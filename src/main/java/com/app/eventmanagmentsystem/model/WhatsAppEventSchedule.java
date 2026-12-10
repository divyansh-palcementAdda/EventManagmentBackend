package com.app.eventmanagmentsystem.model;

import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;
import java.time.LocalTime;
import java.util.UUID;

@Entity
@Table(name = "whatsapp_event_schedules", uniqueConstraints = {
        @UniqueConstraint(name = "uq_wes_event_type", columnNames = {"event_id", "campaign_type"})
}, indexes = {
        @Index(name = "idx_wes_enabled", columnList = "enabled, next_execution_at"),
        @Index(name = "idx_wes_lease", columnList = "enabled, processing_lease_until")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WhatsAppEventSchedule {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.RANDOM)
    @Column(name = "id", updatable = false, nullable = false, columnDefinition = "BINARY(16)")
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "event_id", nullable = false)
    private Event event;

    @Enumerated(EnumType.STRING)
    @Column(name = "campaign_type", nullable = false, length = 40)
    private WhatsAppCampaignType campaignType;

    @Column(name = "enabled", nullable = false)
    @Builder.Default
    private boolean enabled = false;

    @Column(name = "scheduled_time", nullable = false)
    private LocalTime scheduledTime;

    @Column(name = "timezone", nullable = false, length = 60)
    @Builder.Default
    private String timezone = "Asia/Kolkata";

    @Column(name = "template_name", nullable = false, length = 120)
    private String templateName;

    @Column(name = "template_language", nullable = false, length = 20)
    @Builder.Default
    private String templateLanguage = "en";

    @Column(name = "max_attempts", nullable = false)
    @Builder.Default
    private int maxAttempts = 5;

    @Column(name = "fallback_next_eligible_day", nullable = false)
    @Builder.Default
    private boolean fallbackNextEligibleDay = true;

    @Column(name = "use_personalized_image", nullable = false)
    @Builder.Default
    private boolean usePersonalizedImage = true;

    @Column(name = "last_executed_at")
    private Instant lastExecutedAt;

    @Column(name = "next_execution_at")
    private Instant nextExecutionAt;

    @Column(name = "last_execution_status", length = 40)
    private String lastExecutionStatus;

    @Column(name = "last_validation_error", length = 500)
    private String lastValidationError;

    @Column(name = "processing_lease_until")
    private Instant processingLeaseUntil;

    @Column(name = "last_processed_sequence")
    private Long lastProcessedSequence;

    @Column(name = "eligible_recipients_count", nullable = false)
    @Builder.Default
    private int eligibleRecipientsCount = 0;

    @Column(name = "updated_by", length = 150)
    private String updatedBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at")
    private Instant updatedAt;
}
