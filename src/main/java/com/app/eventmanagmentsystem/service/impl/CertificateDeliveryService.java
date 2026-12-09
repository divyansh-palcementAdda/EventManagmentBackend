package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.exceptions.InvalidRequestException;
import com.app.eventmanagmentsystem.exceptions.ResourceNotFoundException;
import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.CertificateDeliveryStatus;
import com.app.eventmanagmentsystem.model.enums.ChannelDeliveryStatus;
import com.app.eventmanagmentsystem.model.enums.RegistrationStatus;
import com.app.eventmanagmentsystem.repository.CertificateDeliveryRepository;
import com.app.eventmanagmentsystem.repository.CheckInRepository;
import com.app.eventmanagmentsystem.repository.EventDayRepository;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.app.eventmanagmentsystem.util.PassDateFormatter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Schedules and manages durable 1-hour delayed participation certificate deliveries
 * triggered exclusively upon genuine successful check-in transactions.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CertificateDeliveryService {

    private final CertificateDeliveryRepository certificateRepository;
    private final CheckInRepository checkInRepository;
    private final EventDayRepository eventDayRepository;
    private final WhatsAppSettingsService settingsService;

    @Value("${app.certificate.delay-minutes:60}")
    private long certificateDelayMinutes;

    /**
     * Creates one durable delayed certificate job per (attendee, event) with
     * scheduledAt = checkedInAt + 1 hour (configurable via app.certificate.delay-minutes, default 60).
     * Never throws or rolls back the parent check-in transaction.
     */
    public boolean scheduleCertificateAfterCheckIn(CheckIn checkIn, EventPass pass, Attendee attendee, EventDay eventDay) {
        if (checkIn == null || pass == null || checkIn.getCheckedInAt() == null) {
            return false;
        }
        if (attendee == null || attendee.getId() == null) {
            log.info("Skipping certificate scheduling for checkIn {} (pass {} has no attendee identity)",
                    checkIn.getId(), pass.getPassNumber());
            return false;
        }
        if (attendee.getRegistrationStatus() == RegistrationStatus.CANCELLED) {
            log.info("Skipping certificate scheduling for cancelled attendee {}", attendee.getId());
            return false;
        }

        Event event = pass.getEvent();
        if (event == null || event.getId() == null) {
            return false;
        }

        UUID eventId = event.getId();
        UUID attendeeId = attendee.getId();
        String idempotencyKey = buildIdempotencyKey(eventId, attendeeId);

        if (certificateRepository.existsByAttendeeIdAndEventId(attendeeId, eventId)) {
            log.info("Certificate job already scheduled/completed for attendee {} in event {} — preserving original countdown (checkInId={})",
                    attendeeId, eventId, checkIn.getId());
            return false;
        }

        String recipientEmail = (attendee.getEmail() != null && !attendee.getEmail().isBlank())
                ? attendee.getEmail().trim()
                : null;
        String rawMobile = attendee.getMobileNumber();
        String formattedMobile = (rawMobile != null && !rawMobile.isBlank()
                && rawMobile.replaceAll("[^0-9]", "").length() >= 10)
                ? BotsenseApiClient.formatPhoneNumber(rawMobile)
                : null;

        if (recipientEmail == null && formattedMobile == null) {
            log.warn("No email or mobile number present for attendee {} — skipping certificate scheduling", attendeeId);
            return false;
        }

        String eventDateLabel = resolveCheckInEventDateLabel(pass, event, eventDay);
        Instant checkedInAt = checkIn.getCheckedInAt();
        long activeDelayMinutes = resolveActiveCertificateDelayMinutes();
        Instant scheduledAt = checkedInAt.plus(Duration.ofMinutes(activeDelayMinutes));

        CertificateDeliveryJob job = CertificateDeliveryJob.builder()
                .eventId(eventId)
                .passId(pass.getId())
                .attendeeId(attendeeId)
                .checkinId(checkIn.getId())
                .attendeeName(attendee.getFullName() != null ? attendee.getFullName().trim() : "Participant")
                .recipientEmail(recipientEmail)
                .recipientMobile(formattedMobile)
                .passNumber(pass.getPassNumber())
                .eventDateLabel(eventDateLabel)
                .checkedInAt(checkedInAt)
                .scheduledAt(scheduledAt)
                .overallStatus(CertificateDeliveryStatus.SCHEDULED)
                .certGenerated(false)
                .emailStatus(recipientEmail != null ? ChannelDeliveryStatus.PENDING : ChannelDeliveryStatus.SKIPPED)
                .whatsappStatus(formattedMobile != null ? ChannelDeliveryStatus.PENDING : ChannelDeliveryStatus.SKIPPED)
                .idempotencyKey(idempotencyKey)
                .maxAttempts(5)
                .createdAt(Instant.now())
                .build();

        try {
            certificateRepository.saveAndFlush(job);
            log.info("CERTIFICATE_SCHEDULED jobId={} eventId={} attendeeId={} passId={} checkInId={} checkedInAt={} scheduledAt={} emailChannel={} whatsappChannel={}",
                    job.getId(), eventId, attendeeId, pass.getId(), checkIn.getId(),
                    checkedInAt, scheduledAt, job.getEmailStatus(), job.getWhatsappStatus());
            return true;
        } catch (DataIntegrityViolationException e) {
            log.info("Concurrent certificate schedule ignored for attendee {} event {} (unique constraint)", attendeeId, eventId);
            return false;
        } catch (Exception e) {
            log.error("Unexpected error scheduling certificate for checkIn {}: {}", checkIn.getId(), e.getMessage());
            return false;
        }
    }

    public long resolveActiveCertificateDelayMinutes() {
        try {
            WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();
            return Math.max(0, settingsService.resolveCertificateDelayMinutes(settings));
        } catch (Exception e) {
            log.warn("Falling back to property certificate delay ({}m): {}", certificateDelayMinutes, e.getMessage());
            return Math.max(0, certificateDelayMinutes);
        }
    }

    public static String buildIdempotencyKey(UUID eventId, UUID attendeeId) {
        return "CERT:" + eventId + ":" + attendeeId;
    }

    private String resolveCheckInEventDateLabel(EventPass pass, Event event, EventDay checkInDay) {
        if (checkInDay != null && checkInDay.getEventDate() != null) {
            return PassDateFormatter.formatDates(List.of(checkInDay.getEventDate()));
        }
        List<EventDay> allDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());
        return PassDateFormatter.formatEligibilityDate(pass.getValidDays(), event, allDays);
    }

    @PreAuthorize("hasAnyAuthority('WHATSAPP_CONFIG_VIEW', 'PASS_VIEW', 'EVENT_VIEW')")
    @Transactional(readOnly = true)
    public Page<CertificateDeliveryJob> listCertificateJobs(UUID eventId, Pageable pageable) {
        if (eventId != null) {
            return certificateRepository.findByEventIdOrderByCreatedAtDesc(eventId, pageable);
        }
        return certificateRepository.findAll(pageable);
    }

    /**
     * Controlled admin resend/retry for incomplete or failed certificate deliveries.
     * Respects channel independence: already SENT channels are NEVER re-dispatched.
     */
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_MANAGE')")
    @Transactional
    public CertificateDeliveryJob adminResendCertificate(UUID jobId, boolean includeWhatsAppIfUnknown, String operator) {
        CertificateDeliveryJob job = certificateRepository.findById(jobId)
                .orElseThrow(() -> new ResourceNotFoundException("CertificateDeliveryJob", jobId.toString()));

        if (!checkInRepository.existsById(job.getCheckinId())) {
            throw new InvalidRequestException("Associated check-in record no longer exists; certificate cannot be resent.");
        }

        boolean emailNeedsSend = job.getEmailStatus() == ChannelDeliveryStatus.FAILED
                || job.getEmailStatus() == ChannelDeliveryStatus.PENDING;
        boolean waNeedsSend = job.getWhatsappStatus() == ChannelDeliveryStatus.FAILED
                || job.getWhatsappStatus() == ChannelDeliveryStatus.PENDING
                || (includeWhatsAppIfUnknown && job.getWhatsappStatus() == ChannelDeliveryStatus.UNKNOWN);

        if (!emailNeedsSend && !waNeedsSend) {
            throw new InvalidRequestException("All enabled certificate channels are already completed for this attendee.");
        }

        if (job.getEmailStatus() == ChannelDeliveryStatus.FAILED) {
            job.setEmailStatus(ChannelDeliveryStatus.PENDING);
            job.setEmailError(null);
        }
        if (job.getWhatsappStatus() == ChannelDeliveryStatus.FAILED
                || (includeWhatsAppIfUnknown && job.getWhatsappStatus() == ChannelDeliveryStatus.UNKNOWN)) {
            job.setWhatsappStatus(ChannelDeliveryStatus.PENDING);
            job.setWhatsappMediaId(null);
            job.setWhatsappError("Authorized admin resend by " + operator);
        }

        job.setOverallStatus(CertificateDeliveryStatus.SCHEDULED);
        job.setNextRetryAt(null);
        job.setRetryCount(0);
        job.setProcessingLeaseUntil(null);
        job.setUpdatedAt(Instant.now());
        CertificateDeliveryJob saved = certificateRepository.save(job);
        log.info("Admin '{}' authorized certificate resend for job {} (emailStatus={}, whatsappStatus={})",
                operator, saved.getId(), saved.getEmailStatus(), saved.getWhatsappStatus());
        return saved;
    }
}
