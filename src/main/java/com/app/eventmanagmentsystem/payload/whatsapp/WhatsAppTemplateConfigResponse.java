package com.app.eventmanagmentsystem.payload.whatsapp;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WhatsAppTemplateConfigResponse {
    private UUID id;
    private String templateKey;
    private String templateName;
    private String language;
    private String category;
    private String approvalStatus;
    private String headerFormat;
    private String headerMediaBehavior;
    private String artworkType;
    private String staticArtworkPath;
    private String artworkPreviewUrl;
    private List<TemplateParameterMetadata> bodyParameters;
    private List<TemplateParameterMetadata> buttonParameters;
    private String purpose;
    private String mismatchNotes;
    private String proposedTemplateUpdateJson;
    private boolean enabled;
    private boolean liveVerified;
    private String liveHeaderType;
    private String liveStatus;
    private String liveBodyText;
    private Instant updatedAt;
}
