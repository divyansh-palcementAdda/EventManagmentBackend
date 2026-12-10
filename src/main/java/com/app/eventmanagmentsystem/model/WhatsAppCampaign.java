package com.app.eventmanagmentsystem.model;

import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignJobStatus;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "whatsapp_campaigns", uniqueConstraints = {
        @UniqueConstraint(name = "uq_wc_idempotency", columnNames = {"idempotency_key"})
}, indexes = {
        @Index(name = "idx_wc_event_type", columnList = "event_id, campaign_type"),
        @Index(name = "idx_wc_status", columnList = "status")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WhatsAppCampaign {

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

    @Column(name = "name", nullable = false, length = 200)
    private String name;

    @Column(name = "template_name", nullable = false, length = 120)
    private String templateName;

    @Column(name = "template_language", nullable = false, length = 20)
    @Builder.Default
    private String templateLanguage = "en";

    @Column(name = "idempotency_key", nullable = false, length = 120)
    private String idempotencyKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 40)
    @Builder.Default
    private WhatsAppCampaignJobStatus status = WhatsAppCampaignJobStatus.SCHEDULED;

    @Column(name = "filter_criteria_json", columnDefinition = "TEXT")
    private String filterCriteriaJson;

    @Column(name = "variable_mappings_json", columnDefinition = "TEXT")
    private String variableMappingsJson;

    @Column(name = "header_media_ref", length = 500)
    private String headerMediaRef;

    @Column(name = "total_recipients", nullable = false)
    @Builder.Default
    private int totalRecipients = 0;

    @Column(name = "expand_completed", nullable = false)
    @Builder.Default
    private boolean expandCompleted = true;

    @Column(name = "last_processed_sequence")
    private Long lastProcessedSequence;

    @Column(name = "processing_lease_until")
    private Instant processingLeaseUntil;

    @Column(name = "created_by", length = 150)
    private String createdBy;

    @Column(name = "scheduled_at")
    private Instant scheduledAt;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at")
    private Instant updatedAt;
}
