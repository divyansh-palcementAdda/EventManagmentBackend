package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.config.BackgroundProcessingProperties;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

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
    private final TransactionTemplate transactionTemplate;
    private final BackgroundProcessingProperties workerProps;
    private final WorkerMetricsService metricsService;

    @Qualifier("campaignPlannerExecutor")
    private final ThreadPoolTaskExecutor campaignPlannerExecutor;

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

        // If newly enabled, trigger bounded asynchronous eligibility planning AFTER commit (never block HTTP thread)
        if (saved.isEnabled()) {
            triggerAsyncScheduleEvaluationAfterCommit(saved.getId());
        }

        return toScheduleResponse(scheduleRepository.findById(saved.getId()).orElse(saved), event);
    }

    public void triggerAsyncScheduleEvaluation(UUID scheduleId) {
        if (scheduleId == null) return;
        try {
            campaignPlannerExecutor.execute(() -> {
                try {
                    scheduleAutomatedCampaign(scheduleId);
                } catch (Exception ex) {
                    log.error("Async campaign schedule evaluation failed for {}: {}", scheduleId, ex.getMessage(), ex);
                }
            });
        } catch (Exception ex) {
            log.warn("Could not enqueue async schedule evaluation for {}: {}", scheduleId, ex.getMessage());
        }
    }

    private void triggerAsyncScheduleEvaluationAfterCommit(UUID scheduleId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    triggerAsyncScheduleEvaluation(scheduleId);
                }
            });
        } else {
            triggerAsyncScheduleEvaluation(scheduleId);
        }
    }

    private void triggerAsyncBulkExpansionAfterCommit(UUID campaignId) {
        Runnable job = () -> {
            try {
                expandPendingBulkCampaign(campaignId);
            } catch (Exception ex) {
                log.error("Async bulk campaign expansion failed for {}: {}", campaignId, ex.getMessage(), ex);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    campaignPlannerExecutor.execute(job);
                }
            });
        } else {
            campaignPlannerExecutor.execute(job);
        }
    }

    /**
     * Evaluates activated passes for the schedule's event using keyset pagination,
     * short per-batch transactions, batch valid-day lookups, batch dedup-key checks,
     * and atomic schedule lease locking to prevent concurrent re-execution.
     */
    public int scheduleAutomatedCampaign(UUID scheduleId) {
        long startNs = System.nanoTime();
        Instant claimTime = Instant.now();
        int leaseSec = workerProps != null ? Math.max(30, workerProps.getCampaign().getScheduleLeaseSeconds()) : 180;
        Instant leaseUntil = claimTime.plusSeconds(leaseSec);

        int claimed = scheduleRepository.claimScheduleAtomically(scheduleId, leaseUntil, claimTime);
        if (claimed == 0) {
            return 0;
        }

        int scheduledCount = 0;
        int totalEligibleSeen = 0;
        UUID eventIdForMetrics = null;
        try {
            record ScheduleInitData(
                    UUID eventId,
                    Event event,
                    List<EventDay> allDays,
                    ZoneId zone,
                    WhatsAppCampaignType campaignType,
                    LocalTime scheduledTime,
                    String templateName,
                    String templateLanguage,
                    int maxAttempts,
                    boolean fallbackNextEligibleDay
            ) {}

            ScheduleInitData init = transactionTemplate.execute(tx -> {
                WhatsAppEventSchedule schedule = scheduleRepository.findById(scheduleId).orElse(null);
                if (schedule == null || !schedule.isEnabled()) {
                    return null;
                }
                Event event = schedule.getEvent();
                if (event == null || event.getStatus() == EventStatus.CANCELLED) {
                    return null;
                }
                List<EventDay> allDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());
                if (allDays.isEmpty()) {
                    schedule.setLastExecutionStatus("NO_EVENT_DAYS");
                    schedule.setLastValidationError("Event has no event_days configured.");
                    scheduleRepository.save(schedule);
                    return null;
                }
                ZoneId zone = eligibilityService.resolveEventZone(event, schedule.getTimezone());
                return new ScheduleInitData(
                        event.getId(),
                        event,
                        allDays,
                        zone,
                        schedule.getCampaignType(),
                        schedule.getScheduledTime(),
                        schedule.getTemplateName(),
                        schedule.getTemplateLanguage(),
                        schedule.getMaxAttempts(),
                        schedule.isFallbackNextEligibleDay()
                );
            });

            if (init == null) {
                return 0;
            }
            eventIdForMetrics = init.eventId();

            int batchSize = workerProps != null ? Math.max(20, workerProps.getCampaign().getAttendeeBatchSize()) : 200;
            Long cursorSeq = null;
            UUID cursorPassId = null;

            while (true) {
                final Long afterSeq = cursorSeq;
                final UUID afterId = cursorPassId;

                long queryStartNs = System.nanoTime();
                List<Object[]> rows = transactionTemplate.execute(tx ->
                        passRepository.findEligibilityBatchAfterSequence(
                                init.eventId(),
                                PassStatus.ACTIVATED,
                                afterSeq,
                                afterId,
                                PageRequest.of(0, batchSize)));
                long queryMs = (System.nanoTime() - queryStartNs) / 1_000_000L;
                metricsService.recordEligibilityQueryDuration(queryMs, init.eventId(), rows != null ? rows.size() : 0);

                if (rows == null || rows.isEmpty()) {
                    break;
                }

                // Batch-load validDays and existing dedupKeys in at most 2 queries per 200 passes (zero N+1)
                List<UUID> passIds = new ArrayList<>(rows.size());
                List<String> candidateDedupKeys = new ArrayList<>(rows.size());
                for (Object[] row : rows) {
                    UUID passId = (UUID) row[0];
                    UUID attendeeId = (UUID) row[3];
                    passIds.add(passId);
                    candidateDedupKeys.add("AUTO:" + init.eventId() + ":" + attendeeId + ":" + init.campaignType().name());
                }

                Map<UUID, Set<UUID>> validDayMap = new HashMap<>();
                Set<String> existingDedupKeys = new HashSet<>();
                transactionTemplate.executeWithoutResult(tx -> {
                    for (Object[] m : passRepository.findValidDayMappingsByPassIds(passIds)) {
                        validDayMap.computeIfAbsent((UUID) m[0], k -> new HashSet<>()).add((UUID) m[1]);
                    }
                    existingDedupKeys.addAll(deliveryRepository.findExistingDedupKeys(candidateDedupKeys));
                });

                List<WhatsAppCampaignDelivery> batchToInsert = new ArrayList<>();
                Set<String> seenInBatch = new HashSet<>();
                Long lastSeqInBatch = cursorSeq;
                UUID lastPassIdInBatch = cursorPassId;

                for (Object[] row : rows) {
                    UUID passId = (UUID) row[0];
                    long seqNum = row[1] != null ? ((Number) row[1]).longValue() : -1L;
                    UUID attendeeId = (UUID) row[3];
                    String fullName = (String) row[4];
                    String mobile = (String) row[5];
                    RegistrationStatus regStatus = (RegistrationStatus) row[6];

                    lastSeqInBatch = seqNum;
                    lastPassIdInBatch = passId;

                    Set<UUID> passDayIds = validDayMap.getOrDefault(passId, Collections.emptySet());
                    EventEligibilityService.EligibilitySummary summary =
                            eligibilityService.evaluatePassProjectionEligibility(
                                    init.event(), regStatus, mobile, passDayIds, init.allDays());

                    if (!summary.isEligible() || summary.getFirstEligibleDay() == null) {
                        continue;
                    }
                    totalEligibleSeen++;

                    String dedupKey = "AUTO:" + init.eventId() + ":" + attendeeId + ":" + init.campaignType().name();
                    if (existingDedupKeys.contains(dedupKey) || !seenInBatch.add(dedupKey)) {
                        continue;
                    }

                    EventDay firstDay = summary.getFirstEligibleDay();
                    EventDay nextDay = eligibilityService.findNextEligibleDayAfter(summary.getEligibleDays(), firstDay.getEventDate())
                            .orElse(null);
                    Instant targetInstant = eligibilityService.computeScheduledInstant(firstDay.getEventDate(), init.scheduledTime(), init.zone());

                    batchToInsert.add(WhatsAppCampaignDelivery.builder()
                            .eventId(init.eventId())
                            .attendeeId(attendeeId)
                            .passId(passId)
                            .campaignType(init.campaignType())
                            .dedupKey(dedupKey)
                            .recipientMobile(summary.getFormattedMobile())
                            .recipientName(fullName)
                            .templateName(init.templateName())
                            .templateLanguage(init.templateLanguage())
                            .targetEventDayId(firstDay.getId())
                            .targetDate(firstDay.getEventDate())
                            .nextFallbackDayId(nextDay != null ? nextDay.getId() : null)
                            .nextFallbackDate(nextDay != null ? nextDay.getEventDate() : null)
                            .scheduledAt(targetInstant)
                            .maxAttemptsPerDay(init.maxAttempts())
                            .fallbackEnabled(init.fallbackNextEligibleDay())
                            .status(WhatsAppCampaignDeliveryStatus.SCHEDULED)
                            .build());
                }

                if (!batchToInsert.isEmpty()) {
                    List<WhatsAppCampaignDelivery> savedBatch = saveDeliveriesSafelyInTx(batchToInsert);
                    scheduledCount += savedBatch.size();
                    for (WhatsAppCampaignDelivery saved : savedBatch) {
                        auditService.logEvent("CAMPAIGN_JOB_SCHEDULED", init.eventId(), null, saved.getId(),
                                saved.getAttendeeId(), saved.getPassId(), saved.getTemplateName(), saved.getTargetDate(),
                                0, null, null, saved.getRecipientMobile(), null, "SCHEDULED",
                                "scheduledAt=" + saved.getScheduledAt());
                    }
                }

                cursorSeq = lastSeqInBatch;
                cursorPassId = lastPassIdInBatch;
                final Long checkpointSeq = cursorSeq;
                transactionTemplate.executeWithoutResult(tx -> {
                    WhatsAppEventSchedule s = scheduleRepository.findById(scheduleId).orElse(null);
                    if (s != null) {
                        s.setLastProcessedSequence(checkpointSeq);
                        s.setProcessingLeaseUntil(Instant.now().plusSeconds(leaseSec));
                        scheduleRepository.save(s);
                    }
                });

                if (rows.size() < batchSize) {
                    break;
                }
            }

            final int finalScheduled = scheduledCount;
            final int finalEligible = totalEligibleSeen;
            transactionTemplate.executeWithoutResult(tx -> {
                Instant finishTime = Instant.now();
                WhatsAppEventSchedule s = scheduleRepository.findById(scheduleId).orElse(null);
                if (s != null) {
                    s.setLastExecutedAt(finishTime);
                    s.setLastExecutionStatus("OK (" + finalScheduled + " newly scheduled)");
                    s.setEligibleRecipientsCount(finalEligible);
                    s.setNextExecutionAt(computeNextEventScheduleInstant(init.allDays(), init.scheduledTime(), init.zone()));
                    s.setProcessingLeaseUntil(null);
                    s.setUpdatedAt(finishTime);
                    scheduleRepository.save(s);
                }
            });

            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            metricsService.recordCampaignScheduleDuration(durationMs, init.eventId(), scheduledCount);
            return scheduledCount;
        } finally {
            transactionTemplate.executeWithoutResult(tx -> {
                scheduleRepository.renewScheduleLease(scheduleId, null, Instant.now());
            });
            if (eventIdForMetrics == null) {
                long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
                metricsService.recordCampaignScheduleDuration(durationMs, null, scheduledCount);
            }
        }
    }

    private List<WhatsAppCampaignDelivery> saveDeliveriesSafelyInTx(List<WhatsAppCampaignDelivery> batchToInsert) {
        try {
            return Objects.requireNonNull(transactionTemplate.execute(tx -> deliveryRepository.saveAll(batchToInsert)));
        } catch (DataIntegrityViolationException dive) {
            List<WhatsAppCampaignDelivery> saved = new ArrayList<>();
            for (WhatsAppCampaignDelivery candidate : batchToInsert) {
                try {
                    WhatsAppCampaignDelivery one = transactionTemplate.execute(tx -> deliveryRepository.save(candidate));
                    if (one != null) saved.add(one);
                } catch (DataIntegrityViolationException ignored) {
                    // Benign concurrent duplicate prevented by uq_wcd_dedup_key
                }
            }
            return saved;
        }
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

        List<EventDay> allDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());
        boolean hasExplicitIds = request.getSelectedPassIds() != null && !request.getSelectedPassIds().isEmpty();
        BulkRecipientFilterRequest effectiveFilter = request.getFilters() != null
                ? request.getFilters()
                : BulkRecipientFilterRequest.builder().eventId(event.getId()).build();
        effectiveFilter.setEventId(event.getId());

        int syncThreshold = workerProps != null ? Math.max(50, workerProps.getCampaign().getBulkSyncThreshold()) : 200;
        long matchedCount = hasExplicitIds
                ? request.getSelectedPassIds().size()
                : passRepository.count(buildBulkRecipientSpec(effectiveFilter, allDays));
        boolean expandSynchronously = hasExplicitIds || matchedCount <= syncThreshold;

        Map<String, String> mergedMappings = new LinkedHashMap<>();
        if (request.getVariableMappings() != null) {
            mergedMappings.putAll(request.getVariableMappings());
        }
        if (request.getCustomValues() != null) {
            mergedMappings.putAll(request.getCustomValues());
        }

        String filterJson = writeJsonSafely(effectiveFilter);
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
                    .expandCompleted(expandSynchronously)
                    .createdBy(operatorUsername != null ? operatorUsername : "admin")
                    .scheduledAt(now)
                    .build());
        } catch (DataIntegrityViolationException e) {
            return campaignRepository.findByIdempotencyKey(idemKey)
                    .map(this::toCampaignResponse)
                    .orElseThrow(() -> e);
        }

        if (!expandSynchronously) {
            triggerAsyncBulkExpansionAfterCommit(campaign.getId());
            auditService.persistAudit("CAMPAIGN_CREATED", event.getId(), campaign.getId(), null,
                    cfg.getTemplateName(), null, operatorUsername, null, "QUEUED_ASYNC",
                    "Large bulk campaign '" + campaign.getName() + "' queued for background paginated expansion (estimated ~" + matchedCount + ").");
            return toCampaignResponse(campaign);
        }

        List<EventPass> targetPasses = hasExplicitIds
                ? passRepository.findByEventIdAndIdIn(event.getId(), request.getSelectedPassIds())
                : passRepository.findAll(buildBulkRecipientSpec(effectiveFilter, allDays),
                        PageRequest.of(0, syncThreshold, Sort.by("sequenceNumber", "id"))).getContent();

        List<WhatsAppCampaignDelivery> toSave = buildBulkDeliveriesForSlice(campaign, event, cfg, lang, targetPasses, allDays, new HashSet<>(), now);
        if (!toSave.isEmpty()) {
            deliveryRepository.saveAll(toSave);
        }
        campaign.setTotalRecipients(toSave.size());
        campaign.setExpandCompleted(true);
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

    public void expandPendingBulkCampaign(UUID campaignId) {
        int leaseSec = workerProps != null ? Math.max(30, workerProps.getCampaign().getScheduleLeaseSeconds()) : 180;
        Instant now = Instant.now();
        if (campaignRepository.claimExpansionAtomically(campaignId, now.plusSeconds(leaseSec), now) == 0) {
            return;
        }

        try {
            BulkInit init = transactionTemplate.execute(tx -> {
                WhatsAppCampaign c = campaignRepository.findById(campaignId).orElse(null);
                if (c == null || c.isExpandCompleted()) return null;
                Event e = c.getEvent();
                e.getName();
                BulkRecipientFilterRequest f = null;
                if (c.getFilterCriteriaJson() != null && !c.getFilterCriteriaJson().isBlank()) {
                    try {
                        f = objectMapper.readValue(c.getFilterCriteriaJson(), BulkRecipientFilterRequest.class);
                    } catch (Exception ignored) {}
                }
                if (f == null) f = BulkRecipientFilterRequest.builder().eventId(e.getId()).build();
                f.setEventId(e.getId());
                return new BulkInit(e.getId(), e, c.getTemplateName(), c.getTemplateLanguage(), f,
                        eventDayRepository.findByEventIdOrderByDayNumberAsc(e.getId()), c);
            });
            if (init == null) return;

            int batchSize = workerProps != null ? Math.max(50, workerProps.getCampaign().getAttendeeBatchSize()) : 200;
            int pageNum = 0;
            int insertedTotal = 0;
            Set<String> batchPhones = new HashSet<>();
            Specification<EventPass> spec = buildBulkRecipientSpec(init.filter(), init.allDays());
            WhatsAppTemplateConfig tplCfg = WhatsAppTemplateConfig.builder()
                    .templateName(init.templateName())
                    .language(init.templateLanguage())
                    .build();

            while (true) {
                final int p = pageNum;
                BulkSliceOutcome sliceOutcome = transactionTemplate.execute(tx -> {
                    List<EventPass> slice = passRepository.findAll(
                            spec, PageRequest.of(p, batchSize, Sort.by("sequenceNumber", "id"))).getContent();
                    if (slice.isEmpty()) {
                        return new BulkSliceOutcome(0, Collections.emptyList());
                    }
                    List<WhatsAppCampaignDelivery> deliveries = buildBulkDeliveriesForSlice(
                            init.campaign(), init.event(), tplCfg,
                            init.templateLanguage(), slice, init.allDays(), batchPhones, Instant.now());
                    return new BulkSliceOutcome(slice.size(), deliveries);
                });
                if (sliceOutcome == null || sliceOutcome.fetchedCount() == 0) {
                    break;
                }
                if (!sliceOutcome.deliveries().isEmpty()) {
                    insertedTotal += saveDeliveriesSafelyInTx(sliceOutcome.deliveries()).size();
                }
                pageNum++;
                if (sliceOutcome.fetchedCount() < batchSize) {
                    break;
                }
            }

            final int finalTotal = insertedTotal;
            transactionTemplate.executeWithoutResult(tx -> {
                WhatsAppCampaign c = campaignRepository.findById(campaignId).orElse(null);
                if (c != null) {
                    long actualCount = deliveryRepository.countByCampaignIdGroupByStatus(campaignId).stream()
                            .mapToLong(r -> ((Number) r[1]).longValue())
                            .sum();
                    c.setTotalRecipients((int) Math.max(finalTotal, actualCount));
                    c.setExpandCompleted(true);
                    c.setProcessingLeaseUntil(null);
                    if (c.getTotalRecipients() == 0) {
                        c.setStatus(WhatsAppCampaignJobStatus.COMPLETED);
                        c.setCompletedAt(Instant.now());
                    }
                    c.setUpdatedAt(Instant.now());
                    campaignRepository.save(c);
                }
            });
        } finally {
            transactionTemplate.executeWithoutResult(tx -> {
                WhatsAppCampaign c = campaignRepository.findById(campaignId).orElse(null);
                if (c != null && c.getProcessingLeaseUntil() != null) {
                    c.setProcessingLeaseUntil(null);
                    campaignRepository.save(c);
                }
            });
        }
    }

    private List<WhatsAppCampaignDelivery> buildBulkDeliveriesForSlice(
            WhatsAppCampaign campaign,
            Event event,
            WhatsAppTemplateConfig cfg,
            String lang,
            List<EventPass> targetPasses,
            List<EventDay> allDays,
            Set<String> batchPhones,
            Instant now) {
        List<WhatsAppCampaignDelivery> toSave = new ArrayList<>();
        for (EventPass p : targetPasses) {
            EventEligibilityService.EligibilitySummary summary = eligibilityService.evaluatePassEligibility(p, allDays);
            if (!summary.isEligible() || !batchPhones.add(summary.getFormattedMobile())) {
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
        return toSave;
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

    private record BulkInit(
            UUID eventId,
            Event event,
            String templateName,
            String templateLanguage,
            BulkRecipientFilterRequest filter,
            List<EventDay> allDays,
            WhatsAppCampaign campaign) {}

    private record BulkSliceOutcome(int fetchedCount, List<WhatsAppCampaignDelivery> deliveries) {}
}
