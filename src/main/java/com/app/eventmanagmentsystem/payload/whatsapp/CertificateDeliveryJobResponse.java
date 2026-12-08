package com.app.eventmanagmentsystem.payload.whatsapp;

import com.app.eventmanagmentsystem.model.CertificateDeliveryJob;
import lombok.Builder;
import lombok.Getter;

import java.time.Instant;
import java.util.UUID;

@Getter
@Builder
public class CertificateDeliveryJobResponse {
    private final UUID id;
    private final UUID eventId;
    private final UUID passId;
    private final UUID attendeeId;
    private final UUID checkinId;
    private final String attendeeName;
    private final String recipientEmail;
    private final String recipientMobile;
    private final String passNumber;
    private final String eventDateLabel;
    private final Instant checkedInAt;
    private final Instant scheduledAt;
    private final String overallStatus;
    private final boolean certGenerated;
    private final String certPdfPath;
    private final String certError;
    private final String emailStatus;
    private final int emailAttemptCount;
    private final Instant emailSentAt;
    private final String emailError;
    private final String whatsappStatus;
    private final int whatsappAttemptCount;
    private final String whatsappProviderMessageId;
    private final String whatsappMediaId;
    private final Instant whatsappSentAt;
    private final String whatsappError;
    private final int retryCount;
    private final int maxAttempts;
    private final Instant nextRetryAt;
    private final Instant completedAt;
    private final Instant createdAt;
    private final Instant updatedAt;

    public static CertificateDeliveryJobResponse fromEntity(CertificateDeliveryJob job) {
        if (job == null) {
            return null;
        }
        return CertificateDeliveryJobResponse.builder()
                .id(job.getId())
                .eventId(job.getEventId())
                .passId(job.getPassId())
                .attendeeId(job.getAttendeeId())
                .checkinId(job.getCheckinId())
                .attendeeName(job.getAttendeeName())
                .recipientEmail(job.getRecipientEmail())
                .recipientMobile(job.getRecipientMobile())
                .passNumber(job.getPassNumber())
                .eventDateLabel(job.getEventDateLabel())
                .checkedInAt(job.getCheckedInAt())
                .scheduledAt(job.getScheduledAt())
                .overallStatus(job.getOverallStatus() != null ? job.getOverallStatus().name() : null)
                .certGenerated(job.isCertGenerated())
                .certPdfPath(job.getCertPdfPath())
                .certError(job.getCertError())
                .emailStatus(job.getEmailStatus() != null ? job.getEmailStatus().name() : null)
                .emailAttemptCount(job.getEmailAttemptCount())
                .emailSentAt(job.getEmailSentAt())
                .emailError(job.getEmailError())
                .whatsappStatus(job.getWhatsappStatus() != null ? job.getWhatsappStatus().name() : null)
                .whatsappAttemptCount(job.getWhatsappAttemptCount())
                .whatsappProviderMessageId(job.getWhatsappProviderMessageId())
                .whatsappMediaId(job.getWhatsappMediaId())
                .whatsappSentAt(job.getWhatsappSentAt())
                .whatsappError(job.getWhatsappError())
                .retryCount(job.getRetryCount())
                .maxAttempts(job.getMaxAttempts())
                .nextRetryAt(job.getNextRetryAt())
                .completedAt(job.getCompletedAt())
                .createdAt(job.getCreatedAt())
                .updatedAt(job.getUpdatedAt())
                .build();
    }
}
