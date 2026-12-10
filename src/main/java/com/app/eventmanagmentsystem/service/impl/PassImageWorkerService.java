package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.model.WhatsAppCampaignDelivery;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/**
 * Dedicated, bounded image worker isolating CPU/memory-heavy Java2D/ZXing/PNG generation
 * from Tomcat REST threads and scheduler threads.
 *
 * <p>Uses key-striped locking and disk cache checks so identical pass/campaign images
 * are reused cleanly and never regenerated merely because an external API call retried.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PassImageWorkerService {

    private final PassImageService passImageService;
    private final PersonalizedPassArtworkService artworkService;
    private final WorkerMetricsService metricsService;

    @Qualifier("imageWorkerExecutor")
    private final ThreadPoolTaskExecutor imageWorkerExecutor;

    private final ConcurrentHashMap<UUID, Object> passLocks = new ConcurrentHashMap<>();

    public byte[] getOrPrepareWhatsAppPassImage(UUID passId, boolean forceRegenerate) {
        if (passId == null) {
            throw new IllegalArgumentException("passId is required");
        }
        long startNs = System.nanoTime();
        if (!forceRegenerate) {
            byte[] cached = passImageService.getWhatsAppPassImage(passId);
            if (cached != null && cached.length > 0) {
                metricsService.recordImageGeneration((System.nanoTime() - startNs) / 1_000_000L, true, passId);
                return cached;
            }
        }

        return runOnBoundedImageWorker(() -> {
            Object lock = passLocks.computeIfAbsent(passId, k -> new Object());
            try {
                synchronized (lock) {
                    if (!forceRegenerate) {
                        byte[] doubleChecked = passImageService.getWhatsAppPassImage(passId);
                        if (doubleChecked != null && doubleChecked.length > 0) {
                            metricsService.recordImageGeneration((System.nanoTime() - startNs) / 1_000_000L, true, passId);
                            return doubleChecked;
                        }
                    }
                    byte[] generated = passImageService.getOrGenerateWhatsAppPassImage(passId, forceRegenerate);
                    metricsService.recordImageGeneration((System.nanoTime() - startNs) / 1_000_000L, false, passId);
                    return generated;
                }
            } finally {
                passLocks.remove(passId, lock);
            }
        });
    }

    public byte[] getOrPreparePassImage(UUID passId, boolean forceRegenerate) {
        if (passId == null) {
            throw new IllegalArgumentException("passId is required");
        }
        long startNs = System.nanoTime();
        if (!forceRegenerate) {
            byte[] cached = passImageService.getPassImage(passId);
            if (cached != null && cached.length > 0) {
                metricsService.recordImageGeneration((System.nanoTime() - startNs) / 1_000_000L, true, passId);
                return cached;
            }
        }

        return runOnBoundedImageWorker(() -> {
            Object lock = passLocks.computeIfAbsent(passId, k -> new Object());
            try {
                synchronized (lock) {
                    if (!forceRegenerate) {
                        byte[] doubleChecked = passImageService.getPassImage(passId);
                        if (doubleChecked != null && doubleChecked.length > 0) {
                            metricsService.recordImageGeneration((System.nanoTime() - startNs) / 1_000_000L, true, passId);
                            return doubleChecked;
                        }
                    }
                    byte[] generated = passImageService.getOrGeneratePassImage(passId, forceRegenerate);
                    metricsService.recordImageGeneration((System.nanoTime() - startNs) / 1_000_000L, false, passId);
                    return generated;
                }
            } finally {
                passLocks.remove(passId, lock);
            }
        });
    }

    public byte[] loadOrReadExistingArtifact(String artifactPath, UUID passId) {
        if (artifactPath == null || artifactPath.isBlank()) {
            return null;
        }
        long startNs = System.nanoTime();
        byte[] bytes = artworkService.loadOrReadExistingArtifact(artifactPath);
        if (bytes != null && bytes.length > 0) {
            metricsService.recordImageGeneration((System.nanoTime() - startNs) / 1_000_000L, true, passId);
        }
        return bytes;
    }

    public PersonalizedPassArtworkService.GeneratedArtifact prepareCampaignArtwork(
            WhatsAppCampaignDelivery d, String artworkType) {
        if (d == null) return null;
        long startNs = System.nanoTime();

        if ("ITINERARY_STATIC".equalsIgnoreCase(artworkType)
                || d.getCampaignType() == WhatsAppCampaignType.ITINERARY) {
            metricsService.recordImageGeneration((System.nanoTime() - startNs) / 1_000_000L, true, d.getPassId());
            return artworkService.loadStaticItineraryArtwork();
        }

        return runOnBoundedImageWorker(() -> {
            UUID passId = d.getPassId();
            PersonalizedPassArtworkService.GeneratedArtifact result = null;
            if ("MIDNIGHT_REMINDER".equalsIgnoreCase(artworkType)
                    || d.getCampaignType() == WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER) {
                result = passId != null ? artworkService.generatePersonalizedMidnightReminder(passId, d.getId()) : null;
            } else if ("GATE_REMINDER".equalsIgnoreCase(artworkType)
                    || d.getCampaignType() == WhatsAppCampaignType.GATE_OPEN_REMINDER) {
                result = passId != null ? artworkService.generatePersonalizedEntryPassReminder(passId, d.getId()) : null;
            }
            metricsService.recordImageGeneration((System.nanoTime() - startNs) / 1_000_000L, false, passId);
            return result;
        });
    }

    private <T> T runOnBoundedImageWorker(Supplier<T> task) {
        String threadName = Thread.currentThread().getName();
        if (threadName.startsWith("img-worker-")) {
            return task.get();
        }
        try {
            return CompletableFuture.supplyAsync(task, imageWorkerExecutor).get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Image worker interrupted", ie);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException("Image worker execution failed: " + (cause != null ? cause.getMessage() : ee.getMessage()), cause);
        }
    }
}

