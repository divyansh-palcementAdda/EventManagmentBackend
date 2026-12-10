package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.config.BackgroundProcessingProperties;
import com.app.eventmanagmentsystem.model.EmailOutbox;
import com.app.eventmanagmentsystem.model.enums.EmailOutboxStatus;
import com.app.eventmanagmentsystem.model.enums.NotificationType;
import com.app.eventmanagmentsystem.payload.pass.PassImageSnapshot;
import com.app.eventmanagmentsystem.repository.EmailOutboxRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.data.domain.PageRequest;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Independent scheduled email outbox processor running on {@code emailWorkerExecutor}.
 *
 * <p>Uses atomic lease claiming ({@link EmailOutboxStatus#PROCESSING}) and expired-lease recovery
 * so multiple bounded worker threads never double-send emails, while staying completely isolated
 * from WhatsApp outbox/campaign latencies or failures.
 *
 * <p>SMTP credentials are never logged.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmailOutboxProcessor {

    private final EmailOutboxRepository outboxRepository;
    private final JavaMailSender mailSender;
    private final RcfEmailPassService rcfEmailPassService;
    private final PassImageDataLoader passImageDataLoader;
    private final PassImageService passImageService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final BackgroundProcessingProperties workerProps;
    private final WorkerMetricsService metricsService;

    @Qualifier("emailWorkerExecutor")
    private final ThreadPoolTaskExecutor emailWorkerExecutor;

    @Value("${app.mail.from:noreply@eventpass.local}")
    private String fromAddress;

    @Value("${app.mail.outbox.batch-size:10}")
    private int batchSize;

    @Value("${app.mail.outbox.max-attempts:5}")
    private int maxAttempts;

    /**
     * Intentionally NOT annotated with @Transactional so slow PNG rendering and external SMTP I/O
     * never hold database connections or row locks open.
     */
    @Scheduled(fixedDelayString = "${app.mail.outbox.poll-delay-ms:30000}")
    public void processOutbox() {
        recoverExpiredProcessingLeases();

        int effectiveBatch = workerProps != null && workerProps.getEmail().getBatchSize() > 0
                ? workerProps.getEmail().getBatchSize()
                : batchSize;
        int leaseSec = workerProps != null ? Math.max(30, workerProps.getEmail().getLeaseSeconds()) : 120;

        Instant now = Instant.now();
        List<UUID> candidateIds = transactionTemplate.execute(status ->
                outboxRepository.findPendingIdsReadyForDelivery(
                        EmailOutboxStatus.PENDING, now, PageRequest.of(0, effectiveBatch)));

        if (candidateIds == null || candidateIds.isEmpty()) {
            return;
        }

        List<UUID> claimedIds = new ArrayList<>(candidateIds.size());
        for (UUID id : candidateIds) {
            Instant claimNow = Instant.now();
            Instant leaseUntil = claimNow.plusSeconds(leaseSec);
            Integer claimed = transactionTemplate.execute(status ->
                    outboxRepository.claimRecord(id, EmailOutboxStatus.PENDING, EmailOutboxStatus.PROCESSING, leaseUntil, claimNow));
            if (claimed != null && claimed > 0) {
                claimedIds.add(id);
            }
        }

        if (claimedIds.isEmpty()) {
            return;
        }

        long perMsgDelayMs = workerProps != null ? Math.max(0L, workerProps.getEmail().getPerMessageDelayMs()) : 100L;
        if (claimedIds.size() > 1 && emailWorkerExecutor != null) {
            List<CompletableFuture<Void>> futures = new ArrayList<>(claimedIds.size());
            for (UUID id : claimedIds) {
                futures.add(CompletableFuture.runAsync(() -> attemptDeliveryById(id, perMsgDelayMs), emailWorkerExecutor));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } else {
            for (UUID id : claimedIds) {
                attemptDeliveryById(id, perMsgDelayMs);
            }
        }
    }

    public void recoverExpiredProcessingLeases() {
        transactionTemplate.executeWithoutResult(status -> {
            Instant now = Instant.now();
            List<EmailOutbox> expired = outboxRepository.findExpiredProcessing(EmailOutboxStatus.PROCESSING, now);
            for (EmailOutbox e : expired) {
                int attempts = e.getAttemptCount() + 1;
                e.setAttemptCount(attempts);
                e.setProcessingLeaseUntil(null);
                e.setLastError("Worker lease expired during email processing; safely recovered.");
                if (attempts >= Math.min(e.getMaxAttempts(), maxAttempts)) {
                    e.setStatus(EmailOutboxStatus.FAILED);
                } else {
                    e.setStatus(EmailOutboxStatus.PENDING);
                    long backoffMinutes = (long) Math.pow(2, attempts);
                    e.setNextRetryAt(now.plusSeconds(backoffMinutes * 60));
                }
                e.setUpdatedAt(now);
                outboxRepository.save(e);
            }
        });
    }

    private void attemptDeliveryById(UUID recordId, long delayMs) {
        EmailOutbox record = transactionTemplate.execute(status -> outboxRepository.findById(recordId).orElse(null));
        if (record == null) {
            return;
        }
        attemptDelivery(record);
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void attemptDelivery(EmailOutbox record) {
        long startNs = System.nanoTime();
        try {
            boolean sent = false;

            // Pass Activation: Always send the rich pass email with artwork background & dynamic QR code
            if (record.getNotificationType() == NotificationType.PASS_ACTIVATION) {
                PassImageSnapshot snapshot = transactionTemplate.execute(status -> loadActivationSnapshot(record));

                if (snapshot != null) {
                    sendPassActivationEmail(record, snapshot);
                    sent = true;
                } else {
                    log.error("Unable to obtain PassImageSnapshot for pass activation record {}. Triggering retry.", record.getId());
                    throw new IllegalStateException("Missing pass snapshot data for activation outbox record " + record.getId());
                }
            }

            if (!sent) {
                SimpleMailMessage message = new SimpleMailMessage();
                message.setFrom(fromAddress);
                message.setTo(record.getRecipientEmail());
                message.setSubject(buildSubject(record));
                message.setText(buildBody(record));
                mailSender.send(message);
            }

            transactionTemplate.executeWithoutResult(status -> {
                EmailOutbox fresh = outboxRepository.findById(record.getId()).orElse(record);
                fresh.setStatus(EmailOutboxStatus.SENT);
                fresh.setSentAt(Instant.now());
                fresh.setProcessingLeaseUntil(null);
                fresh.setUpdatedAt(Instant.now());
                outboxRepository.save(fresh);
            });
            metricsService.recordEmailDelivery((System.nanoTime() - startNs) / 1_000_000L, true, record.getId());
            log.info("Email sent for type {} outboxId={}", record.getNotificationType(), record.getId());

        } catch (Exception e) {
            metricsService.recordEmailDelivery((System.nanoTime() - startNs) / 1_000_000L, false, record.getId());
            transactionTemplate.executeWithoutResult(status -> {
                EmailOutbox fresh = outboxRepository.findById(record.getId()).orElse(record);
                int attempts = fresh.getAttemptCount() + 1;
                fresh.setAttemptCount(attempts);
                fresh.setProcessingLeaseUntil(null);
                fresh.setUpdatedAt(Instant.now());
                fresh.setLastError(sanitizeError(e.getMessage()));

                if (attempts >= Math.min(fresh.getMaxAttempts(), maxAttempts)) {
                    fresh.setStatus(EmailOutboxStatus.FAILED);
                    log.warn("Email permanently failed for outboxId {} after {} attempts",
                            fresh.getId(), attempts);
                } else {
                    fresh.setStatus(EmailOutboxStatus.PENDING);
                    long backoffMinutes = (long) Math.pow(2, attempts);
                    fresh.setNextRetryAt(Instant.now().plusSeconds(backoffMinutes * 60));
                    log.warn("Email delivery failed (outboxId={}, attempt {}), next retry in {} minutes: {}",
                            fresh.getId(), attempts, backoffMinutes, e.getMessage());
                }
                outboxRepository.save(fresh);
            });
        }
    }

    private PassImageSnapshot loadActivationSnapshot(EmailOutbox record) {
        PassImageSnapshot snapshot = null;
        if (record.getReferenceId() != null) {
            try {
                UUID passId = UUID.fromString(record.getReferenceId());
                snapshot = passImageDataLoader.loadSnapshot(passId);
            } catch (Exception ex) {
                log.warn("Could not load snapshot from referenceId {}: {}", record.getReferenceId(), ex.getMessage());
            }
        }
        if (snapshot == null && record.getPayload() != null && !record.getPayload().isBlank()) {
            snapshot = parseSnapshotFromPayload(record);
        }
        return snapshot;
    }

    private void sendPassActivationEmail(EmailOutbox record, PassImageSnapshot snapshot) throws Exception {
        MimeMessage mimeMessage = mailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true, "UTF-8");
        helper.setFrom(fromAddress);
        helper.setTo(record.getRecipientEmail());

        String passIdentifier = snapshot.getPassNumber() != null ? snapshot.getPassNumber() : snapshot.getPassId().toString();
        String eventName = snapshot.getEventName() != null && !snapshot.getEventName().isBlank()
                ? snapshot.getEventName() : "Renaissance Coffee Festival";
        helper.setSubject("Your " + eventName + " Entry Pass — " + passIdentifier);

        String activationUrl = passImageService.buildActivationUrl(passIdentifier);
        String htmlBody = rcfEmailPassService.renderEmailHtml(snapshot, activationUrl);
        helper.setText(htmlBody, true);

        // Add inline images with Content-ID matching cid: in the HTML body
        byte[] rcfPassImgBytes = rcfEmailPassService.renderRcfEmailPassImage(snapshot);
        boolean isPng = rcfPassImgBytes.length >= 4
                && rcfPassImgBytes[0] == (byte) 0x89
                && rcfPassImgBytes[1] == 0x50
                && rcfPassImgBytes[2] == 0x4E
                && rcfPassImgBytes[3] == 0x47;
        helper.addInline("rcfPassImage", new ByteArrayResource(rcfPassImgBytes), isPng ? "image/png" : "image/jpeg");

        byte[] qrBytes = rcfEmailPassService.generateStandaloneQrPng(snapshot);
        helper.addInline("passQrCode", new ByteArrayResource(qrBytes), "image/png");

        mailSender.send(mimeMessage);
    }

    private PassImageSnapshot parseSnapshotFromPayload(EmailOutbox record) {
        try {
            JsonNode node = objectMapper.readTree(record.getPayload());
            String passNumber = node.has("passNumber") ? node.get("passNumber").asText() : null;
            String category = node.has("category") ? node.get("category").asText() : "STUDENT";
            String eventName = node.has("eventName") ? node.get("eventName").asText() : "Renaissance Coffee Festival";
            String attendeeName = node.has("attendeeName") ? node.get("attendeeName").asText() : record.getRecipientName();
            UUID passId = record.getReferenceId() != null ? UUID.fromString(record.getReferenceId()) : UUID.randomUUID();

            Long seqNum = null;
            if (passNumber != null && passNumber.contains("-")) {
                try {
                    String[] parts = passNumber.split("-");
                    seqNum = Long.parseLong(parts[parts.length - 1].replaceAll("\\D+", ""));
                } catch (Exception ignored) {}
            }

            return PassImageSnapshot.builder()
                    .passId(passId)
                    .passNumber(passNumber)
                    .sequenceNumber(seqNum)
                    .category(category)
                    .attendeeName(attendeeName)
                    .eventName(eventName)
                    .build();
        } catch (Exception e) {
            log.warn("Could not parse snapshot from outbox payload: {}", e.getMessage());
            return null;
        }
    }

    private String buildSubject(EmailOutbox record) {
        return switch (record.getNotificationType()) {
            case PASS_ACTIVATION -> "Your Event Pass Has Been Activated";
            case PASS_REVOCATION -> "Your Event Pass Has Been Revoked";
            case EVENT_UPDATE -> "Event Update Notification";
            case CHECKIN_CONFIRMATION -> "Check-In Confirmation";
		case CERTIFICATE -> throw new UnsupportedOperationException("Unimplemented case: " + record.getNotificationType());
		default -> throw new IllegalArgumentException("Unexpected value: " + record.getNotificationType());
        };
    }

    private String buildBody(EmailOutbox record) {
        return switch (record.getNotificationType()) {
            case PASS_ACTIVATION ->
                    "Dear " + record.getRecipientName() + ",\n\n" +
                    "Your event pass has been successfully activated.\n\n" +
                    "We look forward to seeing you at the event!\n\nEventPass Team";
            case PASS_REVOCATION ->
                    "Dear " + record.getRecipientName() + ",\n\n" +
                    "Your event pass has been revoked. Please contact the event organizer for assistance.\n\nEventPass Team";
            default -> "Dear " + record.getRecipientName() + ",\n\nPlease see your event notification.\n\nEventPass Team";
        };
    }

    private String sanitizeError(String message) {
        if (message == null) return "Unknown error";
        // Truncate and strip any potential credential info
        String sanitized = message.replaceAll("(?i)(password|secret|credential|auth)[^\\s]*", "[REDACTED]");
        return sanitized.length() > 500 ? sanitized.substring(0, 497) + "..." : sanitized;
    }
}

