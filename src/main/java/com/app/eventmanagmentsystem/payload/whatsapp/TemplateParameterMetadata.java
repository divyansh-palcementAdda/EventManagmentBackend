package com.app.eventmanagmentsystem.payload.whatsapp;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TemplateParameterMetadata {
    private int index;
    private String key;
    private String label;
    private String description;
    private String sampleValue;
    /**
     * AUTO_REMAINING_DAYS, AUTO_ELIGIBLE_DATES, AUTO_ATTENDEE_NAME, AUTO_PASS_NUMBER,
     * AUTO_EVENT_NAME, AUTO_VENUE, CUSTOM_TEXT
     */
    private String source;
    private boolean required;
}
