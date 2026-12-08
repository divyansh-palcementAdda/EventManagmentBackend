package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.CertificateDeliveryJob;
import com.app.eventmanagmentsystem.model.enums.CertificateDeliveryStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface CertificateDeliveryRepository
        extends JpaRepository<CertificateDeliveryJob, UUID>, JpaSpecificationExecutor<CertificateDeliveryJob> {

    boolean existsByAttendeeIdAndEventId(UUID attendeeId, UUID eventId);

    boolean existsByIdempotencyKey(String idempotencyKey);

    Optional<CertificateDeliveryJob> findByAttendeeIdAndEventId(UUID attendeeId, UUID eventId);

    Optional<CertificateDeliveryJob> findByPassIdAndEventId(UUID passId, UUID eventId);

    Page<CertificateDeliveryJob> findByEventIdOrderByCreatedAtDesc(UUID eventId, Pageable pageable);

    @Query("SELECT j.id FROM CertificateDeliveryJob j " +
           "WHERE j.scheduledAt <= :now " +
           "  AND (j.overallStatus IN (:immediateStatuses) " +
           "       OR (j.overallStatus = :retryStatus AND (j.nextRetryAt IS NULL OR j.nextRetryAt <= :now))) " +
           "ORDER BY j.scheduledAt ASC")
    List<UUID> findDueJobIds(
            @Param("now") Instant now,
            @Param("immediateStatuses") List<CertificateDeliveryStatus> immediateStatuses,
            @Param("retryStatus") CertificateDeliveryStatus retryStatus,
            Pageable pageable);

    @Transactional
    @Modifying
    @Query("UPDATE CertificateDeliveryJob j SET j.overallStatus = :processingStatus, " +
           "j.processingLeaseUntil = :leaseUntil, j.updatedAt = :now " +
           "WHERE j.id = :id AND j.overallStatus IN (:eligibleStatuses)")
    int claimJobAtomically(
            @Param("id") UUID id,
            @Param("eligibleStatuses") List<CertificateDeliveryStatus> eligibleStatuses,
            @Param("processingStatus") CertificateDeliveryStatus processingStatus,
            @Param("leaseUntil") Instant leaseUntil,
            @Param("now") Instant now);

    @Query("SELECT j FROM CertificateDeliveryJob j " +
           "WHERE j.overallStatus = :processingStatus " +
           "  AND j.processingLeaseUntil IS NOT NULL AND j.processingLeaseUntil < :now")
    List<CertificateDeliveryJob> findExpiredProcessingJobs(
            @Param("processingStatus") CertificateDeliveryStatus processingStatus,
            @Param("now") Instant now);
}
