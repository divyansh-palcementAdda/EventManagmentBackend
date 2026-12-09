package com.app.eventmanagmentsystem.payload.whatsapp;

import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UpdateWhatsAppEventScheduleRequest {

    @NotNull(message = "Campaign type is required")
    private WhatsAppCampaignType campaignType;

    private boolean enabled;

    @NotNull(message = "Scheduled local time is required")
    private LocalTime scheduledTime;

    private String timezone;
    private String templateName;
    private String templateLanguage;

    @Min(1)
    @Max(10)
    @Builder.Default
    private int maxAttempts = 5;

    @Builder.Default
    private boolean fallbackNextEligibleDay = true;

    @Builder.Default
    private boolean usePersonalizedImage = true;
}
