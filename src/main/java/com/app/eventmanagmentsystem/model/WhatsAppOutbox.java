package com.app.eventmanagmentsystem.model;

import com.app.eventmanagmentsystem.model.enums.WhatsAppNotificationType;
import com.app.eventmanagmentsystem.model.enums.WhatsAppOutboxStatus;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "whatsapp_outbox", indexes = {
        @Index(name = "idx_wo_status_retry", columnList = "status, next_retry_at"),
        @Index(name = "idx_wo_status_next_created", columnList = "status, next_retry_at, created_at"),
        @Index(name = "idx_wo_status_lease", columnList = "status, processing_lease_until"),
        @Index(name = "idx_wo_reference", columnList = "reference_id, notification_type"),
        @Index(name = "idx_wo_provider_msg", columnList = "provider_message_id")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WhatsAppOutbox {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.RANDOM)
    @Column(name = "id", updatable = false, nullable = false, columnDefinition = "BINARY(16)")
    private UUID id;

    @Column(name = "recipient_mobile", nullable = false, length = 20)
    private String recipientMobile;

    @Column(name = "recipient_name", length = 150)
    private String recipientName;

    @Enumerated(EnumType.STRING)
    @Column(name = "notification_type", nullable = false, length = 40)
    private WhatsAppNotificationType notificationType;

    /**
     * Pass ID or Attendee ID for deduplication and correlation
     */
    @Column(name = "reference_id", length = 36)
    private String referenceId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "event_id")
    private Event event;

    @Column(name = "template_name", nullable = false, length = 100)
    private String templateName;

    @Column(name = "payload", columnDefinition = "TEXT")
    private String payload;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 30)
    @Builder.Default
    private WhatsAppOutboxStatus status = WhatsAppOutboxStatus.PENDING;

    @Column(name = "attempt_count", nullable = false)
    @Builder.Default
    private int attemptCount = 0;

    @Column(name = "max_attempts", nullable = false)
    @Builder.Default
    private int maxAttempts = 5;

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    @Column(name = "last_error_category", length = 50)
    private String lastErrorCategory;

    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    @Column(name = "provider_message_id", length = 100)
    private String providerMessageId;

    @Column(name = "last_dispatch_at")
    private Instant lastDispatchAt;

    @Column(name = "unknown_outcome_at")
    private Instant unknownOutcomeAt;

    @Column(name = "processing_lease_until")
    private Instant processingLeaseUntil;

    @Column(name = "reconciliation_status", length = 50)
    private String reconciliationStatus;

    @Column(name = "reconciliation_attempts", nullable = false)
    @Builder.Default
    private int reconciliationAttempts = 0;

    @Column(name = "correlation_id", length = 64)
    private String correlationId;

    @Column(name = "created_at", nullable = false, updatable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at")
    private Instant updatedAt;
}
