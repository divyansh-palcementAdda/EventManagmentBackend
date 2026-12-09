package com.app.eventmanagmentsystem.payload.whatsapp;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BulkWhatsAppCampaignRequest {

    @NotNull(message = "Event ID is required")
    private UUID eventId;

    @NotBlank(message = "Campaign name is required")
    private String name;

    @NotBlank(message = "Template name is required")
    private String templateName;

    private String templateLanguage;

    /**
     * Explicit idempotency key to guarantee duplicate bulk campaign submission is ignored.
     */
    @NotBlank(message = "Idempotency key is required")
    private String idempotencyKey;

    private BulkRecipientFilterRequest filters;

    /**
     * Variable source mappings by index (1-based) or key, e.g. {"1": "AUTO_ATTENDEE_NAME", "2": "AUTO_ELIGIBLE_DATES"} or static override value.
     */
    private Map<String, String> variableMappings;

    /**
     * Optional static override values keyed by parameter index/key.
     */
    private Map<String, String> customValues;

    /**
     * Optional explicit pass IDs when selecting specific subset; if empty/null, resolves via filters.
     */
    private List<UUID> selectedPassIds;

    private String headerMediaUrl;
    @Builder.Default
    private boolean useTemplateDefaultArtwork = true;
    @Builder.Default
    private boolean confirmed = false;
}
