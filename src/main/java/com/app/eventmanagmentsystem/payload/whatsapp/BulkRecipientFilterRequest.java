package com.app.eventmanagmentsystem.payload.whatsapp;

import com.app.eventmanagmentsystem.model.enums.PassStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BulkRecipientFilterRequest {
    private UUID eventId;
    private String categoryCode;
    private PassStatus passStatus;
    private String search;
    private UUID eventDayId;
    private List<UUID> exactDayIds;
    private UUID attendeeId;
    private String mobileNumber;
    @Builder.Default
    private boolean requireConsentOrActive = true;
}
