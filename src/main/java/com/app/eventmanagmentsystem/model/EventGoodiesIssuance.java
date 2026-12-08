package com.app.eventmanagmentsystem.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.UuidGenerator;

import java.time.Instant;
import java.util.UUID;

/**
 * Event-level record enforcing strictly one goodies issuance per attendee per event,
 * across all event days and all passes owned by the attendee in that event.
 */
@Entity
@Table(name = "event_goodies_issuances", indexes = {
        @Index(name = "idx_egy_event", columnList = "event_id"),
        @Index(name = "idx_egy_source_checkin", columnList = "source_checkin_id")
}, uniqueConstraints = {
        @UniqueConstraint(name = "uq_egy_attendee_event", columnNames = {"attendee_id", "event_id"})
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class EventGoodiesIssuance {

    @Id
    @UuidGenerator(style = UuidGenerator.Style.RANDOM)
    @Column(name = "id", updatable = false, nullable = false, columnDefinition = "BINARY(16)")
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "attendee_id", nullable = false, updatable = false)
    private Attendee attendee;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "event_id", nullable = false, updatable = false)
    private Event event;

    @Column(name = "pass_id", columnDefinition = "BINARY(16)")
    private UUID passId;

    @Column(name = "source_checkin_id", columnDefinition = "BINARY(16)")
    private UUID sourceCheckinId;

    @Column(name = "goodies_provided", nullable = false)
    @Builder.Default
    private boolean goodiesProvided = true;

    @Column(name = "provided_at", nullable = false)
    private Instant providedAt;

    @Column(name = "provided_by_id", length = 36)
    private String providedById;

    @Column(name = "provided_by_name", length = 150)
    private String providedByName;

    @Column(name = "created_at", nullable = false, updatable = false)
    @Builder.Default
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at")
    private Instant updatedAt;
}
