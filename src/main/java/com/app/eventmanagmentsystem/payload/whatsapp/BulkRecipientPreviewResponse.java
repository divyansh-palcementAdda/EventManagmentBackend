package com.app.eventmanagmentsystem.payload.whatsapp;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BulkRecipientPreviewResponse {
    private UUID passId;
    private String passNumber;
    private UUID attendeeId;
    private String attendeeName;
    private String maskedMobile;
    private String category;
    private String passStatus;
    private String eligibleDatesText;
    private int eligibleDayCount;
}
