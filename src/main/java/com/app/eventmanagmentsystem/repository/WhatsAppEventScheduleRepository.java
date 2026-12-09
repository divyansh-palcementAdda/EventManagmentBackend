package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.WhatsAppEventSchedule;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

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
}
