package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.model.Attendee;
import com.app.eventmanagmentsystem.model.Event;
import com.app.eventmanagmentsystem.model.EventPass;
import com.app.eventmanagmentsystem.model.WhatsAppNotificationSettings;
import com.app.eventmanagmentsystem.model.enums.EventStatus;
import com.app.eventmanagmentsystem.model.enums.PassStatus;
import com.app.eventmanagmentsystem.model.enums.RegistrationStatus;
import com.app.eventmanagmentsystem.repository.EventPassRepository;
import com.app.eventmanagmentsystem.repository.EventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class EventReminderScheduler {

    private static final int BATCH_SIZE = 200;

    private final WhatsAppSettingsService settingsService;
    private final WhatsAppNotificationService notificationService;
    private final EventRepository eventRepository;
    private final EventPassRepository passRepository;
    private final TransactionTemplate transactionTemplate;

    /**
     * Bounded, keyset-paginated reminder scanner.
     * Avoids loading all events/passes into memory or holding a single long transaction.
     */
    @Scheduled(cron = "0 0 * * * *")
    public void scanAndEnqueueReminders() {
        WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();
        if (!settings.isIntegrationEnabled() || !settings.isEventReminderEnabled()) {
            return;
        }

        Instant now = Instant.now();
        Instant windowEnd = now.plus(Duration.ofHours(settings.getReminderLeadHours()));

        List<Event> upcomingEvents = eventRepository.findUpcomingEventsInWindow(
                EventStatus.PUBLISHED, now, windowEnd, PageRequest.of(0, 50));

        for (Event event : upcomingEvents) {
            long daysRemaining = Math.max(1, Duration.between(now, event.getStartsAt()).toDays());
            Long cursorSeq = null;
            UUID cursorPassId = null;

            while (true) {
                final Long afterSeq = cursorSeq;
                final UUID afterId = cursorPassId;
                List<Object[]> batch = transactionTemplate.execute(tx ->
                        passRepository.findEligibilityBatchAfterSequence(
                                event.getId(), PassStatus.ACTIVATED, afterSeq, afterId, PageRequest.of(0, BATCH_SIZE)));
                if (batch == null || batch.isEmpty()) {
                    break;
                }

                for (Object[] row : batch) {
                    UUID passId = (UUID) row[0];
                    long seqNum = row[1] != null ? ((Number) row[1]).longValue() : -1L;
                    String passNum = (String) row[2];
                    UUID attendeeId = (UUID) row[3];
                    String fullName = (String) row[4];
                    String mobile = (String) row[5];
                    RegistrationStatus regStatus = (RegistrationStatus) row[6];

                    cursorSeq = seqNum;
                    cursorPassId = passId;

                    if (regStatus == RegistrationStatus.CANCELLED || mobile == null || mobile.isBlank()) {
                        continue;
                    }

                    EventPass lightPass = new EventPass();
                    lightPass.setId(passId);
                    lightPass.setPassNumber(passNum);

                    Attendee lightAttendee = new Attendee();
                    lightAttendee.setId(attendeeId);
                    lightAttendee.setFullName(fullName);
                    lightAttendee.setMobileNumber(mobile);

                    notificationService.enqueueEventReminder(event, lightAttendee, lightPass, (int) daysRemaining);
                }

                if (batch.size() < BATCH_SIZE) {
                    break;
                }
            }
        }
    }
}
