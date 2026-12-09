package com.app.eventmanagmentsystem.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "whatsapp_campaign_audit_logs", indexes = {
        @Index(name = "idx_wcal_event", columnList = "event_id, created_at"),
        @Index(name = "idx_wcal_action", columnList = "action, created_at")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WhatsAppCampaignAuditLog {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.RANDOM)
    @Column(name = "id", updatable = false, nullable = false, columnDefinition = "BINARY(16)")
    private UUID id;

    @Column(name = "event_id", columnDefinition = "BINARY(16)")
    private UUID eventId;

    @Column(name = "campaign_id", columnDefinition = "BINARY(16)")
    private UUID campaignId;

    @Column(name = "delivery_id", columnDefinition = "BINARY(16)")
    private UUID deliveryId;

    @Column(name = "action", nullable = false, length = 80)
    private String action;

    @Column(name = "template_name", length = 120)
    private String templateName;

    @Column(name = "masked_mobile", length = 30)
    private String maskedMobile;

    @Column(name = "operator_username", length = 150)
    private String operatorUsername;

    @Column(name = "provider_message_id", length = 100)
    private String providerMessageId;

    @Column(name = "outcome", nullable = false, length = 40)
    private String outcome;

    @Column(name = "details", columnDefinition = "TEXT")
    private String details;

    @Column(name = "created_at", nullable = false, updatable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();
}
