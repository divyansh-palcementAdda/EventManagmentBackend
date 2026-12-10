package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.model.Event;
import com.app.eventmanagmentsystem.model.EventDay;
import com.app.eventmanagmentsystem.model.EventPass;
import com.app.eventmanagmentsystem.model.WhatsAppCampaignDelivery;
import com.app.eventmanagmentsystem.model.WhatsAppEventSchedule;
import com.app.eventmanagmentsystem.model.WhatsAppMessageLog;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignDeliveryStatus;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageResponse;
import com.app.eventmanagmentsystem.repository.EventPassRepository;
import com.app.eventmanagmentsystem.repository.EventRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppCampaignDeliveryRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppEventScheduleRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppMessageLogRepository;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;

/**
 * Handles retry backoff, maximum-5-attempts-per-day enforcement, authoritative
 * next-eligible-day deferral, expired lease recovery, and UNKNOWN outcome reconciliation
 * without duplicating successful deliveries.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppCampaignRetryService {

    private static final int MAX_RECONCILIATION_ATTEMPTS = 3;

    private final WhatsAppCampaignDeliveryRepository deliveryRepository;
    private final WhatsAppEventScheduleRepository scheduleRepository;
    private final EventPassRepository passRepository;
    private final EventRepository eventRepository;
    private final WhatsAppMessageLogRepository messageLogRepository;
    private final EventEligibilityService eligibilityService;
    private final BotsenseApiClient botsenseApiClient;
    private final WhatsAppCampaignAuditService auditService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final WorkerMetricsService metricsService;

    @Transactional
    public void recoverExpiredProcessingLeases() {
        Instant now = Instant.now();
        List<WhatsAppCampaignDelivery> expired = deliveryRepository.findExpiredProcessing(
                WhatsAppCampaignDeliveryStatus.PROCESSING, now);
        for (WhatsAppCampaignDelivery d : expired) {
            d.setStatus(WhatsAppCampaignDeliveryStatus.UNKNOWN);
            d.setUnknownOutcomeAt(now);
            d.setProcessingLeaseUntil(null);
            d.setErrorCode("LEASE_EXPIRED");
            d.setErrorMessage("Worker lease expired during dispatch; outcome unknown pending reconciliation.");
            d.setReconciliationStatus("PENDING_RECONCILIATION");
            d.setUpdatedAt(now);
            appendAttemptHistory(d, "LEASE_EXPIRED_UNKNOWN", null, "LEASE_EXPIRED", d.getErrorMessage());
            deliveryRepository.save(d);

            auditService.logEvent("WHATSAPP_DELIVERY_UNKNOWN", d.getEventId(), d.getCampaignId(), d.getId(),
                    d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                    d.getDayAttemptCount(), d.getProviderRequestId(), d.getProviderMessageId(),
                    d.getRecipientMobile(), null, "LEASE_EXPIRED", d.getErrorMessage());
        }
    }

    public void reconcileUnknownDeliveries() {
        List<WhatsAppCampaignDelivery> unknowns = deliveryRepository.findByStatusLimited(
                WhatsAppCampaignDeliveryStatus.UNKNOWN, PageRequest.of(0, 10));
        Instant now = Instant.now();
        for (WhatsAppCampaignDelivery d : unknowns) {
            if (d.getUnknownOutcomeAt() != null &&
                    Duration.between(d.getUnknownOutcomeAt(), now).getSeconds() < 15) {
                continue;
            }
            if (d.getReconciliationAttempts() < MAX_RECONCILIATION_ATTEMPTS) {
                reconcileSingleDelivery(d.getId());
            }
        }
    }

    public Map<String, Object> inspectProviderMessageStatus(String providerMessageId) {
        String trimmedId = providerMessageId != null ? providerMessageId.trim() : "";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("providerMessageId", trimmedId);

        // External HTTP lookup runs OUTSIDE any DB transaction
        BotsenseApiClient.ProviderMessageInspection inspection = botsenseApiClient.inspectMessageStatus(trimmedId);

        return Objects.requireNonNull(transactionTemplate.execute(tx -> {
            Optional<WhatsAppMessageLog> logOpt = !trimmedId.isEmpty()
                    ? messageLogRepository.findByProviderMessageId(trimmedId)
                    : Optional.empty();
            Optional<WhatsAppCampaignDelivery> deliveryOpt = !trimmedId.isEmpty()
                    ? deliveryRepository.findByProviderMessageId(trimmedId)
                    : Optional.empty();

            if (inspection != null) {
                result.put("apiConfigured", inspection.apiConfigured());
                result.put("providerHttpStatus", inspection.httpStatus());
                result.put("providerStatus", inspection.providerStatus());
                result.put("failureCode", inspection.failureCode());
                result.put("failureReason", inspection.failureReason());
                result.put("lookupError", inspection.lookupError());
                result.put("rawProviderResponse", inspection.rawBody());

                String ps = inspection.providerStatus();
                if ("DELIVERED".equals(ps) || "READ".equals(ps)) {
                    result.put("deliveryState", "DELIVERED");
                    Instant now = Instant.now();
                    logOpt.ifPresent(msgLog -> {
                        msgLog.setStatus("DELIVERED");
                        if (msgLog.getDeliveredAt() == null) msgLog.setDeliveredAt(now);
                        messageLogRepository.save(msgLog);
                    });
                    deliveryOpt.ifPresent(delivery -> {
                        markConfirmedSentOrDelivered(delivery, trimmedId, true);
                        deliveryRepository.save(delivery);
                    });
                    metricsService.recordWebhookDeliveryConfirmed();
                } else if ("FAILED".equals(ps) || "UNDELIVERED".equals(ps) || "REJECTED".equals(ps)) {
                    result.put("deliveryState", "FAILED");
                    Instant now = Instant.now();
                    logOpt.ifPresent(msgLog -> {
                        msgLog.setStatus("FAILED");
                        if (inspection.failureCode() != null) msgLog.setErrorCode(inspection.failureCode());
                        if (inspection.failureReason() != null) msgLog.setErrorMessage(inspection.failureReason());
                        if (msgLog.getFailedAt() == null) msgLog.setFailedAt(now);
                        messageLogRepository.save(msgLog);
                    });
                    deliveryOpt.ifPresent(delivery -> {
                        delivery.setStatus(WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY);
                        delivery.setReconciliationStatus("FAILED_CONFIRMED");
                        if (inspection.failureCode() != null) delivery.setErrorCode(inspection.failureCode());
                        if (inspection.failureReason() != null) delivery.setErrorMessage(inspection.failureReason());
                        delivery.setUpdatedAt(now);
                        appendAttemptHistory(delivery, "PROVIDER_INSPECT_FAILED", trimmedId,
                                inspection.failureCode(), inspection.failureReason());
                        deliveryRepository.save(delivery);
                    });
                    metricsService.recordWebhookFailureConfirmed();
                } else if ("SENT".equals(ps) || "ACCEPTED".equals(ps) || "QUEUED".equals(ps) || "PENDING".equals(ps)) {
                    result.put("deliveryState", "ACCEPTED_PENDING_DELIVERY");
                } else {
                    result.put("deliveryState", "UNVERIFIED");
                }
            } else {
                result.put("apiConfigured", botsenseApiClient.isConfigured());
                result.put("deliveryState", "UNVERIFIED");
            }

            logOpt.ifPresent(msgLog -> {
                result.put("localLogStatus", msgLog.getStatus());
                result.put("localErrorCode", msgLog.getErrorCode());
                result.put("localErrorMessage", msgLog.getErrorMessage());
            });
            deliveryOpt.ifPresent(delivery -> {
                result.put("localDeliveryStatus", delivery.getStatus().name());
                result.put("localReconciliationStatus", delivery.getReconciliationStatus());
            });
            return result;
        }));
    }

    public WhatsAppCampaignDelivery reconcileSingleDelivery(UUID deliveryId) {
        record ReconcileSnapshot(String providerMsgId, String recipientMobile, String templateName) {}
        ReconcileSnapshot snap = transactionTemplate.execute(tx -> {
            WhatsAppCampaignDelivery d = deliveryRepository.findById(deliveryId).orElse(null);
            if (d == null) return null;
            d.setReconciliationAttempts(d.getReconciliationAttempts() + 1);
            d.setUpdatedAt(Instant.now());
            deliveryRepository.save(d);
            return new ReconcileSnapshot(d.getProviderMessageId(), d.getRecipientMobile(), d.getTemplateName());
        });
        if (snap == null) return null;

        // 1. Check local message logs first (short read tx)
        if (snap.providerMsgId() != null && !snap.providerMsgId().isBlank()) {
            Optional<WhatsAppCampaignDelivery> resolvedFromLog = transactionTemplate.execute(tx -> {
                Optional<WhatsAppMessageLog> logMatch = messageLogRepository.findByProviderMessageId(snap.providerMsgId());
                if (logMatch.isPresent()) {
                    String logStatus = logMatch.get().getStatus();
                    if ("DELIVERED".equalsIgnoreCase(logStatus) || "SENT".equalsIgnoreCase(logStatus)) {
                        WhatsAppCampaignDelivery d = deliveryRepository.findById(deliveryId).orElse(null);
                        if (d != null) {
                            markConfirmedSentOrDelivered(d, snap.providerMsgId(), "DELIVERED".equalsIgnoreCase(logStatus));
                            return Optional.of(deliveryRepository.save(d));
                        }
                    }
                }
                return Optional.empty();
            });
            if (resolvedFromLog != null && resolvedFromLog.isPresent()) {
                return resolvedFromLog.get();
            }
        }

        // 2 & 3. Query Botsense OUTSIDE any DB transaction
        Optional<Map<String, Object>> statusOpt = (snap.providerMsgId() != null && !snap.providerMsgId().isBlank())
                ? botsenseApiClient.checkMessageStatus(snap.providerMsgId())
                : Optional.empty();
        Optional<Map<String, Object>> recOpt = statusOpt.isEmpty()
                ? botsenseApiClient.checkMessageByRecipient(snap.recipientMobile())
                : Optional.empty();

        return transactionTemplate.execute(tx -> {
            WhatsAppCampaignDelivery d = deliveryRepository.findById(deliveryId).orElse(null);
            if (d == null) return null;

            if (statusOpt.isPresent()) {
                Map<String, Object> body = statusOpt.get();
                String provStatus = String.valueOf(body.getOrDefault("status", "")).trim().toUpperCase();
                if ("SENT".equals(provStatus) || "DELIVERED".equals(provStatus) || "READ".equals(provStatus)) {
                    markConfirmedSentOrDelivered(d, snap.providerMsgId(), !"SENT".equals(provStatus));
                    return deliveryRepository.save(d);
                } else if ("FAILED".equals(provStatus)) {
                    d.setReconciliationStatus("CONFIRMED_NOT_ACCEPTED");
                    handleRetryOrDefer(d, "PROVIDER_CONFIRMED_FAILED",
                            String.valueOf(body.getOrDefault("error", "Provider reported delivery failed")), false);
                    return d;
                }
            }

            if (recOpt.isPresent() && recOpt.get().get("data") instanceof List<?> list && !list.isEmpty()) {
                for (Object entry : list) {
                    if (entry instanceof Map<?, ?> m) {
                        Object tplObj = m.get("template_name") != null ? m.get("template_name") : m.get("templateName");
                        if (tplObj == null || snap.templateName().equalsIgnoreCase(tplObj.toString())) {
                            String msgId = m.get("id") != null ? m.get("id").toString() : snap.providerMsgId();
                            String st = m.get("status") != null ? m.get("status").toString().toUpperCase() : "SENT";
                            if ("FAILED".equals(st)) {
                                d.setReconciliationStatus("CONFIRMED_NOT_ACCEPTED");
                                handleRetryOrDefer(d, "RECIPIENT_HISTORY_FAILED", "Confirmed failed in Botsense history", false);
                                return d;
                            }
                            markConfirmedSentOrDelivered(d, msgId, "DELIVERED".equals(st) || "READ".equals(st));
                            return deliveryRepository.save(d);
                        }
                    }
                }
            }

            d.setReconciliationStatus(d.getReconciliationAttempts() >= MAX_RECONCILIATION_ATTEMPTS
                    ? "AMBIGUOUS"
                    : "UNRECONCILED");
            d.setErrorMessage("Delivery outcome remains ambiguous after reconciliation check #" + d.getReconciliationAttempts()
                    + ". Held in UNKNOWN to avoid duplicate send.");
            appendAttemptHistory(d, "RECONCILE_" + d.getReconciliationStatus(), d.getProviderMessageId(), d.getErrorCode(), d.getErrorMessage());
            return deliveryRepository.save(d);
        });
    }

    private void markConfirmedSentOrDelivered(WhatsAppCampaignDelivery d, String msgId, boolean delivered) {
        Instant now = Instant.now();
        d.setStatus(delivered ? WhatsAppCampaignDeliveryStatus.DELIVERED : WhatsAppCampaignDeliveryStatus.SENT);
        if (msgId != null && !msgId.isBlank()) {
            d.setProviderMessageId(msgId);
        }
        d.setReconciliationStatus("ACCEPTED");
        d.setSentAt(d.getSentAt() != null ? d.getSentAt() : now);
        if (delivered) {
            d.setDeliveredAt(now);
        }
        d.setCompletedAt(now);
        d.setErrorCode(null);
        d.setErrorMessage("Confirmed accepted via reconciliation.");
        appendAttemptHistory(d, "RECONCILED_ACCEPTED", msgId, null, "Confirmed accepted");

        auditService.logEvent("WHATSAPP_DELIVERY_CONFIRMED", d.getEventId(), d.getCampaignId(), d.getId(),
                d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                d.getDayAttemptCount(), d.getProviderRequestId(), msgId,
                d.getRecipientMobile(), null, d.getStatus().name(), "Confirmed via reconciliation");
    }

    @Transactional
    public void handleDispatchOutcome(
            UUID deliveryId,
            BotsenseMessageResponse response,
            Exception ex,
            boolean permanentValidationFailure,
            String validationErrCode,
            String validationErrMsg) {

        WhatsAppCampaignDelivery d = deliveryRepository.findById(deliveryId).orElse(null);
        if (d == null) return;

        Instant now = Instant.now();
        d.setProcessingLeaseUntil(null);
        d.setUpdatedAt(now);

        if (permanentValidationFailure) {
            d.setStatus(WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY);
            d.setErrorCode(validationErrCode);
            d.setErrorMessage(validationErrMsg);
            d.setNextRetryAt(null);
            d.setCompletedAt(now);
            appendAttemptHistory(d, "FAILED_VALIDATION", null, validationErrCode, validationErrMsg);
            deliveryRepository.save(d);

            auditService.logEvent("WHATSAPP_DISPATCH_FAILED", d.getEventId(), d.getCampaignId(), d.getId(),
                    d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                    d.getDayAttemptCount(), null, null, d.getRecipientMobile(), null,
                    "FAILED_PERMANENTLY", validationErrMsg);
            return;
        }

        if (ex != null) {
            boolean isPerm = WhatsAppOutboxProcessor.isPermanentFailure(null, ex);
            handleRetryOrDefer(d, "DISPATCH_EXCEPTION", ex.getMessage(), isPerm);
            return;
        }

        if (response != null && response.getError() == null) {
            String msgId = response.resolveMessageId();
            d.setStatus(WhatsAppCampaignDeliveryStatus.SENT);
            d.setProviderMessageId(msgId);
            d.setSentAt(now);
            d.setCompletedAt(now);
            d.setNextRetryAt(null);
            d.setErrorCode(null);
            d.setErrorMessage(null);
            appendAttemptHistory(d, "ACCEPTED", msgId, null, "Provider accepted message");
            deliveryRepository.save(d);

            auditService.logEvent("WHATSAPP_DISPATCH_ACCEPTED", d.getEventId(), d.getCampaignId(), d.getId(),
                    d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                    d.getDayAttemptCount(), d.getProviderRequestId(), msgId,
                    d.getRecipientMobile(), null, "SENT", "Provider accepted");
            return;
        }

        BotsenseMessageResponse.ErrorDetails err = response != null ? response.getError() : null;
        String errCode = err != null && err.getCode() != null ? err.getCode().toUpperCase() : "SEND_FAILED";
        String errMsg = err != null && err.resolveDetailedMessage() != null && !err.resolveDetailedMessage().isBlank()
                ? err.resolveDetailedMessage()
                : "Botsense rejected dispatch.";
        Integer httpStatus = err != null ? err.getHttpStatus() : null;
        if (err != null && err.getFbtraceId() != null) {
            d.setProviderRequestId(err.getFbtraceId());
        }

        // READ TIMEOUT = AMBIGUOUS! Never blindly retry.
        if ("READ_TIMEOUT".equals(errCode) || "READ_TIMEOUT".equalsIgnoreCase(err != null ? err.getType() : null)
                || errMsg.toLowerCase().contains("read timed out")
                || Integer.valueOf(504).equals(httpStatus)) {
            d.setStatus(WhatsAppCampaignDeliveryStatus.UNKNOWN);
            d.setUnknownOutcomeAt(now);
            d.setNextRetryAt(null);
            d.setErrorCode("READ_TIMEOUT");
            d.setErrorMessage("Read timed out waiting for Botsense response; delivery outcome unknown. Pending reconciliation.");
            d.setReconciliationStatus("PENDING_RECONCILIATION");
            appendAttemptHistory(d, "READ_TIMEOUT_UNKNOWN", null, "READ_TIMEOUT", d.getErrorMessage());
            deliveryRepository.save(d);

            auditService.logEvent("WHATSAPP_DELIVERY_UNKNOWN", d.getEventId(), d.getCampaignId(), d.getId(),
                    d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                    d.getDayAttemptCount(), d.getProviderRequestId(), null,
                    d.getRecipientMobile(), null, "UNKNOWN", d.getErrorMessage());
            return;
        }

        boolean isPermanent = WhatsAppOutboxProcessor.isPermanentFailure(response, null);
        handleRetryOrDefer(d, errCode, errMsg, isPermanent);
    }

    private void handleRetryOrDefer(WhatsAppCampaignDelivery d, String errCode, String errMsg, boolean isPermanent) {
        Instant now = Instant.now();
        d.setErrorCode(errCode);
        d.setErrorMessage(errMsg);
        d.setProcessingLeaseUntil(null);
        d.setUpdatedAt(now);

        if (isPermanent) {
            d.setStatus(WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY);
            d.setNextRetryAt(null);
            d.setCompletedAt(now);
            appendAttemptHistory(d, "FAILED_PERMANENT", null, errCode, errMsg);
            deliveryRepository.save(d);

            auditService.logEvent("WHATSAPP_DISPATCH_FAILED", d.getEventId(), d.getCampaignId(), d.getId(),
                    d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                    d.getDayAttemptCount(), d.getProviderRequestId(), null,
                    d.getRecipientMobile(), null, "FAILED_PERMANENTLY", errMsg);
            return;
        }

        int maxPerDay = Math.max(1, d.getMaxAttemptsPerDay());
        if (d.getDayAttemptCount() < maxPerDay) {
            Instant retryAt = calculateBackoff(d.getDayAttemptCount());
            d.setStatus(WhatsAppCampaignDeliveryStatus.RETRY_WAIT);
            d.setNextRetryAt(retryAt);
            appendAttemptHistory(d, "RETRY_SCHEDULED", null, errCode, errMsg);
            deliveryRepository.save(d);

            auditService.logEvent("WHATSAPP_RETRY_SCHEDULED", d.getEventId(), d.getCampaignId(), d.getId(),
                    d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                    d.getDayAttemptCount(), d.getProviderRequestId(), null,
                    d.getRecipientMobile(), null, "RETRY_WAIT",
                    "nextRetryAt=" + retryAt + " error=" + errMsg);
            return;
        }

        // Day attempts exhausted (>= maxAttemptsPerDay, default 5).
        // Check if attendee has another eligible event day to defer THIS SAME logical campaign record.
        if (d.isFallbackEnabled() && d.getCampaignType() != WhatsAppCampaignType.BULK_CAMPAIGN && d.getPassId() != null) {
            Optional<DeferralTarget> nextTarget = resolveNextEligibleDayTarget(d);
            if (nextTarget.isPresent()) {
                DeferralTarget target = nextTarget.get();
                LocalDate prevDate = d.getTargetDate();
                d.setTargetEventDayId(target.day().getId());
                d.setTargetDate(target.day().getEventDate());
                d.setScheduledAt(target.scheduledInstant());
                d.setDayAttemptCount(0); // Reset current day counter; preserve totalAttemptCount & attemptHistoryJson!
                d.setNextRetryAt(null);
                d.setNextFallbackDayId(target.followingDay() != null ? target.followingDay().getId() : null);
                d.setNextFallbackDate(target.followingDay() != null ? target.followingDay().getEventDate() : null);
                d.setStatus(WhatsAppCampaignDeliveryStatus.DEFERRED_TO_NEXT_ELIGIBLE_DAY);
                appendAttemptHistory(d, "DEFERRED_TO_" + target.day().getEventDate(), null, errCode,
                        "Exhausted " + maxPerDay + " attempts on " + prevDate + "; deferred to " + target.day().getEventDate());
                deliveryRepository.save(d);

                auditService.logEvent("CAMPAIGN_DEFERRED_TO_NEXT_ELIGIBLE_DAY", d.getEventId(), d.getCampaignId(), d.getId(),
                        d.getAttendeeId(), d.getPassId(), d.getTemplateName(), target.day().getEventDate(),
                        d.getTotalAttemptCount(), d.getProviderRequestId(), null,
                        d.getRecipientMobile(), null, "DEFERRED_TO_NEXT_ELIGIBLE_DAY",
                        "Deferred from " + prevDate + " to " + target.day().getEventDate());
                return;
            }
        }

        // No eligible remaining day -> terminal failure
        d.setStatus(WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY);
        d.setNextRetryAt(null);
        d.setCompletedAt(now);
        appendAttemptHistory(d, "EXHAUSTED_NO_MORE_DAYS", null, errCode, errMsg);
        deliveryRepository.save(d);

        auditService.logEvent("WHATSAPP_DISPATCH_FAILED", d.getEventId(), d.getCampaignId(), d.getId(),
                d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                d.getDayAttemptCount(), d.getProviderRequestId(), null,
                d.getRecipientMobile(), null, "FAILED_PERMANENTLY",
                "Exhausted attempts and no remaining eligible day: " + errMsg);
    }

    private record DeferralTarget(EventDay day, EventDay followingDay, Instant scheduledInstant) {}

    private Optional<DeferralTarget> resolveNextEligibleDayTarget(WhatsAppCampaignDelivery d) {
        EventPass pass = passRepository.findByIdWithEventAndDaysAndAttendee(d.getPassId()).orElse(null);
        if (pass == null) return Optional.empty();
        EventEligibilityService.EligibilitySummary summary = eligibilityService.evaluatePassEligibility(pass);
        if (!summary.isEligible()) return Optional.empty();

        LocalDate refDate = d.getTargetDate();
        Optional<EventDay> nextOpt = eligibilityService.findNextEligibleDayAfter(summary.getEligibleDays(), refDate);
        if (nextOpt.isEmpty()) return Optional.empty();

        EventDay nextDay = nextOpt.get();
        EventDay afterNext = eligibilityService.findNextEligibleDayAfter(summary.getEligibleDays(), nextDay.getEventDate()).orElse(null);

        WhatsAppEventSchedule schedule = scheduleRepository.findByEventIdAndCampaignType(d.getEventId(), d.getCampaignType()).orElse(null);
        Event event = eventRepository.findById(d.getEventId()).orElse(pass.getEvent());
        LocalTime localTime = schedule != null && schedule.getScheduledTime() != null
                ? schedule.getScheduledTime()
                : defaultTimeForType(d.getCampaignType());
        ZoneId zone = eligibilityService.resolveEventZone(event, schedule != null ? schedule.getTimezone() : null);

        Instant scheduledAt = eligibilityService.computeScheduledInstant(nextDay.getEventDate(), localTime, zone);
        return Optional.of(new DeferralTarget(nextDay, afterNext, scheduledAt));
    }

    private LocalTime defaultTimeForType(WhatsAppCampaignType type) {
        return switch (type) {
            case MIDNIGHT_PASS_REMINDER -> LocalTime.of(0, 0);
            case ITINERARY -> LocalTime.of(9, 0);
            case GATE_OPEN_REMINDER -> LocalTime.of(14, 30);
            case BULK_CAMPAIGN -> LocalTime.now();
        };
    }

    private Instant calculateBackoff(int attemptCount) {
        long baseMinutes = (long) Math.min(30, Math.pow(2, Math.max(1, attemptCount)));
        long jitterSeconds = (long) (Math.random() * 20);
        return Instant.now().plus(Duration.ofMinutes(baseMinutes)).plusSeconds(jitterSeconds);
    }

    public void appendAttemptHistory(WhatsAppCampaignDelivery d, String outcome, String providerMsgId,
                                     String errorCode, String details) {
        List<Map<String, Object>> history = new ArrayList<>();
        if (d.getAttemptHistoryJson() != null && !d.getAttemptHistoryJson().isBlank()) {
            try {
                history = objectMapper.readValue(d.getAttemptHistoryJson(), new TypeReference<>() {});
            } catch (Exception ignored) {}
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("dayAttempt", d.getDayAttemptCount());
        entry.put("totalAttempt", d.getTotalAttemptCount());
        entry.put("targetDate", d.getTargetDate() != null ? d.getTargetDate().toString() : null);
        entry.put("timestamp", Instant.now().toString());
        entry.put("outcome", outcome);
        if (providerMsgId != null) entry.put("providerMessageId", providerMsgId);
        if (errorCode != null) entry.put("errorCode", errorCode);
        if (details != null) entry.put("details", details.length() > 300 ? details.substring(0, 300) : details);
        history.add(entry);
        try {
            d.setAttemptHistoryJson(objectMapper.writeValueAsString(history));
        } catch (Exception ignored) {}
    }
}
