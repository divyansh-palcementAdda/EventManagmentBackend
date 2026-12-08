package com.app.eventmanagmentsystem.payload.whatsapp;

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
public class SendWhatsAppTemplateResponse {

    private boolean success;
    private String status;
    private String providerMessageId;
    private String templateName;
    private String templateLanguage;
    private String recipientMobile;
    private String maskedMobile;
    private String errorCode;
    private String errorMessage;
    private UUID logId;
    private Instant sentAt;
}
