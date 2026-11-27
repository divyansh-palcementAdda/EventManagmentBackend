package com.app.eventmanagmentsystem.util;

import com.app.eventmanagmentsystem.model.Event;
import com.app.eventmanagmentsystem.model.EventDay;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Utility to format pass eligibility dates cleanly for user-facing notifications
 * such as Meta-approved WhatsApp template rcf_activation_01 variable {{1}}.
 */
public final class PassDateFormatter {

    public static final String DEFAULT_RCF_DATE = "14th – 16th November, 2026";

    private PassDateFormatter() {}

    /**
     * Formats pass eligibility dates based on the pass's valid days, or falls back to
     * event days / event start & end times.
     */
    public static String formatEligibilityDate(Set<EventDay> validDays, Event event, List<EventDay> eventDaysFallback) {
        List<LocalDate> sortedDates = extractSortedDates(validDays);

        if (sortedDates.isEmpty() && eventDaysFallback != null && !eventDaysFallback.isEmpty()) {
            sortedDates = extractSortedDates(eventDaysFallback);
        }

        if (sortedDates.isEmpty() && event != null) {
            sortedDates = extractDatesFromEvent(event);
        }

        if (sortedDates.isEmpty()) {
            return DEFAULT_RCF_DATE;
        }

        return formatDates(sortedDates);
    }

    public static List<LocalDate> extractSortedDates(Collection<EventDay> days) {
        if (days == null || days.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            return days.stream()
                    .map(EventDay::getEventDate)
                    .filter(Objects::nonNull)
                    .distinct()
                    .sorted()
                    .collect(Collectors.toList());
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private static List<LocalDate> extractDatesFromEvent(Event event) {
        if (event == null || event.getStartsAt() == null) {
            return Collections.emptyList();
        }
        ZoneId zone;
        try {
            zone = event.getTimezone() != null && !event.getTimezone().isBlank()
                    ? ZoneId.of(event.getTimezone())
                    : ZoneId.of("Asia/Kolkata");
        } catch (Exception e) {
            zone = ZoneId.of("Asia/Kolkata");
        }

        LocalDate start = event.getStartsAt().atZone(zone).toLocalDate();
        if (event.getEndsAt() == null) {
            return List.of(start);
        }

        LocalDate end = event.getEndsAt().atZone(zone).toLocalDate();
        if (start.isEqual(end)) {
            return List.of(start);
        }

        List<LocalDate> dates = new ArrayList<>();
        LocalDate curr = start;
        while (!curr.isAfter(end) && dates.size() < 31) {
            dates.add(curr);
            curr = curr.plusDays(1);
        }
        return dates;
    }

    public static String formatDates(List<LocalDate> sortedDates) {
        if (sortedDates == null || sortedDates.isEmpty()) {
            return DEFAULT_RCF_DATE;
        }

        if (sortedDates.size() == 1) {
            LocalDate d = sortedDates.get(0);
            return formatOrdinal(d.getDayOfMonth()) + " " + formatMonth(d) + ", " + d.getYear();
        }

        LocalDate first = sortedDates.get(0);
        LocalDate last = sortedDates.get(sortedDates.size() - 1);

        boolean consecutive = isConsecutive(sortedDates);
        boolean sameMonth = allSameMonth(sortedDates);
        boolean sameYear = allSameYear(sortedDates);

        if (consecutive) {
            if (sameMonth && sameYear) {
                return String.format("%s – %s %s, %d",
                        formatOrdinal(first.getDayOfMonth()),
                        formatOrdinal(last.getDayOfMonth()),
                        formatMonth(first),
                        first.getYear());
            } else if (sameYear) {
                return String.format("%s %s – %s %s, %d",
                        formatOrdinal(first.getDayOfMonth()),
                        formatMonth(first),
                        formatOrdinal(last.getDayOfMonth()),
                        formatMonth(last),
                        first.getYear());
            } else {
                return String.format("%s %s, %d – %s %s, %d",
                        formatOrdinal(first.getDayOfMonth()),
                        formatMonth(first),
                        first.getYear(),
                        formatOrdinal(last.getDayOfMonth()),
                        formatMonth(last),
                        last.getYear());
            }
        } else {
            // Non-consecutive dates
            if (sameMonth && sameYear) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < sortedDates.size(); i++) {
                    if (i > 0) {
                        if (i == sortedDates.size() - 1) {
                            sb.append(" & ");
                        } else {
                            sb.append(", ");
                        }
                    }
                    sb.append(formatOrdinal(sortedDates.get(i).getDayOfMonth()));
                }
                sb.append(" ").append(formatMonth(first)).append(", ").append(first.getYear());
                return sb.toString();
            } else {
                // Non-consecutive across months
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < sortedDates.size(); i++) {
                    if (i > 0) {
                        if (i == sortedDates.size() - 1) {
                            sb.append(" & ");
                        } else {
                            sb.append(", ");
                        }
                    }
                    LocalDate d = sortedDates.get(i);
                    sb.append(formatOrdinal(d.getDayOfMonth())).append(" ").append(formatMonth(d));
                }
                sb.append(", ").append(last.getYear());
                return sb.toString();
            }
        }
    }

    private static boolean isConsecutive(List<LocalDate> dates) {
        for (int i = 0; i < dates.size() - 1; i++) {
            if (!dates.get(i).plusDays(1).isEqual(dates.get(i + 1))) {
                return false;
            }
        }
        return true;
    }

    private static boolean allSameMonth(List<LocalDate> dates) {
        int m = dates.get(0).getMonthValue();
        for (LocalDate d : dates) {
            if (d.getMonthValue() != m) return false;
        }
        return true;
    }

    private static boolean allSameYear(List<LocalDate> dates) {
        int y = dates.get(0).getYear();
        for (LocalDate d : dates) {
            if (d.getYear() != y) return false;
        }
        return true;
    }

    public static String formatOrdinal(int day) {
        if (day >= 11 && day <= 13) {
            return day + "th";
        }
        return switch (day % 10) {
            case 1 -> day + "st";
            case 2 -> day + "nd";
            case 3 -> day + "rd";
            default -> day + "th";
        };
    }

    public static String formatMonth(LocalDate date) {
        return date.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH);
    }
}
