package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.WhatsAppCampaign;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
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
public interface WhatsAppCampaignRepository extends JpaRepository<WhatsAppCampaign, UUID>, JpaSpecificationExecutor<WhatsAppCampaign> {

    Optional<WhatsAppCampaign> findByIdempotencyKey(String idempotencyKey);

    Page<WhatsAppCampaign> findByEventIdOrderByCreatedAtDesc(UUID eventId, Pageable pageable);

    Page<WhatsAppCampaign> findAllByOrderByCreatedAtDesc(Pageable pageable);

    List<WhatsAppCampaign> findByEventIdAndCampaignType(UUID eventId, WhatsAppCampaignType campaignType);

    @Query("SELECT c FROM WhatsAppCampaign c WHERE c.expandCompleted = false " +
           "AND (c.processingLeaseUntil IS NULL OR c.processingLeaseUntil < :now)")
    List<WhatsAppCampaign> findPendingAsyncExpansionCampaigns(@Param("now") Instant now);

    @Transactional
    @Modifying
    @Query("UPDATE WhatsAppCampaign c SET c.processingLeaseUntil = :leaseUntil, c.updatedAt = :now " +
           "WHERE c.id = :id AND c.expandCompleted = false " +
           "AND (c.processingLeaseUntil IS NULL OR c.processingLeaseUntil < :now)")
    int claimExpansionAtomically(@Param("id") UUID id, @Param("leaseUntil") Instant leaseUntil, @Param("now") Instant now);
}
