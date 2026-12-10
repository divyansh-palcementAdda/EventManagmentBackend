package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.model.Attendee;
import com.app.eventmanagmentsystem.model.Event;
import com.app.eventmanagmentsystem.model.EventDay;
import com.app.eventmanagmentsystem.model.EventPass;
import com.app.eventmanagmentsystem.model.enums.EventStatus;
import com.app.eventmanagmentsystem.model.enums.PassStatus;
import com.app.eventmanagmentsystem.model.enums.RegistrationStatus;
import com.app.eventmanagmentsystem.repository.EventDayRepository;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.app.eventmanagmentsystem.util.PassDateFormatter;
import lombok.Builder;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Resolves authoritative per-attendee / per-pass event-day eligibility directly
 * from the pass validity model ({@code EventPass.validDays} + {@code EventDay}),
 * computes remaining eligible days, next fallback day, and user-facing eligible date strings.
 */
@Service
@RequiredArgsConstructor
public class EventEligibilityService {

    public static final String DEFAULT_EVENT_TIMEZONE = "Asia/Kolkata";

    private final EventDayRepository eventDayRepository;

    @Getter
    @Builder
    public static class EligibilitySummary {
        private final boolean eligible;
        private final String ineligibilityReason;
        private final List<EventDay> allEventDays;
        private final List<EventDay> eligibleDays;
        private final EventDay firstEligibleDay;
        private final String formattedEligibleDates;
        private final String formattedMobile;
        private final ZoneId eventZone;
    }

    public EligibilitySummary evaluatePassEligibility(EventPass pass) {
        return evaluatePassEligibility(pass, null);
    }

    public EligibilitySummary evaluatePassEligibility(EventPass pass, List<EventDay> preloadedEventDays) {
        if (pass == null) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Pass not found").build();
        }
        Event event = pass.getEvent();
        if (event == null) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Pass has no event").build();
        }
        if (event.getStatus() == EventStatus.CANCELLED) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Event is cancelled").build();
        }
        if (pass.getStatus() == PassStatus.REVOKED) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Pass is REVOKED").build();
        }
        if (pass.getStatus() != PassStatus.ACTIVATED) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Pass is not ACTIVATED (" + pass.getStatus() + ")").build();
        }
        Attendee attendee = pass.getAttendee();
        if (attendee == null) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Pass has no attendee assigned").build();
        }
        if (attendee.getRegistrationStatus() == RegistrationStatus.CANCELLED) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Attendee registration is CANCELLED").build();
        }
        String rawMobile = attendee.getMobileNumber();
        String digits = rawMobile != null ? rawMobile.replaceAll("[^0-9]", "") : "";
        if (digits.length() < 10) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Attendee has no valid WhatsApp mobile number").build();
        }

        List<EventDay> allEventDays = preloadedEventDays != null
                ? preloadedEventDays
                : eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());

        List<EventDay> eligibleDays = resolveEligibleDays(pass, allEventDays);
        if (eligibleDays.isEmpty()) {
            return EligibilitySummary.builder()
                    .eligible(false)
                    .ineligibilityReason("No eligible event days configured or matched for pass")
                    .allEventDays(allEventDays)
                    .eligibleDays(Collections.emptyList())
                    .build();
        }

        String formattedDates = formatEligibleDates(eligibleDays, allEventDays);
        ZoneId zone = resolveEventZone(event, null);

        return EligibilitySummary.builder()
                .eligible(true)
                .allEventDays(allEventDays)
                .eligibleDays(eligibleDays)
                .firstEligibleDay(eligibleDays.get(0))
                .formattedEligibleDates(formattedDates)
                .formattedMobile(BotsenseApiClient.formatPhoneNumber(rawMobile))
                .eventZone(zone)
                .build();
    }

    /**
     * Evaluates eligibility directly from lightweight batch-loaded columns without requiring
     * lazy JPA entity traversal (zero N+1 queries). Preserves exact day-validity & December 11/12 formatting.
     */
    public EligibilitySummary evaluatePassProjectionEligibility(
            Event event,
            RegistrationStatus registrationStatus,
            String rawMobile,
            Set<UUID> validDayIdsForPass,
            List<EventDay> allEventDays) {
        if (event == null || event.getStatus() == EventStatus.CANCELLED) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Event missing or cancelled").build();
        }
        if (registrationStatus == RegistrationStatus.CANCELLED) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Attendee registration is CANCELLED").build();
        }
        String digits = rawMobile != null ? rawMobile.replaceAll("[^0-9]", "") : "";
        if (digits.length() < 10) {
            return EligibilitySummary.builder().eligible(false).ineligibilityReason("Attendee has no valid WhatsApp mobile number").build();
        }
        if (allEventDays == null || allEventDays.isEmpty()) {
            return EligibilitySummary.builder()
                    .eligible(false)
                    .ineligibilityReason("No eligible event days configured or matched for pass")
                    .allEventDays(Collections.emptyList())
                    .eligibleDays(Collections.emptyList())
                    .build();
        }

        List<EventDay> eligibleDays;
        if (validDayIdsForPass == null || validDayIdsForPass.isEmpty()) {
            eligibleDays = new ArrayList<>(allEventDays);
        } else {
            eligibleDays = allEventDays.stream()
                    .filter(d -> validDayIdsForPass.contains(d.getId()))
                    .collect(Collectors.toList());
        }
        eligibleDays.sort(Comparator.comparing(EventDay::getEventDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingInt(EventDay::getDayNumber));

        if (eligibleDays.isEmpty()) {
            return EligibilitySummary.builder()
                    .eligible(false)
                    .ineligibilityReason("No eligible event days configured or matched for pass")
                    .allEventDays(allEventDays)
                    .eligibleDays(Collections.emptyList())
                    .build();
        }

        return EligibilitySummary.builder()
                .eligible(true)
                .allEventDays(allEventDays)
                .eligibleDays(eligibleDays)
                .firstEligibleDay(eligibleDays.get(0))
                .formattedEligibleDates(formatEligibleDates(eligibleDays, allEventDays))
                .formattedMobile(BotsenseApiClient.formatPhoneNumber(rawMobile))
                .eventZone(resolveEventZone(event, null))
                .build();
    }

    /**
     * Empty {@code pass.getValidDays()} explicitly means the pass is valid for ALL event days.
     */
    public List<EventDay> resolveEligibleDays(EventPass pass, List<EventDay> allEventDays) {
        if (pass == null || allEventDays == null || allEventDays.isEmpty()) {
            return Collections.emptyList();
        }
        Set<EventDay> validSet = pass.getValidDays();
        List<EventDay> matched;
        if (validSet == null || validSet.isEmpty()) {
            matched = new ArrayList<>(allEventDays);
        } else {
            Set<UUID> validIds = validSet.stream().map(EventDay::getId).collect(Collectors.toSet());
            matched = allEventDays.stream()
                    .filter(d -> validIds.contains(d.getId()))
                    .collect(Collectors.toList());
        }
        matched.sort(Comparator.comparing(EventDay::getEventDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingInt(EventDay::getDayNumber));
        return matched;
    }

    public Optional<EventDay> findNextEligibleDayAfter(List<EventDay> eligibleDays, LocalDate currentTargetDate) {
        if (eligibleDays == null || eligibleDays.isEmpty()) {
            return Optional.empty();
        }
        if (currentTargetDate == null) {
            return Optional.of(eligibleDays.get(0));
        }
        return eligibleDays.stream()
                .filter(d -> d.getEventDate() != null && d.getEventDate().isAfter(currentTargetDate))
                .findFirst();
    }

    public int calculateRemainingEligibleDays(List<EventDay> eligibleDays, LocalDate onOrAfterDate) {
        if (eligibleDays == null || eligibleDays.isEmpty()) {
            return 0;
        }
        if (onOrAfterDate == null) {
            return eligibleDays.size();
        }
        long count = eligibleDays.stream()
                .filter(d -> d.getEventDate() != null && !d.getEventDate().isBefore(onOrAfterDate))
                .count();
        return (int) Math.max(0, count);
    }

    /**
     * Produces reminder date copy per specification:
     * - Multi-day event, pass valid only on one day -> "Only 11th December" / "Only 12th December"
     * - Multiple eligible days -> "11th & 12th December" (or "11th, 12th & 13th December")
     */
    public String formatEligibleDates(List<EventDay> eligibleDays, List<EventDay> allEventDays) {
        if (eligibleDays == null || eligibleDays.isEmpty()) {
            return PassDateFormatter.DEFAULT_RCF_DATE;
        }
        List<LocalDate> sortedDates = eligibleDays.stream()
                .map(EventDay::getEventDate)
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .collect(Collectors.toList());
        if (sortedDates.isEmpty()) {
            return PassDateFormatter.DEFAULT_RCF_DATE;
        }
        if (sortedDates.size() == 1) {
            LocalDate d = sortedDates.get(0);
            String formatted = PassDateFormatter.formatOrdinal(d.getDayOfMonth()) + " " + PassDateFormatter.formatMonth(d);
            boolean isSubsetOfMultiDayEvent = allEventDays != null && allEventDays.size() > 1;
            return isSubsetOfMultiDayEvent ? ("Only " + formatted) : formatted;
        }

        boolean sameMonth = sortedDates.stream().map(LocalDate::getMonthValue).distinct().count() == 1
                && sortedDates.stream().map(LocalDate::getYear).distinct().count() == 1;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sortedDates.size(); i++) {
            if (i > 0) {
                sb.append(i == sortedDates.size() - 1 ? " & " : ", ");
            }
            LocalDate d = sortedDates.get(i);
            sb.append(PassDateFormatter.formatOrdinal(d.getDayOfMonth()));
            if (!sameMonth) {
                sb.append(" ").append(PassDateFormatter.formatMonth(d));
            }
        }
        if (sameMonth) {
            sb.append(" ").append(PassDateFormatter.formatMonth(sortedDates.get(0)));
        }
        return sb.toString();
    }

    public ZoneId resolveEventZone(Event event, String scheduleTimezoneOverride) {
        List<String> candidates = new ArrayList<>();
        if (scheduleTimezoneOverride != null && !scheduleTimezoneOverride.isBlank()) {
            candidates.add(scheduleTimezoneOverride.trim());
        }
        if (event != null && event.getTimezone() != null && !event.getTimezone().isBlank()
                && !"UTC".equalsIgnoreCase(event.getTimezone().trim())) {
            candidates.add(event.getTimezone().trim());
        }
        candidates.add(DEFAULT_EVENT_TIMEZONE);

        for (String tz : candidates) {
            try {
                return ZoneId.of(tz);
            } catch (Exception ignored) {
            }
        }
        return ZoneId.of(DEFAULT_EVENT_TIMEZONE);
    }

    public Instant computeScheduledInstant(LocalDate eventDate, LocalTime localTime, ZoneId zone) {
        return ZonedDateTime.of(eventDate, localTime, zone).toInstant();
    }
}
