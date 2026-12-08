package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.Attendee;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface AttendeeRepository extends JpaRepository<Attendee, UUID>, JpaSpecificationExecutor<Attendee> {

    Page<Attendee> findByEventId(UUID eventId, Pageable pageable);

    @Query("SELECT COUNT(a) > 0 FROM Attendee a WHERE a.event.id = :eventId AND a.normalizedMobileNumber = :normalizedMobileNumber")
    boolean existsByEventIdAndNormalizedMobileNumber(@Param("eventId") UUID eventId, @Param("normalizedMobileNumber") String normalizedMobileNumber);

    Optional<Attendee> findByEventIdAndNormalizedMobileNumber(UUID eventId, String normalizedMobileNumber);

    @Query("SELECT COUNT(a) > 0 FROM Attendee a WHERE a.event.id = :eventId AND a.normalizedMobileNumber = :normalizedMobileNumber AND a.id <> :excludeId")
    boolean existsByEventIdAndNormalizedMobileNumberAndIdNot(@Param("eventId") UUID eventId, @Param("normalizedMobileNumber") String normalizedMobileNumber, @Param("excludeId") UUID excludeId);

    @Query("SELECT COUNT(a) > 0 FROM Attendee a WHERE a.event.id = :eventId AND LOWER(a.email) = LOWER(:email)")
    boolean existsByEventAndEmail(@Param("eventId") UUID eventId, @Param("email") String email);

    Optional<Attendee> findByEventIdAndEmail(UUID eventId, String email);

    default Optional<Attendee> findByEventIdAndEmailIgnoreCase(UUID eventId, String email) {
        return findByEventIdAndEmail(eventId, email != null ? email.toLowerCase().trim() : null);
    }

    @Query("SELECT COUNT(a) FROM Attendee a WHERE a.event.id = :eventId")
    long countByEventId(@Param("eventId") UUID eventId);

    @Query("SELECT COUNT(a) FROM Attendee a WHERE a.event.id = :eventId AND a.registrationStatus = 'CONFIRMED'")
    long countConfirmedByEventId(@Param("eventId") UUID eventId);

    @Query("SELECT COUNT(a) FROM Attendee a WHERE a.event.id = :eventId AND a.registrationStatus = 'CANCELLED'")
    long countCancelledByEventId(@Param("eventId") UUID eventId);

    @Query("SELECT COUNT(a) FROM Attendee a WHERE a.registrationStatus = 'CONFIRMED'")
    long countConfirmed();

    @Query("SELECT COUNT(a) FROM Attendee a WHERE a.registrationStatus = 'CANCELLED'")
    long countCancelled();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM Attendee a WHERE a.id = :id")
    Optional<Attendee> findByIdForUpdate(@Param("id") UUID id);
}
