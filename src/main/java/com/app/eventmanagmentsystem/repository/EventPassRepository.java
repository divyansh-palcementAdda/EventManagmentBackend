package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.EventPass;
import com.app.eventmanagmentsystem.model.enums.PassStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface EventPassRepository extends JpaRepository<EventPass, UUID>, JpaSpecificationExecutor<EventPass> {

    @Query("SELECT p FROM EventPass p WHERE p.tokenHash = :tokenHash")
    Optional<EventPass> findByTokenHash(@Param("tokenHash") String tokenHash);

    Optional<EventPass> findByPassNumber(String passNumber);

    /**
     * Pessimistic write lock — used during activation to prevent concurrent state changes.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM EventPass p " +
           "LEFT JOIN FETCH p.event " +
           "LEFT JOIN FETCH p.passCategory " +
           "LEFT JOIN FETCH p.eventCategory ec " +
           "LEFT JOIN FETCH ec.category " +
           "WHERE p.tokenHash = :tokenHash")
    Optional<EventPass> findByTokenHashForUpdate(@Param("tokenHash") String tokenHash);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM EventPass p " +
           "LEFT JOIN FETCH p.event " +
           "LEFT JOIN FETCH p.passCategory " +
           "LEFT JOIN FETCH p.eventCategory ec " +
           "LEFT JOIN FETCH ec.category " +
           "WHERE p.passNumber = :passNumber")
    Optional<EventPass> findByPassNumberForUpdate(@Param("passNumber") String passNumber);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM EventPass p " +
           "LEFT JOIN FETCH p.event " +
           "LEFT JOIN FETCH p.passCategory " +
           "LEFT JOIN FETCH p.eventCategory ec " +
           "LEFT JOIN FETCH ec.category " +
           "WHERE p.id = :id")
    Optional<EventPass> findByIdForUpdate(@Param("id") UUID id);

    @Query("SELECT p FROM EventPass p LEFT JOIN FETCH p.event LEFT JOIN FETCH p.validDays WHERE p.id = :id")
    Optional<EventPass> findByIdWithEventAndDays(@Param("id") UUID id);

    @Query("SELECT p FROM EventPass p LEFT JOIN FETCH p.event LEFT JOIN FETCH p.attendee LEFT JOIN FETCH p.validDays WHERE p.id = :id")
    Optional<EventPass> findByIdWithEventAndDaysAndAttendee(@Param("id") UUID id);

    boolean existsByPassNumber(String passNumber);

    boolean existsByUniqueCode(String uniqueCode);

    Optional<EventPass> findByUniqueCode(String uniqueCode);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM EventPass p " +
           "LEFT JOIN FETCH p.event " +
           "LEFT JOIN FETCH p.passCategory " +
           "LEFT JOIN FETCH p.eventCategory ec " +
           "LEFT JOIN FETCH ec.category " +
           "WHERE p.uniqueCode = :uniqueCode")
    Optional<EventPass> findByUniqueCodeForUpdate(@Param("uniqueCode") String uniqueCode);

    boolean existsByTokenHash(String tokenHash);

    Optional<EventPass> findByIdempotencyKey(String idempotencyKey);

    Page<EventPass> findByEventId(UUID eventId, Pageable pageable);

    Page<EventPass> findByEventIdAndStatus(UUID eventId, PassStatus status, Pageable pageable);

    @Query("SELECT COUNT(p) FROM EventPass p WHERE p.event.id = :eventId")
    long countByEventId(@Param("eventId") UUID eventId);

    @Query("SELECT COUNT(p) FROM EventPass p WHERE p.event.id = :eventId AND p.status = :status")
    long countByEventIdAndStatus(@Param("eventId") UUID eventId, @Param("status") PassStatus status);

    long countByStatus(PassStatus status);

    /**
     * Keyset-paginated projection returning only columns needed for campaign eligibility & scheduling.
     * Eliminates unbounded heap loads and N+1 attendee fetches.
     * Columns: [0]=passId, [1]=sequenceNumber, [2]=passNumber, [3]=attendeeId, [4]=fullName, [5]=mobileNumber, [6]=registrationStatus
     */
    @Query("SELECT p.id, COALESCE(p.sequenceNumber, -1L), p.passNumber, a.id, a.fullName, a.mobileNumber, a.registrationStatus " +
           "FROM EventPass p " +
           "JOIN p.attendee a " +
           "WHERE p.event.id = :eventId AND p.status = :status " +
           "AND (:afterSeq IS NULL " +
           "     OR COALESCE(p.sequenceNumber, -1L) > :afterSeq " +
           "     OR (COALESCE(p.sequenceNumber, -1L) = :afterSeq AND p.id > :afterId)) " +
           "ORDER BY COALESCE(p.sequenceNumber, -1L) ASC, p.id ASC")
    List<Object[]> findEligibilityBatchAfterSequence(
            @Param("eventId") UUID eventId,
            @Param("status") PassStatus status,
            @Param("afterSeq") Long afterSeq,
            @Param("afterId") UUID afterId,
            Pageable pageable);

    @Query("SELECT UPPER(p.category), p.status, COUNT(p) FROM EventPass p WHERE p.event.id = :eventId GROUP BY UPPER(p.category), p.status")
    List<Object[]> countByEventIdGroupByCategoryAndStatus(@Param("eventId") UUID eventId);

    @Query("SELECT UPPER(p.category), pc.code, pc.id, epc.id, p.status, COUNT(p) " +
           "FROM EventPass p " +
           "LEFT JOIN p.passCategory pc " +
           "LEFT JOIN p.eventCategory epc " +
           "WHERE p.event.id = :eventId " +
           "GROUP BY UPPER(p.category), pc.code, pc.id, epc.id, p.status")
    List<Object[]> countByEventIdGroupByCategoryDetailsAndStatus(@Param("eventId") UUID eventId);

    @Query("SELECT p.id, p.status, UPPER(p.category), pc.code, pc.id, epc.id " +
           "FROM EventPass p " +
           "LEFT JOIN p.passCategory pc " +
           "LEFT JOIN p.eventCategory epc " +
           "WHERE p.event.id = :eventId")
    List<Object[]> findPassStatsRowsByEventId(@Param("eventId") UUID eventId);

    @Query("SELECT p.id, d.id FROM EventPass p JOIN p.validDays d WHERE p.event.id = :eventId")
    List<Object[]> findValidDayMappingsByEventId(@Param("eventId") UUID eventId);

    List<EventPass> findByEventIdAndSequenceNumberBetweenOrderBySequenceNumberAsc(UUID eventId, Long fromSeq, Long toSeq);

    List<EventPass> findByEventIdOrderBySequenceNumberAsc(UUID eventId);

    List<EventPass> findByEventIdAndStatusOrderBySequenceNumberAsc(UUID eventId, PassStatus status);

    List<EventPass> findByEventIdAndIdIn(UUID eventId, java.util.Collection<UUID> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM EventPass p WHERE p.id IN :ids")
    List<EventPass> findAllByIdForUpdate(@Param("ids") java.util.Collection<UUID> ids);

    Optional<EventPass> findByAttendeeId(UUID attendeeId);

    List<EventPass> findByAttendeeIdIn(java.util.Collection<UUID> attendeeIds);

    @Query("SELECT COUNT(p) FROM EventPass p WHERE p.attendee IS NOT NULL")
    long countWithAttendee();

    @Query("SELECT COUNT(p) FROM EventPass p WHERE p.event.id = :eventId AND p.attendee IS NOT NULL")
    long countWithAttendeeByEventId(@Param("eventId") UUID eventId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM EventPass p WHERE p.event.id = :eventId AND UPPER(p.category) = UPPER(:categoryCode) AND p.sequenceNumber >= :fromSeq AND p.sequenceNumber <= :toSeq AND p.allotment IS NULL ORDER BY p.sequenceNumber ASC")
    List<EventPass> findUnallottedPassesForUpdate(
            @Param("eventId") UUID eventId,
            @Param("categoryCode") String categoryCode,
            @Param("fromSeq") Long fromSeq,
            @Param("toSeq") Long toSeq
    );

    @Query("SELECT COUNT(p) FROM EventPass p WHERE p.event.id = :eventId AND UPPER(p.category) = UPPER(:categoryCode) AND p.sequenceNumber >= :fromSeq AND p.sequenceNumber <= :toSeq")
    long countByEventIdAndCategoryAndSequenceNumberBetween(
            @Param("eventId") UUID eventId,
            @Param("categoryCode") String categoryCode,
            @Param("fromSeq") Long fromSeq,
            @Param("toSeq") Long toSeq
    );

    @Query("SELECT COUNT(p) FROM EventPass p WHERE p.event.id = :eventId AND UPPER(p.category) = UPPER(:categoryCode) AND p.sequenceNumber >= :fromSeq AND p.sequenceNumber <= :toSeq AND p.allotment IS NOT NULL")
    long countAllottedByEventIdAndCategoryAndSequenceNumberBetween(
            @Param("eventId") UUID eventId,
            @Param("categoryCode") String categoryCode,
            @Param("fromSeq") Long fromSeq,
            @Param("toSeq") Long toSeq
    );

    @Query("SELECT p FROM EventPass p WHERE p.event.id = :eventId AND UPPER(p.category) = UPPER(:categoryCode) ORDER BY p.sequenceNumber ASC")
    List<EventPass> findByEventIdAndCategoryOrderBySequenceNumberAsc(
            @Param("eventId") UUID eventId,
            @Param("categoryCode") String categoryCode
    );

    List<EventPass> findByAllotmentIdOrderBySequenceNumberAsc(UUID allotmentId);

    @Query("SELECT p FROM EventPass p LEFT JOIN FETCH p.attendee WHERE p.allotment.id IN :allotmentIds ORDER BY p.sequenceNumber ASC")
    List<EventPass> findByAllotmentIdInOrderBySequenceNumberAsc(@Param("allotmentIds") java.util.Collection<UUID> allotmentIds);

    @Query("SELECT COUNT(p) FROM EventPass p WHERE p.allotment.id = :allotmentId")
    long countByAllotmentId(@Param("allotmentId") UUID allotmentId);

    @Query("SELECT COUNT(p) FROM EventPass p WHERE p.allotment.id = :allotmentId AND p.status = 'ACTIVATED'")
    long countActivatedByAllotmentId(@Param("allotmentId") UUID allotmentId);

    /**
     * Single-query optimized fetch for check-in pass verification (eliminates 5 sequential lookup queries + N+1 lazy loads).
     */
    @Query("SELECT DISTINCT p FROM EventPass p " +
           "LEFT JOIN FETCH p.event " +
           "LEFT JOIN FETCH p.attendee " +
           "LEFT JOIN FETCH p.validDays " +
           "WHERE p.passNumber = :identifier " +
           "OR p.uniqueCode = :identifier " +
           "OR p.tokenHash = :tokenHash " +
           "OR p.tokenHash = :identifier " +
           "OR (:uuid IS NOT NULL AND p.id = :uuid)")
    Optional<EventPass> findForCheckInVerify(
            @Param("identifier") String identifier,
            @Param("tokenHash") String tokenHash,
            @Param("uuid") UUID uuid
    );

    /**
     * Pessimistic write lock lookup by direct pass UUID with event + attendee pre-fetched.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM EventPass p LEFT JOIN FETCH p.event LEFT JOIN FETCH p.attendee WHERE p.id = :passId")
    Optional<EventPass> findByIdForCheckInWithLock(@Param("passId") UUID passId);

    /**
     * Single-query pessimistic write lock lookup by pass identifier / token / UUID with event + attendee pre-fetched.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM EventPass p LEFT JOIN FETCH p.event LEFT JOIN FETCH p.attendee " +
           "WHERE p.passNumber = :identifier " +
           "OR p.uniqueCode = :identifier " +
           "OR p.tokenHash = :tokenHash " +
           "OR p.tokenHash = :identifier " +
           "OR (:uuid IS NOT NULL AND p.id = :uuid)")
    Optional<EventPass> findForCheckInConfirmWithLock(
            @Param("identifier") String identifier,
            @Param("tokenHash") String tokenHash,
            @Param("uuid") UUID uuid
    );

    @Query(value = "SELECT p FROM EventPass p WHERE p.event.id = :eventId ORDER BY p.sequenceNumber ASC, p.id ASC",
           countQuery = "SELECT COUNT(p) FROM EventPass p WHERE p.event.id = :eventId")
    Page<EventPass> findManifestPassesByEventId(@Param("eventId") UUID eventId, Pageable pageable);

    @Query(value = "SELECT p FROM EventPass p WHERE p.event.id = :eventId " +
                   "AND (p.updatedAt >= :since OR EXISTS (SELECT 1 FROM CheckIn c WHERE c.pass.id = p.id AND c.checkedInAt >= :since)) " +
                   "ORDER BY p.updatedAt ASC, p.id ASC",
           countQuery = "SELECT COUNT(p) FROM EventPass p WHERE p.event.id = :eventId " +
                        "AND (p.updatedAt >= :since OR EXISTS (SELECT 1 FROM CheckIn c WHERE c.pass.id = p.id AND c.checkedInAt >= :since))")
    Page<EventPass> findManifestPassesByEventIdSince(
            @Param("eventId") UUID eventId,
            @Param("since") java.time.Instant since,
            Pageable pageable
    );

    @Query("SELECT p.id, d.id FROM EventPass p JOIN p.validDays d WHERE p.id IN :passIds")
    List<Object[]> findValidDayMappingsByPassIds(@Param("passIds") java.util.Collection<UUID> passIds);

    @Query("SELECT MAX(p.updatedAt) FROM EventPass p WHERE p.event.id = :eventId")
    Optional<java.time.Instant> findLatestUpdatedAtByEventId(@Param("eventId") UUID eventId);
}


