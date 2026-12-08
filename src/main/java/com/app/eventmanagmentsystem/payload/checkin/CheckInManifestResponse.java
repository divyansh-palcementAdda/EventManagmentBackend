package com.app.eventmanagmentsystem.payload.checkin;

import com.app.eventmanagmentsystem.payload.event.EventDayResponse;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Getter;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Getter
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CheckInManifestResponse {
    private final String manifestVersion;
    private final Instant generatedAt;
    private final Instant expiresAt;
    private final long maxOfflineAgeSeconds;
    private final UUID eventId;
    private final String eventCode;
    private final String eventName;
    private final String eventStatus;
    private final String checkInPolicy;
    private final String timezone;
    private final String venue;
    private final List<EventDayResponse> eventDays;
    private final int page;
    private final int size;
    private final long totalPasses;
    private final int totalPages;
    private final boolean hasMore;
    private final boolean incremental;
    private final List<ManifestPassItem> passes;

    @Getter
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ManifestPassItem {
        private final UUID passId;
        private final String passNumber;
        private final String uniqueCode;
        private final String tokenHash;
        private final String category;
        private final String status; // NOT_ACTIVATED, ACTIVATED, REVOKED
        private final boolean qrRequired;
        private final List<UUID> validDayIds;
        private final List<UUID> checkedInDayIds;
        private final List<UUID> goodiesProvidedDayIds;
        private final Boolean goodiesAlreadyProvidedForAttendee;
        private final Instant attendeeGoodiesProvidedAt;
        private final String attendeeGoodiesProvidedByName;
        private final Instant updatedAt;
    }
}
