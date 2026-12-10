package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.EmailOutbox;
import com.app.eventmanagmentsystem.model.enums.EmailOutboxStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface EmailOutboxRepository extends JpaRepository<EmailOutbox, UUID> {

    /**
     * Fetch PENDING records whose next_retry_at is in the past, limited by batchSize.
     */
    @Query("SELECT e FROM EmailOutbox e WHERE e.status = :status AND (e.nextRetryAt IS NULL OR e.nextRetryAt <= :now) ORDER BY e.nextRetryAt ASC")
    List<EmailOutbox> findPendingReadyForDelivery(
            @Param("status") EmailOutboxStatus status,
            @Param("now") Instant now,
            Pageable pageable);

    @Query("SELECT e.id FROM EmailOutbox e WHERE e.status = :status AND (e.nextRetryAt IS NULL OR e.nextRetryAt <= :now) ORDER BY e.createdAt ASC")
    List<UUID> findPendingIdsReadyForDelivery(
            @Param("status") EmailOutboxStatus status,
            @Param("now") Instant now,
            Pageable pageable);

    @Transactional
    @Modifying
    @Query("UPDATE EmailOutbox e SET e.status = :processingStatus, e.processingLeaseUntil = :leaseUntil, e.updatedAt = :now " +
           "WHERE e.id = :id AND e.status = :expectedStatus")
    int claimRecord(
            @Param("id") UUID id,
            @Param("expectedStatus") EmailOutboxStatus expectedStatus,
            @Param("processingStatus") EmailOutboxStatus processingStatus,
            @Param("leaseUntil") Instant leaseUntil,
            @Param("now") Instant now);

    @Query("SELECT e FROM EmailOutbox e WHERE e.status = :status AND e.processingLeaseUntil IS NOT NULL AND e.processingLeaseUntil < :now")
    List<EmailOutbox> findExpiredProcessing(
            @Param("status") EmailOutboxStatus status,
            @Param("now") Instant now);

    long countByStatus(EmailOutboxStatus status);
}

