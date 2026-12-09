package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.WhatsAppCampaignAuditLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface WhatsAppCampaignAuditLogRepository extends JpaRepository<WhatsAppCampaignAuditLog, UUID> {

    Page<WhatsAppCampaignAuditLog> findByEventIdOrderByCreatedAtDesc(UUID eventId, Pageable pageable);

    Page<WhatsAppCampaignAuditLog> findAllByOrderByCreatedAtDesc(Pageable pageable);
}
