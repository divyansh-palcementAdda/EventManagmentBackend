package com.app.eventmanagmentsystem.payload.whatsapp;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WhatsAppTemplateTestResponse {
    private boolean success;
    private String status;
    private String templateName;
    private String language;
    private String maskedMobile;
    private String providerMessageId;
    private String headerFormat;
    private String headerMediaBehavior;
    private String resolvedHeaderPreviewUrl;
    private List<String> resolvedBodyParameters;
    private Map<String, Object> sanitizedPayloadPreview;
    private String errorCode;
    private String errorMessage;
    private Instant testedAt;
}
