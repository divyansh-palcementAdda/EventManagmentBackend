package com.app.eventmanagmentsystem.payload.whatsapp;

import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.time.LocalTime;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WhatsAppEventScheduleResponse {
    private UUID id;
    private UUID eventId;
    private String eventName;
    private String eventCode;
    private WhatsAppCampaignType campaignType;
    private boolean enabled;
    private LocalTime scheduledTime;
    private String timezone;
    private String templateName;
    private String templateLanguage;
    private int maxAttempts;
    private boolean fallbackNextEligibleDay;
    private boolean usePersonalizedImage;
    private Instant lastExecutedAt;
    private Instant nextExecutionAt;
    private String lastExecutionStatus;
    private String lastValidationError;
    private String updatedBy;
    private Instant updatedAt;
}
