package com.app.eventmanagmentsystem.payload.whatsapp;

import com.app.eventmanagmentsystem.model.enums.WhatsAppNotificationType;
import jakarta.validation.constraints.NotBlank;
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
public class SendWhatsAppTemplateRequest {

    @NotBlank(message = "Recipient mobile number is required")
    private String recipientMobile;

    @NotBlank(message = "Template name is required")
    private String templateName;

    private String templateLanguage;

    private UUID attendeeId;
    private UUID passId;
    private UUID eventId;

    private WhatsAppNotificationType notificationType;

    /**
     * Ordered text parameters for body placeholders {{1}}, {{2}}, ...
     */
    private List<String> bodyParameters;

    /**
     * When true and passId (or attendee's linked pass) is available,
     * backend generates and attaches the official WhatsApp pass image as IMAGE header.
     */
    private Boolean usePassImageHeader;

    /**
     * Optional manual header media type ("IMAGE", "DOCUMENT", "TEXT")
     */
    private String headerMediaType;

    /**
     * Optional manual header value (public HTTPS URL for IMAGE/DOCUMENT or text string)
     */
    private String headerValue;

    /**
     * Optional ordered button parameters (e.g. dynamic URL suffix or copy-code parameter)
     */
    private List<String> buttonParameters;
}
