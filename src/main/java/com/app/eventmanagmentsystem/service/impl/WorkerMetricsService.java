package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.model.enums.EmailOutboxStatus;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignDeliveryStatus;
import com.app.eventmanagmentsystem.model.enums.WhatsAppOutboxStatus;
import com.app.eventmanagmentsystem.repository.EmailOutboxRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppCampaignDeliveryRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppOutboxRepository;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Production metrics and telemetry collector for REST APIs, campaign planners,
 * eligibility scans, image workers, WhatsApp/Email workers, and HikariCP pool health.
 * Never logs raw phone numbers, API tokens, or attendee PII.
 */
@Slf4j
@Service
public class WorkerMetricsService {

    private static final int MAX_SAMPLES = 2048;

    private final LatencyRecorder apiLatencies = new LatencyRecorder();
    private final LatencyRecorder campaignScheduleLatencies = new LatencyRecorder();
    private final LatencyRecorder eligibilityQueryLatencies = new LatencyRecorder();
    private final LatencyRecorder whatsappDispatchLatencies = new LatencyRecorder();
    private final LatencyRecorder imageGenerationLatencies = new LatencyRecorder();
    private final LatencyRecorder emailDeliveryLatencies = new LatencyRecorder();

    private final LongAdder whatsappAcceptedCount = new LongAdder();
    private final LongAdder whatsappConfirmedDeliveredCount = new LongAdder();
    private final LongAdder whatsappUnknownCount = new LongAdder();
    private final LongAdder whatsappFailedCount = new LongAdder();
    private final LongAdder imageCacheHitCount = new LongAdder();
    private final LongAdder imageGeneratedCount = new LongAdder();
    private final LongAdder emailSentCount = new LongAdder();
    private final LongAdder emailFailedCount = new LongAdder();

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @Autowired(required = false)
    private DataSource dataSource;

    @Autowired(required = false)
    private WhatsAppOutboxRepository whatsAppOutboxRepository;

    @Autowired(required = false)
    private WhatsAppCampaignDeliveryRepository campaignDeliveryRepository;

    @Autowired(required = false)
    private EmailOutboxRepository emailOutboxRepository;

    @Autowired(required = false)
    @Qualifier("appTaskScheduler")
    private ThreadPoolTaskScheduler appTaskScheduler;

    @Autowired(required = false)
    @Qualifier("campaignPlannerExecutor")
    private ThreadPoolTaskExecutor campaignPlannerExecutor;

    @Autowired(required = false)
    @Qualifier("campaignDispatchExecutor")
    private ThreadPoolTaskExecutor campaignDispatchExecutor;

    @Autowired(required = false)
    @Qualifier("whatsappWorkerExecutor")
    private ThreadPoolTaskExecutor whatsappWorkerExecutor;

    @Autowired(required = false)
    @Qualifier("emailWorkerExecutor")
    private ThreadPoolTaskExecutor emailWorkerExecutor;

    @Autowired(required = false)
    @Qualifier("imageWorkerExecutor")
    private ThreadPoolTaskExecutor imageWorkerExecutor;

    public void recordApiLatency(long durationMs) {
        apiLatencies.record(durationMs);
        recordMeterTimer("eventpass.api.latency", durationMs);
    }

    public void recordCampaignScheduleDuration(long durationMs, UUID eventId, int newlyScheduled) {
        campaignScheduleLatencies.record(durationMs);
        recordMeterTimer("eventpass.campaign.schedule.duration", durationMs);
        log.info("METRIC_CAMPAIGN_SCHEDULE eventId={} durationMs={} newlyScheduled={}",
                eventId, durationMs, newlyScheduled);
    }

    public void recordEligibilityQueryDuration(long durationMs, UUID eventId, int batchSize) {
        eligibilityQueryLatencies.record(durationMs);
        recordMeterTimer("eventpass.campaign.eligibility.query.duration", durationMs);
        if (durationMs > 250) {
            log.info("METRIC_ELIGIBILITY_BATCH eventId={} batchSize={} durationMs={}",
                    eventId, batchSize, durationMs);
        }
    }

    public void recordWhatsAppDispatch(long durationMs, String outcome, UUID campaignId, UUID deliveryId, UUID passId) {
        whatsappDispatchLatencies.record(durationMs);
        recordMeterTimer("eventpass.whatsapp.dispatch.duration", durationMs);
        if (outcome != null) {
            switch (outcome.toUpperCase()) {
                case "ACCEPTED", "SENT" -> {
                    whatsappAcceptedCount.increment();
                    incrementMeterCounter("eventpass.whatsapp.accepted");
                }
                case "DELIVERED" -> {
                    whatsappConfirmedDeliveredCount.increment();
                    incrementMeterCounter("eventpass.whatsapp.delivered");
                }
                case "UNKNOWN" -> {
                    whatsappUnknownCount.increment();
                    incrementMeterCounter("eventpass.whatsapp.unknown");
                }
                case "FAILED", "FAILED_PERMANENTLY" -> {
                    whatsappFailedCount.increment();
                    incrementMeterCounter("eventpass.whatsapp.failed");
                }
                default -> {}
            }
        }
        log.debug("METRIC_WA_DISPATCH campaignId={} deliveryId={} passId={} durationMs={} outcome={}",
                campaignId, deliveryId, passId, durationMs, outcome);
    }

    public void recordWebhookDeliveryConfirmed() {
        whatsappConfirmedDeliveredCount.increment();
        incrementMeterCounter("eventpass.whatsapp.delivered");
    }

    public void recordWebhookFailureConfirmed() {
        whatsappFailedCount.increment();
        incrementMeterCounter("eventpass.whatsapp.failed");
    }

    public void recordImageGeneration(long durationMs, boolean cacheHit, UUID passId) {
        imageGenerationLatencies.record(durationMs);
        recordMeterTimer("eventpass.image.generation.duration", durationMs);
        if (cacheHit) {
            imageCacheHitCount.increment();
            incrementMeterCounter("eventpass.image.cache.hit");
        } else {
            imageGeneratedCount.increment();
            incrementMeterCounter("eventpass.image.generated");
        }
        log.debug("METRIC_IMAGE passId={} cacheHit={} durationMs={}", passId, cacheHit, durationMs);
    }

    public void recordEmailDelivery(long durationMs, boolean success, UUID outboxId) {
        emailDeliveryLatencies.record(durationMs);
        recordMeterTimer("eventpass.email.delivery.duration", durationMs);
        if (success) {
            emailSentCount.increment();
            incrementMeterCounter("eventpass.email.sent");
        } else {
            emailFailedCount.increment();
            incrementMeterCounter("eventpass.email.failed");
        }
        log.debug("METRIC_EMAIL outboxId={} success={} durationMs={}", outboxId, success, durationMs);
    }

    public void resetApiLatencyStats() {
        apiLatencies.reset();
    }

    public LatencySummary getApiLatencySummary() {
        return apiLatencies.summary();
    }

    public Map<String, Object> getFullMetricsSnapshot() {
        Map<String, Object> out = new LinkedHashMap<>();

        Map<String, Object> latencies = new LinkedHashMap<>();
        latencies.put("apiRequestMs", apiLatencies.summary().toMap());
        latencies.put("campaignScheduleMs", campaignScheduleLatencies.summary().toMap());
        latencies.put("eligibilityQueryMs", eligibilityQueryLatencies.summary().toMap());
        latencies.put("whatsappDispatchMs", whatsappDispatchLatencies.summary().toMap());
        latencies.put("imageGenerationMs", imageGenerationLatencies.summary().toMap());
        latencies.put("emailDeliveryMs", emailDeliveryLatencies.summary().toMap());
        out.put("latencies", latencies);

        Map<String, Object> counters = new LinkedHashMap<>();
        counters.put("whatsappAccepted", whatsappAcceptedCount.sum());
        counters.put("whatsappConfirmedDelivered", whatsappConfirmedDeliveredCount.sum());
        counters.put("whatsappUnknown", whatsappUnknownCount.sum());
        counters.put("whatsappFailed", whatsappFailedCount.sum());
        counters.put("imageCacheHits", imageCacheHitCount.sum());
        counters.put("imageGenerated", imageGeneratedCount.sum());
        counters.put("emailSent", emailSentCount.sum());
        counters.put("emailFailed", emailFailedCount.sum());
        out.put("counters", counters);

        Map<String, Object> outbox = new LinkedHashMap<>();
        if (whatsAppOutboxRepository != null) {
            outbox.put("whatsappPending", whatsAppOutboxRepository.countByStatusIn(
                    List.of(WhatsAppOutboxStatus.PENDING, WhatsAppOutboxStatus.RETRY_WAIT)));
            outbox.put("whatsappProcessing", whatsAppOutboxRepository.countByStatus(WhatsAppOutboxStatus.PROCESSING));
            outbox.put("whatsappUnknown", whatsAppOutboxRepository.countByStatus(WhatsAppOutboxStatus.UNKNOWN));
        }
        if (campaignDeliveryRepository != null) {
            outbox.put("campaignPending", campaignDeliveryRepository.countByStatusIn(List.of(
                    WhatsAppCampaignDeliveryStatus.PENDING,
                    WhatsAppCampaignDeliveryStatus.SCHEDULED,
                    WhatsAppCampaignDeliveryStatus.RETRY_WAIT,
                    WhatsAppCampaignDeliveryStatus.DEFERRED_TO_NEXT_ELIGIBLE_DAY)));
            outbox.put("campaignProcessing", campaignDeliveryRepository.countByStatus(WhatsAppCampaignDeliveryStatus.PROCESSING));
            outbox.put("campaignUnknown", campaignDeliveryRepository.countByStatus(WhatsAppCampaignDeliveryStatus.UNKNOWN));
        }
        if (emailOutboxRepository != null) {
            outbox.put("emailPending", emailOutboxRepository.countByStatus(EmailOutboxStatus.PENDING));
            outbox.put("emailProcessing", emailOutboxRepository.countByStatus(EmailOutboxStatus.PROCESSING));
        }
        out.put("outboxBacklog", outbox);

        Map<String, Object> workers = new LinkedHashMap<>();
        if (appTaskScheduler != null) {
            workers.put("schedulerPool", Map.of(
                    "activeCount", appTaskScheduler.getActiveCount(),
                    "poolSize", appTaskScheduler.getPoolSize()
            ));
        }
        putExecutorStats(workers, "campaignPlanner", campaignPlannerExecutor);
        putExecutorStats(workers, "campaignDispatcher", campaignDispatchExecutor);
        putExecutorStats(workers, "whatsappWorker", whatsappWorkerExecutor);
        putExecutorStats(workers, "emailWorker", emailWorkerExecutor);
        putExecutorStats(workers, "imageWorker", imageWorkerExecutor);
        out.put("workers", workers);

        out.put("hikariPool", captureHikariStats());
        return out;
    }

    public Map<String, Object> captureHikariStats() {
        Map<String, Object> db = new LinkedHashMap<>();
        if (dataSource instanceof HikariDataSource hds) {
            db.put("maximumPoolSize", hds.getMaximumPoolSize());
            HikariPoolMXBean mxBean = hds.getHikariPoolMXBean();
            if (mxBean != null) {
                db.put("activeConnections", mxBean.getActiveConnections());
                db.put("idleConnections", mxBean.getIdleConnections());
                db.put("totalConnections", mxBean.getTotalConnections());
                db.put("threadsAwaitingConnection", mxBean.getThreadsAwaitingConnection());
            }
        }
        return db;
    }

    private void putExecutorStats(Map<String, Object> map, String name, ThreadPoolTaskExecutor exec) {
        if (exec == null) return;
        var tp = exec.getThreadPoolExecutor();
        map.put(name, Map.of(
                "activeCount", exec.getActiveCount(),
                "poolSize", exec.getPoolSize(),
                "maxPoolSize", exec.getMaxPoolSize(),
                "queueSize", tp.getQueue().size(),
                "queueRemainingCapacity", tp.getQueue().remainingCapacity(),
                "completedTaskCount", tp.getCompletedTaskCount()
        ));
    }

    private void recordMeterTimer(String name, long durationMs) {
        if (meterRegistry != null) {
            meterRegistry.timer(name).record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
        }
    }

    private void incrementMeterCounter(String name) {
        if (meterRegistry != null) {
            meterRegistry.counter(name).increment();
        }
    }

    public record LatencySummary(long count, long p50Ms, long p95Ms, long p99Ms, long maxMs, double avgMs) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("count", count);
            m.put("p50Ms", p50Ms);
            m.put("p95Ms", p95Ms);
            m.put("p99Ms", p99Ms);
            m.put("maxMs", maxMs);
            m.put("avgMs", Math.round(avgMs * 100.0) / 100.0);
            return m;
        }
    }

    private static class LatencyRecorder {
        private final long[] ring = new long[MAX_SAMPLES];
        private int writeIdx = 0;
        private int populated = 0;
        private long totalCount = 0;
        private long totalSum = 0;
        private long maxVal = 0;

        synchronized void record(long ms) {
            long clamped = Math.max(0L, ms);
            ring[writeIdx] = clamped;
            writeIdx = (writeIdx + 1) % MAX_SAMPLES;
            if (populated < MAX_SAMPLES) populated++;
            totalCount++;
            totalSum += clamped;
            if (clamped > maxVal) maxVal = clamped;
        }

        synchronized void reset() {
            writeIdx = 0;
            populated = 0;
            totalCount = 0;
            totalSum = 0;
            maxVal = 0;
        }

        synchronized LatencySummary summary() {
            if (populated == 0) {
                return new LatencySummary(0, 0, 0, 0, 0, 0.0);
            }
            long[] copy = Arrays.copyOf(ring, populated);
            Arrays.sort(copy);
            long p50 = copy[Math.min(copy.length - 1, (int) Math.floor(0.50 * (copy.length - 1)))];
            long p95 = copy[Math.min(copy.length - 1, (int) Math.floor(0.95 * (copy.length - 1)))];
            long p99 = copy[Math.min(copy.length - 1, (int) Math.floor(0.99 * (copy.length - 1)))];
            double avg = totalCount > 0 ? ((double) totalSum / totalCount) : 0.0;
            return new LatencySummary(totalCount, p50, p95, p99, maxVal, avg);
        }
    }
}
