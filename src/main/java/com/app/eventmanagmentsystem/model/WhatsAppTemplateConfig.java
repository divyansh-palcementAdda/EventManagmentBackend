package com.app.eventmanagmentsystem.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "whatsapp_template_configs", uniqueConstraints = {
        @UniqueConstraint(name = "uq_wtc_template_key", columnNames = {"template_key"}),
        @UniqueConstraint(name = "uq_wtc_name_lang", columnNames = {"template_name", "language"})
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WhatsAppTemplateConfig {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.RANDOM)
    @Column(name = "id", updatable = false, nullable = false, columnDefinition = "BINARY(16)")
    private UUID id;

    @Column(name = "template_key", nullable = false, length = 60)
    private String templateKey;

    @Column(name = "template_name", nullable = false, length = 120)
    private String templateName;

    @Column(name = "language", nullable = false, length = 20)
    @Builder.Default
    private String language = "en";

    @Column(name = "category", nullable = false, length = 40)
    @Builder.Default
    private String category = "UTILITY";

    @Column(name = "approval_status", nullable = false, length = 40)
    @Builder.Default
    private String approvalStatus = "APPROVED";

    @Column(name = "header_format", nullable = false, length = 30)
    @Builder.Default
    private String headerFormat = "IMAGE";

    @Column(name = "header_media_behavior", nullable = false, length = 40)
    @Builder.Default
    private String headerMediaBehavior = "DYNAMIC_IMAGE";

    @Column(name = "artwork_type", nullable = false, length = 40)
    @Builder.Default
    private String artworkType = "NONE";

    @Column(name = "static_artwork_path", length = 255)
    private String staticArtworkPath;

    @Column(name = "body_parameters_json", columnDefinition = "TEXT")
    private String bodyParametersJson;

    @Column(name = "button_parameters_json", columnDefinition = "TEXT")
    private String buttonParametersJson;

    @Column(name = "purpose", length = 500)
    private String purpose;

    @Column(name = "mismatch_notes", columnDefinition = "TEXT")
    private String mismatchNotes;

    @Column(name = "proposed_template_update_json", columnDefinition = "TEXT")
    private String proposedTemplateUpdateJson;

    @Column(name = "enabled", nullable = false)
    @Builder.Default
    private boolean enabled = true;

    @Column(name = "created_at", nullable = false, updatable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at")
    private Instant updatedAt;
}
