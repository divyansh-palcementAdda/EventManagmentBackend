package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.EventGoodiesIssuance;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public interface EventGoodiesRepository extends JpaRepository<EventGoodiesIssuance, UUID> {

    Optional<EventGoodiesIssuance> findByAttendeeIdAndEventId(UUID attendeeId, UUID eventId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT g FROM EventGoodiesIssuance g WHERE g.attendee.id = :attendeeId AND g.event.id = :eventId")
    Optional<EventGoodiesIssuance> findByAttendeeIdAndEventIdForUpdate(
            @Param("attendeeId") UUID attendeeId,
            @Param("eventId") UUID eventId);

    boolean existsByAttendeeIdAndEventIdAndGoodiesProvidedTrue(UUID attendeeId, UUID eventId);

    @Query("SELECT COUNT(DISTINCT g.attendee.id) FROM EventGoodiesIssuance g WHERE g.event.id = :eventId AND g.goodiesProvided = true")
    long countUniqueAttendeesWithGoodiesByEventId(@Param("eventId") UUID eventId);

    @Query("SELECT g FROM EventGoodiesIssuance g JOIN FETCH g.attendee WHERE g.event.id = :eventId AND g.goodiesProvided = true ORDER BY g.providedAt DESC")
    List<EventGoodiesIssuance> findAllProvidedWithAttendeeByEventId(@Param("eventId") UUID eventId);

    @Query("SELECT DISTINCT g.attendee.id FROM EventGoodiesIssuance g WHERE g.event.id = :eventId AND g.goodiesProvided = true AND g.attendee.id IN :attendeeIds")
    Set<UUID> findGoodiesProvidedAttendeeIds(
            @Param("eventId") UUID eventId,
            @Param("attendeeIds") Collection<UUID> attendeeIds);

    @Query("SELECT g FROM EventGoodiesIssuance g WHERE g.event.id = :eventId AND g.goodiesProvided = true AND g.attendee.id IN :attendeeIds")
    List<EventGoodiesIssuance> findAllProvidedByEventIdAndAttendeeIdIn(
            @Param("eventId") UUID eventId,
            @Param("attendeeIds") Collection<UUID> attendeeIds);
}
