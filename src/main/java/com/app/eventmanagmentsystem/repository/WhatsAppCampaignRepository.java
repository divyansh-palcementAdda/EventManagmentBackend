package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.WhatsAppCampaign;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface WhatsAppCampaignRepository extends JpaRepository<WhatsAppCampaign, UUID>, JpaSpecificationExecutor<WhatsAppCampaign> {

    Optional<WhatsAppCampaign> findByIdempotencyKey(String idempotencyKey);

    Page<WhatsAppCampaign> findByEventIdOrderByCreatedAtDesc(UUID eventId, Pageable pageable);

    Page<WhatsAppCampaign> findAllByOrderByCreatedAtDesc(Pageable pageable);

    List<WhatsAppCampaign> findByEventIdAndCampaignType(UUID eventId, WhatsAppCampaignType campaignType);
}
