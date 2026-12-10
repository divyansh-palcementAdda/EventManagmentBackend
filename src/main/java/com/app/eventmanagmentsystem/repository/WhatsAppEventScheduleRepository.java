package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.WhatsAppEventSchedule;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import org.springframework.data.jpa.repository.JpaRepository;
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
public interface WhatsAppEventScheduleRepository extends JpaRepository<WhatsAppEventSchedule, UUID> {

    List<WhatsAppEventSchedule> findByEventIdOrderByScheduledTimeAsc(UUID eventId);

    Optional<WhatsAppEventSchedule> findByEventIdAndCampaignType(UUID eventId, WhatsAppCampaignType campaignType);

    @Query("SELECT s FROM WhatsAppEventSchedule s JOIN FETCH s.event WHERE s.enabled = true")
    List<WhatsAppEventSchedule> findAllEnabledWithEvent();

    List<WhatsAppEventSchedule> findByEnabledTrue();

    /**
     * Atomically claims an enabled schedule with a bounded lease so two scheduler ticks
     * or REST triggers cannot evaluate the same campaign concurrently.
     */
    @Transactional
    @Modifying
    @Query("UPDATE WhatsAppEventSchedule s SET s.processingLeaseUntil = :leaseUntil, s.updatedAt = :now " +
           "WHERE s.id = :id AND s.enabled = true " +
           "AND (s.processingLeaseUntil IS NULL OR s.processingLeaseUntil < :now)")
    int claimScheduleAtomically(
            @Param("id") UUID id,
            @Param("leaseUntil") Instant leaseUntil,
            @Param("now") Instant now);

    @Transactional
    @Modifying
    @Query("UPDATE WhatsAppEventSchedule s SET s.processingLeaseUntil = :leaseUntil, s.updatedAt = :now " +
           "WHERE s.id = :id")
    int renewScheduleLease(
            @Param("id") UUID id,
            @Param("leaseUntil") Instant leaseUntil,
            @Param("now") Instant now);
}
