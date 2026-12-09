package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.model.WhatsAppCampaignAuditLog;
import com.app.eventmanagmentsystem.repository.WhatsAppCampaignAuditLogRepository;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Structured logger and persistent audit recorder for all WhatsApp campaign
 * lifecycle events and template test sends. Never logs raw phone numbers,
 * API keys, Authorization headers, or full QR payloads.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppCampaignAuditService {

    private final WhatsAppCampaignAuditLogRepository auditLogRepository;

    public void logEvent(
            String eventName,
            UUID eventId,
            UUID campaignId,
            UUID deliveryId,
            UUID attendeeId,
            UUID passId,
            String templateName,
            LocalDate scheduledDate,
            Integer attemptNumber,
            String providerRequestId,
            String providerMessageId,
            String rawPhone,
            String operatorUsername,
            String outcome,
            String details) {

        String masked = rawPhone != null && !rawPhone.isBlank() ? BotsenseApiClient.maskPhone(rawPhone) : null;

        log.info("{} eventId={} campaignId={} deliveryId={} attendeeId={} passId={} templateName={} scheduledDate={} attempt={} providerRequestId={} providerMessageId={} recipient={} outcome={} details={}",
                eventName, eventId, campaignId, deliveryId, attendeeId, passId, templateName,
                scheduledDate, attemptNumber, providerRequestId, providerMessageId, masked, outcome, details);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void persistAudit(
            String action,
            UUID eventId,
            UUID campaignId,
            UUID deliveryId,
            String templateName,
            String rawPhone,
            String operatorUsername,
            String providerMessageId,
            String outcome,
            String details) {
        String masked = rawPhone != null && !rawPhone.isBlank() ? BotsenseApiClient.maskPhone(rawPhone) : null;
        auditLogRepository.save(WhatsAppCampaignAuditLog.builder()
                .eventId(eventId)
                .campaignId(campaignId)
                .deliveryId(deliveryId)
                .action(action)
                .templateName(templateName)
                .maskedMobile(masked)
                .operatorUsername(operatorUsername)
                .providerMessageId(providerMessageId)
                .outcome(outcome != null ? outcome : "RECORDED")
                .details(truncate(details, 2000))
                .build());
    }

    private String truncate(String val, int maxLen) {
        if (val == null || val.length() <= maxLen) return val;
        return val.substring(0, maxLen);
    }
}
