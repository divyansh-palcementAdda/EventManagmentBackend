package com.app.eventmanagmentsystem.payload.whatsapp;

import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignDeliveryStatus;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WhatsAppCampaignDeliveryResponse {
    private UUID id;
    private UUID campaignId;
    private UUID eventId;
    private UUID attendeeId;
    private UUID passId;
    private WhatsAppCampaignType campaignType;
    private String maskedMobile;
    private String recipientName;
    private String templateName;
    private String templateLanguage;
    private UUID targetEventDayId;
    private LocalDate targetDate;
    private UUID nextFallbackDayId;
    private LocalDate nextFallbackDate;
    private Instant scheduledAt;
    private int dayAttemptCount;
    private int totalAttemptCount;
    private int maxAttemptsPerDay;
    private boolean fallbackEnabled;
    private Instant nextRetryAt;
    private String reconciliationStatus;
    private int reconciliationAttempts;
    private String providerMessageId;
    private String artifactPreviewUrl;
    private WhatsAppCampaignDeliveryStatus status;
    private String errorCode;
    private String errorMessage;
    private String resolvedParamsJson;
    private String attemptHistoryJson;
    private Instant sentAt;
    private Instant deliveredAt;
    private Instant completedAt;
    private Instant createdAt;
    private Instant updatedAt;
}
