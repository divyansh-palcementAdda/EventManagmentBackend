package com.app.eventmanagmentsystem.payload.checkin;

import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Getter
@Setter
public class CheckInRequest {

    /** Canonical QR payload, pass number, unique code, or token. Optional when passId is supplied. */
    private String rawToken;

    /** Direct pass UUID for lightweight confirmation and offline sync. */
    private UUID passId;

    @NotNull
    private UUID eventId;

    /** Optional explicit event day UUID for multi-day check-in. If omitted, resolves automatically. */
    private UUID eventDayId;

    /** Optional client request ID for correlation tracing. */
    private String requestId;

    /** Stable UUID for idempotent check-in retries and offline synchronization. */
    private String idempotencyKey;

    /** Authorized client device identifier. */
    private String deviceId;

    /** Client offline operation UUID. */
    private String operationId;

    /** Informational device scan timestamp (never trusted as authoritative server time). */
    private Instant scannedAt;

    /**
     * Optional indicator whether attendee goodies / event kit was distributed at check-in.
     * Defaults to false if omitted or null.
     */
    private Boolean goodiesProvided = false;
}
