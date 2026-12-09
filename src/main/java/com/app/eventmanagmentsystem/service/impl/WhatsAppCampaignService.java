package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.exceptions.InvalidRequestException;
import com.app.eventmanagmentsystem.exceptions.ResourceNotFoundException;
import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.*;
import com.app.eventmanagmentsystem.payload.whatsapp.*;
import com.app.eventmanagmentsystem.repository.*;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.JoinType;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppCampaignService {

    private final EventRepository eventRepository;
    private final EventDayRepository eventDayRepository;
    private final EventPassRepository passRepository;
    private final WhatsAppEventScheduleRepository scheduleRepository;
    private final WhatsAppCampaignRepository campaignRepository;
    private final WhatsAppCampaignDeliveryRepository deliveryRepository;
    private final WhatsAppTemplateConfigurationService templateConfigService;
    private final EventEligibilityService eligibilityService;
    private final WhatsAppCampaignAuditService auditService;
    private final ObjectMapper objectMapper;

    // =========================================================================
    // 1. EVENT-LEVEL AUTOMATED SCHEDULE MANAGEMENT
    // =========================================================================

    @Transactional
    public List<WhatsAppEventScheduleResponse> getSchedulesForEvent(UUID eventId) {
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new ResourceNotFoundException("Event", eventId.toString()));
        templateConfigService.ensureDefaultTemplatesSeeded();

        ensureDefaultSchedule(event, WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER,
                LocalTime.of(0, 0), "rcf_reminder_today", "en", true);
        ensureDefaultSchedule(event, WhatsAppCampaignType.ITINERARY,
                LocalTime.of(9, 0), "iternary_template_rcf_final_last", "en_US", false);
        ensureDefaultSchedule(event, WhatsAppCampaignType.GATE_OPEN_REMINDER,
                LocalTime.of(14, 30), "rcf_reminder_3pmgatemessage_01", "en_US", true);

        return scheduleRepository.findByEventIdOrderByScheduledTimeAsc(eventId).stream()
                .map(s -> toScheduleResponse(s, event))
                .collect(Collectors.toList());
    }

    private void ensureDefaultSchedule(
            Event event,
            WhatsAppCampaignType type,
            LocalTime defaultTime,
            String defaultTemplate,
            String defaultLang,
            boolean defaultPersonalized) {
        if (scheduleRepository.findByEventIdAndCampaignType(event.getId(), type).isPresent()) {
            return;
        }
        String tz = eligibilityService.resolveEventZone(event, null).getId();
        WhatsAppTemplateConfig cfg = templateConfigService.findByNameAndLanguage(defaultTemplate, defaultLang).orElse(null);
        String tplName = cfg != null ? cfg.getTemplateName() : defaultTemplate;
        String tplLang = cfg != null ? cfg.getLanguage() : defaultLang;

        scheduleRepository.save(WhatsAppEventSchedule.builder()
                .event(event)
                .campaignType(type)
                .enabled(false)
                .scheduledTime(defaultTime)
                .timezone(tz)
                .templateName(tplName)
                .templateLanguage(tplLang)
                .maxAttempts(5)
                .fallbackNextEligibleDay(true)
                .usePersonalizedImage(defaultPersonalized)
                .updatedBy("system")
                .build());
    }

    @Transactional
    public WhatsAppEventScheduleResponse updateScheduleForEvent(
            UUID eventId,
            UpdateWhatsAppEventScheduleRequest request,
            String operatorUsername) {

        if (request.getCampaignType() == WhatsAppCampaignType.BULK_CAMPAIGN) {
            throw new InvalidRequestException("Automated schedules only support MIDNIGHT_PASS_REMINDER, ITINERARY, or GATE_OPEN_REMINDER.");
        }
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new ResourceNotFoundException("Event", eventId.toString()));
        templateConfigService.ensureDefaultTemplatesSeeded();

        WhatsAppEventSchedule schedule = scheduleRepository.findByEventIdAndCampaignType(eventId, request.getCampaignType())
                .orElseGet(() -> WhatsAppEventSchedule.builder()
                        .event(event)
                        .campaignType(request.getCampaignType())
                        .build());

        String targetTemplate = (request.getTemplateName() != null && !request.getTemplateName().isBlank())
                ? request.getTemplateName().trim()
                : resolveDefaultTemplateForCampaignType(request.getCampaignType());

        WhatsAppTemplateConfig cfg = templateConfigService.findByNameAndLanguage(targetTemplate, request.getTemplateLanguage())
                .orElseThrow(() -> new InvalidRequestException("Template '" + targetTemplate + "' is not configured in WhatsApp template catalog."));

        String targetLanguage = (request.getTemplateLanguage() != null && !request.getTemplateLanguage().isBlank())
                ? request.getTemplateLanguage().trim()
                : cfg.getLanguage();

        ZoneId zone = eligibilityService.resolveEventZone(event, request.getTimezone());

        // Validate schedule configuration strictly before saving enabled=true
        List<EventDay> eventDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(eventId);
        if (request.isEnabled()) {
            if (eventDays.isEmpty()) {
                throw new InvalidRequestException("Cannot enable automated campaign schedule: event has no configured event days.");
            }
            List<TemplateParameterMetadata> metaParams = templateConfigService.parseParameters(cfg.getBodyParametersJson());
            List<String> sampleValues = metaParams.stream()
                    .map(p -> p.getSampleValue() != null ? p.getSampleValue() : "sample")
                    .collect(Collectors.toList());
            boolean expectsDynamicImg = "IMAGE".equalsIgnoreCase(cfg.getHeaderFormat())
                    && !"FIXED_IMAGE".equalsIgnoreCase(cfg.getHeaderMediaBehavior());
            WhatsAppTemplateConfigurationService.ValidationResult validation =
                    templateConfigService.validateTemplateForDispatch(targetTemplate, targetLanguage, sampleValues, expectsDynamicImg);
            if (!validation.valid()) {
                schedule.setLastValidationError(validation.errorMessage());
                throw new InvalidRequestException(validation.errorCode(), validation.errorMessage());
            }
        }

        schedule.setEnabled(request.isEnabled());
        schedule.setScheduledTime(request.getScheduledTime());
        schedule.setTimezone(zone.getId());
        schedule.setTemplateName(cfg.getTemplateName());
        schedule.setTemplateLanguage(targetLanguage);
        schedule.setMaxAttempts(Math.max(1, Math.min(10, request.getMaxAttempts())));
        schedule.setFallbackNextEligibleDay(request.isFallbackNextEligibleDay());
        schedule.setUsePersonalizedImage(request.isUsePersonalizedImage());
        schedule.setLastValidationError(null);
        schedule.setUpdatedBy(operatorUsername != null ? operatorUsername : "admin");
        schedule.setUpdatedAt(Instant.now());
        schedule.setNextExecutionAt(computeNextEventScheduleInstant(eventDays, request.getScheduledTime(), zone));

        WhatsAppEventSchedule saved = scheduleRepository.save(schedule);
        auditService.persistAudit(
                "SCHEDULE_UPDATED",
                eventId,
                null,
                null,
                saved.getTemplateName(),
                null,
                saved.getUpdatedBy(),
                null,
                saved.isEnabled() ? "ENABLED" : "DISABLED",
                "campaignType=" + saved.getCampaignType() + " time=" + saved.getScheduledTime() + " tz=" + saved.getTimezone()
        );

        // If newly enabled, immediately compute and enqueue due/upcoming recipient schedules
        if (saved.isEnabled()) {
            scheduleAutomatedCampaign(saved.getId());
        }

        return toScheduleResponse(scheduleRepository.findById(saved.getId()).orElse(saved), event);
    }

    /**
     * Evaluates all activated passes for the schedule's event and creates durable
     * recipient delivery jobs anchored at each attendee's FIRST eligible event day.
     */
    @Transactional
    public int scheduleAutomatedCampaign(UUID scheduleId) {
        WhatsAppEventSchedule schedule = scheduleRepository.findById(scheduleId).orElse(null);
        if (schedule == null || !schedule.isEnabled()) {
            return 0;
        }

        Event event = schedule.getEvent();
        if (event == null || event.getStatus() == EventStatus.CANCELLED) {
            return 0;
        }

        List<EventDay> allDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());
        if (allDays.isEmpty()) {
            schedule.setLastExecutionStatus("NO_EVENT_DAYS");
            schedule.setLastValidationError("Event has no event_days configured.");
            scheduleRepository.save(schedule);
            return 0;
        }

        ZoneId zone = eligibilityService.resolveEventZone(event, schedule.getTimezone());
        List<EventPass> activatedPasses = passRepository.findByEventIdAndStatusOrderBySequenceNumberAsc(
                event.getId(), PassStatus.ACTIVATED);

        int scheduledCount = 0;
        Instant now = Instant.now();

        for (EventPass pass : activatedPasses) {
            EventEligibilityService.EligibilitySummary summary = eligibilityService.evaluatePassEligibility(pass, allDays);
            auditService.logEvent("RECIPIENT_ELIGIBILITY_CHECKED", event.getId(), null, null,
                    pass.getAttendee() != null ? pass.getAttendee().getId() : null, pass.getId(),
                    schedule.getTemplateName(),
                    summary.getFirstEligibleDay() != null ? summary.getFirstEligibleDay().getEventDate() : null,
                    0, null, null,
                    pass.getAttendee() != null ? pass.getAttendee().getMobileNumber() : null,
                    null,
                    summary.isEligible() ? "ELIGIBLE" : "SKIPPED",
                    summary.isEligible() ? summary.getFormattedEligibleDates() : summary.getIneligibilityReason());

            if (!summary.isEligible() || summary.getFirstEligibleDay() == null) {
                continue;
            }

            UUID attendeeId = pass.getAttendee().getId();
            String dedupKey = "AUTO:" + event.getId() + ":" + attendeeId + ":" + schedule.getCampaignType().name();
            if (deliveryRepository.existsByDedupKey(dedupKey)) {
                continue;
            }

            EventDay firstDay = summary.getFirstEligibleDay();
            EventDay nextDay = eligibilityService.findNextEligibleDayAfter(summary.getEligibleDays(), firstDay.getEventDate())
                    .orElse(null);
            Instant targetInstant = eligibilityService.computeScheduledInstant(firstDay.getEventDate(), schedule.getScheduledTime(), zone);

            WhatsAppCampaignDelivery delivery = WhatsAppCampaignDelivery.builder()
                    .eventId(event.getId())
                    .attendeeId(attendeeId)
                    .passId(pass.getId())
                    .campaignType(schedule.getCampaignType())
                    .dedupKey(dedupKey)
                    .recipientMobile(summary.getFormattedMobile())
                    .recipientName(pass.getAttendee().getFullName())
                    .templateName(schedule.getTemplateName())
                    .templateLanguage(schedule.getTemplateLanguage())
                    .targetEventDayId(firstDay.getId())
                    .targetDate(firstDay.getEventDate())
                    .nextFallbackDayId(nextDay != null ? nextDay.getId() : null)
                    .nextFallbackDate(nextDay != null ? nextDay.getEventDate() : null)
                    .scheduledAt(targetInstant)
                    .maxAttemptsPerDay(schedule.getMaxAttempts())
                    .fallbackEnabled(schedule.isFallbackNextEligibleDay())
                    .status(WhatsAppCampaignDeliveryStatus.SCHEDULED)
                    .build();

            try {
                WhatsAppCampaignDelivery saved = deliveryRepository.save(delivery);
                scheduledCount++;
                auditService.logEvent("CAMPAIGN_JOB_SCHEDULED", event.getId(), null, saved.getId(),
                        attendeeId, pass.getId(), schedule.getTemplateName(), firstDay.getEventDate(),
                        0, null, null, summary.getFormattedMobile(), null, "SCHEDULED",
                        "scheduledAt=" + targetInstant + " validDates=" + summary.getFormattedEligibleDates());
            } catch (DataIntegrityViolationException dive) {
                // Benign concurrent deduplication guard
            }
        }

        schedule.setLastExecutedAt(now);
        schedule.setLastExecutionStatus("OK (" + scheduledCount + " newly scheduled)");
        schedule.setNextExecutionAt(computeNextEventScheduleInstant(allDays, schedule.getScheduledTime(), zone));
        schedule.setUpdatedAt(now);
        scheduleRepository.save(schedule);
        return scheduledCount;
    }

    // =========================================================================
    // 2. BULK WHATSAPP SENDER (BACKEND FILTERING + IDEMPOTENCY + ASYNC OUTBOX)
    // =========================================================================

    @Transactional(readOnly = true)
    public Page<BulkRecipientPreviewResponse> previewBulkRecipients(BulkRecipientFilterRequest filter, Pageable pageable) {
        if (filter == null || filter.getEventId() == null) {
            throw new InvalidRequestException("Event ID is required to filter bulk recipients.");
        }
        if (!eventRepository.existsById(filter.getEventId())) {
            throw new ResourceNotFoundException("Event", filter.getEventId().toString());
        }

        List<EventDay> allDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(filter.getEventId());
        Specification<EventPass> spec = buildBulkRecipientSpec(filter, allDays);
        Page<EventPass> passPage = passRepository.findAll(spec, pageable);

        return passPage.map(p -> {
            List<EventDay> eligibleDays = eligibilityService.resolveEligibleDays(p, allDays);
            String eligibleText = eligibilityService.formatEligibleDates(eligibleDays, allDays);
            Attendee a = p.getAttendee();
            return BulkRecipientPreviewResponse.builder()
                    .passId(p.getId())
                    .passNumber(p.getPassNumber())
                    .attendeeId(a != null ? a.getId() : null)
                    .attendeeName(a != null ? a.getFullName() : null)
                    .maskedMobile(a != null && a.getMobileNumber() != null ? BotsenseApiClient.maskPhone(a.getMobileNumber()) : null)
                    .category(p.getCategory())
                    .passStatus(p.getStatus().name())
                    .eligibleDatesText(eligibleText)
                    .eligibleDayCount(eligibleDays.size())
                    .build();
        });
    }

    @Transactional
    public WhatsAppCampaignResponse startBulkCampaign(BulkWhatsAppCampaignRequest request, String operatorUsername) {
        if (!request.isConfirmed()) {
            throw new InvalidRequestException("Admin confirmation is required before starting a bulk WhatsApp campaign.");
        }
        String idemKey = request.getIdempotencyKey().trim();
        Optional<WhatsAppCampaign> existing = campaignRepository.findByIdempotencyKey(idemKey);
        if (existing.isPresent()) {
            return toCampaignResponse(existing.get());
        }

        Event event = eventRepository.findById(request.getEventId())
                .orElseThrow(() -> new ResourceNotFoundException("Event", request.getEventId().toString()));
        templateConfigService.ensureDefaultTemplatesSeeded();

        WhatsAppTemplateConfig cfg = templateConfigService.findByNameAndLanguage(
                        request.getTemplateName(), request.getTemplateLanguage())
                .orElseThrow(() -> new InvalidRequestException("Template '" + request.getTemplateName() + "' is not configured."));

        String lang = (request.getTemplateLanguage() != null && !request.getTemplateLanguage().isBlank())
                ? request.getTemplateLanguage().trim()
                : cfg.getLanguage();

        List<TemplateParameterMetadata> metaParams = templateConfigService.parseParameters(cfg.getBodyParametersJson());
        List<String> validationSamples = metaParams.stream()
                .map(p -> p.getSampleValue() != null ? p.getSampleValue() : "sample")
                .collect(Collectors.toList());
        boolean mediaProvided = (request.getHeaderMediaUrl() != null && !request.getHeaderMediaUrl().isBlank())
                || ("IMAGE".equalsIgnoreCase(cfg.getHeaderFormat()) && !"FIXED_IMAGE".equalsIgnoreCase(cfg.getHeaderMediaBehavior()));

        WhatsAppTemplateConfigurationService.ValidationResult validation =
                templateConfigService.validateTemplateForDispatch(cfg.getTemplateName(), lang, validationSamples, mediaProvided);
        if (!validation.valid()) {
            throw new InvalidRequestException(validation.errorCode(), validation.errorMessage());
        }

        List<EventPass> targetPasses;
        if (request.getSelectedPassIds() != null && !request.getSelectedPassIds().isEmpty()) {
            targetPasses = passRepository.findByEventIdAndIdIn(event.getId(), request.getSelectedPassIds());
        } else {
            BulkRecipientFilterRequest filter = request.getFilters() != null
                    ? request.getFilters()
                    : BulkRecipientFilterRequest.builder().eventId(event.getId()).build();
            filter.setEventId(event.getId());
            List<EventDay> allDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());
            targetPasses = passRepository.findAll(buildBulkRecipientSpec(filter, allDays));
        }

        List<EventDay> allDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());

        Map<String, String> mergedMappings = new LinkedHashMap<>();
        if (request.getVariableMappings() != null) {
            mergedMappings.putAll(request.getVariableMappings());
        }
        if (request.getCustomValues() != null) {
            mergedMappings.putAll(request.getCustomValues());
        }

        String filterJson = writeJsonSafely(request.getFilters());
        String mappingsJson = writeJsonSafely(mergedMappings);

        Instant now = Instant.now();
        WhatsAppCampaign campaign;
        try {
            campaign = campaignRepository.save(WhatsAppCampaign.builder()
                    .event(event)
                    .campaignType(WhatsAppCampaignType.BULK_CAMPAIGN)
                    .name(request.getName().trim())
                    .templateName(cfg.getTemplateName())
                    .templateLanguage(lang)
                    .idempotencyKey(idemKey)
                    .status(WhatsAppCampaignJobStatus.SCHEDULED)
                    .filterCriteriaJson(filterJson)
                    .variableMappingsJson(mappingsJson)
                    .headerMediaRef(request.getHeaderMediaUrl())
                    .totalRecipients(0)
                    .createdBy(operatorUsername != null ? operatorUsername : "admin")
                    .scheduledAt(now)
                    .build());
        } catch (DataIntegrityViolationException e) {
            return campaignRepository.findByIdempotencyKey(idemKey)
                    .map(this::toCampaignResponse)
                    .orElseThrow(() -> e);
        }

        List<WhatsAppCampaignDelivery> toSave = new ArrayList<>();
        Set<String> batchPhones = new HashSet<>();
        for (EventPass p : targetPasses) {
            EventEligibilityService.EligibilitySummary summary = eligibilityService.evaluatePassEligibility(p, allDays);
            if (!summary.isEligible()) {
                continue;
            }
            if (!batchPhones.add(summary.getFormattedMobile())) {
                // Recipient-level deduplication within the same bulk campaign
                continue;
            }
            String dedupKey = "BULK:" + campaign.getId() + ":" + p.getId();
            toSave.add(WhatsAppCampaignDelivery.builder()
                    .campaignId(campaign.getId())
                    .eventId(event.getId())
                    .attendeeId(p.getAttendee().getId())
                    .passId(p.getId())
                    .campaignType(WhatsAppCampaignType.BULK_CAMPAIGN)
                    .dedupKey(dedupKey)
                    .recipientMobile(summary.getFormattedMobile())
                    .recipientName(p.getAttendee().getFullName())
                    .templateName(cfg.getTemplateName())
                    .templateLanguage(lang)
                    .targetEventDayId(summary.getFirstEligibleDay() != null ? summary.getFirstEligibleDay().getId() : null)
                    .targetDate(summary.getFirstEligibleDay() != null ? summary.getFirstEligibleDay().getEventDate() : null)
                    .scheduledAt(now)
                    .maxAttemptsPerDay(5)
                    .fallbackEnabled(false)
                    .status(WhatsAppCampaignDeliveryStatus.PENDING)
                    .build());
        }

        if (!toSave.isEmpty()) {
            deliveryRepository.saveAll(toSave);
        }
        campaign.setTotalRecipients(toSave.size());
        if (toSave.isEmpty()) {
            campaign.setStatus(WhatsAppCampaignJobStatus.COMPLETED);
            campaign.setCompletedAt(now);
        }
        campaign.setUpdatedAt(now);
        campaignRepository.save(campaign);

        auditService.logEvent("CAMPAIGN_CREATED", event.getId(), campaign.getId(), null,
                null, null, cfg.getTemplateName(), null, 0, null, null, null, operatorUsername,
                "CREATED", "recipients=" + toSave.size());
        auditService.logEvent("CAMPAIGN_RECIPIENTS_RESOLVED", event.getId(), campaign.getId(), null,
                null, null, cfg.getTemplateName(), null, 0, null, null, null, operatorUsername,
                "RESOLVED", "matchedPasses=" + targetPasses.size() + ",uniqueDeliveries=" + toSave.size());
        auditService.persistAudit("CAMPAIGN_CREATED", event.getId(), campaign.getId(), null,
                cfg.getTemplateName(), null, operatorUsername, null, "CREATED",
                "Bulk campaign '" + campaign.getName() + "' queued for " + toSave.size() + " recipients.");

        return toCampaignResponse(campaign);
    }

    @Transactional
    public int retryFailedBulkCampaign(UUID campaignId, String operatorUsername) {
        WhatsAppCampaign campaign = campaignRepository.findById(campaignId)
                .orElseThrow(() -> new ResourceNotFoundException("WhatsAppCampaign", campaignId.toString()));

        List<WhatsAppCampaignDelivery> failed = deliveryRepository.findByCampaignIdAndStatusIn(
                campaignId,
                List.of(WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY, WhatsAppCampaignDeliveryStatus.CANCELLED));

        Instant now = Instant.now();
        int requeued = 0;
        for (WhatsAppCampaignDelivery d : failed) {
            if (d.getStatus() == WhatsAppCampaignDeliveryStatus.SENT
                    || d.getStatus() == WhatsAppCampaignDeliveryStatus.DELIVERED) {
                continue;
            }
            d.setStatus(WhatsAppCampaignDeliveryStatus.PENDING);
            d.setDayAttemptCount(0);
            d.setNextRetryAt(now);
            d.setProcessingLeaseUntil(null);
            d.setErrorCode(null);
            d.setErrorMessage("Queued for manual retry-failed by " + operatorUsername);
            d.setCompletedAt(null);
            d.setUpdatedAt(now);
            deliveryRepository.save(d);
            requeued++;
        }

        if (requeued > 0) {
            campaign.setStatus(WhatsAppCampaignJobStatus.SCHEDULED);
            campaign.setCompletedAt(null);
            campaign.setUpdatedAt(now);
            campaignRepository.save(campaign);

            auditService.persistAudit("BULK_RETRY_FAILED", campaign.getEvent().getId(), campaignId, null,
                    campaign.getTemplateName(), null, operatorUsername, null, "REQUEUED",
                    "Re-queued " + requeued + " failed recipient deliveries (successful recipients untouched).");
        }
        return requeued;
    }

    // =========================================================================
    // 3. OVERVIEW, MONITORING, LOGS & CSV EXPORT
    // =========================================================================

    @Transactional(readOnly = true)
    public WhatsAppCampaignOverviewResponse getCampaignOverview(UUID eventId) {
        Event event = eventId != null
                ? eventRepository.findById(eventId).orElseThrow(() -> new ResourceNotFoundException("Event", eventId.toString()))
                : null;

        List<Object[]> rows = eventId != null
                ? deliveryRepository.countByEventIdGroupByTypeAndStatus(eventId)
                : deliveryRepository.countAllGroupByEventTypeAndStatus();

        Map<WhatsAppCampaignType, Map<WhatsAppCampaignDeliveryStatus, Long>> countsByType = new EnumMap<>(WhatsAppCampaignType.class);
        if (eventId != null) {
            for (Object[] r : rows) {
                WhatsAppCampaignType t = (WhatsAppCampaignType) r[0];
                WhatsAppCampaignDeliveryStatus st = (WhatsAppCampaignDeliveryStatus) r[1];
                long c = ((Number) r[2]).longValue();
                countsByType.computeIfAbsent(t, k -> new EnumMap<>(WhatsAppCampaignDeliveryStatus.class)).put(st, c);
            }
        } else {
            for (Object[] r : rows) {
                WhatsAppCampaignType t = (WhatsAppCampaignType) r[1];
                WhatsAppCampaignDeliveryStatus st = (WhatsAppCampaignDeliveryStatus) r[2];
                long c = ((Number) r[3]).longValue();
                countsByType.computeIfAbsent(t, k -> new EnumMap<>(WhatsAppCampaignDeliveryStatus.class))
                        .merge(st, c, Long::sum);
            }
        }

        Map<WhatsAppCampaignType, WhatsAppEventSchedule> schedulesByType = eventId != null
                ? scheduleRepository.findByEventIdOrderByScheduledTimeAsc(eventId).stream()
                        .collect(Collectors.toMap(WhatsAppEventSchedule::getCampaignType, s -> s, (a, b) -> a))
                : Collections.emptyMap();

        List<WhatsAppCampaignOverviewResponse.CampaignTypeStats> statsList = new ArrayList<>();
        long totalAll = 0, totalPending = 0, totalProc = 0, totalSent = 0, totalDel = 0, totalFail = 0, totalDef = 0, totalUnk = 0;

        for (WhatsAppCampaignType type : WhatsAppCampaignType.values()) {
            Map<WhatsAppCampaignDeliveryStatus, Long> m = countsByType.getOrDefault(type, Collections.emptyMap());
            long pend = m.getOrDefault(WhatsAppCampaignDeliveryStatus.PENDING, 0L)
                    + m.getOrDefault(WhatsAppCampaignDeliveryStatus.SCHEDULED, 0L)
                    + m.getOrDefault(WhatsAppCampaignDeliveryStatus.RETRY_WAIT, 0L);
            long proc = m.getOrDefault(WhatsAppCampaignDeliveryStatus.PROCESSING, 0L);
            long sent = m.getOrDefault(WhatsAppCampaignDeliveryStatus.SENT, 0L);
            long deliv = m.getOrDefault(WhatsAppCampaignDeliveryStatus.DELIVERED, 0L);
            long fail = m.getOrDefault(WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY, 0L)
                    + m.getOrDefault(WhatsAppCampaignDeliveryStatus.CANCELLED, 0L);
            long def = m.getOrDefault(WhatsAppCampaignDeliveryStatus.DEFERRED_TO_NEXT_ELIGIBLE_DAY, 0L);
            long unk = m.getOrDefault(WhatsAppCampaignDeliveryStatus.UNKNOWN, 0L);
            long subTotal = pend + proc + sent + deliv + fail + def + unk;

            WhatsAppEventSchedule sch = schedulesByType.get(type);
            statsList.add(WhatsAppCampaignOverviewResponse.CampaignTypeStats.builder()
                    .eventId(eventId)
                    .eventName(event != null ? event.getName() : "All Events")
                    .campaignType(type)
                    .templateName(sch != null ? sch.getTemplateName() : resolveDefaultTemplateForCampaignType(type))
                    .scheduledTimeNext(sch != null ? sch.getNextExecutionAt() : null)
                    .totalEligibleRecipients(subTotal)
                    .pending(pend)
                    .processing(proc)
                    .sent(sent + deliv)
                    .delivered(deliv)
                    .failed(fail)
                    .deferred(def)
                    .unknown(unk)
                    .build());

            totalAll += subTotal;
            totalPending += pend;
            totalProc += proc;
            totalSent += (sent + deliv);
            totalDel += deliv;
            totalFail += fail;
            totalDef += def;
            totalUnk += unk;
        }

        return WhatsAppCampaignOverviewResponse.builder()
                .eventId(eventId)
                .eventName(event != null ? event.getName() : "All Events")
                .automatedCampaignStats(statsList)
                .totalDeliveries(totalAll)
                .totalPendingOrScheduled(totalPending)
                .totalProcessing(totalProc)
                .totalSent(totalSent)
                .totalDelivered(totalDel)
                .totalFailed(totalFail)
                .totalDeferred(totalDef)
                .totalUnknown(totalUnk)
                .build();
    }

    @Transactional(readOnly = true)
    public Page<WhatsAppCampaignResponse> listCampaigns(UUID eventId, Pageable pageable) {
        Page<WhatsAppCampaign> page = eventId != null
                ? campaignRepository.findByEventIdOrderByCreatedAtDesc(eventId, pageable)
                : campaignRepository.findAllByOrderByCreatedAtDesc(pageable);
        return page.map(this::toCampaignResponse);
    }

    @Transactional(readOnly = true)
    public Page<WhatsAppCampaignDeliveryResponse> listDeliveries(
            UUID eventId,
            UUID campaignId,
            WhatsAppCampaignType campaignType,
            String templateName,
            WhatsAppCampaignDeliveryStatus status,
            String errorCode,
            String search,
            Instant fromInstant,
            Instant toInstant,
            Pageable pageable) {

        Specification<WhatsAppCampaignDelivery> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (eventId != null) predicates.add(cb.equal(root.get("eventId"), eventId));
            if (campaignId != null) predicates.add(cb.equal(root.get("campaignId"), campaignId));
            if (campaignType != null) predicates.add(cb.equal(root.get("campaignType"), campaignType));
            if (templateName != null && !templateName.isBlank()) {
                predicates.add(cb.equal(cb.lower(root.get("templateName")), templateName.trim().toLowerCase()));
            }
            if (status != null) predicates.add(cb.equal(root.get("status"), status));
            if (errorCode != null && !errorCode.isBlank()) {
                predicates.add(cb.like(cb.upper(root.get("errorCode")), "%" + errorCode.trim().toUpperCase() + "%"));
            }
            if (search != null && !search.isBlank()) {
                String pat = "%" + search.trim().toLowerCase() + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("recipientName")), pat),
                        cb.like(cb.lower(root.get("recipientMobile")), pat),
                        cb.like(cb.lower(root.get("providerMessageId")), pat)
                ));
            }
            if (fromInstant != null) predicates.add(cb.greaterThanOrEqualTo(root.get("createdAt"), fromInstant));
            if (toInstant != null) predicates.add(cb.lessThanOrEqualTo(root.get("createdAt"), toInstant));
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        return deliveryRepository.findAll(spec, pageable).map(this::toDeliveryResponse);
    }

    @Transactional(readOnly = true)
    public String exportCampaignResultsCsv(UUID campaignId) {
        WhatsAppCampaign campaign = campaignRepository.findById(campaignId)
                .orElseThrow(() -> new ResourceNotFoundException("WhatsAppCampaign", campaignId.toString()));
        List<WhatsAppCampaignDelivery> list = deliveryRepository.findByCampaignIdOrderByCreatedAtDesc(
                campaignId, Pageable.unpaged()).getContent();

        StringBuilder sb = new StringBuilder();
        sb.append("DeliveryId,RecipientName,MaskedMobile,TemplateName,Status,DayAttempts,TotalAttempts,ProviderMessageId,ErrorCode,ErrorMessage,SentAt,DeliveredAt\n");
        for (WhatsAppCampaignDelivery d : list) {
            sb.append(csv(d.getId()))
              .append(',').append(csv(d.getRecipientName()))
              .append(',').append(csv(BotsenseApiClient.maskPhone(d.getRecipientMobile())))
              .append(',').append(csv(campaign.getTemplateName()))
              .append(',').append(csv(d.getStatus()))
              .append(',').append(d.getDayAttemptCount())
              .append(',').append(d.getTotalAttemptCount())
              .append(',').append(csv(d.getProviderMessageId()))
              .append(',').append(csv(d.getErrorCode()))
              .append(',').append(csv(d.getErrorMessage()))
              .append(',').append(csv(d.getSentAt()))
              .append(',').append(csv(d.getDeliveredAt()))
              .append('\n');
        }
        return sb.toString();
    }

    // =========================================================================
    // 4. HELPERS & MAPPERS
    // =========================================================================

    private Specification<EventPass> buildBulkRecipientSpec(BulkRecipientFilterRequest f, List<EventDay> allEventDays) {
        List<EventDay> exactDays = null;
        if (f.getExactDayIds() != null && !f.getExactDayIds().isEmpty()) {
            Set<UUID> targetSet = new HashSet<>(f.getExactDayIds());
            exactDays = allEventDays.stream().filter(d -> targetSet.contains(d.getId())).collect(Collectors.toList());
        }
        EventDay singleDay = f.getEventDayId() != null
                ? allEventDays.stream().filter(d -> d.getId().equals(f.getEventDayId())).findFirst().orElse(null)
                : null;
        final List<EventDay> finalExactDays = exactDays;

        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (query.getResultType() != Long.class && query.getResultType() != long.class) {
                root.fetch("event", JoinType.LEFT);
            }
            Join<EventPass, Attendee> attendeeJoin = root.join("attendee", JoinType.INNER);

            predicates.add(cb.equal(root.get("event").get("id"), f.getEventId()));

            if (f.isRequireConsentOrActive()) {
                predicates.add(cb.equal(root.get("status"), PassStatus.ACTIVATED));
                predicates.add(cb.notEqual(attendeeJoin.get("registrationStatus"), RegistrationStatus.CANCELLED));
                predicates.add(cb.isNotNull(attendeeJoin.get("normalizedMobileNumber")));
            } else if (f.getPassStatus() != null) {
                predicates.add(cb.equal(root.get("status"), f.getPassStatus()));
            }
            if (f.getPassStatus() != null && f.isRequireConsentOrActive()) {
                predicates.add(cb.equal(root.get("status"), f.getPassStatus()));
            }

            if (f.getCategoryCode() != null && !f.getCategoryCode().isBlank() && !"ALL".equalsIgnoreCase(f.getCategoryCode())) {
                predicates.add(cb.equal(cb.upper(root.get("category")), f.getCategoryCode().trim().toUpperCase()));
            }
            if (f.getAttendeeId() != null) {
                predicates.add(cb.equal(attendeeJoin.get("id"), f.getAttendeeId()));
            }
            if (f.getMobileNumber() != null && !f.getMobileNumber().isBlank()) {
                String pat = "%" + f.getMobileNumber().trim().replaceAll("[^0-9]", "") + "%";
                predicates.add(cb.like(attendeeJoin.get("normalizedMobileNumber"), pat));
            }
            if (f.getSearch() != null && !f.getSearch().isBlank()) {
                String pat = "%" + f.getSearch().trim().toLowerCase() + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("passNumber")), pat),
                        cb.like(cb.lower(attendeeJoin.get("fullName")), pat),
                        cb.like(cb.lower(attendeeJoin.get("email")), pat),
                        cb.like(cb.lower(attendeeJoin.get("mobileNumber")), pat)
                ));
            }

            if (finalExactDays != null && !finalExactDays.isEmpty()) {
                List<Predicate> allMembers = new ArrayList<>(finalExactDays.size() + 1);
                allMembers.add(cb.equal(cb.size(root.get("validDays")), finalExactDays.size()));
                for (EventDay d : finalExactDays) {
                    allMembers.add(cb.isMember(d, root.get("validDays")));
                }
                Predicate exactSetMatch = cb.and(allMembers.toArray(new Predicate[0]));
                if (!allEventDays.isEmpty() && finalExactDays.size() == allEventDays.size()) {
                    predicates.add(cb.or(exactSetMatch, cb.isEmpty(root.get("validDays"))));
                } else {
                    predicates.add(exactSetMatch);
                }
            } else if (singleDay != null) {
                predicates.add(cb.or(cb.isMember(singleDay, root.get("validDays")), cb.isEmpty(root.get("validDays"))));
            }

            return cb.and(predicates.toArray(new Predicate[0]));
        };
    }

    private Instant computeNextEventScheduleInstant(List<EventDay> allDays, LocalTime scheduledTime, ZoneId zone) {
        if (allDays == null || allDays.isEmpty() || scheduledTime == null) return null;
        Instant now = Instant.now();
        return allDays.stream()
                .map(EventDay::getEventDate)
                .filter(Objects::nonNull)
                .sorted()
                .map(d -> eligibilityService.computeScheduledInstant(d, scheduledTime, zone))
                .filter(inst -> !inst.isBefore(now.minusSeconds(3600)))
                .findFirst()
                .orElse(eligibilityService.computeScheduledInstant(allDays.get(0).getEventDate(), scheduledTime, zone));
    }

    private String resolveDefaultTemplateForCampaignType(WhatsAppCampaignType type) {
        return switch (type) {
            case MIDNIGHT_PASS_REMINDER -> "rcf_reminder_today";
            case ITINERARY -> "iternary_template_rcf_final_last";
            case GATE_OPEN_REMINDER -> "rcf_reminder_3pmgatemessage_01";
            case BULK_CAMPAIGN -> "rcf_reminder_today";
        };
    }

    private WhatsAppEventScheduleResponse toScheduleResponse(WhatsAppEventSchedule s, Event event) {
        return WhatsAppEventScheduleResponse.builder()
                .id(s.getId())
                .eventId(event.getId())
                .eventName(event.getName())
                .eventCode(event.getEventCode())
                .campaignType(s.getCampaignType())
                .enabled(s.isEnabled())
                .scheduledTime(s.getScheduledTime())
                .timezone(s.getTimezone())
                .templateName(s.getTemplateName())
                .templateLanguage(s.getTemplateLanguage())
                .maxAttempts(s.getMaxAttempts())
                .fallbackNextEligibleDay(s.isFallbackNextEligibleDay())
                .usePersonalizedImage(s.isUsePersonalizedImage())
                .lastExecutedAt(s.getLastExecutedAt())
                .nextExecutionAt(s.getNextExecutionAt())
                .lastExecutionStatus(s.getLastExecutionStatus())
                .lastValidationError(s.getLastValidationError())
                .updatedBy(s.getUpdatedBy())
                .updatedAt(s.getUpdatedAt())
                .build();
    }

    private WhatsAppCampaignResponse toCampaignResponse(WhatsAppCampaign c) {
        List<Object[]> rows = deliveryRepository.countByCampaignIdGroupByStatus(c.getId());
        Map<WhatsAppCampaignDeliveryStatus, Long> m = new EnumMap<>(WhatsAppCampaignDeliveryStatus.class);
        for (Object[] r : rows) {
            m.put((WhatsAppCampaignDeliveryStatus) r[0], ((Number) r[1]).longValue());
        }
        return WhatsAppCampaignResponse.builder()
                .id(c.getId())
                .eventId(c.getEvent().getId())
                .eventName(c.getEvent().getName())
                .eventCode(c.getEvent().getEventCode())
                .campaignType(c.getCampaignType())
                .name(c.getName())
                .templateName(c.getTemplateName())
                .templateLanguage(c.getTemplateLanguage())
                .idempotencyKey(c.getIdempotencyKey())
                .status(c.getStatus())
                .totalRecipients(c.getTotalRecipients())
                .pendingCount(m.getOrDefault(WhatsAppCampaignDeliveryStatus.PENDING, 0L))
                .scheduledCount(m.getOrDefault(WhatsAppCampaignDeliveryStatus.SCHEDULED, 0L))
                .processingCount(m.getOrDefault(WhatsAppCampaignDeliveryStatus.PROCESSING, 0L))
                .sentCount(m.getOrDefault(WhatsAppCampaignDeliveryStatus.SENT, 0L) + m.getOrDefault(WhatsAppCampaignDeliveryStatus.DELIVERED, 0L))
                .deliveredCount(m.getOrDefault(WhatsAppCampaignDeliveryStatus.DELIVERED, 0L))
                .retryWaitCount(m.getOrDefault(WhatsAppCampaignDeliveryStatus.RETRY_WAIT, 0L))
                .failedCount(m.getOrDefault(WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY, 0L))
                .deferredCount(m.getOrDefault(WhatsAppCampaignDeliveryStatus.DEFERRED_TO_NEXT_ELIGIBLE_DAY, 0L))
                .unknownCount(m.getOrDefault(WhatsAppCampaignDeliveryStatus.UNKNOWN, 0L))
                .createdBy(c.getCreatedBy())
                .scheduledAt(c.getScheduledAt())
                .startedAt(c.getStartedAt())
                .completedAt(c.getCompletedAt())
                .createdAt(c.getCreatedAt())
                .build();
    }

    public WhatsAppCampaignDeliveryResponse toDeliveryResponse(WhatsAppCampaignDelivery d) {
        String previewUrl = d.getArtifactKey() != null
                ? "/api/v1/whatsapp/campaigns/media/" + d.getArtifactKey()
                : null;
        return WhatsAppCampaignDeliveryResponse.builder()
                .id(d.getId())
                .campaignId(d.getCampaignId())
                .eventId(d.getEventId())
                .attendeeId(d.getAttendeeId())
                .passId(d.getPassId())
                .campaignType(d.getCampaignType())
                .maskedMobile(BotsenseApiClient.maskPhone(d.getRecipientMobile()))
                .recipientName(d.getRecipientName())
                .templateName(d.getTemplateName())
                .templateLanguage(d.getTemplateLanguage())
                .targetEventDayId(d.getTargetEventDayId())
                .targetDate(d.getTargetDate())
                .nextFallbackDayId(d.getNextFallbackDayId())
                .nextFallbackDate(d.getNextFallbackDate())
                .scheduledAt(d.getScheduledAt())
                .dayAttemptCount(d.getDayAttemptCount())
                .totalAttemptCount(d.getTotalAttemptCount())
                .maxAttemptsPerDay(d.getMaxAttemptsPerDay())
                .fallbackEnabled(d.isFallbackEnabled())
                .nextRetryAt(d.getNextRetryAt())
                .reconciliationStatus(d.getReconciliationStatus())
                .reconciliationAttempts(d.getReconciliationAttempts())
                .providerMessageId(d.getProviderMessageId())
                .artifactPreviewUrl(previewUrl)
                .status(d.getStatus())
                .errorCode(d.getErrorCode())
                .errorMessage(d.getErrorMessage())
                .resolvedParamsJson(d.getResolvedParamsJson())
                .attemptHistoryJson(d.getAttemptHistoryJson())
                .sentAt(d.getSentAt())
                .deliveredAt(d.getDeliveredAt())
                .completedAt(d.getCompletedAt())
                .createdAt(d.getCreatedAt())
                .updatedAt(d.getUpdatedAt())
                .build();
    }

    private String writeJsonSafely(Object obj) {
        if (obj == null) return null;
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return null;
        }
    }

    private String csv(Object v) {
        if (v == null) return "";
        String s = String.valueOf(v).replace("\"", "\"\"");
        return "\"" + s + "\"";
    }
}
