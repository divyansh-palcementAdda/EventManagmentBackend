package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.config.BotsenseProperties;
import com.app.eventmanagmentsystem.exceptions.InvalidRequestException;
import com.app.eventmanagmentsystem.model.EventPass;
import com.app.eventmanagmentsystem.model.WhatsAppMessageLog;
import com.app.eventmanagmentsystem.model.WhatsAppTemplateConfig;
import com.app.eventmanagmentsystem.model.enums.WhatsAppNotificationType;
import com.app.eventmanagmentsystem.payload.whatsapp.*;
import com.app.eventmanagmentsystem.repository.EventPassRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppMessageLogRepository;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * Isolated WhatsApp Template Testing Service.
 * Validates inputs against authoritative template metadata, previews/builds compliant payloads,
 * and sends a test template message without mutating passes, attendees, check-ins, or automated campaigns.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppTemplateTestService {

    private final WhatsAppTemplateConfigurationService templateConfigService;
    private final PersonalizedPassArtworkService artworkService;
    private final EventEligibilityService eligibilityService;
    private final EventPassRepository passRepository;
    private final BotsenseApiClient botsenseApiClient;
    private final BotsenseProperties botsenseProperties;
    private final WhatsAppMessageLogRepository messageLogRepository;
    private final WhatsAppCampaignAuditService auditService;

    public WhatsAppTemplateTestResponse previewOrSendTest(
            WhatsAppTemplateTestRequest request,
            String operatorUsername,
            boolean dryRunPreviewOnly) {

        String rawMobile = request.getRecipientMobile() != null ? request.getRecipientMobile().trim() : "";
        String digits = rawMobile.replaceAll("[^0-9]", "");
        if (digits.length() < 10) {
            throw new InvalidRequestException("Valid mobile number with country code (at least 10 digits) is required.");
        }
        String formattedMobile = BotsenseApiClient.formatPhoneNumber(rawMobile);
        String maskedMobile = BotsenseApiClient.maskPhone(formattedMobile);

        WhatsAppTemplateConfig cfg = templateConfigService.findByNameAndLanguage(
                request.getTemplateName(), request.getLanguage()).orElse(null);

        String effectiveLang = (request.getLanguage() != null && !request.getLanguage().isBlank())
                ? request.getLanguage().trim()
                : (cfg != null ? cfg.getLanguage() : "en");

        // Resolve optional sample pass strictly READ-ONLY for preview/artwork rendering
        EventPass samplePass = null;
        if (request.getSamplePassId() != null) {
            samplePass = passRepository.findByIdWithEventAndDaysAndAttendee(request.getSamplePassId()).orElse(null);
        }

        List<String> resolvedBodyValues = resolveTestBodyParameters(request, cfg, samplePass);

        String headerMediaSource = request.getHeaderMediaSource() != null
                ? request.getHeaderMediaSource().trim().toUpperCase()
                : resolveDefaultMediaSource(cfg);

        byte[] artworkBytes = null;
        String artworkFilename = "test-artwork.png";
        String explicitUrl = (request.getHeaderImageUrl() != null && !request.getHeaderImageUrl().isBlank())
                ? request.getHeaderImageUrl().trim() : null;
        String previewUrl = explicitUrl;
        Long numericMediaId = null;

        boolean expectsDynamicMedia = cfg == null || ("IMAGE".equalsIgnoreCase(cfg.getHeaderFormat())
                && !"FIXED_IMAGE".equalsIgnoreCase(cfg.getHeaderMediaBehavior()));

        if (expectsDynamicMedia && explicitUrl == null && !"NONE".equals(headerMediaSource)) {
            String passQuery = samplePass != null ? ("?passId=" + samplePass.getId()) : "";
            if ("PASS_REMINDER_SAMPLE".equals(headerMediaSource) || "MIDNIGHT_REMINDER".equals(headerMediaSource)) {
                if (samplePass != null) {
                    artworkBytes = artworkService.generatePersonalizedMidnightReminder(samplePass.getId(), null).bytes();
                } else {
                    artworkBytes = artworkService.readStaticPreviewByType("MIDNIGHT_REMINDER");
                }
                previewUrl = resolveBaseUrl() + "/api/v1/whatsapp/campaigns/templates/preview-artwork/MIDNIGHT_REMINDER" + passQuery;
            } else if ("ENTRY_PASS_SAMPLE".equals(headerMediaSource) || "GATE_REMINDER".equals(headerMediaSource)) {
                if (samplePass != null) {
                    artworkBytes = artworkService.generatePersonalizedEntryPassReminder(samplePass.getId(), null).bytes();
                } else {
                    artworkBytes = artworkService.readStaticPreviewByType("GATE_REMINDER");
                }
                previewUrl = resolveBaseUrl() + "/api/v1/whatsapp/campaigns/templates/preview-artwork/GATE_REMINDER" + passQuery;
            } else if ("ITINERARY_GUIDE".equals(headerMediaSource) || "ITINERARY_STATIC".equals(headerMediaSource)) {
                artworkBytes = artworkService.loadStaticItineraryArtwork().bytes();
                previewUrl = resolveBaseUrl() + "/api/v1/whatsapp/campaigns/templates/preview-artwork/ITINERARY_STATIC";
            }
        }

        boolean hasMedia = explicitUrl != null || (artworkBytes != null && artworkBytes.length > 0);
        WhatsAppTemplateConfigurationService.ValidationResult validation =
                templateConfigService.validateTemplateForDispatch(
                        request.getTemplateName(),
                        effectiveLang,
                        resolvedBodyValues,
                        hasMedia);

        if (!validation.valid()) {
            throw new InvalidRequestException(validation.errorCode(), validation.errorMessage());
        }

        if (!dryRunPreviewOnly && "IMAGE".equalsIgnoreCase(validation.headerFormat())
                && !"FIXED_IMAGE".equalsIgnoreCase(validation.headerMediaBehavior())
                && explicitUrl == null && artworkBytes != null && botsenseApiClient.isConfigured()) {
            try {
                boolean isJpeg = PersonalizedPassArtworkService.isJpegBytes(artworkBytes);
                String uploadName = isJpeg ? "test-artwork.jpg" : artworkFilename;
                String uploadMime = isJpeg ? "image/jpeg" : "image/png";
                String uploadedRef = botsenseApiClient.uploadMedia(artworkBytes, uploadName, uploadMime);
                numericMediaId = BotsenseApiClient.parseNumericId(uploadedRef);
                if (numericMediaId == null && uploadedRef != null && uploadedRef.trim().toLowerCase().startsWith("https://")) {
                    previewUrl = uploadedRef.trim();
                }
            } catch (Exception uploadEx) {
                log.warn("Template test media upload failed (falling back to HTTPS preview URL): {}", uploadEx.getMessage());
            }
        }

        List<BotsenseMessageRequest.Component> components = templateConfigService.buildValidatedComponents(
                validation, numericMediaId, previewUrl, resolvedBodyValues);

        BotsenseMessageRequest rawPreviewReq = BotsenseMessageRequest.builder()
                .to(formattedMobile)
                .fromNumberId(botsenseProperties.getFromNumberId())
                .type("template")
                .template(BotsenseMessageRequest.TemplateContent.builder()
                        .name(request.getTemplateName().trim())
                        .language(validation.language())
                        .components(components)
                        .build())
                .build();

        Map<String, Object> sanitizedPreview = botsenseApiClient.sanitizeRequestForLog(rawPreviewReq);

        if (dryRunPreviewOnly) {
            return WhatsAppTemplateTestResponse.builder()
                    .success(true)
                    .status("PREVIEW")
                    .templateName(request.getTemplateName().trim())
                    .language(validation.language())
                    .maskedMobile(maskedMobile)
                    .headerFormat(validation.headerFormat())
                    .headerMediaBehavior(validation.headerMediaBehavior())
                    .resolvedHeaderPreviewUrl(previewUrl)
                    .resolvedBodyParameters(resolvedBodyValues)
                    .sanitizedPayloadPreview(sanitizedPreview)
                    .testedAt(Instant.now())
                    .build();
        }

        if (!botsenseApiClient.isConfigured()) {
            throw new InvalidRequestException("Botsense API credentials are not configured on the server.");
        }

        BotsenseMessageResponse response = botsenseApiClient.sendTemplateMessage(
                formattedMobile, request.getTemplateName().trim(), validation.language(), components);

        Instant now = Instant.now();
        boolean success = response != null && response.getError() == null;
        String msgId = response != null ? response.resolveMessageId() : null;
        String errCode = response != null && response.getError() != null ? response.getError().getCode() : null;
        String errMsg = response != null && response.getError() != null ? response.getError().resolveDetailedMessage() : null;
        String status = success ? "ACCEPTED" : ("READ_TIMEOUT".equalsIgnoreCase(errCode) ? "UNKNOWN" : "FAILED");

        messageLogRepository.save(WhatsAppMessageLog.builder()
                .recipientMobile(formattedMobile)
                .notificationType(WhatsAppNotificationType.TEMPLATE_TEST)
                .eventId(samplePass != null && samplePass.getEvent() != null ? samplePass.getEvent().getId() : null)
                .passId(null) // Never link test send as real pass delivery
                .templateName(request.getTemplateName().trim())
                .providerMessageId(msgId)
                .status(success ? "SENT" : status)
                .errorCode(errCode)
                .errorMessage(errMsg)
                .sentAt(success ? now : null)
                .failedAt(!success && !"UNKNOWN".equals(status) ? now : null)
                .build());

        auditService.persistAudit(
                "TEMPLATE_TEST_SENT",
                samplePass != null && samplePass.getEvent() != null ? samplePass.getEvent().getId() : null,
                null,
                null,
                request.getTemplateName().trim(),
                formattedMobile,
                operatorUsername,
                msgId,
                status,
                success ? "Accepted by Botsense API (pending handset delivery confirmation)" : errMsg
        );

        return WhatsAppTemplateTestResponse.builder()
                .success(success)
                .status(status)
                .templateName(request.getTemplateName().trim())
                .language(validation.language())
                .maskedMobile(maskedMobile)
                .providerMessageId(msgId)
                .headerFormat(validation.headerFormat())
                .headerMediaBehavior(validation.headerMediaBehavior())
                .resolvedHeaderPreviewUrl(previewUrl)
                .resolvedBodyParameters(resolvedBodyValues)
                .sanitizedPayloadPreview(sanitizedPreview)
                .errorCode(errCode)
                .errorMessage(errMsg)
                .testedAt(now)
                .build();
    }

    private List<String> resolveTestBodyParameters(
            WhatsAppTemplateTestRequest request,
            WhatsAppTemplateConfig cfg,
            EventPass samplePass) {

        if (request.getBodyParameters() != null && !request.getBodyParameters().isEmpty()) {
            return request.getBodyParameters();
        }
        Map<String, String> vars = request.getVariables() != null ? request.getVariables() : Collections.emptyMap();
        if (cfg == null) {
            return vars.isEmpty() ? Collections.emptyList() : new ArrayList<>(vars.values());
        }

        List<TemplateParameterMetadata> metaList = templateConfigService.parseParameters(cfg.getBodyParametersJson());
        List<String> resolved = new ArrayList<>();
        EventEligibilityService.EligibilitySummary summary = samplePass != null
                ? eligibilityService.evaluatePassEligibility(samplePass) : null;

        for (TemplateParameterMetadata p : metaList) {
            String val = vars.get(p.getKey());
            if (val == null || val.isBlank()) {
                val = vars.get(String.valueOf(p.getIndex()));
            }
            if ((val == null || val.isBlank()) && samplePass != null) {
                val = switch (p.getSource() != null ? p.getSource() : "") {
                    case "AUTO_ATTENDEE_NAME" -> samplePass.getAttendee() != null ? samplePass.getAttendee().getFullName() : null;
                    case "AUTO_PASS_NUMBER" -> samplePass.getPassNumber();
                    case "AUTO_ELIGIBLE_DATES" -> summary != null && summary.isEligible() ? summary.getFormattedEligibleDates() : null;
                    case "AUTO_REMAINING_DAYS" -> summary != null && summary.isEligible() ? String.valueOf(summary.getEligibleDays().size()) : null;
                    default -> null;
                };
            }
            if (val == null || val.isBlank()) {
                val = p.getSampleValue() != null ? p.getSampleValue() : "-";
            }
            resolved.add(val);
        }
        return resolved;
    }

    private String resolveDefaultMediaSource(WhatsAppTemplateConfig cfg) {
        if (cfg == null || cfg.getArtworkType() == null) return "NONE";
        return cfg.getArtworkType();
    }

    private String resolveBaseUrl() {
        return WhatsAppNotificationService.resolveCanonicalMediaBaseUrl(
                botsenseProperties.getMediaPublicBaseUrl());
    }
}
