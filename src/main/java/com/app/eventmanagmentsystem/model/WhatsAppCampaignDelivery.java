package com.app.eventmanagmentsystem.model;

import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignDeliveryStatus;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

@Entity
@Table(name = "whatsapp_campaign_deliveries", uniqueConstraints = {
        @UniqueConstraint(name = "uq_wcd_dedup_key", columnNames = {"dedup_key"})
}, indexes = {
        @Index(name = "idx_wcd_due", columnList = "status, scheduled_at, next_retry_at"),
        @Index(name = "idx_wcd_due_sched", columnList = "status, scheduled_at, created_at"),
        @Index(name = "idx_wcd_due_retry", columnList = "status, next_retry_at, created_at"),
        @Index(name = "idx_wcd_event_att_type", columnList = "event_id, attendee_id, campaign_type"),
        @Index(name = "idx_wcd_lease", columnList = "status, processing_lease_until"),
        @Index(name = "idx_wcd_campaign", columnList = "campaign_id, status"),
        @Index(name = "idx_wcd_event_type", columnList = "event_id, campaign_type, status"),
        @Index(name = "idx_wcd_provider_msg", columnList = "provider_message_id"),
        @Index(name = "idx_wcd_artifact", columnList = "artifact_key")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WhatsAppCampaignDelivery {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.RANDOM)
    @Column(name = "id", updatable = false, nullable = false, columnDefinition = "BINARY(16)")
    private UUID id;

    @Column(name = "campaign_id", columnDefinition = "BINARY(16)")
    private UUID campaignId;

    @Column(name = "event_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID eventId;

    @Column(name = "attendee_id", columnDefinition = "BINARY(16)")
    private UUID attendeeId;

    @Column(name = "pass_id", columnDefinition = "BINARY(16)")
    private UUID passId;

    @Enumerated(EnumType.STRING)
    @Column(name = "campaign_type", nullable = false, length = 40)
    private WhatsAppCampaignType campaignType;

    /**
     * Authoritative idempotency & deduplication key:
     * - Automated reminders/itinerary: AUTO:{eventId}:{attendeeId}:{campaignType}
     * - Bulk campaigns: BULK:{campaignId}:{passIdOrAttendeeIdOrMobile}
     */
    @Column(name = "dedup_key", nullable = false, length = 160)
    private String dedupKey;

    @Column(name = "recipient_mobile", nullable = false, length = 20)
    private String recipientMobile;

    @Column(name = "recipient_name", length = 150)
    private String recipientName;

    @Column(name = "template_name", nullable = false, length = 120)
    private String templateName;

    @Column(name = "template_language", nullable = false, length = 20)
    @Builder.Default
    private String templateLanguage = "en";

    @Column(name = "target_event_day_id", columnDefinition = "BINARY(16)")
    private UUID targetEventDayId;

    @Column(name = "target_date")
    private LocalDate targetDate;

    @Column(name = "next_fallback_day_id", columnDefinition = "BINARY(16)")
    private UUID nextFallbackDayId;

    @Column(name = "next_fallback_date")
    private LocalDate nextFallbackDate;

    @Column(name = "scheduled_at", nullable = false)
    private Instant scheduledAt;

    @Column(name = "day_attempt_count", nullable = false)
    @Builder.Default
    private int dayAttemptCount = 0;

    @Column(name = "total_attempt_count", nullable = false)
    @Builder.Default
    private int totalAttemptCount = 0;

    @Column(name = "max_attempts_per_day", nullable = false)
    @Builder.Default
    private int maxAttemptsPerDay = 5;

    @Column(name = "fallback_enabled", nullable = false)
    @Builder.Default
    private boolean fallbackEnabled = true;

    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    @Column(name = "processing_lease_until")
    private Instant processingLeaseUntil;

    @Column(name = "last_dispatch_at")
    private Instant lastDispatchAt;

    @Column(name = "unknown_outcome_at")
    private Instant unknownOutcomeAt;

    @Column(name = "reconciliation_status", length = 50)
    private String reconciliationStatus;

    @Column(name = "reconciliation_attempts", nullable = false)
    @Builder.Default
    private int reconciliationAttempts = 0;

    @Column(name = "provider_message_id", length = 100)
    private String providerMessageId;

    @Column(name = "provider_request_id", length = 100)
    private String providerRequestId;

    @Column(name = "media_id", length = 120)
    private String mediaId;

    @Column(name = "artifact_key", length = 100)
    private String artifactKey;

    @Column(name = "artifact_path", length = 500)
    private String artifactPath;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 40)
    @Builder.Default
    private WhatsAppCampaignDeliveryStatus status = WhatsAppCampaignDeliveryStatus.SCHEDULED;

    @Column(name = "error_code", length = 80)
    private String errorCode;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    @Column(name = "resolved_params_json", columnDefinition = "TEXT")
    private String resolvedParamsJson;

    @Column(name = "attempt_history_json", columnDefinition = "TEXT")
    private String attemptHistoryJson;

    @Column(name = "sent_at")
    private Instant sentAt;

    @Column(name = "delivered_at")
    private Instant deliveredAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at")
    private Instant updatedAt;
}
