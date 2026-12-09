package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.config.BotsenseProperties;
import com.app.eventmanagmentsystem.model.WhatsAppNotificationSettings;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseTemplateItem;
import com.app.eventmanagmentsystem.payload.whatsapp.UpdateWhatsAppSettingsRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.WhatsAppSettingsResponse;
import com.app.eventmanagmentsystem.repository.WhatsAppNotificationSettingsRepository;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppSettingsService {

    private final WhatsAppNotificationSettingsRepository settingsRepository;
    private final BotsenseProperties botsenseProperties;
    private final BotsenseApiClient botsenseApiClient;

    @Value("${app.certificate.delay-minutes:60}")
    private int defaultCertificateDelayMinutes;

    @Transactional
    public WhatsAppNotificationSettings getOrCreateSettings() {
        WhatsAppNotificationSettings settings = settingsRepository.findActiveSettings().orElseGet(() -> {
            String defaultActTpl = (botsenseProperties.getPassActivationTemplateName() != null
                    && !botsenseProperties.getPassActivationTemplateName().isBlank())
                    ? botsenseProperties.getPassActivationTemplateName().trim()
                    : "rcf_activation_01";
            String defaultActLang = (botsenseProperties.getPassActivationTemplateLanguage() != null
                    && !botsenseProperties.getPassActivationTemplateLanguage().isBlank())
                    ? botsenseProperties.getPassActivationTemplateLanguage().trim()
                    : "en";
            WhatsAppNotificationSettings initial = WhatsAppNotificationSettings.builder()
                    .integrationEnabled(false)
                    .otpVerificationEnabled(false)
                    .passActivationNotificationEnabled(false)
                    .eventReminderEnabled(false)
                    .otpTemplateName("rcf")
                    .otpTemplateLanguage("en")
                    .passActivationTemplateName(defaultActTpl)
                    .passActivationTemplateLanguage(defaultActLang)
                    .eventReminderTemplateName("reminder_rcf")
                    .eventReminderTemplateLanguage("en")
                    .certificateNotificationEnabled(false)
                    .certificateTemplateName(defaultCertTemplateName())
                    .certificateTemplateLanguage(defaultCertTemplateLanguage())
                    .certificateDelayMinutes(Math.max(0, defaultCertificateDelayMinutes))
                    .reminderLeadHours(24)
                    .updatedBy("system")
                    .build();
            return settingsRepository.save(initial);
        });

        if ("rcf_activation_pass".equalsIgnoreCase(settings.getPassActivationTemplateName())) {
            settings.setPassActivationTemplateName("rcf_activation_01");
            settings.setUpdatedAt(Instant.now());
            settings = settingsRepository.save(settings);
            log.info("Auto-migrated pass activation template from legacy 'rcf_activation_pass' to 'rcf_activation_01'");
        }
        if (settings.getCertificateTemplateName() == null
                || settings.getCertificateTemplateName().isBlank()) {
            settings.setCertificateTemplateName(defaultCertTemplateName());
            settings.setUpdatedAt(Instant.now());
            settings = settingsRepository.save(settings);
            log.info("Initialized default certificate template '{}'", settings.getCertificateTemplateName());
        }

        return settings;
    }

    public String resolvePassActivationTemplateName(WhatsAppNotificationSettings s) {
        String envOverride = botsenseProperties.getPassActivationTemplateName();
        if (envOverride != null && !envOverride.isBlank()) {
            return envOverride.trim();
        }
        return (s != null && s.getPassActivationTemplateName() != null && !s.getPassActivationTemplateName().isBlank())
                ? s.getPassActivationTemplateName().trim()
                : "rcf_activation_01";
    }

    public String resolvePassActivationTemplateLanguage(WhatsAppNotificationSettings s) {
        String envOverride = botsenseProperties.getPassActivationTemplateName();
        if (envOverride != null && !envOverride.isBlank()
                && botsenseProperties.getPassActivationTemplateLanguage() != null
                && !botsenseProperties.getPassActivationTemplateLanguage().isBlank()) {
            return botsenseProperties.getPassActivationTemplateLanguage().trim();
        }
        return (s != null && s.getPassActivationTemplateLanguage() != null && !s.getPassActivationTemplateLanguage().isBlank())
                ? s.getPassActivationTemplateLanguage().trim()
                : "en";
    }

    public String resolvePassActivationConfigSource() {
        String envOverride = botsenseProperties.getPassActivationTemplateName();
        if (envOverride != null && !envOverride.isBlank()) {
            return "ENV_OVERRIDE";
        }
        return "DB_SETTINGS";
    }

    public String resolveCertificateTemplateName(WhatsAppNotificationSettings s) {
        if (s != null && s.getCertificateTemplateName() != null && !s.getCertificateTemplateName().isBlank()) {
            return s.getCertificateTemplateName().trim();
        }
        return defaultCertTemplateName();
    }

    public String resolveCertificateTemplateLanguage(WhatsAppNotificationSettings s) {
        if (s != null && s.getCertificateTemplateLanguage() != null && !s.getCertificateTemplateLanguage().isBlank()) {
            return s.getCertificateTemplateLanguage().trim();
        }
        return defaultCertTemplateLanguage();
    }

    public int resolveCertificateDelayMinutes(WhatsAppNotificationSettings s) {
        if (s != null && s.getCertificateDelayMinutes() >= 0) {
            return s.getCertificateDelayMinutes();
        }
        return Math.max(0, defaultCertificateDelayMinutes);
    }

    private String defaultCertTemplateName() {
        return (botsenseProperties.getCertificateTemplateName() != null
                && !botsenseProperties.getCertificateTemplateName().isBlank())
                ? botsenseProperties.getCertificateTemplateName().trim()
                : "rcf_checkin_certificate_0812";
    }

    private String defaultCertTemplateLanguage() {
        return (botsenseProperties.getCertificateTemplateLanguage() != null
                && !botsenseProperties.getCertificateTemplateLanguage().isBlank())
                ? botsenseProperties.getCertificateTemplateLanguage().trim()
                : "en";
    }

    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_VIEW')")
    @Transactional(readOnly = true)
    public WhatsAppSettingsResponse getSettings() {
        WhatsAppNotificationSettings s = getOrCreateSettings();
        return toResponse(s, null, null);
    }

    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_MANAGE')")
    @Transactional
    public WhatsAppSettingsResponse updateSettings(UpdateWhatsAppSettingsRequest request, String username) {
        WhatsAppNotificationSettings s = getOrCreateSettings();

        s.setIntegrationEnabled(request.isIntegrationEnabled());
        s.setOtpVerificationEnabled(request.isOtpVerificationEnabled());
        s.setPassActivationNotificationEnabled(request.isPassActivationNotificationEnabled());
        s.setEventReminderEnabled(request.isEventReminderEnabled());
        s.setCertificateNotificationEnabled(request.isCertificateNotificationEnabled());

        if (request.getOtpTemplateName() != null && !request.getOtpTemplateName().isBlank()) {
            s.setOtpTemplateName(request.getOtpTemplateName().trim());
        }
        if (request.getOtpTemplateLanguage() != null && !request.getOtpTemplateLanguage().isBlank()) {
            s.setOtpTemplateLanguage(request.getOtpTemplateLanguage().trim());
        }

        if (request.getPassActivationTemplateName() != null && !request.getPassActivationTemplateName().isBlank()) {
            String targetTpl = request.getPassActivationTemplateName().trim();
            String targetLang = (request.getPassActivationTemplateLanguage() != null
                    && !request.getPassActivationTemplateLanguage().isBlank())
                    ? request.getPassActivationTemplateLanguage().trim()
                    : s.getPassActivationTemplateLanguage();
            validateApprovedTemplateIfAvailable(targetTpl, targetLang);
            s.setPassActivationTemplateName(targetTpl);
        }
        if (request.getPassActivationTemplateLanguage() != null && !request.getPassActivationTemplateLanguage().isBlank()) {
            s.setPassActivationTemplateLanguage(request.getPassActivationTemplateLanguage().trim());
        }

        if (request.getEventReminderTemplateName() != null && !request.getEventReminderTemplateName().isBlank()) {
            s.setEventReminderTemplateName(request.getEventReminderTemplateName().trim());
        }
        if (request.getEventReminderTemplateLanguage() != null && !request.getEventReminderTemplateLanguage().isBlank()) {
            s.setEventReminderTemplateLanguage(request.getEventReminderTemplateLanguage().trim());
        }

        String requestedCertLang = (request.getCertificateTemplateLanguage() != null
                && !request.getCertificateTemplateLanguage().isBlank())
                ? request.getCertificateTemplateLanguage().trim()
                : resolveCertificateTemplateLanguage(s);
        BotsenseTemplateItem matchedCertTpl = null;
        if (request.getCertificateTemplateName() != null && !request.getCertificateTemplateName().isBlank()) {
            String targetCertTpl = request.getCertificateTemplateName().trim();
            if (request.isCertificateNotificationEnabled()) {
                matchedCertTpl = validateApprovedTemplateIfAvailable(targetCertTpl, requestedCertLang, "IMAGE", true);
            }
            s.setCertificateTemplateName(targetCertTpl);
        } else if (request.isCertificateNotificationEnabled()) {
            matchedCertTpl = validateApprovedTemplateIfAvailable(resolveCertificateTemplateName(s), requestedCertLang, "IMAGE", true);
        }
        if (matchedCertTpl != null && matchedCertTpl.getLanguage() != null && !matchedCertTpl.getLanguage().isBlank()) {
            s.setCertificateTemplateLanguage(matchedCertTpl.getLanguage().trim());
        } else if (request.getCertificateTemplateLanguage() != null && !request.getCertificateTemplateLanguage().isBlank()) {
            s.setCertificateTemplateLanguage(requestedCertLang);
        }
        if (request.getCertificateDelayMinutes() != null) {
            s.setCertificateDelayMinutes(Math.max(0, request.getCertificateDelayMinutes()));
        }

        if (request.getReminderLeadHours() != null) {
            s.setReminderLeadHours(request.getReminderLeadHours());
        }

        s.setUpdatedAt(Instant.now());
        s.setUpdatedBy(username != null ? username : "admin");

        WhatsAppNotificationSettings saved = settingsRepository.save(s);
        log.info("WhatsApp settings updated by {}: master={}, otp={}, activation={}, reminder={}, certificate={}, certDelayMins={}",
                username, saved.isIntegrationEnabled(), saved.isOtpVerificationEnabled(),
                saved.isPassActivationNotificationEnabled(), saved.isEventReminderEnabled(),
                saved.isCertificateNotificationEnabled(), saved.getCertificateDelayMinutes());

        return toResponse(saved, null, null);
    }

    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_VIEW')")
    public WhatsAppSettingsResponse testConnection() {
        WhatsAppNotificationSettings s = getOrCreateSettings();
        boolean connected = false;
        String errorMsg = null;

        try {
            List<Map<String, Object>> numbers = botsenseApiClient.getAccountNumbers();
            connected = !numbers.isEmpty();
        } catch (Exception e) {
            log.warn("Test connection to Botsense failed: {}", e.getMessage());
            errorMsg = e.getMessage();
        }

        return toResponse(s, connected, errorMsg);
    }

    @PreAuthorize("hasAnyAuthority('WHATSAPP_TEMPLATE_VIEW', 'WHATSAPP_MESSAGE_SEND', 'WHATSAPP_CONFIG_MANAGE')")
    public List<BotsenseTemplateItem> getAvailableTemplates() {
        return botsenseApiClient.listTemplates();
    }

    private BotsenseTemplateItem validateApprovedTemplateIfAvailable(String templateName, String language) {
        return validateApprovedTemplateIfAvailable(templateName, language, null, false);
    }

    private BotsenseTemplateItem validateApprovedTemplateIfAvailable(String templateName, String language, String requiredHeaderType,
                                                                     boolean allowMissingTemplate) {
        if (!botsenseApiClient.isConfigured()) {
            return null;
        }
        List<BotsenseTemplateItem> available = botsenseApiClient.listTemplates();
        if (available == null || available.isEmpty()) {
            return null; // Offline or provider listing unavailable; do not block settings save in unit tests
        }

        BotsenseTemplateItem matched = null;
        for (BotsenseTemplateItem item : available) {
            if (item.getName() != null && item.getName().equalsIgnoreCase(templateName)) {
                if (language == null || language.isBlank()
                        || item.getLanguage() == null || item.getLanguage().equalsIgnoreCase(language)) {
                    matched = item;
                    break;
                }
                if (matched == null) {
                    matched = item;
                }
            }
        }

        if (matched == null) {
            if (allowMissingTemplate) {
                log.warn("WhatsApp template '{}' was not found in Botsense approved templates yet; saving setting anyway (WhatsApp delivery will wait until an APPROVED {} template is available).",
                        templateName, requiredHeaderType != null ? requiredHeaderType : "matching");
                return null;
            }
            throw new com.app.eventmanagmentsystem.exceptions.InvalidRequestException(
                    "WhatsApp template '" + templateName + "' was not found in Botsense approved templates.");
        }
        if (matched.getStatus() != null && !matched.getStatus().isBlank()
                && !"APPROVED".equalsIgnoreCase(matched.getStatus())) {
            throw new com.app.eventmanagmentsystem.exceptions.InvalidRequestException(
                    "WhatsApp template '" + templateName + "' is not APPROVED (status: " + matched.getStatus() + ").");
        }
        String headerType = WhatsAppNotificationService.resolveTemplateHeaderType(matched);
        boolean compatible = requiredHeaderType == null
                || requiredHeaderType.equalsIgnoreCase(headerType)
                || ("IMAGE".equalsIgnoreCase(requiredHeaderType) && "MEDIA".equalsIgnoreCase(headerType));
        if (!compatible) {
            throw new com.app.eventmanagmentsystem.exceptions.InvalidRequestException(
                    "WhatsApp template '" + templateName + "' must use a " + requiredHeaderType
                            + " header (found: " + headerType + ").");
        }
        int bodyVars = WhatsAppNotificationService.extractPlaceholders(
                WhatsAppNotificationService.resolveTemplateBodyText(matched)).size();
        log.info("Validated Botsense template [{} ({})]: status={}, headerType={}, bodyParams={}",
                matched.getName(), matched.getLanguage(), matched.getStatus(), headerType, bodyVars);
        return matched;
    }

    private WhatsAppSettingsResponse toResponse(WhatsAppNotificationSettings s, Boolean connected, String error) {
        boolean isConfigured = botsenseApiClient.isConfigured();
        return WhatsAppSettingsResponse.builder()
                .id(s.getId())
                .integrationEnabled(s.isIntegrationEnabled())
                .otpVerificationEnabled(s.isOtpVerificationEnabled())
                .passActivationNotificationEnabled(s.isPassActivationNotificationEnabled())
                .eventReminderEnabled(s.isEventReminderEnabled())
                .certificateNotificationEnabled(s.isCertificateNotificationEnabled())
                .otpTemplateName(s.getOtpTemplateName())
                .otpTemplateLanguage(s.getOtpTemplateLanguage())
                .passActivationTemplateName(resolvePassActivationTemplateName(s))
                .passActivationTemplateLanguage(resolvePassActivationTemplateLanguage(s))
                .eventReminderTemplateName(s.getEventReminderTemplateName())
                .eventReminderTemplateLanguage(s.getEventReminderTemplateLanguage())
                .certificateTemplateName(resolveCertificateTemplateName(s))
                .certificateTemplateLanguage(resolveCertificateTemplateLanguage(s))
                .certificateDelayMinutes(resolveCertificateDelayMinutes(s))
                .reminderLeadHours(s.getReminderLeadHours())
                .senderPhoneNumber(botsenseProperties.getSenderPhoneNumber())
                .fromNumberId(botsenseProperties.getFromNumberId())
                .configured(isConfigured)
                .connected(connected != null ? connected : isConfigured)
                .lastConnectionError(error)
                .updatedAt(s.getUpdatedAt())
                .updatedBy(s.getUpdatedBy())
                .build();
    }
}
