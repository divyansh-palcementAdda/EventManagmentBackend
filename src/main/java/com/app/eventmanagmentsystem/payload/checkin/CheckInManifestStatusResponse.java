package com.app.eventmanagmentsystem.payload.checkin;

import lombok.Builder;
import lombok.Getter;

import java.time.Instant;
import java.util.UUID;

@Getter
@Builder
public class CheckInManifestStatusResponse {
    private final UUID eventId;
    private final String manifestVersion;
    private final long totalPasses;
    private final long totalCheckedIn;
    private final Instant latestPassUpdatedAt;
    private final Instant latestCheckInAt;
    private final Instant serverTime;
}
