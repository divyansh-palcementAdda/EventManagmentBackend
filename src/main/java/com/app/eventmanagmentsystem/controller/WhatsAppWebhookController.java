package com.app.eventmanagmentsystem.controller;

import com.app.eventmanagmentsystem.model.WhatsAppCampaignDelivery;
import com.app.eventmanagmentsystem.model.WhatsAppMessageLog;
import com.app.eventmanagmentsystem.model.WhatsAppOutbox;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignDeliveryStatus;
import com.app.eventmanagmentsystem.model.enums.WhatsAppOutboxStatus;
import com.app.eventmanagmentsystem.repository.WhatsAppCampaignDeliveryRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppMessageLogRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppOutboxRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Tag(name = "WhatsApp Webhook", description = "Webhook receiver for Botsense / WhatsApp Cloud API delivery receipts and status updates")
@RestController
@RequestMapping("/api/v1/whatsapp/webhook")
@RequiredArgsConstructor
public class WhatsAppWebhookController {

    private final WhatsAppOutboxRepository outboxRepository;
    private final WhatsAppMessageLogRepository logRepository;
    private final WhatsAppCampaignDeliveryRepository campaignDeliveryRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.app.eventmanagmentsystem.service.impl.WorkerMetricsService metricsService;

    @Operation(summary = "Verify webhook subscription", description = "Meta/Botsense webhook verification handshake")
    @GetMapping
    public ResponseEntity<String> verifyWebhook(
            @RequestParam(value = "hub.mode", required = false) String mode,
            @RequestParam(value = "hub.verify_token", required = false) String token,
            @RequestParam(value = "hub.challenge", required = false) String challenge) {

        if ("subscribe".equals(mode) && challenge != null) {
            log.info("WhatsApp webhook subscribed successfully");
            return ResponseEntity.ok(challenge);
        }
        return ResponseEntity.ok("EventPass WhatsApp Webhook Ready");
    }

    @Operation(summary = "Handle webhook delivery receipts", description = "Processes delivered, read, sent, and failed status callbacks")
    @PostMapping
    public ResponseEntity<Map<String, Object>> handleWebhook(@RequestBody Map<String, Object> payload) {
        log.info("Received WhatsApp webhook event: {}", payload);

        try {
            processWebhookPayload(payload);
        } catch (Exception e) {
            log.warn("Error processing WhatsApp webhook payload: {}", e.getMessage());
        }

        return ResponseEntity.ok(Map.of("status", "received"));
    }

    @SuppressWarnings("unchecked")
    private void processWebhookPayload(Map<String, Object> payload) {
        if (!payload.containsKey("entry")) {
            return;
        }

        List<Map<String, Object>> entries = (List<Map<String, Object>>) payload.get("entry");
        if (entries == null) return;

        for (Map<String, Object> entry : entries) {
            List<Map<String, Object>> changes = (List<Map<String, Object>>) entry.get("changes");
            if (changes == null) continue;

            for (Map<String, Object> change : changes) {
                Map<String, Object> value = (Map<String, Object>) change.get("value");
                if (value == null) continue;

                List<Map<String, Object>> statuses = (List<Map<String, Object>>) value.get("statuses");
                if (statuses == null) continue;

                for (Map<String, Object> statusItem : statuses) {
                    String messageId = (String) statusItem.get("id");
                    String status = String.valueOf(statusItem.get("status")).toLowerCase();
                    String recipientId = (String) statusItem.get("recipient_id");
                    String[] errDetails = extractWebhookError(statusItem);

                    log.info("Processing webhook status: id={}, status={}, recipient={}, errCode={}",
                            messageId, status, recipientId, errDetails[0]);
                    updateOutboxAndLog(messageId, status, recipientId, errDetails[0], errDetails[1]);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private String[] extractWebhookError(Map<String, Object> statusItem) {
        if (statusItem == null) return new String[]{null, null};
        Object errsObj = statusItem.get("errors");
        if (errsObj instanceof List<?> errs && !errs.isEmpty() && errs.get(0) instanceof Map<?, ?> first) {
            String code = first.get("code") != null ? first.get("code").toString().trim() : null;
            String title = first.get("title") != null ? first.get("title").toString().trim() : null;
            String msg = first.get("message") != null ? first.get("message").toString().trim() : null;
            String details = null;
            if (first.get("error_data") instanceof Map<?, ?> ed && ed.get("details") != null) {
                details = ed.get("details").toString().trim();
            }
            StringBuilder sb = new StringBuilder();
            if (title != null && !title.isBlank()) sb.append(title);
            if (msg != null && !msg.isBlank() && !msg.equals(title)) {
                if (!sb.isEmpty()) sb.append(": ");
                sb.append(msg);
            }
            if (details != null && !details.isBlank()) {
                if (!sb.isEmpty()) sb.append(" | ");
                sb.append(details);
            }
            return new String[]{code, !sb.isEmpty() ? sb.toString() : null};
        }
        return new String[]{null, null};
    }

    private void updateOutboxAndLog(String messageId, String status, String recipientId, String errorCode, String errorMessage) {
        if (messageId == null || messageId.isBlank()) return;

        if ("delivered".equals(status) || "read".equals(status)) {
            if (metricsService != null) metricsService.recordWebhookDeliveryConfirmed();
        } else if ("failed".equals(status)) {
            if (metricsService != null) metricsService.recordWebhookFailureConfirmed();
        }

        Optional<WhatsAppOutbox> outboxOpt = outboxRepository.findByProviderMessageId(messageId);
        if (outboxOpt.isPresent()) {
            WhatsAppOutbox outbox = outboxOpt.get();
            if ("delivered".equals(status) || "read".equals(status)) {
                outbox.setStatus(WhatsAppOutboxStatus.DELIVERED);
                outbox.setReconciliationStatus("DELIVERED");
                outbox.setUpdatedAt(Instant.now());
                outboxRepository.save(outbox);
            } else if ("failed".equals(status)) {
                outbox.setStatus(WhatsAppOutboxStatus.FAILED);
                outbox.setReconciliationStatus("FAILED_CONFIRMED");
                if (errorCode != null) outbox.setLastErrorCategory(errorCode);
                if (errorMessage != null) outbox.setLastError(errorMessage);
                outbox.setUpdatedAt(Instant.now());
                outboxRepository.save(outbox);
            }
        }

        Optional<WhatsAppMessageLog> logOpt = logRepository.findByProviderMessageId(messageId);
        if (logOpt.isPresent()) {
            WhatsAppMessageLog msgLog = logOpt.get();
            if ("delivered".equals(status) || "read".equals(status)) {
                msgLog.setStatus("DELIVERED");
                msgLog.setDeliveredAt(Instant.now());
                logRepository.save(msgLog);
            } else if ("failed".equals(status)) {
                msgLog.setStatus("FAILED");
                if (errorCode != null) msgLog.setErrorCode(errorCode);
                if (errorMessage != null) msgLog.setErrorMessage(errorMessage);
                msgLog.setFailedAt(Instant.now());
                logRepository.save(msgLog);
            }
        }

        Optional<WhatsAppCampaignDelivery> deliveryOpt = campaignDeliveryRepository.findByProviderMessageId(messageId);
        if (deliveryOpt.isPresent()) {
            WhatsAppCampaignDelivery delivery = deliveryOpt.get();
            Instant now = Instant.now();
            if ("delivered".equals(status) || "read".equals(status)) {
                delivery.setStatus(WhatsAppCampaignDeliveryStatus.DELIVERED);
                delivery.setDeliveredAt(now);
                delivery.setCompletedAt(now);
                delivery.setReconciliationStatus("DELIVERED");
                delivery.setUpdatedAt(now);
                campaignDeliveryRepository.save(delivery);
            } else if ("failed".equals(status)) {
                delivery.setStatus(WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY);
                delivery.setReconciliationStatus("FAILED_CONFIRMED");
                if (errorCode != null) delivery.setErrorCode(errorCode);
                if (errorMessage != null) delivery.setErrorMessage(errorMessage);
                delivery.setUpdatedAt(now);
                campaignDeliveryRepository.save(delivery);
            }
        }
    }
}
