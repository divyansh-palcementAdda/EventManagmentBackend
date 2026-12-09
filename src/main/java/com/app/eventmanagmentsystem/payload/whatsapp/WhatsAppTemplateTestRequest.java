package com.app.eventmanagmentsystem.payload.whatsapp;

import jakarta.validation.constraints.NotBlank;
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
public class WhatsAppTemplateTestRequest {

    @NotBlank(message = "Recipient mobile number with country code is required")
    private String recipientMobile;

    @NotBlank(message = "Template name is required")
    private String templateName;

    private String language;

    /**
     * Keyed template variables (e.g. {"remainingDays": "2", "validDates": "11th & 12th December"} or {"1": "...", "2": "..."})
     */
    private Map<String, String> variables;

    /**
     * Ordered body variable values (alternative to variables map).
     */
    private List<String> bodyParameters;

    /**
     * Optional sample pass ID for previewing personalized reminder artwork ONLY (does not mutate or activate the pass).
     */
    private UUID samplePassId;

    /**
     * Optional explicit image URL for dynamic image header.
     */
    private String headerImageUrl;

    /**
     * Optional header artwork choice: PASS_REMINDER_SAMPLE, ENTRY_PASS_SAMPLE, ITINERARY_GUIDE, CUSTOM_URL, NONE
     */
    private String headerMediaSource;
}
