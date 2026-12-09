package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.config.BotsenseProperties;
import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.*;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseTemplateItem;
import com.app.eventmanagmentsystem.repository.*;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.data.domain.PageRequest;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Durable scheduled worker that processes certificate delivery jobs ONLY once
 * {@code scheduledAt <= now} (1 hour after check-in), handling Email and WhatsApp
 * delivery independently without holding DB transactions open across SMTP/HTTP I/O.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CertificateDeliveryProcessor {

    private static final int BATCH_SIZE = 10;
    private static final Duration LEASE_DURATION = Duration.ofMinutes(2);

    private final CertificateDeliveryRepository certificateRepository;
    private final CheckInRepository checkInRepository;
    private final EventPassRepository passRepository;
    private final AttendeeRepository attendeeRepository;
    private final WhatsAppSettingsService settingsService;
    private final WhatsAppMessageLogRepository whatsAppLogRepository;
    private final BotsenseApiClient botsenseApiClient;
    private final BotsenseProperties botsenseProperties;
    private final CertificateGenerationService certificateGenerationService;
    private final JavaMailSender mailSender;
    private final TransactionTemplate transactionTemplate;

    @Value("${app.mail.from:noreply@eventpass.local}")
    private String fromAddress;

    @Scheduled(fixedDelayString = "${app.certificate.outbox.poll-delay-ms:30000}",
               initialDelayString = "${app.certificate.outbox.initial-delay-ms:30000}")
    public void processDueCertificates() {
        recoverExpiredProcessingLeases();

        Instant now = Instant.now();
        List<UUID> dueIds = certificateRepository.findDueJobIds(
                now,
                List.of(CertificateDeliveryStatus.SCHEDULED, CertificateDeliveryStatus.PARTIALLY_SENT),
                CertificateDeliveryStatus.RETRY_WAIT,
                PageRequest.of(0, BATCH_SIZE)
        );

        if (dueIds == null || dueIds.isEmpty()) {
            return;
        }

        for (UUID id : dueIds) {
            Instant leaseUntil = Instant.now().plus(LEASE_DURATION);
            int claimed = claimAtomically(id, leaseUntil, Instant.now());
            if (claimed > 0) {
                processClaimedJob(id);
            }
        }
    }

    @Transactional
    public int claimAtomically(UUID id, Instant leaseUntil, Instant now) {
        return certificateRepository.claimJobAtomically(
                id,
                List.of(CertificateDeliveryStatus.SCHEDULED, CertificateDeliveryStatus.PARTIALLY_SENT, CertificateDeliveryStatus.RETRY_WAIT),
                CertificateDeliveryStatus.PROCESSING,
                leaseUntil,
                now
        );
    }

    @Transactional
    public void recoverExpiredProcessingLeases() {
        Instant now = Instant.now();
        List<CertificateDeliveryJob> expired = certificateRepository.findExpiredProcessingJobs(
                CertificateDeliveryStatus.PROCESSING, now);
        for (CertificateDeliveryJob job : expired) {
            log.warn("Certificate job {} lease expired while PROCESSING; recovering safely", job.getId());
            if (job.getWhatsappStatus() == ChannelDeliveryStatus.PENDING) {
                // Unknown whether WhatsApp POST completed before crash/restart — mark UNKNOWN so we don't duplicate
                job.setWhatsappStatus(ChannelDeliveryStatus.UNKNOWN);
                job.setWhatsappError("Lease expired during PROCESSING; WhatsApp delivery outcome unknown.");
            }
            job.setProcessingLeaseUntil(null);
            job.setOverallStatus(job.getWhatsappStatus() == ChannelDeliveryStatus.UNKNOWN
                    ? CertificateDeliveryStatus.UNKNOWN
                    : CertificateDeliveryStatus.RETRY_WAIT);
            job.setNextRetryAt(now.plusSeconds(60));
            job.setUpdatedAt(now);
            certificateRepository.save(job);
        }
    }

    public void processClaimedJob(UUID jobId) {
        CertificateDeliveryJob job = certificateRepository.findById(jobId).orElse(null);
        if (job == null) {
            return;
        }

        // 1. Authoritative eligibility verification before generating/sending
        final CertificateDeliveryJob initialJob = job;
        EligibilityOutcome eligibility = transactionTemplate.execute(status -> verifyEligibility(initialJob));
        if (eligibility == null || !eligibility.eligible) {
            String reason = eligibility != null ? eligibility.reason : "Check-in no longer eligible";
            cancelJob(job.getId(), reason);
            return;
        }

        // 2. Generate or load cached certificate PDF + PNG
        byte[] pdfBytes;
        byte[] pngBytes;
        try {
            CertificateGenerationService.CertificateArtifact artifact = certificateGenerationService.getOrGenerateCertificate(
                    job.getEventId(), job.getPassId(), eligibility.attendeeName, false);
            pdfBytes = artifact.getPdfBytes();
            pngBytes = artifact.getPngBytes();
            transactionTemplate.executeWithoutResult(status -> {
                CertificateDeliveryJob j = certificateRepository.findById(jobId).orElse(null);
                if (j != null) {
                    j.setCertGenerated(true);
                    j.setCertPdfPath(artifact.getPdfPath());
                    j.setCertPngPath(artifact.getPngPath());
                    j.setCertError(null);
                    j.setUpdatedAt(Instant.now());
                    certificateRepository.save(j);
                }
            });
        } catch (Exception genEx) {
            log.error("Certificate generation failed for job {} (pass {}): {}", jobId, job.getPassId(), genEx.getMessage());
            recordGenerationFailure(jobId, genEx.getMessage());
            return;
        }

        // Reload fresh snapshot before independent channel dispatches
        job = certificateRepository.findById(jobId).orElse(null);
        if (job == null) {
            return;
        }

        boolean emailRetryNeeded = false;
        boolean waRetryNeeded = false;
        boolean waPausedBySetting = false;

        // 3. Independent Email Channel (PDF attachment named certificate.pdf)
        if (job.getEmailStatus() == ChannelDeliveryStatus.PENDING || job.getEmailStatus() == ChannelDeliveryStatus.FAILED) {
            if (eligibility.recipientEmail == null || eligibility.recipientEmail.isBlank()) {
                markEmailSkipped(jobId);
            } else {
                emailRetryNeeded = deliverEmail(job, eligibility.attendeeName, eligibility.recipientEmail, pdfBytes);
            }
        }

        // 4. Independent WhatsApp Channel (certificate PNG image via Botsense)
        if (job.getWhatsappStatus() == ChannelDeliveryStatus.PENDING || job.getWhatsappStatus() == ChannelDeliveryStatus.FAILED) {
            WhatsAppNotificationSettings settings = transactionTemplate.execute(status -> settingsService.getOrCreateSettings());
            if (settings == null || !settings.isIntegrationEnabled() || !settings.isCertificateNotificationEnabled()) {
                waPausedBySetting = true;
                log.info("Certificate WhatsApp delivery paused for job {} (integrationEnabled={}, certEnabled={})",
                        jobId,
                        settings != null && settings.isIntegrationEnabled(),
                        settings != null && settings.isCertificateNotificationEnabled());
            } else if (eligibility.recipientMobile == null || eligibility.recipientMobile.isBlank()) {
                markWhatsAppSkipped(jobId);
            } else {
                waRetryNeeded = deliverWhatsApp(job, eligibility.attendeeName, eligibility.recipientMobile, pngBytes, settings);
            }
        }

        finalizeJobState(jobId, emailRetryNeeded, waRetryNeeded, waPausedBySetting);
    }

    private EligibilityOutcome verifyEligibility(CertificateDeliveryJob job) {
        CheckIn checkIn = checkInRepository.findById(job.getCheckinId()).orElse(null);
        if (checkIn == null) {
            return EligibilityOutcome.ineligible("Associated check-in record not found.");
        }
        EventPass pass = passRepository.findById(job.getPassId()).orElse(null);
        if (pass == null) {
            return EligibilityOutcome.ineligible("Associated pass not found.");
        }
        if (!pass.getEvent().getId().equals(job.getEventId())) {
            return EligibilityOutcome.ineligible("Pass no longer belongs to event.");
        }
        if (pass.getStatus() == PassStatus.REVOKED || pass.getStatus() == PassStatus.NOT_ACTIVATED) {
            return EligibilityOutcome.ineligible("Pass status invalid for certificate: " + pass.getStatus());
        }
        Attendee attendee = attendeeRepository.findById(job.getAttendeeId()).orElse(null);
        if (attendee == null || attendee.getRegistrationStatus() == RegistrationStatus.CANCELLED) {
            return EligibilityOutcome.ineligible("Attendee missing or registration cancelled.");
        }
        String name = (attendee.getFullName() != null && !attendee.getFullName().isBlank())
                ? attendee.getFullName().trim()
                : job.getAttendeeName();
        String email = (attendee.getEmail() != null && !attendee.getEmail().isBlank())
                ? attendee.getEmail().trim()
                : job.getRecipientEmail();
        String mobile = (attendee.getMobileNumber() != null && !attendee.getMobileNumber().isBlank())
                ? BotsenseApiClient.formatPhoneNumber(attendee.getMobileNumber())
                : job.getRecipientMobile();
        return EligibilityOutcome.valid(name, email, mobile);
    }

    private boolean deliverEmail(CertificateDeliveryJob job, String attendeeName, String recipientEmail, byte[] pdfBytes) {
        try {
            MimeMessage mimeMessage = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true, "UTF-8");
            helper.setFrom(fromAddress);
            helper.setTo(recipientEmail);
            helper.setSubject("Your Renaissance Coffee Festival 2026 Participation Certificate");

            String body = "Hello " + attendeeName + ",\n\n"
                    + "Thank you for being a part of Renaissance Coffee Festival 2026!\n\n"
                    + "We are delighted to share your personalized Participation Certificate with you.\n\n"
                    + "Your presence made RCF 2026 special, bringing together coffee, culture and community.\n\n"
                    + "Please find your certificate attached to this email. You can download and save it for your records.\n\n"
                    + "Thank you for celebrating with us!\n\n"
                    + "Warm regards,\n"
                    + "Team Renaissance University";

            helper.setText(body, false);
            helper.addAttachment(CertificateGenerationService.CERTIFICATE_FILENAME,
                    new ByteArrayResource(pdfBytes), "application/pdf");

            mailSender.send(mimeMessage);

            transactionTemplate.executeWithoutResult(status -> {
                CertificateDeliveryJob j = certificateRepository.findById(job.getId()).orElse(null);
                if (j != null) {
                    j.setEmailStatus(ChannelDeliveryStatus.SENT);
                    j.setEmailAttemptCount(j.getEmailAttemptCount() + 1);
                    j.setEmailSentAt(Instant.now());
                    j.setEmailError(null);
                    j.setUpdatedAt(Instant.now());
                    certificateRepository.save(j);
                }
            });
            log.info("Certificate PDF email delivered for job {} (pass {})", job.getId(), job.getPassNumber());
            return false;
        } catch (Exception e) {
            String safeErr = truncate(e.getMessage(), 450);
            transactionTemplate.executeWithoutResult(status -> {
                CertificateDeliveryJob j = certificateRepository.findById(job.getId()).orElse(null);
                if (j != null) {
                    j.setEmailAttemptCount(j.getEmailAttemptCount() + 1);
                    j.setEmailStatus(ChannelDeliveryStatus.FAILED);
                    j.setEmailError(safeErr);
                    j.setUpdatedAt(Instant.now());
                    certificateRepository.save(j);
                }
            });
            log.warn("Certificate email delivery failed for job {}: {}", job.getId(), safeErr);
            return true;
        }
    }

    /**
     * Sends personalized certificate PNG image via Botsense using an APPROVED IMAGE-header template.
     * PDF is reserved for Email only; WhatsApp sends the certificate image + message body.
     * Never sends unapproved templates or non-IMAGE templates.
     * Returns true if a bounded retry should be scheduled.
     */
    private boolean deliverWhatsApp(CertificateDeliveryJob job, String attendeeName, String recipientMobile,
                                    byte[] pngBytes, WhatsAppNotificationSettings settings) {
        if (!botsenseApiClient.isConfigured()) {
            saveWhatsAppFailure(job.getId(), ChannelDeliveryStatus.FAILED, "NOT_CONFIGURED",
                    "Botsense API credentials not configured.", null, recipientMobile, resolveCertificateTemplateName(settings));
            return false;
        }
        if (pngBytes == null || pngBytes.length == 0) {
            saveWhatsAppFailure(job.getId(), ChannelDeliveryStatus.FAILED, "IMAGE_GENERATION_ERROR",
                    "Certificate PNG image bytes unavailable.", null, recipientMobile, resolveCertificateTemplateName(settings));
            return true;
        }

        String templateName = resolveCertificateTemplateName(settings);
        String templateLang = resolveCertificateTemplateLanguage(settings);

        // 1. Validate live template metadata to guarantee an APPROVED IMAGE-header template exists
        BotsenseTemplateItem liveTpl = findLiveTemplate(templateName, templateLang);
        if (liveTpl != null) {
            if (liveTpl.getStatus() != null && !"APPROVED".equalsIgnoreCase(liveTpl.getStatus())) {
                saveWhatsAppFailure(job.getId(), ChannelDeliveryStatus.FAILED, "TEMPLATE_NOT_APPROVED",
                        "WhatsApp certificate template '" + templateName + "' is not APPROVED (status=" + liveTpl.getStatus() + ").",
                        null, recipientMobile, templateName);
                return false;
            }
            String headerType = WhatsAppNotificationService.resolveTemplateHeaderType(liveTpl);
            if (!"IMAGE".equalsIgnoreCase(headerType) && !"MEDIA".equalsIgnoreCase(headerType)) {
                saveWhatsAppFailure(job.getId(), ChannelDeliveryStatus.FAILED, "INCOMPATIBLE_HEADER_TYPE",
                        "Certificate template '" + templateName + "' has headerType=" + headerType
                                + " instead of IMAGE. Select an approved IMAGE-header template for WhatsApp certificate image delivery.",
                        null, recipientMobile, templateName);
                return false;
            }
        } else {
            // Do not send unverified template blindly when live provider templates list does not contain it
            List<BotsenseTemplateItem> available = safeListTemplates();
            if (!available.isEmpty()) {
                saveWhatsAppFailure(job.getId(), ChannelDeliveryStatus.FAILED, "TEMPLATE_NOT_FOUND",
                        "No approved IMAGE-header template named '" + templateName + "' found in Botsense.",
                        null, recipientMobile, templateName);
                return false;
            }
        }

        // Align language with Botsense's live translation code (e.g. en_US vs en) to avoid Meta #132001
        String effectiveLang = (liveTpl != null && liveTpl.getLanguage() != null && !liveTpl.getLanguage().isBlank())
                ? liveTpl.getLanguage().trim()
                : templateLang;

        // 2. Obtain media reference: uploadMedia (image/png) once or fall back to public HTTPS PNG endpoint
        String mediaId = job.getWhatsappMediaId();
        if (mediaId == null || mediaId.isBlank()) {
            try {
                mediaId = botsenseApiClient.uploadMedia(
                        pngBytes, CertificateGenerationService.CERTIFICATE_IMAGE_FILENAME, "image/png");
                final String cachedMediaId = mediaId;
                transactionTemplate.executeWithoutResult(status -> {
                    CertificateDeliveryJob j = certificateRepository.findById(job.getId()).orElse(null);
                    if (j != null) {
                        j.setWhatsappMediaId(cachedMediaId);
                        j.setUpdatedAt(Instant.now());
                        certificateRepository.save(j);
                    }
                });
            } catch (Exception uploadEx) {
                log.warn("Botsense image upload failed for job {} (falling back to HTTPS certificate image URL): {}",
                        job.getId(), uploadEx.getMessage());
            }
        }

        // 3. Build compliant IMAGE-header + 3-body-param template components
        // Leadsense schema strictly requires image.id to be [integer, null] (never "ls_med_..." strings).
        Long numericMediaId = BotsenseApiClient.parseNumericId(mediaId);
        String imageLink = null;
        if (numericMediaId == null) {
            if (mediaId != null && mediaId.trim().toLowerCase().startsWith("https://")) {
                imageLink = mediaId.trim();
            } else {
                imageLink = buildPublicCertificateImageUrl(job.getPassId());
            }
            log.info("Certificate job {} using HTTPS image.link={} (rawMediaId={})",
                    job.getId(), BotsenseApiClient.sanitizeUrlForLog(imageLink), mediaId);
        }
        List<BotsenseMessageRequest.Component> components = buildCertificateTemplateComponents(
                liveTpl, numericMediaId, imageLink, attendeeName, job.getPassNumber(), job.getEventDateLabel());

        BotsenseMessageResponse response = botsenseApiClient.sendTemplateMessage(
                recipientMobile, templateName, effectiveLang, components);

        if (response != null && response.getError() == null) {
            String providerMsgId = response.resolveMessageId();
            transactionTemplate.executeWithoutResult(status -> {
                CertificateDeliveryJob j = certificateRepository.findById(job.getId()).orElse(null);
                if (j != null) {
                    j.setWhatsappStatus(ChannelDeliveryStatus.SENT);
                    j.setWhatsappAttemptCount(j.getWhatsappAttemptCount() + 1);
                    j.setWhatsappProviderMessageId(providerMsgId);
                    j.setWhatsappSentAt(Instant.now());
                    j.setWhatsappError(null);
                    j.setUpdatedAt(Instant.now());
                    certificateRepository.save(j);
                }
                whatsAppLogRepository.save(WhatsAppMessageLog.builder()
                        .recipientMobile(recipientMobile)
                        .notificationType(WhatsAppNotificationType.CERTIFICATE)
                        .eventId(job.getEventId())
                        .passId(job.getPassId())
                        .attendeeId(job.getAttendeeId())
                        .templateName(templateName)
                        .providerMessageId(providerMsgId)
                        .status("SENT")
                        .sentAt(Instant.now())
                        .build());
            });
            log.info("Certificate WhatsApp template sent for job {} (providerMessageId={}, recipient={})",
                    job.getId(), providerMsgId, BotsenseApiClient.maskPhone(recipientMobile));
            return false;
        }

        BotsenseMessageResponse.ErrorDetails err = response != null ? response.getError() : null;
        String errCode = err != null && err.getCode() != null ? err.getCode().toUpperCase() : "SEND_FAILED";
        String errMsg = err != null && err.resolveDetailedMessage() != null && !err.resolveDetailedMessage().isBlank()
                ? err.resolveDetailedMessage()
                : "Provider rejected WhatsApp certificate dispatch.";
        Integer httpStatus = err != null ? err.getHttpStatus() : null;

        boolean isTimeout = "READ_TIMEOUT".equals(errCode)
                || errMsg.toLowerCase().contains("read timed out")
                || (httpStatus != null && httpStatus == 504);

        if (isTimeout) {
            saveWhatsAppFailure(job.getId(), ChannelDeliveryStatus.UNKNOWN, "READ_TIMEOUT",
                    "Read timed out waiting for Botsense response; delivery outcome unknown.",
                    null, recipientMobile, templateName);
            return false; // NEVER blindly retry uncertain timeout
        }

        boolean isPermanent = WhatsAppOutboxProcessor.isPermanentFailure(response, null);
        saveWhatsAppFailure(job.getId(), ChannelDeliveryStatus.FAILED, errCode, truncate(errMsg, 450),
                null, recipientMobile, templateName);
        return !isPermanent;
    }

    private String buildPublicCertificateImageUrl(UUID passId) {
        String baseUrl = botsenseProperties.getMediaPublicBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "https://event.areyoureporting.com";
        }
        baseUrl = WhatsAppNotificationService.sanitizePublicBaseUrl(baseUrl);
        return baseUrl + "/api/v1/passes/" + passId + "/whatsapp-certificate-image";
    }

    private List<BotsenseMessageRequest.Component> buildCertificateTemplateComponents(
            BotsenseTemplateItem liveTpl, Long numericMediaId, String imageLink,
            String attendeeName, String passNumber, String eventDate) {
        List<BotsenseMessageRequest.Component> components = new ArrayList<>();

        // Header: integer Meta IMAGE media ID OR public HTTPS PNG link (never non-integer string ID)
        BotsenseMessageRequest.MediaContent.MediaContentBuilder imgBuilder =
                BotsenseMessageRequest.MediaContent.builder();
        if (numericMediaId != null) {
            imgBuilder.id(numericMediaId);
        } else if (imageLink != null && !imageLink.isBlank()) {
            imgBuilder.link(imageLink);
        }

        components.add(BotsenseMessageRequest.Component.builder()
                .type("header")
                .parameters(List.of(
                        BotsenseMessageRequest.Parameter.builder()
                                .type("image")
                                .image(imgBuilder.build())
                                .build()
                ))
                .build());

        // Body parameters: {{1}} Attendee Name, {{2}} Pass Number, {{3}} Event Date
        String[] defaults = {
                WhatsAppNotificationService.sanitizeMetaTextParam(attendeeName),
                WhatsAppNotificationService.sanitizeMetaTextParam(passNumber),
                WhatsAppNotificationService.sanitizeMetaTextParam(eventDate)
        };

        List<String> placeholders = liveTpl != null
                ? WhatsAppNotificationService.extractPlaceholders(WhatsAppNotificationService.resolveTemplateBodyText(liveTpl))
                : List.of("1", "2", "3");
        if (placeholders.isEmpty()) {
            placeholders = List.of("1", "2", "3");
        }
        boolean isNamed = liveTpl != null && WhatsAppNotificationService.isNamedTemplate(liveTpl, placeholders);

        List<BotsenseMessageRequest.Parameter> bodyParams = new ArrayList<>();
        for (int i = 0; i < placeholders.size(); i++) {
            String key = placeholders.get(i);
            String val = i < defaults.length ? defaults[i] : defaults[0];
            BotsenseMessageRequest.Parameter.ParameterBuilder pb = BotsenseMessageRequest.Parameter.builder()
                    .type("text")
                    .text(val);
            if (isNamed) {
                pb.parameterName(key);
            }
            bodyParams.add(pb.build());
        }

        components.add(BotsenseMessageRequest.Component.builder()
                .type("body")
                .parameters(bodyParams)
                .build());
        return components;
    }

    private void saveWhatsAppFailure(UUID jobId, ChannelDeliveryStatus status, String errCode, String errMsg,
                                     String providerMsgId, String recipientMobile, String templateName) {
        transactionTemplate.executeWithoutResult(tx -> {
            CertificateDeliveryJob j = certificateRepository.findById(jobId).orElse(null);
            if (j != null) {
                j.setWhatsappStatus(status);
                j.setWhatsappAttemptCount(j.getWhatsappAttemptCount() + 1);
                j.setWhatsappProviderMessageId(providerMsgId);
                j.setWhatsappError(errMsg);
                j.setUpdatedAt(Instant.now());
                certificateRepository.save(j);

                whatsAppLogRepository.save(WhatsAppMessageLog.builder()
                        .recipientMobile(recipientMobile)
                        .notificationType(WhatsAppNotificationType.CERTIFICATE)
                        .eventId(j.getEventId())
                        .passId(j.getPassId())
                        .attendeeId(j.getAttendeeId())
                        .templateName(templateName)
                        .status(status == ChannelDeliveryStatus.UNKNOWN ? "UNKNOWN" : "FAILED")
                        .errorCode(errCode)
                        .errorMessage(errMsg)
                        .failedAt(status == ChannelDeliveryStatus.FAILED ? Instant.now() : null)
                        .build());
            }
        });
    }

    private void finalizeJobState(UUID jobId, boolean emailRetryNeeded, boolean waRetryNeeded, boolean waPausedBySetting) {
        transactionTemplate.executeWithoutResult(status -> {
            CertificateDeliveryJob j = certificateRepository.findById(jobId).orElse(null);
            if (j == null) return;

            Instant now = Instant.now();
            j.setProcessingLeaseUntil(null);
            j.setUpdatedAt(now);

            boolean emailDone = j.getEmailStatus() == ChannelDeliveryStatus.SENT
                    || j.getEmailStatus() == ChannelDeliveryStatus.SKIPPED
                    || j.getEmailStatus() == ChannelDeliveryStatus.CANCELLED;
            boolean waDone = j.getWhatsappStatus() == ChannelDeliveryStatus.SENT
                    || j.getWhatsappStatus() == ChannelDeliveryStatus.DELIVERED
                    || j.getWhatsappStatus() == ChannelDeliveryStatus.SKIPPED
                    || j.getWhatsappStatus() == ChannelDeliveryStatus.CANCELLED;

            if (emailDone && waDone) {
                j.setOverallStatus(CertificateDeliveryStatus.COMPLETED);
                j.setCompletedAt(now);
                j.setNextRetryAt(null);
            } else if (emailRetryNeeded || waRetryNeeded) {
                int attempts = j.getRetryCount() + 1;
                j.setRetryCount(attempts);
                if (attempts >= j.getMaxAttempts()) {
                    j.setOverallStatus(CertificateDeliveryStatus.FAILED);
                    j.setNextRetryAt(null);
                } else {
                    long backoffMinutes = (long) Math.min(60, Math.pow(2, attempts));
                    j.setOverallStatus(CertificateDeliveryStatus.RETRY_WAIT);
                    j.setNextRetryAt(now.plusSeconds(backoffMinutes * 60));
                }
            } else if (j.getWhatsappStatus() == ChannelDeliveryStatus.UNKNOWN) {
                j.setOverallStatus(CertificateDeliveryStatus.UNKNOWN);
                j.setNextRetryAt(null);
            } else if (waPausedBySetting && emailDone) {
                j.setOverallStatus(CertificateDeliveryStatus.PARTIALLY_SENT);
                j.setNextRetryAt(now.plusSeconds(60));
            } else if (waPausedBySetting) {
                j.setOverallStatus(CertificateDeliveryStatus.SCHEDULED);
                j.setNextRetryAt(now.plusSeconds(60));
            } else {
                j.setOverallStatus(emailDone || waDone ? CertificateDeliveryStatus.PARTIALLY_SENT : CertificateDeliveryStatus.FAILED);
                j.setNextRetryAt(null);
            }
            certificateRepository.save(j);
        });
    }

    private void recordGenerationFailure(UUID jobId, String errorMsg) {
        transactionTemplate.executeWithoutResult(status -> {
            CertificateDeliveryJob j = certificateRepository.findById(jobId).orElse(null);
            if (j == null) return;
            Instant now = Instant.now();
            int attempts = j.getRetryCount() + 1;
            j.setRetryCount(attempts);
            j.setCertError(truncate(errorMsg, 500));
            j.setProcessingLeaseUntil(null);
            j.setUpdatedAt(now);
            if (attempts >= j.getMaxAttempts()) {
                j.setOverallStatus(CertificateDeliveryStatus.FAILED);
                j.setNextRetryAt(null);
            } else {
                long backoffMinutes = (long) Math.min(60, Math.pow(2, attempts));
                j.setOverallStatus(CertificateDeliveryStatus.RETRY_WAIT);
                j.setNextRetryAt(now.plusSeconds(backoffMinutes * 60));
            }
            certificateRepository.save(j);
        });
    }

    private void cancelJob(UUID jobId, String reason) {
        transactionTemplate.executeWithoutResult(status -> {
            CertificateDeliveryJob j = certificateRepository.findById(jobId).orElse(null);
            if (j != null) {
                j.setOverallStatus(CertificateDeliveryStatus.CANCELLED);
                if (j.getEmailStatus() == ChannelDeliveryStatus.PENDING) {
                    j.setEmailStatus(ChannelDeliveryStatus.CANCELLED);
                }
                if (j.getWhatsappStatus() == ChannelDeliveryStatus.PENDING) {
                    j.setWhatsappStatus(ChannelDeliveryStatus.CANCELLED);
                }
                j.setCertError(truncate(reason, 500));
                j.setProcessingLeaseUntil(null);
                j.setUpdatedAt(Instant.now());
                certificateRepository.save(j);
            }
        });
        log.info("Cancelled certificate job {}: {}", jobId, reason);
    }

    private void markEmailSkipped(UUID jobId) {
        transactionTemplate.executeWithoutResult(status -> {
            CertificateDeliveryJob j = certificateRepository.findById(jobId).orElse(null);
            if (j != null) {
                j.setEmailStatus(ChannelDeliveryStatus.SKIPPED);
                j.setUpdatedAt(Instant.now());
                certificateRepository.save(j);
            }
        });
    }

    private void markWhatsAppSkipped(UUID jobId) {
        transactionTemplate.executeWithoutResult(status -> {
            CertificateDeliveryJob j = certificateRepository.findById(jobId).orElse(null);
            if (j != null) {
                j.setWhatsappStatus(ChannelDeliveryStatus.SKIPPED);
                j.setUpdatedAt(Instant.now());
                certificateRepository.save(j);
            }
        });
    }

    private String resolveCertificateTemplateName(WhatsAppNotificationSettings settings) {
        String envOverride = botsenseProperties.getCertificateTemplateName();
        if (envOverride != null && !envOverride.isBlank()) {
            return envOverride.trim();
        }
        return (settings != null && settings.getCertificateTemplateName() != null && !settings.getCertificateTemplateName().isBlank())
                ? settings.getCertificateTemplateName().trim()
                : "rcf_checkin_certificate_0812";
    }

    private String resolveCertificateTemplateLanguage(WhatsAppNotificationSettings settings) {
        String envOverride = botsenseProperties.getCertificateTemplateName();
        if (envOverride != null && !envOverride.isBlank()
                && botsenseProperties.getCertificateTemplateLanguage() != null
                && !botsenseProperties.getCertificateTemplateLanguage().isBlank()) {
            return botsenseProperties.getCertificateTemplateLanguage().trim();
        }
        return (settings != null && settings.getCertificateTemplateLanguage() != null && !settings.getCertificateTemplateLanguage().isBlank())
                ? settings.getCertificateTemplateLanguage().trim()
                : "en";
    }

    private List<BotsenseTemplateItem> safeListTemplates() {
        try {
            List<BotsenseTemplateItem> list = botsenseApiClient.listTemplates();
            return list != null ? list : List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    private BotsenseTemplateItem findLiveTemplate(String name, String lang) {
        List<BotsenseTemplateItem> list = safeListTemplates();
        BotsenseTemplateItem fallback = null;
        for (BotsenseTemplateItem item : list) {
            if (item.getName() != null && item.getName().equalsIgnoreCase(name)) {
                if (lang != null && item.getLanguage() != null && item.getLanguage().equalsIgnoreCase(lang)) {
                    return item;
                }
                if (fallback == null) {
                    fallback = item;
                }
            }
        }
        return fallback;
    }

    private String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static class EligibilityOutcome {
        final boolean eligible;
        final String reason;
        final String attendeeName;
        final String recipientEmail;
        final String recipientMobile;

        private EligibilityOutcome(boolean eligible, String reason, String attendeeName,
                                   String recipientEmail, String recipientMobile) {
            this.eligible = eligible;
            this.reason = reason;
            this.attendeeName = attendeeName;
            this.recipientEmail = recipientEmail;
            this.recipientMobile = recipientMobile;
        }

        static EligibilityOutcome valid(String attendeeName, String email, String mobile) {
            return new EligibilityOutcome(true, null, attendeeName, email, mobile);
        }

        static EligibilityOutcome ineligible(String reason) {
            return new EligibilityOutcome(false, reason, null, null, null);
        }
    }
}
