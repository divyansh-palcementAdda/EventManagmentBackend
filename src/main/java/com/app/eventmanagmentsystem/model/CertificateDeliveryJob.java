package com.app.eventmanagmentsystem.model;

import com.app.eventmanagmentsystem.model.enums.CertificateDeliveryStatus;
import com.app.eventmanagmentsystem.model.enums.ChannelDeliveryStatus;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;
import java.util.UUID;

/**
 * Durable database-backed 1-hour delayed job for generating a personalized
 * participation certificate PDF and delivering it independently via Email and WhatsApp.
 */
@Entity
@Table(name = "certificate_delivery_jobs", indexes = {
        @Index(name = "idx_cert_due", columnList = "overall_status, scheduled_at, next_retry_at"),
        @Index(name = "idx_cert_lease", columnList = "overall_status, processing_lease_until"),
        @Index(name = "idx_cert_event", columnList = "event_id"),
        @Index(name = "idx_cert_checkin", columnList = "checkin_id")
}, uniqueConstraints = {
        @UniqueConstraint(name = "uq_cert_attendee_event", columnNames = {"attendee_id", "event_id"}),
        @UniqueConstraint(name = "uq_cert_idempotency_key", columnNames = {"idempotency_key"})
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CertificateDeliveryJob {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.RANDOM)
    @Column(name = "id", updatable = false, nullable = false, columnDefinition = "BINARY(16)")
    private UUID id;

    @Column(name = "event_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID eventId;

    @Column(name = "pass_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID passId;

    @Column(name = "attendee_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID attendeeId;

    @Column(name = "checkin_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID checkinId;

    @Column(name = "attendee_name", nullable = false, length = 150)
    private String attendeeName;

    @Column(name = "recipient_email", length = 180)
    private String recipientEmail;

    @Column(name = "recipient_mobile", length = 25)
    private String recipientMobile;

    @Column(name = "pass_number", nullable = false, length = 100)
    private String passNumber;

    @Column(name = "event_date_label", nullable = false, length = 150)
    private String eventDateLabel;

    @Column(name = "checked_in_at", nullable = false)
    private Instant checkedInAt;

    @Column(name = "scheduled_at", nullable = false)
    private Instant scheduledAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "overall_status", nullable = false, length = 30)
    @Builder.Default
    private CertificateDeliveryStatus overallStatus = CertificateDeliveryStatus.SCHEDULED;

    @Column(name = "cert_generated", nullable = false)
    @Builder.Default
    private boolean certGenerated = false;

    @Column(name = "cert_pdf_path", length = 500)
    private String certPdfPath;

    @Column(name = "cert_png_path", length = 500)
    private String certPngPath;

    @Column(name = "cert_error", columnDefinition = "TEXT")
    private String certError;

    @Enumerated(EnumType.STRING)
    @Column(name = "email_status", nullable = false, length = 30)
    @Builder.Default
    private ChannelDeliveryStatus emailStatus = ChannelDeliveryStatus.PENDING;

    @Column(name = "email_attempt_count", nullable = false)
    @Builder.Default
    private int emailAttemptCount = 0;

    @Column(name = "email_sent_at")
    private Instant emailSentAt;

    @Column(name = "email_error", length = 500)
    private String emailError;

    @Enumerated(EnumType.STRING)
    @Column(name = "whatsapp_status", nullable = false, length = 30)
    @Builder.Default
    private ChannelDeliveryStatus whatsappStatus = ChannelDeliveryStatus.PENDING;

    @Column(name = "whatsapp_attempt_count", nullable = false)
    @Builder.Default
    private int whatsappAttemptCount = 0;

    @Column(name = "whatsapp_provider_message_id", length = 100)
    private String whatsappProviderMessageId;

    @Column(name = "whatsapp_media_id", length = 120)
    private String whatsappMediaId;

    @Column(name = "whatsapp_sent_at")
    private Instant whatsappSentAt;

    @Column(name = "whatsapp_error", columnDefinition = "TEXT")
    private String whatsappError;

    @Column(name = "retry_count", nullable = false)
    @Builder.Default
    private int retryCount = 0;

    @Column(name = "max_attempts", nullable = false)
    @Builder.Default
    private int maxAttempts = 5;

    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    @Column(name = "processing_lease_until")
    private Instant processingLeaseUntil;

    @Column(name = "idempotency_key", nullable = false, length = 120)
    private String idempotencyKey;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at")
    private Instant updatedAt;
}
