package com.app.eventmanagmentsystem.payload.whatsapp;

import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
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
public class WhatsAppCampaignOverviewResponse {
    private UUID eventId;
    private String eventName;
    private List<CampaignTypeStats> automatedCampaignStats;
    private long totalDeliveries;
    private long totalPendingOrScheduled;
    private long totalProcessing;
    private long totalSent;
    private long totalDelivered;
    private long totalFailed;
    private long totalDeferred;
    private long totalUnknown;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CampaignTypeStats {
        private UUID eventId;
        private String eventName;
        private WhatsAppCampaignType campaignType;
        private String templateName;
        private Instant scheduledTimeNext;
        private long totalEligibleRecipients;
        private long pending;
        private long processing;
        private long sent;
        private long delivered;
        private long failed;
        private long deferred;
        private long unknown;
    }
}
