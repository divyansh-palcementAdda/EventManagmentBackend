package com.app.eventmanagmentsystem.payload.checkin;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Getter;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Getter
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BatchSyncCheckInResponse {
    private final UUID eventId;
    private final Instant processedAt;
    private final int totalReceived;
    private final int confirmedCount;
    private final int replayedCount;
    private final int conflictCount;
    private final int failedCount;
    private final List<SyncOperationResult> results;

    @Getter
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class SyncOperationResult {
        private final String operationId;
        private final String idempotencyKey;
        private final UUID passId;
        private final UUID eventDayId;
        private final String status; // CONFIRMED, REPLAYED, CONFLICT_ALREADY_CHECKED_IN, CONFLICT_REVOKED, CONFLICT_NOT_ACTIVATED, CONFLICT_INVALID_DAY, CONFLICT_EVENT_MISMATCH, IDEMPOTENCY_MISMATCH, INVALID_PASS, FAILED_RETRYABLE
        private final String errorCode;
        private final String message;
        private final CheckInResponse checkIn;
        private final Instant existingCheckedInAt;
        private final String existingCheckedInByName;
        private final Boolean existingGoodiesProvided;
    }
}
