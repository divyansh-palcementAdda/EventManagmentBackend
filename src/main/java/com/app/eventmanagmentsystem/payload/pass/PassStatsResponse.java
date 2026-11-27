package com.app.eventmanagmentsystem.payload.pass;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Getter
@Builder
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
    private final Map<String, CategoryStats> categoryStats;
    private final List<CategoryStats> categories;

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CategoryStats {
        private UUID categoryId;
        private String categoryCode;
        private String categoryName;
        private long total;
        private long activated;
        private long available;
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

