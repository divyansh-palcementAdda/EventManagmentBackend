package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.config.BackgroundProcessingProperties;
import com.app.eventmanagmentsystem.model.WhatsAppMessageLog;
import com.app.eventmanagmentsystem.model.WhatsAppNotificationSettings;
import com.app.eventmanagmentsystem.model.WhatsAppOutbox;
import com.app.eventmanagmentsystem.model.enums.WhatsAppNotificationType;
import com.app.eventmanagmentsystem.model.enums.WhatsAppOutboxStatus;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageResponse;
import com.app.eventmanagmentsystem.repository.WhatsAppMessageLogRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppOutboxRepository;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppOutboxProcessor {

    private final WhatsAppOutboxRepository outboxRepository;
    private final WhatsAppMessageLogRepository messageLogRepository;
    private final WhatsAppSettingsService settingsService;
    private final BotsenseApiClient botsenseApiClient;
    private final ObjectMapper objectMapper;
    private final PassImageService passImageService;
    private final com.app.eventmanagmentsystem.config.BotsenseProperties botsenseProperties;
    private final com.app.eventmanagmentsystem.repository.EventPassRepository eventPassRepository;
    private final com.app.eventmanagmentsystem.repository.EventDayRepository eventDayRepository;

    @Autowired(required = false)
    private PassImageWorkerService imageWorkerService;

    @Autowired(required = false)
    private BackgroundProcessingProperties workerProps;

    @Autowired(required = false)
    private WorkerMetricsService metricsService;

    @Autowired(required = false)
    private TransactionTemplate transactionTemplate;

    @Autowired(required = false)
    @Qualifier("whatsappWorkerExecutor")
    private ThreadPoolTaskExecutor whatsappWorkerExecutor;

    private static final int BATCH_SIZE = 15;
    private static final Duration LEASE_DURATION = Duration.ofMinutes(2);
    private final AtomicLong nextAllowedSendNs = new AtomicLong(0L);

    /**
     * Scheduled processor running on isolated scheduler pool.
     * Claims records atomically in short DB transactions, then dispatches concurrently
     * across bounded whatsappWorkerExecutor threads with zero DB locks held during HTTP calls.
     */
    @Scheduled(fixedDelayString = "${app.whatsapp.outbox.poll-delay-ms:20000}", initialDelayString = "${app.whatsapp.outbox.initial-delay-ms:20000}")
    public void processOutbox() {
        WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();

        // 1. If master integration is disabled, do nothing
        if (!settings.isIntegrationEnabled()) {
            return;
        }

        // 2. Recover expired PROCESSING leases (transition to UNKNOWN to prevent blind resend)
        recoverExpiredProcessingLeases();

        // 3. Reconcile bounded batch of UNKNOWN records outside DB transactions
        reconcileUnknownRecords();

        // 4. Find bounded candidate IDs ready for delivery
        int batchSize = workerProps != null ? Math.max(1, workerProps.getWhatsapp().getBatchSize()) : BATCH_SIZE;
        int leaseSec = workerProps != null ? Math.max(30, workerProps.getWhatsapp().getLeaseSeconds()) : (int) LEASE_DURATION.getSeconds();
        Instant now = Instant.now();
        List<UUID> candidateIds = outboxRepository.findCandidateIdsForDelivery(
                List.of(WhatsAppOutboxStatus.PENDING, WhatsAppOutboxStatus.RETRY_WAIT),
                now,
                PageRequest.of(0, batchSize)
        );

        if (candidateIds == null || candidateIds.isEmpty()) {
            return;
        }

        List<UUID> claimedIds = new ArrayList<>(candidateIds.size());
        for (UUID id : candidateIds) {
            Instant claimNow = Instant.now();
            Instant leaseUntil = claimNow.plusSeconds(leaseSec);
            int claimed = claimRecordAtomically(id, leaseUntil, claimNow);
            if (claimed > 0) {
                claimedIds.add(id);
            }
        }

        if (claimedIds.isEmpty()) {
            return;
        }

        if (whatsappWorkerExecutor != null && claimedIds.size() > 1) {
            List<CompletableFuture<Void>> futures = new ArrayList<>(claimedIds.size());
            for (UUID id : claimedIds) {
                futures.add(CompletableFuture.runAsync(() -> {
                    awaitRateLimitSlot();
                    processClaimedItem(id, settings);
                }, whatsappWorkerExecutor));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } else {
            for (UUID id : claimedIds) {
                awaitRateLimitSlot();
                processClaimedItem(id, settings);
            }
        }
    }

    private void awaitRateLimitSlot() {
        long delayMs = workerProps != null ? workerProps.getWhatsapp().getRateLimitDelayMs() : 0L;
        if (delayMs <= 0) return;
        long delayNs = delayMs * 1_000_000L;
        while (true) {
            long nowNs = System.nanoTime();
            long prev = nextAllowedSendNs.get();
            long slotNs = Math.max(nowNs, prev + delayNs);
            if (nextAllowedSendNs.compareAndSet(prev, slotNs)) {
                long waitNs = slotNs - nowNs - delayNs;
                if (waitNs > 1_000_000L) {
                    try {
                        Thread.sleep(waitNs / 1_000_000L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return;
            }
        }
    }

    @Transactional
    public int claimRecordAtomically(UUID id, Instant leaseUntil, Instant now) {
        return outboxRepository.claimRecord(
                id,
                List.of(WhatsAppOutboxStatus.PENDING, WhatsAppOutboxStatus.RETRY_WAIT),
                WhatsAppOutboxStatus.PROCESSING,
                leaseUntil,
                now
        );
    }

    /**
     * Recovers records stuck in PROCESSING whose lease has expired.
     * An expired PROCESSING lease indicates the request may have already been transmitted
     * to Botsense before the worker crashed/stalled. Therefore, it is transitioned to UNKNOWN
     * rather than PENDING to prevent duplicate dispatches.
     */
    @Transactional
    public void recoverExpiredProcessingLeases() {
        Instant now = Instant.now();
        List<WhatsAppOutbox> expired = outboxRepository.findExpiredProcessing(
                WhatsAppOutboxStatus.PROCESSING, now);

        for (WhatsAppOutbox item : expired) {
            log.warn("Outbox record {} has expired PROCESSING lease (leaseUntil={}). Request may have been transmitted. Marking UNKNOWN.",
                    item.getId(), item.getProcessingLeaseUntil());
            item.setStatus(WhatsAppOutboxStatus.UNKNOWN);
            item.setUnknownOutcomeAt(now);
            item.setLastErrorCategory("LEASE_EXPIRED");
            item.setLastError("Worker lease expired while PROCESSING; transmission outcome unknown. Requires reconciliation/review.");
            item.setProcessingLeaseUntil(null);
            item.setUpdatedAt(now);
            outboxRepository.save(item);
        }
    }

    /**
     * Periodic reconciliation for UNKNOWN records:
     * Attempts to query provider or message log to determine whether the message was accepted.
     */
    public void reconcileUnknownRecords() {
        int recBatch = workerProps != null ? Math.max(1, workerProps.getWhatsapp().getReconciliationBatchSize()) : 10;
        List<WhatsAppOutbox> unknowns = outboxRepository.findByStatusLimited(
                WhatsAppOutboxStatus.UNKNOWN, PageRequest.of(0, recBatch));
        for (WhatsAppOutbox item : unknowns) {
            if (item.getUnknownOutcomeAt() != null &&
                    Duration.between(item.getUnknownOutcomeAt(), Instant.now()).getSeconds() >= 30) {
                if (item.getReconciliationAttempts() < 3) {
                    reconcileRecord(item);
                } else if (item.getStatus() == WhatsAppOutboxStatus.UNKNOWN) {
                    runInTx(() -> {
                        WhatsAppOutbox fresh = outboxRepository.findById(item.getId()).orElse(item);
                        fresh.setStatus(WhatsAppOutboxStatus.MANUAL_REVIEW);
                        fresh.setReconciliationStatus("AMBIGUOUS");
                        fresh.setUpdatedAt(Instant.now());
                        outboxRepository.save(fresh);
                        return null;
                    });
                    log.warn("Outbox item {} to {} exhausted reconciliation attempts — moved to MANUAL_REVIEW",
                            item.getId(), BotsenseApiClient.maskPhone(item.getRecipientMobile()));
                }
            }
        }
    }

    /**
     * Reconciles a single UNKNOWN outbox record WITHOUT holding a DB transaction open during Botsense HTTP calls.
     */
    public void reconcileRecord(WhatsAppOutbox item) {
        UUID itemId = item.getId();
        boolean confirmedLocally = Boolean.TRUE.equals(runInTx(() -> {
            item.setReconciliationAttempts(item.getReconciliationAttempts() + 1);
            item.setUpdatedAt(Instant.now());
            if (hasAlreadyBeenSent(item)) {
                log.info("Reconciliation: Outbox item {} was confirmed delivered in message logs — marking SENT", itemId);
                item.setStatus(WhatsAppOutboxStatus.SENT);
                item.setReconciliationStatus("ACCEPTED");
                item.setLastError("Reconciliation confirmed delivery from audit logs");
                outboxRepository.save(item);
                return true;
            }
            outboxRepository.save(item);
            return false;
        }));
        if (confirmedLocally) {
            return;
        }

        // External HTTP queries strictly OUTSIDE any DB transaction
        Optional<Map<String, Object>> statusOpt = (item.getProviderMessageId() != null && !item.getProviderMessageId().isBlank())
                ? botsenseApiClient.checkMessageStatus(item.getProviderMessageId())
                : Optional.empty();
        Optional<Map<String, Object>> recipientQueryOpt = statusOpt.isEmpty()
                ? botsenseApiClient.checkMessageByRecipient(item.getRecipientMobile())
                : Optional.empty();

        runInTx(() -> {
            if (statusOpt.isPresent()) {
                Map<String, Object> statusMap = statusOpt.get();
                String provStatus = String.valueOf(statusMap.getOrDefault("status", "")).toUpperCase();
                if ("SENT".equals(provStatus) || "DELIVERED".equals(provStatus) || "READ".equals(provStatus)) {
                    item.setStatus("DELIVERED".equals(provStatus) ? WhatsAppOutboxStatus.DELIVERED : WhatsAppOutboxStatus.SENT);
                    item.setReconciliationStatus("ACCEPTED");
                    item.setLastError("Reconciliation confirmed by provider status: " + provStatus);
                    outboxRepository.save(item);
                    return null;
                } else if ("FAILED".equals(provStatus)) {
                    item.setStatus(WhatsAppOutboxStatus.RETRY_WAIT);
                    item.setReconciliationStatus("NOT_ACCEPTED");
                    item.setNextRetryAt(calculateBackoff(item.getAttemptCount()));
                    item.setLastError("Provider confirmed failure: " + statusMap.get("error"));
                    outboxRepository.save(item);
                    return null;
                }
            }

            if (recipientQueryOpt.isPresent()) {
                Map<String, Object> queryMap = recipientQueryOpt.get();
                Object dataObj = queryMap.get("data");
                if (dataObj instanceof List && !((List<?>) dataObj).isEmpty()) {
                    log.info("Reconciliation: Provider confirmed message for {} — marking SENT",
                            BotsenseApiClient.maskPhone(item.getRecipientMobile()));
                    item.setStatus(WhatsAppOutboxStatus.SENT);
                    item.setReconciliationStatus("ACCEPTED");
                    item.setLastError("Reconciliation confirmed message in provider recipient history");
                    outboxRepository.save(item);
                    return null;
                }
            }

            if (item.getReconciliationAttempts() >= 3) {
                item.setStatus(WhatsAppOutboxStatus.MANUAL_REVIEW);
                item.setReconciliationStatus("AMBIGUOUS");
                item.setLastError("Reconciliation inconclusive: provider query unsupported or returned no matching records. Admin review required.");
                log.warn("Reconciliation inconclusive for item {} to {} — moved to MANUAL_REVIEW",
                        item.getId(), BotsenseApiClient.maskPhone(item.getRecipientMobile()));
            } else {
                item.setReconciliationStatus("UNRECONCILED");
            }
            outboxRepository.save(item);
            return null;
        });
    }

    private <T> T runInTx(Supplier<T> work) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(tx -> work.get());
        }
        return work.get();
    }

    /**
     * Process an item that has been claimed atomically.
     */
    public void processClaimedItem(UUID id, WhatsAppNotificationSettings settings) {
        WhatsAppOutbox item = outboxRepository.findById(id).orElse(null);
        if (item == null) {
            return;
        }

        // Dynamic re-check of settings at execution time
        if (!settings.isIntegrationEnabled()) {
            suppressItem(item, "Master switch OFF");
            return;
        }

        if (item.getNotificationType() == WhatsAppNotificationType.PASS_ACTIVATION && !settings.isPassActivationNotificationEnabled()) {
            suppressItem(item, "Pass activation toggle OFF");
            return;
        }

        if (item.getNotificationType() == WhatsAppNotificationType.EVENT_REMINDER && !settings.isEventReminderEnabled()) {
            suppressItem(item, "Event reminder toggle OFF");
            return;
        }

        if (item.getNotificationType() == WhatsAppNotificationType.OTP && !settings.isOtpVerificationEnabled()) {
            suppressItem(item, "OTP toggle OFF");
            return;
        }

        // Deduplication check: Has a message already been successfully sent/accepted for this reference?
        if (hasAlreadyBeenSent(item)) {
            log.info("Outbox item {} ({}) already has confirmed SENT delivery — skipping duplicate dispatch",
                    item.getId(), item.getNotificationType());
            item.setStatus(WhatsAppOutboxStatus.SENT);
            item.setProcessingLeaseUntil(null);
            item.setLastError("Marked as SENT: message was already successfully delivered.");
            item.setUpdatedAt(Instant.now());
            outboxRepository.save(item);
            return;
        }

        // Record dispatch attempt
        item.setLastDispatchAt(Instant.now());
        item.setAttemptCount(item.getAttemptCount() + 1);

        DispatchDiagnostics diagnostics = new DispatchDiagnostics(item.getTemplateName());
        long dispatchStartNs = System.nanoTime();
        try {
            Map<String, Object> payloadMap = Collections.emptyMap();
            if (item.getPayload() != null && !item.getPayload().isBlank()) {
                payloadMap = objectMapper.readValue(item.getPayload(), new TypeReference<>() {});
            }

            BotsenseMessageResponse response = dispatchMessage(item, payloadMap, settings, diagnostics);

            if (response != null && response.getError() == null) {
                // Case A: Confirmed Successful HTTP response
                handleSuccess(item, response);
                if (metricsService != null) {
                    metricsService.recordWhatsAppDispatch((System.nanoTime() - dispatchStartNs) / 1_000_000L,
                            "ACCEPTED", item.getEvent() != null ? item.getEvent().getId() : null,
                            item.getId(), parseUuidSafely(item.getReferenceId()));
                }
            } else {
                handleFailureResponse(item, response, null, diagnostics);
                if (metricsService != null) {
                    metricsService.recordWhatsAppDispatch((System.nanoTime() - dispatchStartNs) / 1_000_000L,
                            item.getStatus().name(), item.getEvent() != null ? item.getEvent().getId() : null,
                            item.getId(), parseUuidSafely(item.getReferenceId()));
                }
            }
        } catch (Exception e) {
            handleFailureResponse(item, null, e, diagnostics);
            if (metricsService != null) {
                metricsService.recordWhatsAppDispatch((System.nanoTime() - dispatchStartNs) / 1_000_000L,
                        item.getStatus().name(), item.getEvent() != null ? item.getEvent().getId() : null,
                        item.getId(), parseUuidSafely(item.getReferenceId()));
            }
        }
    }

    private void handleSuccess(WhatsAppOutbox item, BotsenseMessageResponse response) {
        item.setStatus(WhatsAppOutboxStatus.SENT);
        item.setProviderMessageId(response != null ? response.resolveMessageId() : null);
        item.setLastError(null);
        item.setLastErrorCategory(null);
        item.setProcessingLeaseUntil(null);
        item.setUpdatedAt(Instant.now());
        outboxRepository.save(item);

        UUID passUuid = parseUuidSafely(item.getReferenceId());

        WhatsAppMessageLog logEntry = WhatsAppMessageLog.builder()
                .recipientMobile(item.getRecipientMobile())
                .notificationType(item.getNotificationType())
                .eventId(item.getEvent() != null ? item.getEvent().getId() : null)
                .passId(passUuid)
                .templateName(item.getTemplateName())
                .providerMessageId(item.getProviderMessageId())
                .status("SENT")
                .sentAt(Instant.now())
                .build();
        messageLogRepository.save(logEntry);

        log.info("Botsense API accepted WhatsApp {} message (outboxId={}, awaiting delivery receipt) to {}",
                item.getNotificationType(), item.getId(), BotsenseApiClient.maskPhone(item.getRecipientMobile()));
    }

    private void handleFailureResponse(WhatsAppOutbox item, BotsenseMessageResponse response,
                                       Exception ex, DispatchDiagnostics diag) {
        Instant now = Instant.now();
        item.setProcessingLeaseUntil(null);
        item.setUpdatedAt(now);

        String errorType = "";
        String errorCode = "";
        String errorMsg = "";
        String providerRequestId = null;
        Integer httpStatus = null;

        if (response != null && response.getError() != null) {
            BotsenseMessageResponse.ErrorDetails err = response.getError();
            errorType = err.getType() != null ? err.getType().toUpperCase() : "";
            errorCode = err.getCode() != null ? err.getCode().toUpperCase() : "";
            String detailed = err.resolveDetailedMessage();
            errorMsg = (detailed != null && !detailed.isBlank()) ? detailed : "Provider rejected request";
            httpStatus = err.getHttpStatus();
            providerRequestId = err.getFbtraceId();
        } else if (ex != null) {
            errorMsg = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        }

        // =========================================================================
        // Case B: READ TIMEOUT (Ambiguous Delivery Outcome)
        // Request was transmitted; waiting for response timed out.
        // DO NOT AUTOMATICALLY RETRY! Mark UNKNOWN.
        // =========================================================================
        if ("READ_TIMEOUT".equals(errorCode) || "READ_TIMEOUT".equals(errorType)
                || errorMsg.toLowerCase().contains("read timed out")
                || (httpStatus != null && httpStatus == 504)) {

            item.setStatus(WhatsAppOutboxStatus.UNKNOWN);
            item.setUnknownOutcomeAt(now);
            item.setLastErrorCategory("READ_TIMEOUT");
            item.setLastError("Read timed out waiting for Botsense response; delivery outcome is unknown. Auto-retry suspended.");
            item.setNextRetryAt(null);
            outboxRepository.save(item);

            UUID passUuid = parseUuidSafely(item.getReferenceId());
            WhatsAppMessageLog logEntry = WhatsAppMessageLog.builder()
                    .recipientMobile(item.getRecipientMobile())
                    .notificationType(item.getNotificationType())
                    .eventId(item.getEvent() != null ? item.getEvent().getId() : null)
                    .passId(passUuid)
                    .templateName(item.getTemplateName())
                    .status("UNKNOWN")
                    .errorCode("READ_TIMEOUT")
                    .errorMessage("Read timed out waiting for Botsense response; delivery outcome unknown.")
                    .retryCount(item.getAttemptCount())
                    .build();
            messageLogRepository.save(logEntry);

            log.warn("WhatsApp outbox item {} to {} resulted in READ TIMEOUT (template={}, lang={}). Marked UNKNOWN to prevent duplicate delivery.",
                    item.getId(), BotsenseApiClient.maskPhone(item.getRecipientMobile()),
                    diag.templateName, diag.language);
            return;
        }

        // =========================================================================
        // Case C: CONNECT FAILURE (Connection failed BEFORE request transmission)
        // Confirmed transient failure to send; safe to retry.
        // =========================================================================
        if ("CONNECT_FAILURE".equals(errorCode) || "CONNECT_FAILURE".equals(errorType)
                || errorMsg.toLowerCase().contains("connection refused")
                || errorMsg.toLowerCase().contains("connect timed out")) {

            item.setLastErrorCategory("CONNECT_FAILURE");
            item.setLastError("Connection failed before transmission: " + errorMsg);

            if (item.getAttemptCount() >= item.getMaxAttempts()) {
                item.setStatus(WhatsAppOutboxStatus.FAILED_PERMANENTLY);
                item.setNextRetryAt(null);
                log.warn("WhatsApp message {} permanently FAILED after max attempts ({}) [classification=CONNECT_FAILURE, template={}, error={}]",
                        item.getId(), item.getAttemptCount(), diag.templateName, errorMsg);
            } else {
                item.setStatus(WhatsAppOutboxStatus.RETRY_WAIT);
                item.setNextRetryAt(calculateBackoff(item.getAttemptCount()));
                log.info("WhatsApp message {} scheduled for retry (attempt {}/{}) [classification=CONNECT_FAILURE, template={}]",
                        item.getId(), item.getAttemptCount(), item.getMaxAttempts(), diag.templateName);
            }
            outboxRepository.save(item);
            return;
        }

        // =========================================================================
        // Case D: HTTP 4xx Permanent Validation / Auth Errors (Except 429)
        // Invalid template, parameter mismatch, auth error -> Non-retryable.
        // =========================================================================
        boolean isPermanent = isPermanentFailure(response, ex);
        if (isPermanent) {
            String classification = classifyPermanentFailure(httpStatus, errorCode, errorMsg);
            item.setStatus(WhatsAppOutboxStatus.FAILED_PERMANENTLY);
            item.setLastErrorCategory(classification);
            item.setLastError(errorMsg);
            item.setNextRetryAt(null);
            outboxRepository.save(item);

            UUID passUuid = parseUuidSafely(item.getReferenceId());
            WhatsAppMessageLog logEntry = WhatsAppMessageLog.builder()
                    .recipientMobile(item.getRecipientMobile())
                    .notificationType(item.getNotificationType())
                    .eventId(item.getEvent() != null ? item.getEvent().getId() : null)
                    .passId(passUuid)
                    .templateName(item.getTemplateName())
                    .status("FAILED")
                    .errorCode(errorCode != null && !errorCode.isBlank() ? errorCode : "PERMANENT_ERROR")
                    .errorMessage(errorMsg)
                    .retryCount(item.getAttemptCount())
                    .failedAt(now)
                    .build();
            messageLogRepository.save(logEntry);

            log.warn("WhatsApp message {} permanently FAILED: outboxId={}, template={}, language={}, headerType={}, bodyParams={}, buttonParams={}, errorCode={}, providerRequestId={}, classification={}, error={}",
                    item.getId(), item.getId(), diag.templateName, diag.language, diag.headerType,
                    diag.bodyParamCount, diag.buttonParamCount, errorCode, providerRequestId, classification, errorMsg);
            return;
        }

        // =========================================================================
        // Case E: Local Pass Image Generation Failure, HTTP 429, or Transient 5xx Errors
        // Bounded retries with exponential backoff and jitter.
        // =========================================================================
        String category;
        if (diag.imageGenerationFailed) {
            category = "IMAGE_GENERATION_ERROR";
        } else if (httpStatus != null && httpStatus == 429) {
            category = "RATE_LIMIT";
        } else {
            category = "SERVER_ERROR";
        }
        item.setLastErrorCategory(category);
        item.setLastError(errorMsg);

        if (item.getAttemptCount() >= item.getMaxAttempts()) {
            item.setStatus(WhatsAppOutboxStatus.FAILED_PERMANENTLY);
            item.setNextRetryAt(null);
            log.warn("WhatsApp message {} permanently FAILED after max attempts ({}) [classification={}, template={}, language={}, headerType={}, bodyParams={}, errorCode={}, providerRequestId={}, error={}]",
                    item.getId(), item.getAttemptCount(), category, diag.templateName, diag.language,
                    diag.headerType, diag.bodyParamCount, errorCode, providerRequestId, errorMsg);
        } else {
            item.setStatus(WhatsAppOutboxStatus.RETRY_WAIT);
            item.setNextRetryAt(calculateBackoff(item.getAttemptCount()));
            log.info("WhatsApp message {} scheduled for retry at {} (attempt {}/{}) [classification={}, template={}]",
                    item.getId(), item.getNextRetryAt(), item.getAttemptCount(), item.getMaxAttempts(), category, diag.templateName);
        }
        outboxRepository.save(item);
    }

    private String classifyPermanentFailure(Integer httpStatus, String errorCode, String errorMsg) {
        if (httpStatus != null && (httpStatus == 401 || httpStatus == 403)) {
            return "AUTH_ERROR";
        }
        String lower = errorMsg != null ? errorMsg.toLowerCase() : "";
        if (lower.contains("131053") || lower.contains("132015")
                || lower.contains("media upload") || lower.contains("download media")) {
            return "IMAGE_RETRIEVAL_ERROR";
        }
        return "VALIDATION_ERROR";
    }

    private Instant calculateBackoff(int attemptCount) {
        // Exponential backoff: 2^attempt minutes (capped at 60 minutes) + jitter (0-30s)
        long baseMinutes = (long) Math.min(60, Math.pow(2, Math.max(1, attemptCount)));
        long jitterSeconds = (long) (Math.random() * 30);
        return Instant.now().plus(Duration.ofMinutes(baseMinutes)).plusSeconds(jitterSeconds);
    }

    private void suppressItem(WhatsAppOutbox item, String reason) {
        item.setStatus(WhatsAppOutboxStatus.SUPPRESSED);
        item.setProcessingLeaseUntil(null);
        item.setLastError("Suppressed at runtime: " + reason);
        item.setUpdatedAt(Instant.now());
        outboxRepository.save(item);
        logItemSuppressed(item, reason);
    }

    private BotsenseMessageResponse dispatchMessage(WhatsAppOutbox item, Map<String, Object> payload,
                                                    WhatsAppNotificationSettings settings, DispatchDiagnostics diag) {
        String to = item.getRecipientMobile();

        if (item.getNotificationType() == WhatsAppNotificationType.PASS_ACTIVATION) {
            String template = (item.getTemplateName() != null && !item.getTemplateName().isBlank())
                    ? item.getTemplateName().trim()
                    : settingsService.resolvePassActivationTemplateName(settings);
            String payloadLang = payload.get("templateLanguage") instanceof String
                    ? ((String) payload.get("templateLanguage")).trim()
                    : null;
            String lang = (payloadLang != null && !payloadLang.isBlank())
                    ? payloadLang
                    : settingsService.resolvePassActivationTemplateLanguage(settings);
            String configSource = payload.get("configSource") instanceof String
                    ? (String) payload.get("configSource")
                    : settingsService.resolvePassActivationConfigSource();
            String configVersion = payload.get("configVersion") instanceof String
                    ? (String) payload.get("configVersion")
                    : (botsenseProperties.getTemplateConfigVersion() != null ? botsenseProperties.getTemplateConfigVersion() : "v2");
            diag.templateName = template;
            diag.language = lang;

            UUID passUuid = parseUuidSafely(item.getReferenceId());
            if (passUuid == null) {
                throw new IllegalStateException("Invalid pass reference ID: " + item.getReferenceId());
            }

            // Reuse cached pass image if already generated; never regenerate PNG merely on retry
            byte[] generatedImageBytes;
            try {
                generatedImageBytes = imageWorkerService != null
                        ? imageWorkerService.getOrPrepareWhatsAppPassImage(passUuid, false)
                        : passImageService.getOrGenerateWhatsAppPassImage(passUuid, false);
            } catch (RuntimeException imgEx) {
                diag.imageGenerationFailed = true;
                throw imgEx;
            }
            if (generatedImageBytes == null || generatedImageBytes.length == 0) {
                diag.imageGenerationFailed = true;
                log.error("WhatsApp pass image generation produced empty/null payload for pass ID [{}], outbox item [{}] - aborting dispatch",
                        passUuid, item.getId());
                throw new IllegalStateException("WhatsApp pass image generation failed for pass ID: " + passUuid);
            }

            // Construct supported media reference: prefer image.link with stable HTTPS public URL for WhatsApp pass image
            String publicLink = (String) payload.get("imageLink");
            if (publicLink == null || publicLink.isBlank() || publicLink.endsWith("/pass-image")) {
                publicLink = (String) payload.get("imageUrl");
            }
            if (publicLink == null || publicLink.isBlank() || publicLink.endsWith("/pass-image")) {
                String baseUrl = WhatsAppNotificationService.resolveCanonicalMediaBaseUrl(
                        botsenseProperties.getMediaPublicBaseUrl());
                publicLink = baseUrl + "/api/v1/passes/" + passUuid + "/whatsapp-pass-image";
            }

            BotsenseMessageRequest.MediaContent mediaContent;
            Object rawNumericId = payload.get("mediaNumericId");
            if (rawNumericId instanceof Number) {
                mediaContent = BotsenseMessageRequest.MediaContent.builder()
                        .id(((Number) rawNumericId).longValue())
                        .build();
                log.info("Using numeric media ID for pass activation image (outboxId={})", item.getId());
            } else {
                mediaContent = BotsenseMessageRequest.MediaContent.builder()
                        .link(publicLink)
                        .build();
                log.info("Using HTTPS link for pass activation image (outboxId={}): {}",
                        item.getId(), BotsenseApiClient.sanitizeUrlForLog(publicLink));
            }

            // Determine pass eligibility date for variable {{1}}
            String eligibilityDate = (String) payload.get("date");
            if (eligibilityDate == null || eligibilityDate.isBlank()) {
                eligibilityDate = (String) payload.get("eligibilityDate");
            }
            if (eligibilityDate == null || eligibilityDate.isBlank()) {
                try {
                    com.app.eventmanagmentsystem.model.EventPass passEntity = eventPassRepository.findByIdWithEventAndDays(passUuid).orElse(null);
                    if (passEntity != null) {
                        List<com.app.eventmanagmentsystem.model.EventDay> eventDays = null;
                        if ((passEntity.getValidDays() == null || passEntity.getValidDays().isEmpty()) && passEntity.getEvent() != null) {
                            eventDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(passEntity.getEvent().getId());
                        }
                        eligibilityDate = com.app.eventmanagmentsystem.util.PassDateFormatter.formatEligibilityDate(
                                passEntity.getValidDays(), passEntity.getEvent(), eventDays);
                    }
                } catch (Exception e) {
                    log.warn("Could not determine pass eligibility date for pass [{}]: {}", passUuid, e.getMessage());
                }
            }
            if (eligibilityDate == null || eligibilityDate.isBlank()) {
                eligibilityDate = com.app.eventmanagmentsystem.util.PassDateFormatter.DEFAULT_RCF_DATE;
            }

            // Inspect live Botsense template schema (if available) so headerless / named templates also succeed
            com.app.eventmanagmentsystem.payload.whatsapp.BotsenseTemplateItem liveTpl = null;
            try {
                List<com.app.eventmanagmentsystem.payload.whatsapp.BotsenseTemplateItem> list = botsenseApiClient.listTemplates();
                if (list != null) {
                    for (com.app.eventmanagmentsystem.payload.whatsapp.BotsenseTemplateItem t : list) {
                        if (t.getName() != null && t.getName().equalsIgnoreCase(template)) {
                            liveTpl = t;
                            if (t.getLanguage() != null && t.getLanguage().equalsIgnoreCase(lang)) {
                                break;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}

            if (liveTpl != null && liveTpl.getStatus() != null && !liveTpl.getStatus().isBlank()
                    && !"APPROVED".equalsIgnoreCase(liveTpl.getStatus())) {
                return BotsenseMessageResponse.builder()
                        .object("error")
                        .error(BotsenseMessageResponse.ErrorDetails.builder()
                                .httpStatus(422)
                                .type("VALIDATION_ERROR")
                                .code("TEMPLATE_NOT_APPROVED")
                                .message("Template '" + template + "' is not APPROVED in Botsense (status=" + liveTpl.getStatus() + ")")
                                .build())
                        .build();
            }

            String configuredHeaderOverride = botsenseProperties.getPassActivationHeaderType() != null
                    ? botsenseProperties.getPassActivationHeaderType().trim().toUpperCase()
                    : "AUTO";
            String liveHeaderType = WhatsAppNotificationService.resolveTemplateHeaderType(liveTpl);
            if (!"AUTO".equals(configuredHeaderOverride) && !configuredHeaderOverride.isBlank()) {
                liveHeaderType = configuredHeaderOverride;
            }
            boolean includeImageHeader = "IMAGE".equals(liveHeaderType)
                    || "MEDIA".equals(liveHeaderType)
                    || "UNKNOWN".equals(liveHeaderType);
            diag.headerType = includeImageHeader ? "IMAGE" : liveHeaderType;

            List<BotsenseMessageRequest.Component> components = new ArrayList<>();
            if (includeImageHeader) {
                components.add(BotsenseMessageRequest.Component.builder()
                        .type("header")
                        .parameters(List.of(
                                BotsenseMessageRequest.Parameter.builder()
                                        .type("image")
                                        .image(mediaContent)
                                        .build()
                        ))
                        .build());
            }

            String liveBodyText = liveTpl != null ? WhatsAppNotificationService.resolveTemplateBodyText(liveTpl) : "";
            if (liveTpl != null && !liveBodyText.isBlank()) {
                List<String> bodyPlaceholders = WhatsAppNotificationService.extractPlaceholders(liveBodyText);
                boolean isNamed = WhatsAppNotificationService.isNamedTemplate(liveTpl, bodyPlaceholders);
                if (!bodyPlaceholders.isEmpty()) {
                    List<BotsenseMessageRequest.Parameter> bodyParams = new ArrayList<>();
                    for (String key : bodyPlaceholders) {
                        String val = resolveOutboxPlaceholderValue(key, payload, eligibilityDate, item.getRecipientName());
                        BotsenseMessageRequest.Parameter.ParameterBuilder pb = BotsenseMessageRequest.Parameter.builder()
                                .type("text")
                                .text(WhatsAppNotificationService.sanitizeMetaTextParam(val));
                        if (isNamed) {
                            pb.parameterName(key);
                        }
                        bodyParams.add(pb.build());
                    }
                    diag.bodyParamCount = bodyParams.size();
                    components.add(BotsenseMessageRequest.Component.builder()
                            .type("body")
                            .parameters(bodyParams)
                            .build());
                }
            } else {
                // Legacy template 'rcf_activation_pass' had zero body parameters.
                // Meta-approved template 'rcf_activation_01' (and all modern templates) requires 1 text body parameter for {{1}} (date).
                boolean isLegacyZeroParamTemplate = "rcf_activation_pass".equalsIgnoreCase(template);
                if (!isLegacyZeroParamTemplate) {
                    diag.bodyParamCount = 1;
                    components.add(BotsenseMessageRequest.Component.builder()
                            .type("body")
                            .parameters(List.of(
                                    BotsenseMessageRequest.Parameter.builder()
                                            .type("text")
                                            .text(WhatsAppNotificationService.sanitizeMetaTextParam(eligibilityDate))
                                            .build()
                            ))
                            .build());
                }
            }

            List<Integer> dynamicButtonIndices = WhatsAppNotificationService.resolveDynamicUrlButtonIndices(liveTpl);
            if (!dynamicButtonIndices.isEmpty()) {
                Object passNumObj = payload.get("passNumber");
                String btnVal = (passNumObj != null && !passNumObj.toString().isBlank())
                        ? passNumObj.toString()
                        : passUuid.toString();
                for (Integer btnIdx : dynamicButtonIndices) {
                    components.add(BotsenseMessageRequest.Component.builder()
                            .type("button")
                            .subType("url")
                            .index(btnIdx)
                            .parameters(List.of(
                                    BotsenseMessageRequest.Parameter.builder()
                                            .type("text")
                                            .text(WhatsAppNotificationService.sanitizeMetaTextParam(btnVal))
                                            .build()
                            ))
                            .build());
                }
                diag.buttonParamCount = dynamicButtonIndices.size();
            }

            log.info("WHATSAPP_TEMPLATE_DISPATCH outboxId={} templateName={} language={} headerType={} bodyParams={} buttonParams={} imagePresent={} enqueueTemplateName={} configSource={} configVersion={} recipient={}",
                    item.getId(), template, lang, diag.headerType, diag.bodyParamCount, diag.buttonParamCount,
                    includeImageHeader, item.getTemplateName(), configSource, configVersion,
                    BotsenseApiClient.maskPhone(to));
            return botsenseApiClient.sendTemplateMessage(to, template, lang, components);
        } else if (item.getNotificationType() == WhatsAppNotificationType.EVENT_REMINDER) {
            String template = settings.getEventReminderTemplateName();
            String lang = settings.getEventReminderTemplateLanguage();
            diag.templateName = template;
            diag.language = lang;
            diag.headerType = "NONE";
            diag.bodyParamCount = 3;

            String daysRemaining = (String) payload.getOrDefault("daysRemaining", "1");
            String startsAt = (String) payload.getOrDefault("startsAt", "Soon");
            String venue = (String) payload.getOrDefault("venue", "Campus");

            List<BotsenseMessageRequest.Component> components = new ArrayList<>();
            components.add(BotsenseMessageRequest.Component.builder()
                    .type("body")
                    .parameters(List.of(
                            BotsenseMessageRequest.Parameter.builder().type("text").text(daysRemaining).build(),
                            BotsenseMessageRequest.Parameter.builder().type("text").text(startsAt).build(),
                            BotsenseMessageRequest.Parameter.builder().type("text").text(venue).build()
                    ))
                    .build());

            return botsenseApiClient.sendTemplateMessage(to, template, lang, components);
        }

        diag.headerType = "TEXT";
        return botsenseApiClient.sendTextMessage(to, "Notification from EventPass");
    }

    private static class DispatchDiagnostics {
        String templateName;
        String language = "en";
        String headerType = "NONE";
        int bodyParamCount = 0;
        int buttonParamCount = 0;
        boolean imageGenerationFailed = false;

        DispatchDiagnostics(String templateName) {
            this.templateName = templateName;
        }
    }

    private String resolveOutboxPlaceholderValue(String key, Map<String, Object> payload,
                                                 String eligibilityDate, String recipientName) {
        String lower = key != null ? key.toLowerCase() : "";
        Object val = null;
        if (lower.contains("name") || lower.contains("attendee") || lower.equals("user")) {
            val = payload.get("attendeeName");
            if (val == null || val.toString().isBlank()) val = recipientName;
        } else if (lower.contains("pass") || lower.contains("code") || lower.contains("ticket")) {
            val = payload.get("passNumber");
        } else if (lower.contains("event")) {
            val = payload.get("eventName");
        } else if (lower.contains("venue") || lower.contains("location")) {
            val = payload.get("venue");
        } else if (lower.contains("category")) {
            val = payload.get("category");
        }
        return (val != null && !val.toString().isBlank()) ? val.toString() : eligibilityDate;
    }

    public static boolean isPermanentFailure(BotsenseMessageResponse response, Exception ex) {
        if (response != null && response.getError() != null) {
            BotsenseMessageResponse.ErrorDetails error = response.getError();
            Integer httpStatus = error.getHttpStatus();

            // HTTP 4xx (except 429 rate limit) are permanent client/payload errors
            if (httpStatus != null) {
                if (httpStatus == 429) {
                    return false; // Transient rate limit
                }
                if (httpStatus >= 400 && httpStatus < 500) {
                    return true; // Permanent client/validation error
                }
            }

            String type = error.getType() != null ? error.getType().toLowerCase() : "";
            String code = error.getCode() != null ? error.getCode().toLowerCase() : "";
            String message = error.getMessage() != null ? error.getMessage().toLowerCase() : "";

            if (type.contains("invalid_request") || type.contains("validation")
                    || code.contains("invalid_request_body") || code.contains("bad_request")
                    || message.contains("invalid input") || message.contains("expected string")
                    || message.contains("not found") || message.contains("does not exist")
                    || message.contains("invalid parameter") || message.contains("parameter mismatch")) {
                return true;
            }
        }

        if (ex != null) {
            String msg = ex.getMessage() != null ? ex.getMessage().toLowerCase() : "";
            if (msg.contains("400 bad request") || msg.contains("invalid input")
                    || msg.contains("expected string") || msg.contains("422 unprocessable")) {
                return true;
            }
        }

        return false;
    }

    private boolean hasAlreadyBeenSent(WhatsAppOutbox item) {
        if (item.getReferenceId() != null && !item.getReferenceId().isBlank()) {
            UUID passUuid = parseUuidSafely(item.getReferenceId());
            if (passUuid != null && messageLogRepository.existsByPassIdAndStatus(passUuid, "SENT")) {
                return true;
            }
        }

        return messageLogRepository.existsByRecipientMobileAndNotificationTypeAndStatus(
                item.getRecipientMobile(), item.getNotificationType(), "SENT");
    }

    private UUID parseUuidSafely(String ref) {
        if (ref == null || ref.isBlank()) return null;
        try {
            return UUID.fromString(ref);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Permission-protected manual resend action for UNKNOWN or MANUAL_REVIEW outbox records.
     * Requires explicit confirmation that the operator understands the original message may
     * already have been delivered.
     */
    @Transactional
    public void manualResend(UUID outboxId, String operatorUsername) {
        WhatsAppOutbox item = outboxRepository.findById(outboxId)
                .orElseThrow(() -> new IllegalArgumentException("Outbox record not found: " + outboxId));

        if (item.getStatus() != WhatsAppOutboxStatus.UNKNOWN &&
                item.getStatus() != WhatsAppOutboxStatus.MANUAL_REVIEW &&
                item.getStatus() != WhatsAppOutboxStatus.FAILED &&
                item.getStatus() != WhatsAppOutboxStatus.FAILED_PERMANENTLY) {
            throw new IllegalStateException("Only UNKNOWN, MANUAL_REVIEW, or FAILED records can be manually resent. Current status: " + item.getStatus());
        }

        if (item.getStatus() == WhatsAppOutboxStatus.FAILED || item.getStatus() == WhatsAppOutboxStatus.FAILED_PERMANENTLY) {
            if (hasAlreadyBeenSent(item)) {
                log.info("Manual resend aborted for outbox {} — message already marked SENT", item.getId());
                item.setStatus(WhatsAppOutboxStatus.SENT);
                item.setLastError("Already delivered; duplicate resend prevented.");
                item.setUpdatedAt(Instant.now());
                outboxRepository.save(item);
                return;
            }
            WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();
            String oldTemplate = item.getTemplateName();
            if (item.getNotificationType() == WhatsAppNotificationType.PASS_ACTIVATION) {
                item.setTemplateName(settingsService.resolvePassActivationTemplateName(settings));
            } else if (item.getNotificationType() == WhatsAppNotificationType.EVENT_REMINDER) {
                item.setTemplateName(settings.getEventReminderTemplateName());
            }
            item.setLastError("Manual resend by " + operatorUsername + ": template=" + oldTemplate + " -> " + item.getTemplateName());
        } else {
            item.setLastError("Manual resend authorized by operator: " + operatorUsername);
        }

        log.info("Operator '{}' manually triggered resend for WhatsApp outbox record {} (recipient: {}, template: {})",
                operatorUsername, item.getId(), BotsenseApiClient.maskPhone(item.getRecipientMobile()), item.getTemplateName());

        item.setStatus(WhatsAppOutboxStatus.PENDING);
        item.setNextRetryAt(Instant.now());
        item.setProcessingLeaseUntil(null);
        item.setUpdatedAt(Instant.now());
        outboxRepository.save(item);
    }

    /**
     * Safely re-queues failed outbox messages for delivery using the current active template
     * configuration after payload/template correction, verifying that no message has already been accepted.
     */
    @Transactional
    public int retryFailedMessages() {
        WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();
        String activePassTpl = settingsService.resolvePassActivationTemplateName(settings);
        String activeReminderTpl = settings.getEventReminderTemplateName();

        List<WhatsAppOutbox> failedItems = outboxRepository.findByStatus(WhatsAppOutboxStatus.FAILED_PERMANENTLY);
        failedItems.addAll(outboxRepository.findByStatus(WhatsAppOutboxStatus.FAILED));
        int requeuedCount = 0;
        Instant now = Instant.now();

        for (WhatsAppOutbox item : failedItems) {
            if (hasAlreadyBeenSent(item)) {
                log.info("Outbox item {} was already delivered/accepted — marking as SENT to prevent duplicate", item.getId());
                item.setStatus(WhatsAppOutboxStatus.SENT);
                item.setLastError("Marked as SENT: message was already successfully delivered.");
                item.setUpdatedAt(now);
                outboxRepository.save(item);
                continue;
            }

            String oldTpl = item.getTemplateName();
            if (item.getNotificationType() == WhatsAppNotificationType.PASS_ACTIVATION) {
                item.setTemplateName(activePassTpl);
            } else if (item.getNotificationType() == WhatsAppNotificationType.EVENT_REMINDER) {
                item.setTemplateName(activeReminderTpl);
            }
            item.setStatus(WhatsAppOutboxStatus.PENDING);
            item.setAttemptCount(0);
            item.setNextRetryAt(now);
            item.setProcessingLeaseUntil(null);
            item.setLastError("Re-queued for controlled reprocessing: template=" + oldTpl + " -> " + item.getTemplateName());
            item.setUpdatedAt(now);
            outboxRepository.save(item);
            requeuedCount++;
        }

        log.info("Re-queued {} previously failed WhatsApp messages for delivery (passTemplate={})", requeuedCount, activePassTpl);
        return requeuedCount;
    }

    private void logItemSuppressed(WhatsAppOutbox item, String reason) {
        WhatsAppMessageLog logEntry = WhatsAppMessageLog.builder()
                .recipientMobile(item.getRecipientMobile())
                .notificationType(item.getNotificationType())
                .eventId(item.getEvent() != null ? item.getEvent().getId() : null)
                .templateName(item.getTemplateName())
                .status("SUPPRESSED")
                .errorMessage("Suppressed at runtime: " + reason)
                .build();
        messageLogRepository.save(logEntry);
    }
}
