package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.exceptions.InvalidRequestException;
import com.app.eventmanagmentsystem.model.WhatsAppTemplateConfig;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import com.app.eventmanagmentsystem.payload.whatsapp.*;
import com.app.eventmanagmentsystem.repository.WhatsAppTemplateConfigRepository;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;

/**
 * Authoritative template metadata catalog, live Botsense schema inspector,
 * and strict payload validator/builder (prevents Meta #132012 format/count mismatches).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppTemplateConfigurationService {

    private final WhatsAppTemplateConfigRepository templateConfigRepository;
    private final BotsenseApiClient botsenseApiClient;
    private final ObjectMapper objectMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public void ensureDefaultTemplatesSeeded() {
        synchronized (WhatsAppTemplateConfigurationService.class) {
            seedIfMissingSafe(
                    WhatsAppTemplateConfig.builder()
                            .templateKey(WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER.name())
                            .templateName("rcf_reminder_today")
                            .language("en")
                            .category("UTILITY")
                            .approvalStatus("APPROVED")
                            .headerFormat("IMAGE")
                            .headerMediaBehavior("DYNAMIC_IMAGE")
                            .artworkType("MIDNIGHT_REMINDER")
                            .staticArtworkPath("/passes/RCF 2026 Pass Reminder.png")
                            .bodyParametersJson("[{\"index\":1,\"key\":\"remainingDays\",\"label\":\"Remaining Days\",\"description\":\"Eligible event days remaining from scheduled date\",\"sampleValue\":\"2\",\"source\":\"AUTO_REMAINING_DAYS\",\"required\":true},{\"index\":2,\"key\":\"validDates\",\"label\":\"Valid Event Dates\",\"description\":\"Attendee eligible event dates (e.g. 11th & 12th December or Only 12th December)\",\"sampleValue\":\"11th & 12th December\",\"source\":\"AUTO_ELIGIBLE_DATES\",\"required\":true}]")
                            .buttonParametersJson("[]")
                            .purpose("12:00 AM IST Midnight Pass Reminder with personalized QR, sequence #, attendee name, remaining days, and valid dates.")
                            .mismatchNotes("Inspect live Botsense schema to confirm whether header accepts dynamic image parameter or uses a fixed header image; blocks unsafe header override if flagged FIXED_IMAGE.")
                            .proposedTemplateUpdateJson("{\"name\":\"rcf_reminder_today_v2\",\"language\":\"en\",\"category\":\"UTILITY\",\"components\":[{\"type\":\"HEADER\",\"format\":\"IMAGE\",\"example\":{\"header_handle\":\"dynamic_personalized_png\"}},{\"type\":\"BODY\",\"text\":\"Reminder: {{1}} day(s) left for your RCF 2026 entry on {{2}}.\"}]}")
                            .enabled(true)
                            .build()
            );

            seedIfMissingSafe(
                    WhatsAppTemplateConfig.builder()
                            .templateKey(WhatsAppCampaignType.ITINERARY.name())
                            .templateName("iternary_template_rcf_final_last")
                            .language("en_US")
                            .category("UTILITY")
                            .approvalStatus("APPROVED")
                            .headerFormat("IMAGE")
                            .headerMediaBehavior("STATIC_ASSET_IMAGE")
                            .artworkType("ITINERARY_STATIC")
                            .staticArtworkPath("/passes/Renaissance Coffee Festival Guide.png")
                            .bodyParametersJson("[{\"index\":1,\"key\":\"attendeeName\",\"label\":\"Attendee Name\",\"description\":\"Attendee full name\",\"sampleValue\":\"Ayaan Khan\",\"source\":\"AUTO_ATTENDEE_NAME\",\"required\":true},{\"index\":2,\"key\":\"validDates\",\"label\":\"Event Dates\",\"description\":\"Attendee eligible event dates\",\"sampleValue\":\"11th & 12th December\",\"source\":\"AUTO_ELIGIBLE_DATES\",\"required\":true}]")
                            .buttonParametersJson("[]")
                            .purpose("9:00 AM IST Festival Itinerary & Coffee/Food Trail Guide using untouched artwork.")
                            .enabled(true)
                            .build()
            );

            seedIfMissingSafe(
                    WhatsAppTemplateConfig.builder()
                            .templateKey(WhatsAppCampaignType.GATE_OPEN_REMINDER.name())
                            .templateName("rcf_reminder_3pmgatemessage_01")
                            .language("en_US")
                            .category("UTILITY")
                            .approvalStatus("APPROVED")
                            .headerFormat("IMAGE")
                            .headerMediaBehavior("DYNAMIC_IMAGE")
                            .artworkType("GATE_REMINDER")
                            .staticArtworkPath("/passes/rcf whatsapp1.png")
                            .bodyParametersJson("[{\"index\":1,\"key\":\"attendeeName\",\"label\":\"Attendee Name\",\"description\":\"Attendee full name\",\"sampleValue\":\"Ayaan Khan\",\"source\":\"AUTO_ATTENDEE_NAME\",\"required\":true},{\"index\":2,\"key\":\"passNumber\",\"label\":\"Pass Number\",\"description\":\"Approved template {{2}} strictly maps to Pass Number (e.g. RCF26-XXXX-0001)\",\"sampleValue\":\"RCF26-A7K9P2XQ-0001\",\"source\":\"AUTO_PASS_NUMBER\",\"required\":true}]")
                            .buttonParametersJson("[]")
                            .purpose("2:30 PM IST Soft Entry Reminder before gates open at 3:00 PM with personalized entry pass QR artwork.")
                            .mismatchNotes("Approved template {{2}} is strictly Pass Number, not eligible dates. Updated 3-variable template rcf_reminder_3pmgatemessage_02 ({{1}}=Attendee Name, {{2}}=Pass Number, {{3}}=Valid Dates) is prepared and pending provider approval.")
                            .proposedTemplateUpdateJson("{\"name\":\"rcf_reminder_3pmgatemessage_02\",\"language\":\"en_US\",\"category\":\"UTILITY\",\"status\":\"PENDING_SUBMISSION\",\"components\":[{\"type\":\"HEADER\",\"format\":\"IMAGE\",\"example\":{\"header_handle\":\"dynamic_personalized_png\"}},{\"type\":\"BODY\",\"text\":\"Hello {{1}}, entry gates open at 3:00 PM! Present Pass {{2}} (Valid: {{3}}) at the gate.\"}]}")
                            .enabled(true)
                            .build()
            );
        }
    }

    private void seedIfMissingSafe(WhatsAppTemplateConfig candidate) {
        try {
            if (transactionManager != null) {
                TransactionTemplate tt = new TransactionTemplate(transactionManager);
                tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tt.executeWithoutResult(tx -> seedIfMissing(candidate));
            } else {
                seedIfMissing(candidate);
            }
        } catch (DataIntegrityViolationException ignored) {
            // Concurrent node already seeded this template key safely
        }
    }

    private void seedIfMissing(WhatsAppTemplateConfig candidate) {
        if (templateConfigRepository.findByTemplateKey(candidate.getTemplateKey()).isEmpty()
                && templateConfigRepository.findFirstByTemplateNameIgnoreCase(candidate.getTemplateName()).isEmpty()) {
            templateConfigRepository.save(candidate);
        }
    }

    @Transactional
    public List<WhatsAppTemplateConfigResponse> listAllTemplatesWithLiveInspection() {
        ensureDefaultTemplatesSeeded();
        List<WhatsAppTemplateConfig> configs = templateConfigRepository.findAllByOrderByTemplateKeyAsc();
        Map<String, BotsenseTemplateItem> liveByName = fetchLiveTemplatesMap();

        List<WhatsAppTemplateConfigResponse> results = new ArrayList<>();
        for (WhatsAppTemplateConfig cfg : configs) {
            BotsenseTemplateItem live = findBestLiveMatch(liveByName, cfg.getTemplateName(), cfg.getLanguage());
            results.add(toResponse(cfg, live));
        }
        return results;
    }

    @Transactional(readOnly = true)
    public Optional<WhatsAppTemplateConfig> findByNameAndLanguage(String templateName, String language) {
        if (templateName == null || templateName.isBlank()) return Optional.empty();
        if (language != null && !language.isBlank()) {
            Optional<WhatsAppTemplateConfig> exact = templateConfigRepository
                    .findByTemplateNameIgnoreCaseAndLanguageIgnoreCase(templateName.trim(), language.trim());
            if (exact.isPresent()) return exact;
        }
        return templateConfigRepository.findFirstByTemplateNameIgnoreCase(templateName.trim());
    }

    @Transactional
    public WhatsAppTemplateConfigResponse updateTemplateConfig(UUID id, UpdateWhatsAppTemplateConfigRequest req) {
        ensureDefaultTemplatesSeeded();
        WhatsAppTemplateConfig cfg = templateConfigRepository.findById(id)
                .orElseThrow(() -> new InvalidRequestException("Template config not found: " + id));
        if (req.getEnabled() != null) {
            cfg.setEnabled(req.getEnabled());
        }
        if (req.getHeaderMediaBehavior() != null && !req.getHeaderMediaBehavior().isBlank()) {
            String behavior = req.getHeaderMediaBehavior().trim().toUpperCase();
            if (!Set.of("DYNAMIC_IMAGE", "FIXED_IMAGE", "STATIC_ASSET_IMAGE", "NONE").contains(behavior)) {
                throw new InvalidRequestException("Invalid headerMediaBehavior: " + behavior);
            }
            cfg.setHeaderMediaBehavior(behavior);
        }
        if (req.getApprovalStatus() != null && !req.getApprovalStatus().isBlank()) {
            cfg.setApprovalStatus(req.getApprovalStatus().trim().toUpperCase());
        }
        if (req.getPurpose() != null) {
            cfg.setPurpose(req.getPurpose().trim());
        }
        cfg.setUpdatedAt(Instant.now());
        WhatsAppTemplateConfig saved = templateConfigRepository.save(cfg);
        BotsenseTemplateItem live = findBestLiveMatch(fetchLiveTemplatesMap(), saved.getTemplateName(), saved.getLanguage());
        return toResponse(saved, live);
    }

    /**
     * Strictly validates template approval status, language match, header media behavior,
     * and body parameter count against both stored metadata and live Botsense templates.
     */
    public ValidationResult validateTemplateForDispatch(
            String templateName,
            String language,
            List<String> resolvedBodyValues,
            boolean mediaProvided) {

        ensureDefaultTemplatesSeeded();
        if (templateName == null || templateName.isBlank()) {
            return ValidationResult.invalid("TEMPLATE_MISSING", "Template name is required.");
        }

        WhatsAppTemplateConfig cfg = findByNameAndLanguage(templateName, language).orElse(null);
        BotsenseTemplateItem live = findBestLiveMatch(fetchLiveTemplatesMap(), templateName, language);

        if (cfg == null && live == null) {
            return ValidationResult.invalid("TEMPLATE_NOT_CONFIGURED",
                    "Template '" + templateName + "' is neither configured in local catalog nor present in Botsense.");
        }

        if (cfg != null && !cfg.isEnabled()) {
            return ValidationResult.invalid("TEMPLATE_DISABLED", "Template '" + templateName + "' is disabled.");
        }

        String effectiveApproval = cfg != null ? cfg.getApprovalStatus() : (live != null ? live.getStatus() : "UNKNOWN");
        if (live != null && live.getStatus() != null && !live.getStatus().isBlank()) {
            effectiveApproval = live.getStatus().trim().toUpperCase();
        }
        if (!"APPROVED".equalsIgnoreCase(effectiveApproval)) {
            return ValidationResult.invalid("TEMPLATE_NOT_APPROVED",
                    "Template '" + templateName + "' is not APPROVED (status=" + effectiveApproval + ").");
        }

        String cfgLanguage = cfg != null ? cfg.getLanguage() : null;
        String liveLanguage = (live != null && live.getLanguage() != null && !live.getLanguage().isBlank())
                ? live.getLanguage().trim()
                : null;
        String expectedLanguage = liveLanguage != null ? liveLanguage : (cfgLanguage != null ? cfgLanguage : "en");

        if (language != null && !language.isBlank()) {
            String trimmedLang = language.trim();
            boolean matchesCfg = cfgLanguage != null && cfgLanguage.equalsIgnoreCase(trimmedLang);
            boolean matchesLive = liveLanguage != null && liveLanguage.equalsIgnoreCase(trimmedLang);
            if (!matchesCfg && !matchesLive) {
                return ValidationResult.invalid("TEMPLATE_LANGUAGE_MISMATCH",
                        "Template '" + templateName + "' requires language '" + expectedLanguage + "', got '" + language + "'.");
            }
        }

        String expectedHeaderFormat = cfg != null ? cfg.getHeaderFormat() : WhatsAppNotificationService.resolveTemplateHeaderType(live);
        String headerBehavior = cfg != null ? cfg.getHeaderMediaBehavior() : "DYNAMIC_IMAGE";
        if (live != null) {
            // Only treat live Botsense header as a format conflict when Botsense EXPLICITLY declares a header format.
            // Botsense /v1/templates commonly omits HEADER metadata (defaulting headerType to null/"NONE"/"STANDARD"),
            // which must NOT override configured approved IMAGE templates.
            String explicitLiveHeader = resolveExplicitLiveHeaderType(live);
            if (explicitLiveHeader != null && cfg != null && !headersCompatible(explicitLiveHeader, cfg.getHeaderFormat())) {
                return ValidationResult.invalid("HEADER_FORMAT_MISMATCH",
                        "Live Botsense template header is '" + explicitLiveHeader + "', expected '" + cfg.getHeaderFormat() + "'.");
            }
            if (isLiveTemplateFixedImageHeader(live)) {
                headerBehavior = "FIXED_IMAGE";
            }
        }

        boolean requiresMediaParam = "IMAGE".equalsIgnoreCase(expectedHeaderFormat)
                && !"FIXED_IMAGE".equalsIgnoreCase(headerBehavior);
        if (requiresMediaParam && !mediaProvided) {
            return ValidationResult.invalid("HEADER_MEDIA_REQUIRED",
                    "Template '" + templateName + "' requires a dynamic IMAGE header media reference.");
        }
        if (!"IMAGE".equalsIgnoreCase(expectedHeaderFormat) && mediaProvided) {
            return ValidationResult.invalid("HEADER_TYPE_MISMATCH",
                    "Template '" + templateName + "' has headerFormat=" + expectedHeaderFormat + " and cannot accept an IMAGE header parameter.");
        }

        int expectedBodyCount = 0;
        if (live != null) {
            String liveBody = WhatsAppNotificationService.resolveTemplateBodyText(live);
            if (!liveBody.isBlank()) {
                expectedBodyCount = WhatsAppNotificationService.extractPlaceholders(liveBody).size();
            }
        }
        if (expectedBodyCount == 0 && cfg != null) {
            expectedBodyCount = parseParameters(cfg.getBodyParametersJson()).size();
        }

        int actualBodyCount = resolvedBodyValues != null ? resolvedBodyValues.size() : 0;
        if (actualBodyCount != expectedBodyCount) {
            return ValidationResult.invalid("BODY_PARAM_COUNT_MISMATCH",
                    "Template '" + templateName + "' requires " + expectedBodyCount + " body parameter(s), got " + actualBodyCount + ".");
        }

        return ValidationResult.valid(cfg, live, expectedLanguage, expectedHeaderFormat, headerBehavior, expectedBodyCount);
    }

    /**
     * Builds strictly schema-aligned Botsense template components.
     */
    public List<BotsenseMessageRequest.Component> buildValidatedComponents(
            ValidationResult validation,
            Long numericMediaId,
            String imageLink,
            List<String> resolvedBodyValues) {

        List<BotsenseMessageRequest.Component> components = new ArrayList<>();

        if ("IMAGE".equalsIgnoreCase(validation.headerFormat())
                && !"FIXED_IMAGE".equalsIgnoreCase(validation.headerMediaBehavior())) {
            BotsenseMessageRequest.MediaContent.MediaContentBuilder mediaBuilder =
                    BotsenseMessageRequest.MediaContent.builder();
            if (numericMediaId != null) {
                mediaBuilder.id(numericMediaId);
            } else if (imageLink != null && !imageLink.isBlank()) {
                mediaBuilder.link(imageLink);
            } else {
                throw new InvalidRequestException("Missing valid numeric media ID or HTTPS image URL for IMAGE header.");
            }
            components.add(BotsenseMessageRequest.Component.builder()
                    .type("header")
                    .parameters(List.of(
                            BotsenseMessageRequest.Parameter.builder()
                                    .type("image")
                                    .image(mediaBuilder.build())
                                    .build()
                    ))
                    .build());
        }

        if (resolvedBodyValues != null && !resolvedBodyValues.isEmpty()) {
            List<String> livePlaceholders = validation.liveTemplate() != null
                    ? WhatsAppNotificationService.extractPlaceholders(
                    WhatsAppNotificationService.resolveTemplateBodyText(validation.liveTemplate()))
                    : Collections.emptyList();
            boolean isNamed = validation.liveTemplate() != null
                    && WhatsAppNotificationService.isNamedTemplate(validation.liveTemplate(), livePlaceholders);

            List<BotsenseMessageRequest.Parameter> bodyParams = new ArrayList<>();
            for (int i = 0; i < resolvedBodyValues.size(); i++) {
                BotsenseMessageRequest.Parameter.ParameterBuilder pb = BotsenseMessageRequest.Parameter.builder()
                        .type("text")
                        .text(WhatsAppNotificationService.sanitizeMetaTextParam(resolvedBodyValues.get(i)));
                if (isNamed && i < livePlaceholders.size()) {
                    pb.parameterName(livePlaceholders.get(i));
                }
                bodyParams.add(pb.build());
            }
            components.add(BotsenseMessageRequest.Component.builder()
                    .type("body")
                    .parameters(bodyParams)
                    .build());
        }

        return components;
    }

    public List<TemplateParameterMetadata> parseParameters(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("Could not parse template parameters JSON: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    private Map<String, BotsenseTemplateItem> fetchLiveTemplatesMap() {
        try {
            if (!botsenseApiClient.isConfigured()) {
                return Collections.emptyMap();
            }
            List<BotsenseTemplateItem> list = botsenseApiClient.listTemplates();
            if (list == null || list.isEmpty()) return Collections.emptyMap();
            Map<String, BotsenseTemplateItem> map = new LinkedHashMap<>();
            for (BotsenseTemplateItem item : list) {
                if (item.getName() != null) {
                    String key = item.getName().trim().toLowerCase() + "|"
                            + (item.getLanguage() != null ? item.getLanguage().trim().toLowerCase() : "");
                    map.put(key, item);
                    map.putIfAbsent(item.getName().trim().toLowerCase(), item);
                }
            }
            return map;
        } catch (Exception e) {
            log.debug("Live Botsense template lookup unavailable: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    private BotsenseTemplateItem findBestLiveMatch(Map<String, BotsenseTemplateItem> liveMap, String name, String lang) {
        if (liveMap == null || liveMap.isEmpty() || name == null) return null;
        if (lang != null && !lang.isBlank()) {
            BotsenseTemplateItem exact = liveMap.get(name.trim().toLowerCase() + "|" + lang.trim().toLowerCase());
            if (exact != null) return exact;
        }
        return liveMap.get(name.trim().toLowerCase());
    }

    /**
     * Extracts an explicit header format from live Botsense template metadata ONLY when
     * the provider response explicitly declares a HEADER component or explicit non-omitted
     * media type. Returns null when Botsense omits HEADER metadata.
     */
    private String resolveExplicitLiveHeaderType(BotsenseTemplateItem live) {
        if (live == null) return null;
        if (live.getComponents() != null) {
            for (Map<String, Object> comp : live.getComponents()) {
                Object type = comp.get("type");
                if (type != null && "HEADER".equalsIgnoreCase(type.toString())) {
                    Object fmt = comp.get("format") != null ? comp.get("format") : comp.get("header_type");
                    if (fmt == null) fmt = comp.get("headerType");
                    if (fmt == null) fmt = comp.get("sub_type");
                    if (fmt == null) fmt = comp.get("media_type");
                    if (fmt != null && !fmt.toString().isBlank()) {
                        return fmt.toString().trim().toUpperCase();
                    }
                    if (comp.get("example") instanceof Map<?, ?> ex && ex.get("header_handle") != null) {
                        return "IMAGE";
                    }
                    if (comp.get("text") != null && !comp.get("text").toString().isBlank()) {
                        return "TEXT";
                    }
                }
            }
        }
        if (live.getHeaderType() != null && !live.getHeaderType().isBlank()) {
            String ht = live.getHeaderType().trim().toUpperCase();
            if (!"NONE".equals(ht) && !"UNKNOWN".equals(ht) && !"TEXT".equals(ht)) {
                return ht;
            }
        }
        if (live.getTemplateType() != null && !live.getTemplateType().isBlank()) {
            String tt = live.getTemplateType().trim().toUpperCase();
            if ("IMAGE".equals(tt) || "DOCUMENT".equals(tt) || "VIDEO".equals(tt) || "MEDIA".equals(tt)) {
                return tt;
            }
        }
        return null;
    }

    private boolean headersCompatible(String a, String b) {
        if (a == null || b == null) return true;
        if (a.equalsIgnoreCase(b)) return true;
        return ("IMAGE".equalsIgnoreCase(a) && "MEDIA".equalsIgnoreCase(b))
                || ("MEDIA".equalsIgnoreCase(a) && "IMAGE".equalsIgnoreCase(b));
    }

    private boolean isLiveTemplateFixedImageHeader(BotsenseTemplateItem live) {
        if (live == null || live.getComponents() == null) return false;
        for (Map<String, Object> comp : live.getComponents()) {
            Object type = comp.get("type");
            if (type != null && "HEADER".equalsIgnoreCase(type.toString())) {
                Object dynamicFlag = comp.get("dynamic");
                if (Boolean.FALSE.equals(dynamicFlag)) return true;
                Object subType = comp.get("sub_type");
                if (subType != null && "STATIC".equalsIgnoreCase(subType.toString())) return true;
            }
        }
        return false;
    }

    private WhatsAppTemplateConfigResponse toResponse(WhatsAppTemplateConfig cfg, BotsenseTemplateItem live) {
        List<TemplateParameterMetadata> bodyParams = parseParameters(cfg.getBodyParametersJson());
        List<TemplateParameterMetadata> buttonParams = parseParameters(cfg.getButtonParametersJson());
        String previewUrl = null;
        if (cfg.getArtworkType() != null && !"NONE".equalsIgnoreCase(cfg.getArtworkType())) {
            previewUrl = "/api/v1/whatsapp/campaigns/templates/preview-artwork/" + cfg.getArtworkType();
        }
        return WhatsAppTemplateConfigResponse.builder()
                .id(cfg.getId())
                .templateKey(cfg.getTemplateKey())
                .templateName(cfg.getTemplateName())
                .language(cfg.getLanguage())
                .category(cfg.getCategory())
                .approvalStatus(cfg.getApprovalStatus())
                .headerFormat(cfg.getHeaderFormat())
                .headerMediaBehavior(cfg.getHeaderMediaBehavior())
                .artworkType(cfg.getArtworkType())
                .staticArtworkPath(cfg.getStaticArtworkPath())
                .artworkPreviewUrl(previewUrl)
                .bodyParameters(bodyParams)
                .buttonParameters(buttonParams)
                .purpose(cfg.getPurpose())
                .mismatchNotes(cfg.getMismatchNotes())
                .proposedTemplateUpdateJson(cfg.getProposedTemplateUpdateJson())
                .enabled(cfg.isEnabled())
                .liveVerified(live != null)
                .liveHeaderType(live != null ? WhatsAppNotificationService.resolveTemplateHeaderType(live) : null)
                .liveStatus(live != null ? live.getStatus() : null)
                .liveBodyText(live != null ? WhatsAppNotificationService.resolveTemplateBodyText(live) : null)
                .updatedAt(cfg.getUpdatedAt())
                .build();
    }

    public record ValidationResult(
            boolean valid,
            String errorCode,
            String errorMessage,
            WhatsAppTemplateConfig config,
            BotsenseTemplateItem liveTemplate,
            String language,
            String headerFormat,
            String headerMediaBehavior,
            int expectedBodyCount
    ) {
        static ValidationResult valid(
                WhatsAppTemplateConfig config,
                BotsenseTemplateItem liveTemplate,
                String language,
                String headerFormat,
                String headerMediaBehavior,
                int expectedBodyCount) {
            return new ValidationResult(true, null, null, config, liveTemplate, language, headerFormat, headerMediaBehavior, expectedBodyCount);
        }

        static ValidationResult invalid(String code, String msg) {
            return new ValidationResult(false, code, msg, null, null, null, null, null, 0);
        }
    }
}
