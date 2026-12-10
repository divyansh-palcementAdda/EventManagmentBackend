package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.config.BotsenseProperties;
import com.app.eventmanagmentsystem.exceptions.InvalidRequestException;
import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.WhatsAppNotificationType;
import com.app.eventmanagmentsystem.model.enums.WhatsAppOutboxStatus;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseTemplateItem;
import com.app.eventmanagmentsystem.payload.whatsapp.SendWhatsAppTemplateRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.SendWhatsAppTemplateResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.WhatsAppMessageLogResponse;
import com.app.eventmanagmentsystem.repository.EventPassRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppMessageLogRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppOutboxRepository;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppNotificationService {

    private final WhatsAppSettingsService settingsService;
    private final WhatsAppOutboxRepository outboxRepository;
    private final WhatsAppMessageLogRepository messageLogRepository;
    private final ObjectMapper objectMapper;
    private final com.app.eventmanagmentsystem.repository.EventDayRepository eventDayRepository;
    private final EventPassRepository eventPassRepository;
    private final BotsenseApiClient botsenseApiClient;
    private final BotsenseProperties botsenseProperties;
    private final PassImageService passImageService;

    /**
     * Enqueue a Pass Activation confirmation message.
     * Checks master switch + pass activation toggle.
     */
    @Transactional
    public boolean enqueuePassActivation(EventPass pass, Attendee attendee) {
        return enqueuePassActivation(pass, attendee, settingsService.getOrCreateSettings());
    }

    @Transactional
    public boolean enqueuePassActivation(EventPass pass, Attendee attendee, WhatsAppNotificationSettings settings) {
        if (settings == null) {
            settings = settingsService.getOrCreateSettings();
        }
        if (!settings.isIntegrationEnabled() || !settings.isPassActivationNotificationEnabled()) {
            log.debug("Pass activation WhatsApp notification skipped (Integration: {}, Toggle: {})",
                    settings.isIntegrationEnabled(), settings.isPassActivationNotificationEnabled());
            return false;
        }

        String mobile = attendee.getMobileNumber();
        if (mobile == null || mobile.isBlank()) {
            log.debug("Attendee {} has no mobile number for WhatsApp pass activation", attendee.getId());
            return false;
        }

        // Atomic deduplication: Check if an outbox record already exists for this pass
        boolean alreadyQueued = outboxRepository.existsByReferenceIdAndNotificationType(
                pass.getId().toString(),
                WhatsAppNotificationType.PASS_ACTIVATION
        );
        if (alreadyQueued) {
            log.info("Pass activation WhatsApp notification already queued/sent for pass {} — skipping duplicate", pass.getId());
            return false;
        }

        try {
            EventPass resolvedPass = (pass.getId() != null)
                    ? eventPassRepository.findByIdWithEventAndDays(pass.getId()).orElse(pass)
                    : pass;
            Event passEvent = resolvedPass.getEvent();

            java.util.Set<EventDay> validDays = null;
            try {
                validDays = resolvedPass.getValidDays();
            } catch (Exception ignored) {}

            List<EventDay> eventDays = null;
            if ((validDays == null || validDays.isEmpty()) && passEvent != null) {
                try {
                    eventDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(passEvent.getId());
                } catch (Exception ignored) {}
            }
            String eligibilityDate = com.app.eventmanagmentsystem.util.PassDateFormatter.formatEligibilityDate(
                    validDays, passEvent, eventDays);

            String resolvedTemplateName = settingsService.resolvePassActivationTemplateName(settings);
            String resolvedTemplateLanguage = settingsService.resolvePassActivationTemplateLanguage(settings);
            String configSource = settingsService.resolvePassActivationConfigSource();
            String configVersion = botsenseProperties.getTemplateConfigVersion() != null
                    ? botsenseProperties.getTemplateConfigVersion()
                    : "v2";

            Map<String, Object> payloadMap = new HashMap<>();
            payloadMap.put("passId", resolvedPass.getId().toString());
            payloadMap.put("passNumber", resolvedPass.getPassNumber());
            payloadMap.put("category", resolvedPass.getCategory());
            payloadMap.put("eventId", passEvent != null ? passEvent.getId().toString() : "");
            payloadMap.put("eventName", passEvent != null ? passEvent.getName() : "");
            payloadMap.put("venue", passEvent != null ? passEvent.getVenue() : "");
            payloadMap.put("attendeeName", attendee.getFullName());
            payloadMap.put("date", eligibilityDate);
            payloadMap.put("eligibilityDate", eligibilityDate);
            payloadMap.put("templateLanguage", resolvedTemplateLanguage);
            payloadMap.put("configSource", configSource);
            payloadMap.put("configVersion", configVersion);

            WhatsAppOutbox outbox = WhatsAppOutbox.builder()
                    .recipientMobile(BotsenseApiClient.formatPhoneNumber(mobile))
                    .recipientName(attendee.getFullName())
                    .notificationType(WhatsAppNotificationType.PASS_ACTIVATION)
                    .referenceId(resolvedPass.getId().toString())
                    .event(passEvent)
                    .templateName(resolvedTemplateName)
                    .payload(objectMapper.writeValueAsString(payloadMap))
                    .status(WhatsAppOutboxStatus.PENDING)
                    .maxAttempts(5)
                    .build();

            try {
                outboxRepository.save(outbox);
                log.info("WHATSAPP_TEMPLATE_SELECTED eventId={} passId={} templateName={} language={} configSource={} configVersion={}",
                        passEvent != null ? passEvent.getId() : null,
                        resolvedPass.getId(), resolvedTemplateName, resolvedTemplateLanguage, configSource, configVersion);
                log.info("Enqueued pass activation WhatsApp message for pass {} to {}",
                        resolvedPass.getPassNumber(), BotsenseApiClient.maskPhone(mobile));
                return true;
            } catch (org.springframework.dao.DataIntegrityViolationException e) {
                log.info("Concurrent activation enqueue detected for pass {} — benign duplicate ignored", pass.getId());
                return false;
            }
        } catch (Exception e) {
            log.error("Failed to enqueue pass activation WhatsApp notification for pass {}: {}", pass.getId(), e.getMessage());
            return false;
        }
    }

    /**
     * Enqueue an Event Reminder message.
     * Checks master switch + reminder toggle.
     */
    @Transactional
    public void enqueueEventReminder(Event event, Attendee attendee, EventPass pass, int daysRemaining) {
        WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();
        if (!settings.isIntegrationEnabled() || !settings.isEventReminderEnabled()) {
            return;
        }

        String mobile = attendee.getMobileNumber();
        if (mobile == null || mobile.isBlank()) return;

        // Deduplication: only one reminder per pass per event
        boolean alreadyQueued = outboxRepository.existsByReferenceIdAndNotificationTypeAndStatusIn(
                pass.getId().toString(),
                WhatsAppNotificationType.EVENT_REMINDER,
                List.of(WhatsAppOutboxStatus.PENDING, WhatsAppOutboxStatus.PROCESSING, WhatsAppOutboxStatus.SENT)
        );
        if (alreadyQueued) {
            return;
        }

        try {
            Map<String, Object> payloadMap = new HashMap<>();
            payloadMap.put("passId", pass.getId().toString());
            payloadMap.put("passNumber", pass.getPassNumber());
            payloadMap.put("eventId", event.getId().toString());
            payloadMap.put("eventName", event.getName());
            payloadMap.put("venue", event.getVenue() != null ? event.getVenue() : "Official Venue");
            payloadMap.put("startsAt", event.getStartsAt() != null ? event.getStartsAt().toString() : "");
            payloadMap.put("daysRemaining", String.valueOf(daysRemaining));
            payloadMap.put("attendeeName", attendee.getFullName());

            WhatsAppOutbox outbox = WhatsAppOutbox.builder()
                    .recipientMobile(BotsenseApiClient.formatPhoneNumber(mobile))
                    .recipientName(attendee.getFullName())
                    .notificationType(WhatsAppNotificationType.EVENT_REMINDER)
                    .referenceId(pass.getId().toString())
                    .event(event)
                    .templateName(settings.getEventReminderTemplateName())
                    .payload(objectMapper.writeValueAsString(payloadMap))
                    .status(WhatsAppOutboxStatus.PENDING)
                    .maxAttempts(3)
                    .build();

            outboxRepository.save(outbox);
            log.info("Enqueued WhatsApp reminder for attendee {} (pass {}) for event {}",
                    attendee.getFullName(), pass.getPassNumber(), event.getName());
        } catch (Exception e) {
            log.error("Failed to enqueue WhatsApp event reminder for attendee {}: {}", attendee.getId(), e.getMessage());
        }
    }

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_]+)\\s*}}");

    /**
     * Directly sends (or resends) an approved WhatsApp template message through Botsense API
     * for a specific attendee or pass, bypassing automatic outbox deduplication.
     */
    public SendWhatsAppTemplateResponse sendApprovedTemplateMessage(
            SendWhatsAppTemplateRequest request, String operatorUsername) {
        return sendApprovedTemplateMessage(request, operatorUsername, null);
    }

    /**
     * Directly sends (or resends) an approved WhatsApp template message through Botsense API,
     * auto-inspecting the live Botsense template schema so header, body (positional or named),
     * and button parameters always match the Meta template format.
     * Intentionally not @Transactional so the external HTTP call does not hold a DB connection.
     */
    public SendWhatsAppTemplateResponse sendApprovedTemplateMessage(
            SendWhatsAppTemplateRequest request, String operatorUsername, String requestPublicBaseUrl) {

        if (!botsenseApiClient.isConfigured()) {
            throw new InvalidRequestException("Botsense API credentials are not configured on the server.");
        }

        String rawMobile = request.getRecipientMobile() != null ? request.getRecipientMobile().trim() : "";
        String digitsOnly = rawMobile.replaceAll("[^0-9]", "");
        if (digitsOnly.length() < 10) {
            throw new InvalidRequestException("Please provide a valid 10-digit WhatsApp mobile number.");
        }
        String formattedMobile = BotsenseApiClient.formatPhoneNumber(rawMobile);

        String templateName = request.getTemplateName() != null ? request.getTemplateName().trim() : "";
        if (templateName.isBlank()) {
            throw new InvalidRequestException("Approved template name is required.");
        }

        WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();

        // Fetch live template definition from Botsense (best-effort; never blocks send if listTemplates fails)
        BotsenseTemplateItem liveTemplate = resolveLiveTemplate(templateName, request.getTemplateLanguage());
        if (liveTemplate != null && liveTemplate.getStatus() != null && !liveTemplate.getStatus().isBlank()
                && !"APPROVED".equalsIgnoreCase(liveTemplate.getStatus())) {
            throw new InvalidRequestException("WhatsApp template '" + templateName
                    + "' is not APPROVED (status: " + liveTemplate.getStatus() + ").");
        }

        String activePassTpl = settingsService.resolvePassActivationTemplateName(settings);
        String templateLanguage = request.getTemplateLanguage();
        if ((templateLanguage == null || templateLanguage.isBlank()) && liveTemplate != null
                && liveTemplate.getLanguage() != null && !liveTemplate.getLanguage().isBlank()) {
            templateLanguage = liveTemplate.getLanguage();
        }
        if (templateLanguage == null || templateLanguage.isBlank()) {
            if (templateName.equalsIgnoreCase(activePassTpl)) {
                templateLanguage = settingsService.resolvePassActivationTemplateLanguage(settings);
            } else if (templateName.equalsIgnoreCase(settings.getEventReminderTemplateName())) {
                templateLanguage = settings.getEventReminderTemplateLanguage();
            } else {
                templateLanguage = "en";
            }
        }

        // Resolve pass & event context if passId or attendeeId is provided
        EventPass passEntity = null;
        if (request.getPassId() != null) {
            passEntity = eventPassRepository.findByIdWithEventAndDaysAndAttendee(request.getPassId()).orElse(null);
        } else if (request.getAttendeeId() != null) {
            passEntity = eventPassRepository.findByAttendeeId(request.getAttendeeId())
                    .flatMap(p -> eventPassRepository.findByIdWithEventAndDaysAndAttendee(p.getId()))
                    .orElse(null);
        }

        UUID resolvedPassId = passEntity != null ? passEntity.getId() : request.getPassId();
        UUID resolvedAttendeeId = request.getAttendeeId() != null
                ? request.getAttendeeId()
                : (passEntity != null && passEntity.getAttendee() != null ? passEntity.getAttendee().getId() : null);
        UUID resolvedEventId = request.getEventId() != null
                ? request.getEventId()
                : (passEntity != null && passEntity.getEvent() != null ? passEntity.getEvent().getId() : null);

        String eligibilityDate = resolveEligibilityDate(passEntity);

        // Determine effective header type from explicit override or live Botsense template.
        // Only fall back to request hints when live template metadata is unavailable ("UNKNOWN");
        // if live template explicitly has NONE header, never force an image header (prevents #132012).
        String configuredHeaderOverride = (templateName.equalsIgnoreCase(activePassTpl)
                && botsenseProperties.getPassActivationHeaderType() != null)
                ? botsenseProperties.getPassActivationHeaderType().trim().toUpperCase()
                : "AUTO";
        String liveHeaderType = resolveTemplateHeaderType(liveTemplate);
        if (!"AUTO".equals(configuredHeaderOverride) && !configuredHeaderOverride.isBlank()) {
            liveHeaderType = configuredHeaderOverride;
        }
        String effectiveHeaderType;
        if (!"UNKNOWN".equals(liveHeaderType)) {
            effectiveHeaderType = liveHeaderType;
        } else if (Boolean.TRUE.equals(request.getUsePassImageHeader())) {
            effectiveHeaderType = "IMAGE";
        } else if (request.getHeaderMediaType() != null && !request.getHeaderMediaType().isBlank()) {
            effectiveHeaderType = request.getHeaderMediaType().trim().toUpperCase();
        } else {
            effectiveHeaderType = "NONE";
        }

        if (liveTemplate != null) {
            log.info("Resolved live template [{} ({})]: templateType={}, headerType={}, liveHeaderType={}, paramFormat={}, hasComponents={}, bodyLen={}",
                    liveTemplate.getName(), liveTemplate.getLanguage(), liveTemplate.getTemplateType(),
                    liveTemplate.getHeaderType(), liveHeaderType, liveTemplate.getParameterFormat(),
                    liveTemplate.getComponents() != null && !liveTemplate.getComponents().isEmpty(),
                    resolveTemplateBodyText(liveTemplate).length());
        } else {
            log.info("Live template [{} ({})] not found in Botsense listTemplates(); falling back to request hints (effectiveHeaderType={})",
                    templateName, templateLanguage, effectiveHeaderType);
        }

        List<BotsenseMessageRequest.Component> components = new ArrayList<>();

        // 1. Header Component (strictly aligned with template's actual header format)
        if ("IMAGE".equals(effectiveHeaderType) || "MEDIA".equals(effectiveHeaderType)) {
            String imageLink = request.getHeaderValue() != null ? request.getHeaderValue().trim() : "";
            if (imageLink.isBlank() && resolvedPassId != null) {
                byte[] generatedImageBytes = passImageService.getOrGenerateWhatsAppPassImage(resolvedPassId, false);
                if (generatedImageBytes == null || generatedImageBytes.length == 0) {
                    throw new InvalidRequestException("Failed to generate WhatsApp pass image for pass: " + resolvedPassId);
                }
                imageLink = resolveMediaBaseUrl(requestPublicBaseUrl) + "/api/v1/passes/" + resolvedPassId + "/whatsapp-pass-image";
            }
            if (imageLink.isBlank()) {
                throw new InvalidRequestException("Template '" + templateName + "' requires an IMAGE header, but neither passId/attendeeId nor headerValue (image URL) was provided.");
            }
            components.add(BotsenseMessageRequest.Component.builder()
                    .type("header")
                    .parameters(List.of(
                            BotsenseMessageRequest.Parameter.builder()
                                    .type("image")
                                    .image(BotsenseMessageRequest.MediaContent.builder()
                                            .link(imageLink)
                                            .build())
                                    .build()
                    ))
                    .build());
        } else if ("VIDEO".equals(effectiveHeaderType)) {
            String videoLink = request.getHeaderValue() != null ? request.getHeaderValue().trim() : "";
            if (videoLink.isBlank()) {
                throw new InvalidRequestException("Template '" + templateName + "' requires a VIDEO header URL (headerValue).");
            }
            components.add(BotsenseMessageRequest.Component.builder()
                    .type("header")
                    .parameters(List.of(
                            BotsenseMessageRequest.Parameter.builder()
                                    .type("video")
                                    .video(BotsenseMessageRequest.MediaContent.builder()
                                            .link(videoLink)
                                            .build())
                                    .build()
                    ))
                    .build());
        } else if ("DOCUMENT".equals(effectiveHeaderType)) {
            String docLink = request.getHeaderValue() != null ? request.getHeaderValue().trim() : "";
            if (docLink.isBlank()) {
                throw new InvalidRequestException("Template '" + templateName + "' requires a DOCUMENT header URL (headerValue).");
            }
            components.add(BotsenseMessageRequest.Component.builder()
                    .type("header")
                    .parameters(List.of(
                            BotsenseMessageRequest.Parameter.builder()
                                    .type("document")
                                    .document(BotsenseMessageRequest.DocumentContent.builder()
                                            .link(docLink)
                                            .build())
                                    .build()
                    ))
                    .build());
        } else if ("TEXT".equals(effectiveHeaderType)) {
            String liveHeaderText = resolveTemplateHeaderText(liveTemplate);
            List<String> headerPlaceholders = extractPlaceholders(liveHeaderText);
            if (!headerPlaceholders.isEmpty()) {
                String headerParamKey = headerPlaceholders.get(0);
                boolean isNamedHeader = isNamedTemplate(liveTemplate, headerPlaceholders);
                String rawHeaderVal = (request.getHeaderValue() != null && !request.getHeaderValue().isBlank())
                        ? request.getHeaderValue()
                        : resolveSmartPlaceholderValue(headerParamKey, passEntity, eligibilityDate);
                BotsenseMessageRequest.Parameter.ParameterBuilder headerParamBuilder = BotsenseMessageRequest.Parameter.builder()
                        .type("text")
                        .text(sanitizeMetaTextParam(rawHeaderVal));
                if (isNamedHeader) {
                    headerParamBuilder.parameterName(headerParamKey);
                }
                components.add(BotsenseMessageRequest.Component.builder()
                        .type("header")
                        .parameters(List.of(headerParamBuilder.build()))
                        .build());
            }
        }

        // 2. Body Parameters (handles positional {{1}}, named {{name}}, and zero-param templates)
        List<String> reqBodyParams = request.getBodyParameters();
        String liveBodyText = liveTemplate != null ? resolveTemplateBodyText(liveTemplate) : "";
        if (liveTemplate != null && !liveBodyText.isBlank()) {
            List<String> bodyPlaceholders = extractPlaceholders(liveBodyText);
            boolean isNamed = isNamedTemplate(liveTemplate, bodyPlaceholders);

            if (!bodyPlaceholders.isEmpty()) {
                List<BotsenseMessageRequest.Parameter> paramsList = new ArrayList<>();
                for (int i = 0; i < bodyPlaceholders.size(); i++) {
                    String key = bodyPlaceholders.get(i);
                    String rawVal = (reqBodyParams != null && i < reqBodyParams.size() && reqBodyParams.get(i) != null && !reqBodyParams.get(i).isBlank())
                            ? reqBodyParams.get(i)
                            : resolveSmartPlaceholderValue(key, passEntity, eligibilityDate);

                    BotsenseMessageRequest.Parameter.ParameterBuilder paramBuilder = BotsenseMessageRequest.Parameter.builder()
                            .type("text")
                            .text(sanitizeMetaTextParam(rawVal));
                    if (isNamed) {
                        paramBuilder.parameterName(key);
                    }
                    paramsList.add(paramBuilder.build());
                }
                components.add(BotsenseMessageRequest.Component.builder()
                        .type("body")
                        .parameters(paramsList)
                        .build());
            }
        } else {
            // Fallback when Botsense template list or body text isn't available
            if (reqBodyParams != null && !reqBodyParams.isEmpty()) {
                List<BotsenseMessageRequest.Parameter> paramsList = new ArrayList<>();
                for (String param : reqBodyParams) {
                    paramsList.add(BotsenseMessageRequest.Parameter.builder()
                            .type("text")
                            .text(sanitizeMetaTextParam(param))
                            .build());
                }
                components.add(BotsenseMessageRequest.Component.builder()
                        .type("body")
                        .parameters(paramsList)
                        .build());
            } else if ("rcf_activation_01".equalsIgnoreCase(templateName)
                    || (templateName.equalsIgnoreCase(settings.getPassActivationTemplateName())
                        && !"rcf_activation_pass".equalsIgnoreCase(templateName))) {
                components.add(BotsenseMessageRequest.Component.builder()
                        .type("body")
                        .parameters(List.of(
                                BotsenseMessageRequest.Parameter.builder()
                                        .type("text")
                                        .text(sanitizeMetaTextParam(eligibilityDate))
                                        .build()
                        ))
                        .build());
            }
        }

        // 3. Dynamic URL Button Parameters (only when template defines dynamic URL buttons)
        List<Integer> dynamicButtonIndices = resolveDynamicUrlButtonIndices(liveTemplate);
        if (!dynamicButtonIndices.isEmpty()) {
            List<String> reqButtons = request.getButtonParameters();
            for (int bIdx = 0; bIdx < dynamicButtonIndices.size(); bIdx++) {
                int templateBtnIndex = dynamicButtonIndices.get(bIdx);
                String rawBtnVal = (reqButtons != null && bIdx < reqButtons.size() && reqButtons.get(bIdx) != null && !reqButtons.get(bIdx).isBlank())
                        ? reqButtons.get(bIdx)
                        : (passEntity != null && passEntity.getPassNumber() != null ? passEntity.getPassNumber() : "-");
                components.add(BotsenseMessageRequest.Component.builder()
                        .type("button")
                        .subType("url")
                        .index(templateBtnIndex)
                        .parameters(List.of(
                                BotsenseMessageRequest.Parameter.builder()
                                        .type("text")
                                        .text(sanitizeMetaTextParam(rawBtnVal))
                                        .build()
                        ))
                        .build());
            }
        } else if (liveTemplate == null && request.getButtonParameters() != null && !request.getButtonParameters().isEmpty()) {
            for (int i = 0; i < request.getButtonParameters().size(); i++) {
                String btnParam = request.getButtonParameters().get(i);
                if (btnParam != null && !btnParam.isBlank()) {
                    components.add(BotsenseMessageRequest.Component.builder()
                            .type("button")
                            .subType("url")
                            .index(i)
                            .parameters(List.of(
                                    BotsenseMessageRequest.Parameter.builder()
                                            .type("text")
                                            .text(sanitizeMetaTextParam(btnParam))
                                            .build()
                            ))
                            .build());
                }
            }
        }

        log.info("Operator '{}' sending approved Botsense template [{} ({})] to {} (passId={}, attendeeId={}, headerType={}, components={})",
                operatorUsername, templateName, templateLanguage,
                BotsenseApiClient.maskPhone(formattedMobile), resolvedPassId, resolvedAttendeeId,
                effectiveHeaderType, components.size());

        BotsenseMessageResponse response = botsenseApiClient.sendTemplateMessage(
                formattedMobile, templateName, templateLanguage, components);

        Instant now = Instant.now();
        boolean isSuccess = response != null && response.getError() == null;
        String providerMsgId = response != null ? response.resolveMessageId() : null;
        String errorCode = null;
        String errorMessage = null;
        String status;

        if (isSuccess) {
            status = "SENT";
            log.info("Botsense accepted WhatsApp template [{} ({})] for {}: providerMessageId={}",
                    templateName, templateLanguage, BotsenseApiClient.maskPhone(formattedMobile), providerMsgId);
        } else {
            BotsenseMessageResponse.ErrorDetails err = response != null ? response.getError() : null;
            errorCode = err != null && err.getCode() != null ? err.getCode() : "SEND_FAILED";
            String detailed = err != null ? err.resolveDetailedMessage() : null;
            errorMessage = (detailed != null && !detailed.isBlank())
                    ? detailed
                    : "Botsense API failed to accept template message.";
            boolean isTimeout = "READ_TIMEOUT".equalsIgnoreCase(errorCode)
                    || (err != null && Integer.valueOf(504).equals(err.getHttpStatus()));
            status = isTimeout ? "UNKNOWN" : "FAILED";
            log.warn("Botsense rejected/failed WhatsApp template [{} ({})] for {}: status={}, errorCode={}, errorMessage={}",
                    templateName, templateLanguage, BotsenseApiClient.maskPhone(formattedMobile),
                    status, errorCode, errorMessage);
        }

        WhatsAppNotificationType notifType = request.getNotificationType() != null
                ? request.getNotificationType()
                : WhatsAppNotificationType.PASS_ACTIVATION;

        WhatsAppMessageLog logEntry = WhatsAppMessageLog.builder()
                .recipientMobile(formattedMobile)
                .notificationType(notifType)
                .eventId(resolvedEventId)
                .passId(resolvedPassId)
                .attendeeId(resolvedAttendeeId)
                .templateName(templateName)
                .providerMessageId(providerMsgId)
                .status(status)
                .errorCode(errorCode)
                .errorMessage(errorMessage)
                .sentAt(isSuccess ? now : null)
                .failedAt(!isSuccess && !"UNKNOWN".equals(status) ? now : null)
                .build();
        WhatsAppMessageLog savedLog = messageLogRepository.save(logEntry);

        return SendWhatsAppTemplateResponse.builder()
                .success(isSuccess)
                .status(status)
                .providerMessageId(providerMsgId)
                .templateName(templateName)
                .templateLanguage(templateLanguage)
                .recipientMobile(formattedMobile)
                .maskedMobile(WhatsAppMessageLogResponse.maskPhoneNumber(formattedMobile))
                .errorCode(errorCode)
                .errorMessage(errorMessage)
                .logId(savedLog.getId())
                .sentAt(now)
                .build();
    }

    private BotsenseTemplateItem resolveLiveTemplate(String templateName, String preferredLanguage) {
        try {
            List<BotsenseTemplateItem> list = botsenseApiClient.listTemplates();
            if (list == null || list.isEmpty()) return null;

            if (preferredLanguage != null && !preferredLanguage.isBlank()) {
                for (BotsenseTemplateItem t : list) {
                    if (t.getName() != null && t.getName().equalsIgnoreCase(templateName)
                            && t.getLanguage() != null && t.getLanguage().equalsIgnoreCase(preferredLanguage)) {
                        return t;
                    }
                }
            }
            for (BotsenseTemplateItem t : list) {
                if (t.getName() != null && t.getName().equalsIgnoreCase(templateName)) {
                    return t;
                }
            }
        } catch (Exception e) {
            log.debug("Could not resolve live Botsense template metadata for {}: {}", templateName, e.getMessage());
        }
        return null;
    }

    public static String resolveTemplateHeaderType(BotsenseTemplateItem tpl) {
        if (tpl == null) return "UNKNOWN";
        String resolved = "UNKNOWN";
        if (tpl.getComponents() != null && !tpl.getComponents().isEmpty()) {
            for (Map<String, Object> comp : tpl.getComponents()) {
                Object type = comp.get("type");
                if (type != null && "HEADER".equalsIgnoreCase(type.toString())) {
                    Object fmt = comp.get("format") != null ? comp.get("format") : comp.get("header_type");
                    if (fmt == null) fmt = comp.get("headerType");
                    if (fmt == null) fmt = comp.get("sub_type");
                    if (fmt == null) fmt = comp.get("media_type");
                    if (fmt != null && !fmt.toString().isBlank()) {
                        resolved = fmt.toString().trim().toUpperCase();
                        break;
                    }
                    if (comp.get("example") instanceof Map<?, ?> ex && ex.get("header_handle") != null) {
                        return "IMAGE";
                    }
                    if (comp.get("text") != null && !comp.get("text").toString().isBlank()) {
                        return "TEXT";
                    }
                }
            }
            if ("UNKNOWN".equals(resolved)
                    && (tpl.getHeaderType() == null || tpl.getHeaderType().isBlank() || "NONE".equalsIgnoreCase(tpl.getHeaderType()))) {
                if (tpl.getTemplateType() == null || "TEXT".equalsIgnoreCase(tpl.getTemplateType())
                        || "STANDARD".equalsIgnoreCase(tpl.getTemplateType()) || "NONE".equalsIgnoreCase(tpl.getTemplateType())) {
                    resolved = "NONE";
                }
            }
        }
        if ("UNKNOWN".equals(resolved) && tpl.getHeaderType() != null && !tpl.getHeaderType().isBlank()) {
            String ht = tpl.getHeaderType().trim().toUpperCase();
            if ("NONE".equals(ht) || "IMAGE".equals(ht) || "MEDIA".equals(ht)
                    || "VIDEO".equals(ht) || "DOCUMENT".equals(ht) || "TEXT".equals(ht)) {
                resolved = ht;
            }
        }
        if ("UNKNOWN".equals(resolved) && tpl.getTemplateType() != null && !tpl.getTemplateType().isBlank()) {
            String tt = tpl.getTemplateType().trim().toUpperCase();
            if ("IMAGE".equals(tt) || "DOCUMENT".equals(tt) || "VIDEO".equals(tt) || "MEDIA".equals(tt)) {
                resolved = tt;
            } else if ("TEXT".equals(tt) || "STANDARD".equals(tt)) {
                resolved = "NONE";
            }
        }
        if ("UNKNOWN".equals(resolved) && tpl.getHeader() != null && !tpl.getHeader().isBlank()) {
            resolved = "TEXT";
        }
        // Known RCF pass, certificate, reminder & itinerary image utility templates where Botsense /templates may omit HEADER metadata
        if (("NONE".equals(resolved) || "UNKNOWN".equals(resolved)) && tpl.getName() != null) {
            String n = tpl.getName().trim().toLowerCase();
            if ("rcf_activation_01".equals(n)
                    || "rcf_activation_pass".equals(n)
                    || "rcf_checkin_certificate_0812".equals(n)
                    || "rcf_reminder_today".equals(n)
                    || "rcf_reminder_today_v2".equals(n)
                    || "iternary_template_rcf_final_last".equals(n)
                    || "rcf_reminder_3pmgatemessage_01".equals(n)
                    || "rcf_reminder_3pmgatemessage_02".equals(n)) {
                return "IMAGE";
            }
        }
        return resolved;
    }

    public static String resolveTemplateHeaderText(BotsenseTemplateItem tpl) {
        if (tpl == null) return "";
        if (tpl.getHeader() != null && !tpl.getHeader().isBlank()) {
            return tpl.getHeader();
        }
        if (tpl.getComponents() != null) {
            for (Map<String, Object> comp : tpl.getComponents()) {
                Object type = comp.get("type");
                if (type != null && "HEADER".equalsIgnoreCase(type.toString()) && comp.get("text") != null) {
                    return comp.get("text").toString();
                }
            }
        }
        return "";
    }

    public static String resolveTemplateBodyText(BotsenseTemplateItem tpl) {
        if (tpl == null) return "";
        if (tpl.getBody() != null && !tpl.getBody().isBlank()) {
            return tpl.getBody();
        }
        if (tpl.getComponents() != null) {
            for (Map<String, Object> comp : tpl.getComponents()) {
                Object type = comp.get("type");
                if (type != null && "BODY".equalsIgnoreCase(type.toString()) && comp.get("text") != null) {
                    return comp.get("text").toString();
                }
            }
        }
        return "";
    }

    public static List<String> extractPlaceholders(String text) {
        if (text == null || text.isBlank()) return List.of();
        Set<String> ordered = new LinkedHashSet<>();
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(text);
        while (matcher.find()) {
            ordered.add(matcher.group(1));
        }
        List<String> keys = new ArrayList<>(ordered);
        if (!keys.isEmpty() && keys.stream().allMatch(k -> k.matches("\\d+"))) {
            keys.sort((a, b) -> Integer.compare(Integer.parseInt(a), Integer.parseInt(b)));
        }
        return keys;
    }

    public static boolean isNamedTemplate(BotsenseTemplateItem tpl, List<String> placeholders) {
        if (placeholders != null && !placeholders.isEmpty()) {
            return placeholders.stream().anyMatch(p -> !p.matches("\\d+"));
        }
        return tpl != null && "NAMED".equalsIgnoreCase(tpl.getParameterFormat());
    }

    public static List<Integer> resolveDynamicUrlButtonIndices(BotsenseTemplateItem tpl) {
        if (tpl == null) return List.of();
        List<Map<String, Object>> buttons = tpl.getButtons();
        if ((buttons == null || buttons.isEmpty()) && tpl.getComponents() != null) {
            for (Map<String, Object> comp : tpl.getComponents()) {
                Object type = comp.get("type");
                if (type != null && "BUTTONS".equalsIgnoreCase(type.toString()) && comp.get("buttons") instanceof List) {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> nested = (List<Map<String, Object>>) comp.get("buttons");
                    buttons = nested;
                    break;
                }
            }
        }
        if (buttons == null || buttons.isEmpty()) return List.of();
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < buttons.size(); i++) {
            Map<String, Object> btn = buttons.get(i);
            String type = btn.get("type") != null ? btn.get("type").toString().toUpperCase() : "";
            String url = btn.get("url") != null ? btn.get("url").toString() : "";
            if ("URL".equals(type) && url.contains("{{")) {
                indices.add(i);
            }
        }
        return indices;
    }

    private String resolveEligibilityDate(EventPass passEntity) {
        String eligibilityDate = com.app.eventmanagmentsystem.util.PassDateFormatter.DEFAULT_RCF_DATE;
        if (passEntity != null) {
            List<EventDay> eventDays = null;
            if ((passEntity.getValidDays() == null || passEntity.getValidDays().isEmpty()) && passEntity.getEvent() != null) {
                eventDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(passEntity.getEvent().getId());
            }
            eligibilityDate = com.app.eventmanagmentsystem.util.PassDateFormatter.formatEligibilityDate(
                    passEntity.getValidDays(), passEntity.getEvent(), eventDays);
        }
        return eligibilityDate;
    }

    private String resolveSmartPlaceholderValue(String key, EventPass passEntity, String eligibilityDate) {
        String lower = key != null ? key.toLowerCase() : "";
        if (lower.contains("name") || lower.contains("attendee") || lower.equals("user")) {
            if (passEntity != null && passEntity.getAttendee() != null && passEntity.getAttendee().getFullName() != null) {
                return passEntity.getAttendee().getFullName();
            }
        }
        if (lower.contains("pass") || lower.contains("code") || lower.contains("ticket")) {
            if (passEntity != null && passEntity.getPassNumber() != null) {
                return passEntity.getPassNumber();
            }
        }
        if (lower.contains("event")) {
            if (passEntity != null && passEntity.getEvent() != null && passEntity.getEvent().getName() != null) {
                return passEntity.getEvent().getName();
            }
        }
        if (lower.contains("venue") || lower.contains("location")) {
            if (passEntity != null && passEntity.getEvent() != null && passEntity.getEvent().getVenue() != null) {
                return passEntity.getEvent().getVenue();
            }
        }
        if (lower.contains("category")) {
            if (passEntity != null && passEntity.getCategory() != null) {
                return passEntity.getCategory();
            }
        }
        return eligibilityDate;
    }

    public static final String CANONICAL_PUBLIC_BASE_URL = "https://events.renaissance.ac.in";

    public static String resolveCanonicalMediaBaseUrl(String configuredBaseUrl) {
        if (configuredBaseUrl == null || configuredBaseUrl.isBlank()) {
            return CANONICAL_PUBLIC_BASE_URL;
        }
        String sanitized = sanitizePublicBaseUrl(configuredBaseUrl);
        if (sanitized.equalsIgnoreCase("https://event.areyoureporting.com")
                || sanitized.equalsIgnoreCase("http://event.areyoureporting.com")) {
            return CANONICAL_PUBLIC_BASE_URL;
        }
        return sanitized;
    }

    private String resolveMediaBaseUrl(String requestPublicBaseUrl) {
        String configured = botsenseProperties.getMediaPublicBaseUrl();
        if (requestPublicBaseUrl != null && !requestPublicBaseUrl.isBlank()
                && !requestPublicBaseUrl.contains("localhost")
                && !requestPublicBaseUrl.contains("127.0.0.1")) {
            if (configured == null || configured.isBlank()) {
                return resolveCanonicalMediaBaseUrl(requestPublicBaseUrl);
            }
        }
        return resolveCanonicalMediaBaseUrl(configured);
    }

    public static String sanitizePublicBaseUrl(String rawUrl) {
        if (rawUrl == null) return "";
        String cleaned = rawUrl.trim().replaceAll("/+$", "");
        // Strip mismatched or default HTTP/HTTPS ports (:80 / :443) so Meta never attempts TLS on port 80
        cleaned = cleaned.replaceFirst("^(https://[^/:]+):(?:80|443)(?=/|$)", "$1");
        cleaned = cleaned.replaceFirst("^(http://[^/:]+):(?:80|443)(?=/|$)", "$1");
        return cleaned;
    }

    /**
     * Meta WhatsApp Cloud API rejects template text parameters that are empty,
     * contain newlines/tabs, or have 4+ consecutive spaces (#132012 / #131008).
     */
    public static String sanitizeMetaTextParam(String value) {
        if (value == null) return "-";
        String cleaned = value
                .replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll(" {4,}", "   ")
                .trim();
        return cleaned.isEmpty() ? "-" : cleaned;
    }
}
