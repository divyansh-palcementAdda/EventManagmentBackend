package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.WhatsAppCampaignDelivery;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignDeliveryStatus;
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
public interface WhatsAppCampaignDeliveryRepository
        extends JpaRepository<WhatsAppCampaignDelivery, UUID>, JpaSpecificationExecutor<WhatsAppCampaignDelivery> {

    Optional<WhatsAppCampaignDelivery> findByDedupKey(String dedupKey);

    boolean existsByDedupKey(String dedupKey);

    @Query("SELECT d.dedupKey FROM WhatsAppCampaignDelivery d WHERE d.dedupKey IN :dedupKeys")
    List<String> findExistingDedupKeys(@Param("dedupKeys") java.util.Collection<String> dedupKeys);

    Optional<WhatsAppCampaignDelivery> findByArtifactKey(String artifactKey);

    Optional<WhatsAppCampaignDelivery> findByProviderMessageId(String providerMessageId);

    List<WhatsAppCampaignDelivery> findByStatus(WhatsAppCampaignDeliveryStatus status);

    @Query("SELECT d FROM WhatsAppCampaignDelivery d WHERE d.status = :status ORDER BY d.unknownOutcomeAt ASC, d.createdAt ASC")
    List<WhatsAppCampaignDelivery> findByStatusLimited(
            @Param("status") WhatsAppCampaignDeliveryStatus status,
            Pageable pageable);

    long countByStatus(WhatsAppCampaignDeliveryStatus status);

    long countByStatusIn(List<WhatsAppCampaignDeliveryStatus> statuses);

    @Query("SELECT d.id FROM WhatsAppCampaignDelivery d " +
           "WHERE (d.status IN (:scheduledStatuses) AND d.scheduledAt <= :now) " +
           "   OR (d.status = :retryStatus AND (d.nextRetryAt IS NULL OR d.nextRetryAt <= :now)) " +
           "ORDER BY d.scheduledAt ASC, d.createdAt ASC")
    List<UUID> findDueDeliveryIds(
            @Param("now") Instant now,
            @Param("scheduledStatuses") List<WhatsAppCampaignDeliveryStatus> scheduledStatuses,
            @Param("retryStatus") WhatsAppCampaignDeliveryStatus retryStatus,
            Pageable pageable);

    @Transactional
    @Modifying
    @Query("UPDATE WhatsAppCampaignDelivery d " +
           "SET d.status = :processingStatus, d.processingLeaseUntil = :leaseUntil, d.updatedAt = :now " +
           "WHERE d.id = :id AND d.status IN (:eligibleStatuses)")
    int claimDeliveryAtomically(
            @Param("id") UUID id,
            @Param("eligibleStatuses") List<WhatsAppCampaignDeliveryStatus> eligibleStatuses,
            @Param("processingStatus") WhatsAppCampaignDeliveryStatus processingStatus,
            @Param("leaseUntil") Instant leaseUntil,
            @Param("now") Instant now);

    @Query("SELECT d FROM WhatsAppCampaignDelivery d " +
           "WHERE d.status = :processingStatus AND d.processingLeaseUntil IS NOT NULL AND d.processingLeaseUntil < :now")
    List<WhatsAppCampaignDelivery> findExpiredProcessing(
            @Param("processingStatus") WhatsAppCampaignDeliveryStatus processingStatus,
            @Param("now") Instant now);

    List<WhatsAppCampaignDelivery> findByCampaignIdAndStatusIn(UUID campaignId, List<WhatsAppCampaignDeliveryStatus> statuses);

    Page<WhatsAppCampaignDelivery> findByCampaignIdOrderByCreatedAtDesc(UUID campaignId, Pageable pageable);

    @Query("SELECT d.status, COUNT(d) FROM WhatsAppCampaignDelivery d WHERE d.campaignId = :campaignId GROUP BY d.status")
    List<Object[]> countByCampaignIdGroupByStatus(@Param("campaignId") UUID campaignId);

    @Query("SELECT d.campaignType, d.status, COUNT(d) FROM WhatsAppCampaignDelivery d " +
           "WHERE d.eventId = :eventId GROUP BY d.campaignType, d.status")
    List<Object[]> countByEventIdGroupByTypeAndStatus(@Param("eventId") UUID eventId);

    @Query("SELECT d.eventId, d.campaignType, d.status, COUNT(d) FROM WhatsAppCampaignDelivery d " +
           "GROUP BY d.eventId, d.campaignType, d.status")
    List<Object[]> countAllGroupByEventTypeAndStatus();

    @Query("SELECT d FROM WhatsAppCampaignDelivery d WHERE d.artifactPath IS NOT NULL AND d.status IN (:terminalStatuses) AND d.completedAt < :cutoff")
    List<WhatsAppCampaignDelivery> findDeliveriesForArtifactCleanup(
            @Param("terminalStatuses") List<WhatsAppCampaignDeliveryStatus> terminalStatuses,
            @Param("cutoff") Instant cutoff,
            Pageable pageable);

    List<WhatsAppCampaignDelivery> findByEventIdAndCampaignTypeAndStatus(
            UUID eventId, WhatsAppCampaignType campaignType, WhatsAppCampaignDeliveryStatus status);
}
