package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.model.WhatsAppEventSchedule;
import com.app.eventmanagmentsystem.model.WhatsAppNotificationSettings;
import com.app.eventmanagmentsystem.repository.WhatsAppEventScheduleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Dynamic, event-day-eligibility-aware scheduler.
 * Periodically inspects enabled event campaign schedules and enqueues due/upcoming
 * recipient deliveries anchored on each attendee's first eligible {@code EventDay}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppCampaignScheduler {

    private final WhatsAppSettingsService settingsService;
    private final WhatsAppEventScheduleRepository scheduleRepository;
    private final WhatsAppCampaignService campaignService;

    @Scheduled(fixedDelayString = "${app.whatsapp.campaign.schedule-poll-delay-ms:60000}",
               initialDelayString = "${app.whatsapp.campaign.schedule-initial-delay-ms:30000}")
    public void scanEnabledEventSchedules() {
        WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();
        if (!settings.isIntegrationEnabled()) {
            return;
        }

        List<WhatsAppEventSchedule> enabledSchedules = scheduleRepository.findByEnabledTrue();
        for (WhatsAppEventSchedule schedule : enabledSchedules) {
            try {
                campaignService.scheduleAutomatedCampaign(schedule.getId());
            } catch (Exception e) {
                log.error("Error evaluating automated WhatsApp schedule {} (event={}, type={}): {}",
                        schedule.getId(),
                        schedule.getEvent() != null ? schedule.getEvent().getId() : null,
                        schedule.getCampaignType(),
                        e.getMessage());
            }
        }
    }
}
