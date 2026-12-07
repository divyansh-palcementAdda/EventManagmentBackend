package com.app.eventmanagmentsystem.payload.attendee;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Represents a single registration form field submitted by an attendee,
 * enriched with human-readable label, type, and display order from the form schema.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AttendeeFormDetailDto {
    private String fieldKey;
    private String label;
    private String fieldType;
    private String value;
    private Integer displayOrder;
}
