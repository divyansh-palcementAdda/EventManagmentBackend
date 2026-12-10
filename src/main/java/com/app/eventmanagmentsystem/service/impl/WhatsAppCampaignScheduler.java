package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.model.WhatsAppCampaign;
import com.app.eventmanagmentsystem.model.WhatsAppEventSchedule;
import com.app.eventmanagmentsystem.model.WhatsAppNotificationSettings;
import com.app.eventmanagmentsystem.repository.WhatsAppCampaignRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppEventScheduleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Lightweight, non-blocking scheduler trigger.
 * Delegates enabled event-day schedules and pending bulk expansions to the
 * single-concurrency bounded {@code campaignPlannerExecutor} protected by DB leases.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppCampaignScheduler {

    private final WhatsAppSettingsService settingsService;
    private final WhatsAppEventScheduleRepository scheduleRepository;
    private final WhatsAppCampaignRepository campaignRepository;
    private final WhatsAppCampaignService campaignService;

    @Qualifier("campaignPlannerExecutor")
    private final ThreadPoolTaskExecutor campaignPlannerExecutor;

    @Scheduled(fixedDelayString = "${app.whatsapp.campaign.schedule-poll-delay-ms:60000}",
               initialDelayString = "${app.whatsapp.campaign.schedule-initial-delay-ms:30000}")
    public void scanEnabledEventSchedules() {
        WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();
        if (!settings.isIntegrationEnabled()) {
            return;
        }

        List<CompletableFuture<Void>> futures = new ArrayList<>();
        List<WhatsAppEventSchedule> enabledSchedules = scheduleRepository.findByEnabledTrue();
        for (WhatsAppEventSchedule schedule : enabledSchedules) {
            futures.add(CompletableFuture.runAsync(() -> {
                try {
                    campaignService.scheduleAutomatedCampaign(schedule.getId());
                } catch (Exception e) {
                    log.error("Error evaluating automated WhatsApp schedule {} (event={}, type={}): {}",
                            schedule.getId(),
                            schedule.getEvent() != null ? schedule.getEvent().getId() : null,
                            schedule.getCampaignType(),
                            e.getMessage());
                }
            }, campaignPlannerExecutor));
        }

        List<WhatsAppCampaign> pendingBulk = campaignRepository.findPendingAsyncExpansionCampaigns(Instant.now());
        for (WhatsAppCampaign campaign : pendingBulk) {
            futures.add(CompletableFuture.runAsync(() -> {
                try {
                    campaignService.expandPendingBulkCampaign(campaign.getId());
                } catch (Exception e) {
                    log.error("Error expanding async bulk campaign {}: {}", campaign.getId(), e.getMessage());
                }
            }, campaignPlannerExecutor));
        }

        if (!futures.isEmpty()) {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        }
    }
}
