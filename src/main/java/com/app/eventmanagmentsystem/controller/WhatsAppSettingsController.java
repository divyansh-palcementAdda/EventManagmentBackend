package com.app.eventmanagmentsystem.controller;

import com.app.eventmanagmentsystem.payload.ApiResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseTemplateItem;
import com.app.eventmanagmentsystem.payload.whatsapp.CertificateDeliveryJobResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.SendWhatsAppTemplateRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.SendWhatsAppTemplateResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.UpdateWhatsAppSettingsRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.WhatsAppOutboxResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.WhatsAppSettingsResponse;
import com.app.eventmanagmentsystem.repository.WhatsAppOutboxRepository;
import com.app.eventmanagmentsystem.model.WhatsAppOutbox;
import com.app.eventmanagmentsystem.model.enums.WhatsAppNotificationType;
import com.app.eventmanagmentsystem.model.enums.WhatsAppOutboxStatus;
import com.app.eventmanagmentsystem.service.impl.CertificateDeliveryService;
import com.app.eventmanagmentsystem.service.impl.WhatsAppNotificationService;
import com.app.eventmanagmentsystem.service.impl.WhatsAppSettingsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.persistence.criteria.Predicate;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Tag(name = "WhatsApp Settings", description = "Endpoints for managing Botsense WhatsApp integration settings, independent feature toggles, and templates")
@RestController
@RequestMapping("/api/v1/whatsapp")
@RequiredArgsConstructor
public class WhatsAppSettingsController {

    private final WhatsAppSettingsService settingsService;
    private final WhatsAppNotificationService notificationService;
    private final com.app.eventmanagmentsystem.service.impl.WhatsAppOutboxProcessor outboxProcessor;
    private final WhatsAppOutboxRepository outboxRepository;
    private final CertificateDeliveryService certificateDeliveryService;

    @Operation(summary = "Get WhatsApp integration settings", description = "Retrieves master and independent feature toggles (OTP, Pass Activation, Reminders) and template mappings.")
    @GetMapping("/settings")
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_VIEW')")
    public ResponseEntity<ApiResponse<WhatsAppSettingsResponse>> getSettings() {
        return ResponseEntity.ok(ApiResponse.success(settingsService.getSettings()));
    }

    @Operation(summary = "Update WhatsApp integration settings", description = "Updates master toggle and independent feature toggles. Requires WHATSAPP_CONFIG_MANAGE.")
    @PutMapping("/settings")
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<WhatsAppSettingsResponse>> updateSettings(
            @Valid @RequestBody UpdateWhatsAppSettingsRequest request,
            @AuthenticationPrincipal UserDetails userDetails) {
        String username = userDetails != null ? userDetails.getUsername() : "admin";
        WhatsAppSettingsResponse response = settingsService.updateSettings(request, username);
        return ResponseEntity.ok(ApiResponse.success("WhatsApp settings updated successfully", response));
    }

    @Operation(summary = "Test Botsense WhatsApp API connection", description = "Tests connection to Botsense API and verifies connected phone numbers.")
    @PostMapping("/test-connection")
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_VIEW')")
    public ResponseEntity<ApiResponse<WhatsAppSettingsResponse>> testConnection() {
        return ResponseEntity.ok(ApiResponse.success("Connection test completed", settingsService.testConnection()));
    }

    @Operation(summary = "List approved WhatsApp templates", description = "Retrieves all approved templates from Botsense for admin mapping and dispatch.")
    @GetMapping("/templates")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_TEMPLATE_VIEW', 'WHATSAPP_MESSAGE_SEND', 'WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<List<BotsenseTemplateItem>>> listTemplates() {
        return ResponseEntity.ok(ApiResponse.success(settingsService.getAvailableTemplates()));
    }

    @Operation(summary = "Send or resend an approved WhatsApp template message via Botsense",
               description = "Dispatches a Meta-approved WhatsApp template directly through the Botsense API to a recipient number and logs the result.")
    @PostMapping("/send-template")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_SEND', 'WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<SendWhatsAppTemplateResponse>> sendTemplateMessage(
            @Valid @RequestBody SendWhatsAppTemplateRequest request,
            @AuthenticationPrincipal UserDetails userDetails,
            HttpServletRequest httpRequest) {
        String operator = userDetails != null ? userDetails.getUsername() : "admin";
        String requestBaseUrl = resolvePublicBaseUrl(httpRequest);
        SendWhatsAppTemplateResponse response = notificationService.sendApprovedTemplateMessage(
                request, operator, requestBaseUrl);
        if (response.isSuccess()) {
            return ResponseEntity.ok(ApiResponse.success("WhatsApp template message sent via Botsense", response));
        }
        String errMsg = response.getErrorMessage() != null
                ? response.getErrorMessage()
                : "Botsense failed to send WhatsApp template message";
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(ApiResponse.<SendWhatsAppTemplateResponse>builder()
                        .success(false)
                        .message(errMsg)
                        .data(response)
                        .build());
    }

    private String resolvePublicBaseUrl(HttpServletRequest req) {
        if (req == null) return null;
        String forwardedProto = req.getHeader("X-Forwarded-Proto");
        boolean hasForwardedProto = forwardedProto != null && !forwardedProto.isBlank();
        String scheme = hasForwardedProto
                ? forwardedProto.split(",")[0].trim().toLowerCase()
                : req.getScheme().toLowerCase();

        String forwardedHost = req.getHeader("X-Forwarded-Host");
        if (forwardedHost != null && !forwardedHost.isBlank()) {
            return scheme + "://" + normalizeHostForScheme(forwardedHost.split(",")[0].trim(), scheme);
        }

        String hostHeader = req.getHeader("Host");
        if (hostHeader != null && !hostHeader.isBlank()) {
            return scheme + "://" + normalizeHostForScheme(hostHeader.split(",")[0].trim(), scheme);
        }

        String host = req.getServerName();
        String forwardedPort = req.getHeader("X-Forwarded-Port");
        int port = req.getServerPort();
        if (forwardedPort != null && !forwardedPort.isBlank()) {
            try {
                port = Integer.parseInt(forwardedPort.split(",")[0].trim());
            } catch (NumberFormatException ignored) {}
        } else if (hasForwardedProto) {
            port = "https".equals(scheme) ? 443 : 80;
        }

        boolean omitPort = port <= 0
                || ("http".equals(scheme) && (port == 80 || port == 443))
                || ("https".equals(scheme) && (port == 443 || port == 80));
        return omitPort ? (scheme + "://" + host) : (scheme + "://" + host + ":" + port);
    }

    private String normalizeHostForScheme(String hostWithOptionalPort, String scheme) {
        if (hostWithOptionalPort == null) return "";
        String trimmed = hostWithOptionalPort.trim();
        if (trimmed.endsWith(":80") || ("https".equals(scheme) && trimmed.endsWith(":443"))
                || ("http".equals(scheme) && trimmed.endsWith(":443"))) {
            return trimmed.substring(0, trimmed.lastIndexOf(':'));
        }
        return trimmed;
    }

    @Operation(summary = "Retry failed WhatsApp outbox messages", description = "Safely re-queues failed messages for redelivery after template payload correction, with deduplication checks.")
    @PostMapping("/outbox/retry-failed")
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<java.util.Map<String, Object>>> retryFailedMessages() {
        int count = outboxProcessor.retryFailedMessages();
        return ResponseEntity.ok(ApiResponse.success("Re-queued " + count + " failed message(s) for delivery",
                java.util.Map.of("requeuedCount", count)));
    }

    @Operation(summary = "List WhatsApp outbox items", description = "Retrieves paginated outbox items with state, attempts, timeout status, and reconciliation details.")
    @GetMapping("/outbox")
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_VIEW')")
    public ResponseEntity<ApiResponse<Page<WhatsAppOutboxResponse>>> listOutbox(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) WhatsAppNotificationType type,
            @RequestParam(required = false) WhatsAppOutboxStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "createdAt") String sortBy,
            @RequestParam(defaultValue = "desc") String sortDir) {

        Sort.Direction direction = "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.min(100, Math.max(1, size)), Sort.by(direction, sortBy));

        Specification<WhatsAppOutbox> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (search != null && !search.isBlank()) {
                String pattern = "%" + search.trim() + "%";
                predicates.add(cb.or(
                        cb.like(root.get("recipientMobile"), pattern),
                        cb.like(root.get("recipientName"), pattern),
                        cb.like(root.get("templateName"), pattern),
                        cb.like(root.get("referenceId"), pattern),
                        cb.like(root.get("providerMessageId"), pattern)
                ));
            }
            if (type != null) {
                predicates.add(cb.equal(root.get("notificationType"), type));
            }
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        Page<WhatsAppOutbox> result = outboxRepository.findAll(spec, pageable);
        Page<WhatsAppOutboxResponse> responses = result.map(this::toOutboxResponse);
        return ResponseEntity.ok(ApiResponse.success(responses));
    }

    @Operation(summary = "Manually resend an ambiguous or failed WhatsApp outbox record",
               description = "Requires explicit admin confirmation. Operator must acknowledge the message may already have been delivered.")
    @PostMapping("/outbox/{outboxId}/manual-resend")
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<String>> manualResend(
            @Parameter(description = "Outbox UUID") @PathVariable UUID outboxId,
            @AuthenticationPrincipal UserDetails userDetails) {

        String operator = userDetails != null ? userDetails.getUsername() : "admin";
        outboxProcessor.manualResend(outboxId, operator);
        return ResponseEntity.ok(ApiResponse.success("Message re-queued for delivery by " + operator, null));
    }

    @Operation(summary = "Trigger reconciliation for an UNKNOWN outbox record",
               description = "Checks message audit logs and provider APIs to reconcile delivery status.")
    @PostMapping("/outbox/{outboxId}/reconcile")
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<WhatsAppOutboxResponse>> reconcile(
            @Parameter(description = "Outbox UUID") @PathVariable UUID outboxId) {

        WhatsAppOutbox item = outboxRepository.findById(outboxId)
                .orElseThrow(() -> new IllegalArgumentException("Outbox record not found: " + outboxId));
        outboxProcessor.reconcileRecord(item);
        return ResponseEntity.ok(ApiResponse.success("Reconciliation completed", toOutboxResponse(item)));
    }

    @Operation(summary = "List participation certificate delivery jobs",
               description = "Retrieves paginated 1-hour delayed certificate jobs with independent Email and WhatsApp channel statuses.")
    @GetMapping("/certificates")
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_VIEW')")
    public ResponseEntity<ApiResponse<Page<CertificateDeliveryJobResponse>>> listCertificateJobs(
            @RequestParam(required = false) UUID eventId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.min(100, Math.max(1, size)),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<CertificateDeliveryJobResponse> result = certificateDeliveryService
                .listCertificateJobs(eventId, pageable)
                .map(CertificateDeliveryJobResponse::fromEntity);
        return ResponseEntity.ok(ApiResponse.success(result));
    }

    @Operation(summary = "Manually resend pending/failed certificate delivery",
               description = "Re-queues only incomplete channels without duplicating already-sent channels.")
    @PostMapping("/certificates/{jobId}/resend")
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<CertificateDeliveryJobResponse>> resendCertificate(
            @Parameter(description = "Certificate job UUID") @PathVariable UUID jobId,
            @RequestParam(defaultValue = "false") boolean includeWhatsAppIfUnknown,
            @AuthenticationPrincipal UserDetails userDetails) {
        String operator = userDetails != null ? userDetails.getUsername() : "admin";
        CertificateDeliveryJobResponse response = CertificateDeliveryJobResponse.fromEntity(
                certificateDeliveryService.adminResendCertificate(jobId, includeWhatsAppIfUnknown, operator));
        return ResponseEntity.ok(ApiResponse.success("Certificate delivery re-queued by " + operator, response));
    }

    private WhatsAppOutboxResponse toOutboxResponse(WhatsAppOutbox o) {
        return WhatsAppOutboxResponse.builder()
                .id(o.getId())
                .recipientMobile(o.getRecipientMobile())
                .maskedMobile(WhatsAppOutboxResponse.maskPhoneNumber(o.getRecipientMobile()))
                .recipientName(o.getRecipientName())
                .notificationType(o.getNotificationType())
                .referenceId(o.getReferenceId())
                .templateName(o.getTemplateName())
                .status(o.getStatus())
                .attemptCount(o.getAttemptCount())
                .maxAttempts(o.getMaxAttempts())
                .lastError(o.getLastError())
                .lastErrorCategory(o.getLastErrorCategory())
                .nextRetryAt(o.getNextRetryAt())
                .providerMessageId(o.getProviderMessageId())
                .lastDispatchAt(o.getLastDispatchAt())
                .unknownOutcomeAt(o.getUnknownOutcomeAt())
                .reconciliationStatus(o.getReconciliationStatus())
                .reconciliationAttempts(o.getReconciliationAttempts())
                .createdAt(o.getCreatedAt())
                .updatedAt(o.getUpdatedAt())
                .build();
    }
}
