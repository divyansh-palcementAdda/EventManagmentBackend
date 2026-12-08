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
            java.util.Set<EventDay> validDays = null;
            try {
                validDays = pass.getValidDays();
            } catch (Exception ignored) {}

            List<EventDay> eventDays = null;
            if ((validDays == null || validDays.isEmpty()) && pass.getEvent() != null) {
                try {
                    eventDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(pass.getEvent().getId());
                } catch (Exception ignored) {}
            }
            String eligibilityDate = com.app.eventmanagmentsystem.util.PassDateFormatter.formatEligibilityDate(
                    validDays, pass.getEvent(), eventDays);

            Map<String, Object> payloadMap = new HashMap<>();
            payloadMap.put("passId", pass.getId().toString());
            payloadMap.put("passNumber", pass.getPassNumber());
            payloadMap.put("category", pass.getCategory());
            payloadMap.put("eventId", pass.getEvent() != null ? pass.getEvent().getId().toString() : "");
            payloadMap.put("eventName", pass.getEvent() != null ? pass.getEvent().getName() : "");
            payloadMap.put("venue", pass.getEvent() != null ? pass.getEvent().getVenue() : "");
            payloadMap.put("attendeeName", attendee.getFullName());
            payloadMap.put("date", eligibilityDate);
            payloadMap.put("eligibilityDate", eligibilityDate);

            WhatsAppOutbox outbox = WhatsAppOutbox.builder()
                    .recipientMobile(BotsenseApiClient.formatPhoneNumber(mobile))
                    .recipientName(attendee.getFullName())
                    .notificationType(WhatsAppNotificationType.PASS_ACTIVATION)
                    .referenceId(pass.getId().toString())
                    .event(pass.getEvent())
                    .templateName(settings.getPassActivationTemplateName())
                    .payload(objectMapper.writeValueAsString(payloadMap))
                    .status(WhatsAppOutboxStatus.PENDING)
                    .maxAttempts(5)
                    .build();

            try {
                outboxRepository.save(outbox);
                log.info("Enqueued pass activation WhatsApp message for pass {} to {}", pass.getPassNumber(), mobile);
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

        String templateLanguage = request.getTemplateLanguage();
        if ((templateLanguage == null || templateLanguage.isBlank()) && liveTemplate != null
                && liveTemplate.getLanguage() != null && !liveTemplate.getLanguage().isBlank()) {
            templateLanguage = liveTemplate.getLanguage();
        }
        if (templateLanguage == null || templateLanguage.isBlank()) {
            if (templateName.equalsIgnoreCase(settings.getPassActivationTemplateName())) {
                templateLanguage = settings.getPassActivationTemplateLanguage();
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

        // Determine effective header type from live Botsense template (falling back to request hints)
        String liveHeaderType = resolveTemplateHeaderType(liveTemplate);
        String effectiveHeaderType = !"NONE".equals(liveHeaderType)
                ? liveHeaderType
                : (Boolean.TRUE.equals(request.getUsePassImageHeader())
                    ? "IMAGE"
                    : (request.getHeaderMediaType() != null && !request.getHeaderMediaType().isBlank()
                        ? request.getHeaderMediaType().trim().toUpperCase()
                        : "NONE"));

        List<BotsenseMessageRequest.Component> components = new ArrayList<>();

        // 1. Header Component (strictly aligned with template's actual header format)
        if ("IMAGE".equals(effectiveHeaderType) || "MEDIA".equals(effectiveHeaderType)) {
            String imageLink = request.getHeaderValue() != null ? request.getHeaderValue().trim() : "";
            if (imageLink.isBlank() && resolvedPassId != null) {
                byte[] generatedImageBytes = passImageService.getOrGenerateWhatsAppPassImage(resolvedPassId, true);
                if (generatedImageBytes == null || generatedImageBytes.length == 0) {
                    throw new InvalidRequestException("Failed to generate WhatsApp pass image for pass: " + resolvedPassId);
                }
                imageLink = resolveMediaBaseUrl(requestPublicBaseUrl) + "/api/v1/passes/" + resolvedPassId + "/whatsapp-pass-image";
            }
            if (!imageLink.isBlank()) {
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
            }
        } else if ("DOCUMENT".equals(effectiveHeaderType)) {
            if (request.getHeaderValue() != null && !request.getHeaderValue().isBlank()) {
                components.add(BotsenseMessageRequest.Component.builder()
                        .type("header")
                        .parameters(List.of(
                                BotsenseMessageRequest.Parameter.builder()
                                        .type("document")
                                        .document(BotsenseMessageRequest.DocumentContent.builder()
                                                .link(request.getHeaderValue().trim())
                                                .build())
                                        .build()
                        ))
                        .build());
            }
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
        if (liveTemplate != null) {
            String liveBodyText = resolveTemplateBodyText(liveTemplate);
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
            // Fallback when Botsense template list isn't available (e.g. unit tests / offline)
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
        } else {
            BotsenseMessageResponse.ErrorDetails err = response != null ? response.getError() : null;
            errorCode = err != null && err.getCode() != null ? err.getCode() : "SEND_FAILED";
            errorMessage = err != null && err.getMessage() != null
                    ? err.getMessage()
                    : "Botsense API failed to accept template message.";
            boolean isTimeout = "READ_TIMEOUT".equalsIgnoreCase(errorCode)
                    || (err != null && Integer.valueOf(504).equals(err.getHttpStatus()));
            status = isTimeout ? "UNKNOWN" : "FAILED";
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

    private String resolveTemplateHeaderType(BotsenseTemplateItem tpl) {
        if (tpl == null) return "NONE";
        if (tpl.getComponents() != null) {
            for (Map<String, Object> comp : tpl.getComponents()) {
                Object type = comp.get("type");
                if (type != null && "HEADER".equalsIgnoreCase(type.toString())) {
                    Object fmt = comp.get("format");
                    if (fmt != null && !fmt.toString().isBlank()) {
                        return fmt.toString().trim().toUpperCase();
                    }
                }
            }
        }
        if (tpl.getHeaderType() != null && !tpl.getHeaderType().isBlank()
                && !"NONE".equalsIgnoreCase(tpl.getHeaderType())) {
            return tpl.getHeaderType().trim().toUpperCase();
        }
        if (tpl.getTemplateType() != null && !tpl.getTemplateType().isBlank()) {
            String tt = tpl.getTemplateType().trim().toUpperCase();
            if ("IMAGE".equals(tt) || "DOCUMENT".equals(tt) || "VIDEO".equals(tt) || "MEDIA".equals(tt)) {
                return tt;
            }
        }
        return "NONE";
    }

    private String resolveTemplateHeaderText(BotsenseTemplateItem tpl) {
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

    private String resolveTemplateBodyText(BotsenseTemplateItem tpl) {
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

    private List<String> extractPlaceholders(String text) {
        if (text == null || text.isBlank()) return List.of();
        Set<String> ordered = new LinkedHashSet<>();
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(text);
        while (matcher.find()) {
            ordered.add(matcher.group(1));
        }
        return new ArrayList<>(ordered);
    }

    private boolean isNamedTemplate(BotsenseTemplateItem tpl, List<String> placeholders) {
        if (tpl != null && "NAMED".equalsIgnoreCase(tpl.getParameterFormat())) {
            return true;
        }
        for (String p : placeholders) {
            if (!p.matches("\\d+")) {
                return true;
            }
        }
        return false;
    }

    private List<Integer> resolveDynamicUrlButtonIndices(BotsenseTemplateItem tpl) {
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

    private String resolveMediaBaseUrl(String requestPublicBaseUrl) {
        String configured = botsenseProperties.getMediaPublicBaseUrl();
        if (requestPublicBaseUrl != null && !requestPublicBaseUrl.isBlank()
                && !requestPublicBaseUrl.contains("localhost")
                && !requestPublicBaseUrl.contains("127.0.0.1")) {
            if (configured == null || configured.isBlank() || configured.contains("event.areyoureporting.com")) {
                return requestPublicBaseUrl.replaceAll("/+$", "");
            }
        }
        String baseUrl = (configured != null && !configured.isBlank())
                ? configured
                : "https://event.areyoureporting.com";
        return baseUrl.replaceAll("/+$", "");
    }

    /**
     * Meta WhatsApp Cloud API rejects template text parameters that are empty,
     * contain newlines/tabs, or have 4+ consecutive spaces (#132012 / #131008).
     */
    private String sanitizeMetaTextParam(String value) {
        if (value == null) return "-";
        String cleaned = value
                .replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll(" {4,}", "   ")
                .trim();
        return cleaned.isEmpty() ? "-" : cleaned;
    }
}
