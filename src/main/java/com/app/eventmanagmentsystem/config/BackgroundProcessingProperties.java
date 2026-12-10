package com.app.eventmanagmentsystem.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Bounded concurrency, batch sizing, lease duration, rate limiting,
 * and timeout tuning for isolated background workers.
 *
 * <p>Total worst-case worker DB threads stays bounded well below HikariCP
 * {@code maximum-pool-size} (default 30) so normal REST API requests always
 * have dedicated database connections available.
 */
@Configuration
@ConfigurationProperties(prefix = "app.workers")
@Getter
@Setter
public class BackgroundProcessingProperties {

    private Scheduler scheduler = new Scheduler();
    private Campaign campaign = new Campaign();
    private WhatsApp whatsapp = new WhatsApp();
    private Email email = new Email();
    private Image image = new Image();
    private Botsense botsense = new Botsense();

    @Getter
    @Setter
    public static class Scheduler {
        /** Thread pool size for Spring @Scheduled triggers (replaces single-threaded scheduling-1). */
        private int poolSize = 4;
    }

    @Getter
    @Setter
    public static class Campaign {
        /** Keyset page size when scanning activated passes for campaign eligibility/expansion. */
        private int attendeeBatchSize = 200;
        /** Number of due campaign deliveries claimed per dispatch cycle. */
        private int dispatchBatchSize = 20;
        /** Bounded concurrent dispatch threads for campaign messages. */
        private int concurrency = 2;
        /** Bounded queue size for campaign planner/dispatcher executors. */
        private int queueCapacity = 100;
        /** Atomic worker lease duration in seconds before crashed job recovery. */
        private int leaseSeconds = 120;
        /** Atomic schedule planner lease duration in seconds. */
        private int scheduleLeaseSeconds = 180;
        /** Bulk filters with more than this many matching passes expand asynchronously off HTTP threads. */
        private int bulkSyncThreshold = 200;
    }

    @Getter
    @Setter
    public static class WhatsApp {
        /** Bounded worker threads dispatching outbox WhatsApp messages concurrently. */
        private int concurrency = 4;
        /** Number of pending/retry outbox IDs claimed per poll tick. */
        private int batchSize = 20;
        /** Bounded task queue depth for outbox workers. */
        private int queueCapacity = 100;
        /** Minimum interval (ms) across worker threads between outbound Botsense sends. */
        private long rateLimitDelayMs = 60L;
        /** Atomic worker lease duration in seconds before transitioning abandoned work to UNKNOWN. */
        private int leaseSeconds = 120;
        /** Max UNKNOWN records reconciled per scheduler pass (outside DB tx). */
        private int reconciliationBatchSize = 10;
    }

    @Getter
    @Setter
    public static class Email {
        /** Bounded worker threads for EmailOutboxProcessor, isolated from WhatsApp. */
        private int concurrency = 2;
        /** Number of pending emails claimed per poll tick. */
        private int batchSize = 15;
        /** Bounded queue capacity for email workers. */
        private int queueCapacity = 100;
        /** Delay (ms) between consecutive SMTP sends per worker thread. */
        private long perMessageDelayMs = 100L;
        /** Atomic processing lease duration in seconds for email outbox recovery. */
        private int leaseSeconds = 120;
    }

    @Getter
    @Setter
    public static class Image {
        /** Bounded CPU/disk workers for pass/reminder artwork rendering. */
        private int concurrency = 2;
        /** Bounded queue depth preventing OOM on BufferedImage allocations. */
        private int queueCapacity = 100;
    }

    @Getter
    @Setter
    public static class Botsense {
        /** TTL (seconds) for caching Botsense /templates metadata to avoid per-message template fetches. */
        private long templateCacheTtlSeconds = 120L;
    }
}
