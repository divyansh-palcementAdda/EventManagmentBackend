package com.app.eventmanagmentsystem.payload.whatsapp;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UpdateWhatsAppTemplateConfigRequest {
    private Boolean enabled;
    private String headerMediaBehavior;
    private String approvalStatus;
    private String purpose;
}
