package com.app.eventmanagmentsystem.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;
import java.util.UUID;

/**
 * Database-backed idempotency record for check-in operations.
 * Guarantees at-most-once check-in commit per logical operation key across retries and offline sync.
 */
@Entity
@Table(name = "checkin_idempotency", indexes = {
        @Index(name = "uq_ci_idem_key", columnList = "idempotency_key", unique = true),
        @Index(name = "idx_ci_idem_event_pass", columnList = "event_id, pass_id"),
        @Index(name = "idx_ci_idem_created", columnList = "created_at")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CheckInIdempotency {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.RANDOM)
    @Column(name = "id", updatable = false, nullable = false, columnDefinition = "BINARY(16)")
    private UUID id;

    @Column(name = "idempotency_key", nullable = false, unique = true, length = 100)
    private String idempotencyKey;

    @Column(name = "event_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID eventId;

    @Column(name = "pass_id", columnDefinition = "BINARY(16)")
    private UUID passId;

    @Column(name = "event_day_id", columnDefinition = "BINARY(16)")
    private UUID eventDayId;

    @Column(name = "actor_user_id", nullable = false, columnDefinition = "BINARY(16)")
    private UUID actorUserId;

    @Column(name = "device_id", length = 120)
    private String deviceId;

    @Column(name = "request_hash", nullable = false, length = 64)
    private String requestHash;

    @Column(name = "status", nullable = false, length = 30)
    private String status; // PROCESSING, COMPLETED, CONFLICT

    @Column(name = "http_status", nullable = false)
    @Builder.Default
    private int httpStatus = 201;

    @Column(name = "response_payload", columnDefinition = "TEXT")
    private String responsePayload;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;
}
