package com.app.eventmanagmentsystem.payload.whatsapp;

import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignJobStatus;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class WhatsAppCampaignResponse {
    private UUID id;
    private UUID eventId;
    private String eventName;
    private String eventCode;
    private WhatsAppCampaignType campaignType;
    private String name;
    private String templateName;
    private String templateLanguage;
    private String idempotencyKey;
    private WhatsAppCampaignJobStatus status;
    private int totalRecipients;
    private long pendingCount;
    private long scheduledCount;
    private long processingCount;
    private long sentCount;
    private long deliveredCount;
    private long retryWaitCount;
    private long failedCount;
    private long deferredCount;
    private long unknownCount;
    private String createdBy;
    private Instant scheduledAt;
    private Instant startedAt;
    private Instant completedAt;
    private Instant createdAt;
}
