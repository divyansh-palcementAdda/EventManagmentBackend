package com.app.eventmanagmentsystem.payload.pass;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Getter
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PassStatsResponse {
    private final UUID eventId;
    private final String eventCode;
    private final String eventName;
    private final long totalPasses;
    private final long activatedPasses;
    private final long availablePasses;
    private final long revokedPasses;
    private final long checkedInCount;
    private final long goodiesProvidedCount;
    private final long goodiesNotProvidedCount;
    private final long totalUniqueAttendeesCheckedIn;
    private final long uniqueAttendeesWithGoodies;
    private final long uniqueAttendeesWithoutGoodies;
    private final Map<String, CategoryStats> categoryStats;
    private final List<CategoryStats> categories;
    private final List<EventDayStats> dayStats;
    private final List<DayCombinationStats> dayCombinationStats;

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CategoryStats {
        private UUID categoryId;
        private String categoryCode;
        private String categoryName;
        private long total;
        private long activated;
        private long available;
        private long revoked;
        private List<CategoryDayCombinationStats> dayCombinations;

        public long getTotalPasses() {
            return total;
        }

        public long getAvailablePasses() {
            return available;
        }

        public long getActivatedPasses() {
            return activated;
        }

        public long getRevokedPasses() {
            return revoked;
        }
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class EventDayStats {
        private UUID dayId;
        private int dayNumber;
        private LocalDate eventDate;
        private String formattedDate;
        private String label;
        private long total;
        private long available;
        private long activated;
        private long revoked;
        private long checkedInCount;
        private List<CategoryStats> categories;

        public long getTotalPasses() {
            return total;
        }

        public long getAvailablePasses() {
            return available;
        }

        public long getActivatedPasses() {
            return activated;
        }

        public long getRevokedPasses() {
            return revoked;
        }
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class DayCombinationStats {
        private String combinationKey;
        private String label;
        private String dateLabel;
        private List<UUID> dayIds;
        private List<Integer> dayNumbers;
        private List<LocalDate> eventDates;
        private int dayCount;
        private boolean allDays;
        private long total;
        private long available;
        private long activated;
        private long revoked;
        private List<CategoryStats> categories;

        public long getTotalPasses() {
            return total;
        }

        public long getAvailablePasses() {
            return available;
        }

        public long getActivatedPasses() {
            return activated;
        }

        public long getRevokedPasses() {
            return revoked;
        }
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CategoryDayCombinationStats {
        private String combinationKey;
        private String label;
        private String dateLabel;
        private List<UUID> dayIds;
        private List<Integer> dayNumbers;
        private List<LocalDate> eventDates;
        private int dayCount;
        private boolean allDays;
        private long total;
        private long available;
        private long activated;
        private long revoked;

        public long getTotalPasses() {
            return total;
        }

        public long getAvailablePasses() {
            return available;
        }

        public long getActivatedPasses() {
            return activated;
        }

        public long getRevokedPasses() {
            return revoked;
        }
    }
}

