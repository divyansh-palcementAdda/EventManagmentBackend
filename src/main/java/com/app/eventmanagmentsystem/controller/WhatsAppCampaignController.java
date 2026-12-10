package com.app.eventmanagmentsystem.controller;

import com.app.eventmanagmentsystem.model.WhatsAppCampaignAuditLog;
import com.app.eventmanagmentsystem.model.WhatsAppCampaignDelivery;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignDeliveryStatus;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import com.app.eventmanagmentsystem.payload.ApiResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.*;
import com.app.eventmanagmentsystem.repository.WhatsAppCampaignAuditLogRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppCampaignDeliveryRepository;
import com.app.eventmanagmentsystem.service.impl.*;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Tag(name = "WhatsApp Campaigns", description = "Automated campaigns, event schedules, personalized artwork, bulk sender, template config & testing")
@RestController
@RequestMapping("/api/v1/whatsapp/campaigns")
@RequiredArgsConstructor
public class WhatsAppCampaignController {

    private final WhatsAppCampaignService campaignService;
    private final WhatsAppTemplateConfigurationService templateConfigService;
    private final WhatsAppTemplateTestService templateTestService;
    private final PersonalizedPassArtworkService artworkService;
    private final WhatsAppCampaignRetryService retryService;
    private final WorkerMetricsService metricsService;
    private final WhatsAppCampaignDeliveryRepository deliveryRepository;
    private final WhatsAppCampaignAuditLogRepository auditLogRepository;

    @Operation(summary = "Get WhatsApp campaign overview stats")
    @GetMapping("/overview")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_CONFIG_VIEW', 'WHATSAPP_MESSAGE_VIEW')")
    public ResponseEntity<ApiResponse<WhatsAppCampaignOverviewResponse>> getOverview(
            @RequestParam(required = false) UUID eventId) {
        return ResponseEntity.ok(ApiResponse.success(campaignService.getCampaignOverview(eventId)));
    }

    @Operation(summary = "List template metadata catalog with live Botsense inspection")
    @GetMapping("/templates")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_TEMPLATE_VIEW', 'WHATSAPP_CONFIG_VIEW', 'WHATSAPP_MESSAGE_SEND')")
    public ResponseEntity<ApiResponse<List<WhatsAppTemplateConfigResponse>>> listTemplateConfigs() {
        return ResponseEntity.ok(ApiResponse.success(templateConfigService.listAllTemplatesWithLiveInspection()));
    }

    @Operation(summary = "Update template metadata enabled toggle or header media behavior")
    @PutMapping("/templates/{id}")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_TEMPLATE_MANAGE', 'WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<WhatsAppTemplateConfigResponse>> updateTemplateConfig(
            @PathVariable UUID id,
            @RequestBody UpdateWhatsAppTemplateConfigRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Template metadata updated",
                templateConfigService.updateTemplateConfig(id, request)));
    }

    @Operation(summary = "Preview static or personalized sample artwork for template verification")
    @GetMapping(value = "/templates/preview-artwork/{artworkType}", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> previewTemplateArtwork(
            @PathVariable String artworkType,
            @RequestParam(required = false) UUID passId) {
        byte[] bytes;
        if (passId != null && "MIDNIGHT_REMINDER".equalsIgnoreCase(artworkType)) {
            bytes = artworkService.generatePersonalizedMidnightReminder(passId, null).bytes();
        } else if (passId != null && "GATE_REMINDER".equalsIgnoreCase(artworkType)) {
            bytes = artworkService.generatePersonalizedEntryPassReminder(passId, null).bytes();
        } else {
            bytes = artworkService.readStaticPreviewByType(artworkType);
        }
        if (bytes == null || bytes.length == 0) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(PersonalizedPassArtworkService.isJpegBytes(bytes) ? MediaType.IMAGE_JPEG : MediaType.IMAGE_PNG)
                .header(HttpHeaders.CACHE_CONTROL, "public, max-age=3600")
                .body(bytes);
    }

    @Operation(summary = "Serve generated campaign artwork cleanly via opaque artifact key")
    @GetMapping(value = "/media/{artifactKey}", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> serveArtifact(@PathVariable String artifactKey) {
        if ("itinerary-guide-static".equalsIgnoreCase(artifactKey)) {
            byte[] bytes = artworkService.getItineraryArtworkBytes();
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_PNG)
                    .header(HttpHeaders.CACHE_CONTROL, "public, max-age=3600")
                    .body(bytes);
        }
        WhatsAppCampaignDelivery d = deliveryRepository.findByArtifactKey(artifactKey).orElse(null);
        if (d == null) {
            return ResponseEntity.notFound().build();
        }
        byte[] bytes = artworkService.loadOrReadExistingArtifact(d.getArtifactPath());
        if (bytes == null || bytes.length == 0) {
            if (d.getPassId() != null && d.getCampaignType() == WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER) {
                bytes = artworkService.generatePersonalizedMidnightReminder(d.getPassId(), d.getId()).bytes();
            } else if (d.getPassId() != null && d.getCampaignType() == WhatsAppCampaignType.GATE_OPEN_REMINDER) {
                bytes = artworkService.generatePersonalizedEntryPassReminder(d.getPassId(), d.getId()).bytes();
            } else if (d.getCampaignType() == WhatsAppCampaignType.ITINERARY) {
                bytes = artworkService.getItineraryArtworkBytes();
            }
        }
        if (bytes == null || bytes.length == 0) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(PersonalizedPassArtworkService.isJpegBytes(bytes) ? MediaType.IMAGE_JPEG : MediaType.IMAGE_PNG)
                .header(HttpHeaders.CACHE_CONTROL, "public, max-age=86400")
                .body(bytes);
    }

    @Operation(summary = "Get automated campaign schedules for an event")
    @GetMapping("/events/{eventId}/schedules")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_CONFIG_VIEW', 'WHATSAPP_MESSAGE_VIEW')")
    public ResponseEntity<ApiResponse<List<WhatsAppEventScheduleResponse>>> getEventSchedules(
            @PathVariable UUID eventId) {
        return ResponseEntity.ok(ApiResponse.success(campaignService.getSchedulesForEvent(eventId)));
    }

    @Operation(summary = "Update an automated campaign schedule for an event")
    @PutMapping("/events/{eventId}/schedules")
    @PreAuthorize("hasAuthority('WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<WhatsAppEventScheduleResponse>> updateEventSchedule(
            @PathVariable UUID eventId,
            @Valid @RequestBody UpdateWhatsAppEventScheduleRequest request,
            @AuthenticationPrincipal UserDetails userDetails) {
        String operator = userDetails != null ? userDetails.getUsername() : "admin";
        return ResponseEntity.ok(ApiResponse.success("Schedule updated",
                campaignService.updateScheduleForEvent(eventId, request, operator)));
    }

    @Operation(summary = "Queue asynchronous evaluation of eligible recipients for an event schedule")
    @PostMapping("/events/{eventId}/schedules/{scheduleId}/evaluate")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_CONFIG_MANAGE', 'WHATSAPP_MESSAGE_SEND')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> evaluateSchedule(
            @PathVariable UUID eventId,
            @PathVariable UUID scheduleId) {
        campaignService.triggerAsyncScheduleEvaluation(scheduleId);
        return ResponseEntity.accepted().body(ApiResponse.success(
                "Campaign schedule evaluation queued asynchronously on background planner",
                Map.of("scheduleId", scheduleId, "queued", true)));
    }

    @Operation(summary = "Live worker pools, outbox backlog, API latency, and HikariCP metrics")
    @GetMapping("/metrics")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_CONFIG_VIEW', 'REPORT_VIEW')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getWorkerMetrics() {
        return ResponseEntity.ok(ApiResponse.success(metricsService.getFullMetricsSnapshot()));
    }

    @Operation(summary = "Preview filtered bulk WhatsApp recipients with backend pagination")
    @PostMapping("/bulk/preview-recipients")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_SEND', 'WHATSAPP_CONFIG_MANAGE', 'PASS_VIEW')")
    public ResponseEntity<ApiResponse<Page<BulkRecipientPreviewResponse>>> previewBulkRecipients(
            @RequestBody BulkRecipientFilterRequest filter,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.min(100, Math.max(1, size)),
                Sort.by(Sort.Direction.ASC, "sequenceNumber"));
        return ResponseEntity.ok(ApiResponse.success(campaignService.previewBulkRecipients(filter, pageable)));
    }

    @Operation(summary = "Start an asynchronous idempotent bulk WhatsApp campaign")
    @PostMapping("/bulk")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_SEND', 'WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<WhatsAppCampaignResponse>> startBulkCampaign(
            @Valid @RequestBody BulkWhatsAppCampaignRequest request,
            @AuthenticationPrincipal UserDetails userDetails) {
        String operator = userDetails != null ? userDetails.getUsername() : "admin";
        return ResponseEntity.ok(ApiResponse.success("Bulk campaign queued",
                campaignService.startBulkCampaign(request, operator)));
    }

    @Operation(summary = "List bulk & scheduled campaign batches")
    @GetMapping
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_VIEW', 'WHATSAPP_CONFIG_VIEW')")
    public ResponseEntity<ApiResponse<Page<WhatsAppCampaignResponse>>> listCampaigns(
            @RequestParam(required = false) UUID eventId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.min(100, Math.max(1, size)));
        return ResponseEntity.ok(ApiResponse.success(campaignService.listCampaigns(eventId, pageable)));
    }

    @Operation(summary = "Retry only failed deliveries in a bulk campaign without resending successful ones")
    @PostMapping("/{campaignId}/retry-failed")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_RETRY', 'WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> retryFailedBulkCampaign(
            @PathVariable UUID campaignId,
            @AuthenticationPrincipal UserDetails userDetails) {
        String operator = userDetails != null ? userDetails.getUsername() : "admin";
        int requeued = campaignService.retryFailedBulkCampaign(campaignId, operator);
        return ResponseEntity.ok(ApiResponse.success("Re-queued " + requeued + " failed recipient(s)",
                Map.of("requeuedCount", requeued)));
    }

    @Operation(summary = "Export campaign delivery results as CSV")
    @GetMapping("/{campaignId}/export")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_VIEW', 'WHATSAPP_CONFIG_VIEW', 'ATTENDEE_EXPORT')")
    public ResponseEntity<byte[]> exportCampaignCsv(@PathVariable UUID campaignId) {
        String csv = campaignService.exportCampaignResultsCsv(campaignId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/csv"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"whatsapp-campaign-" + campaignId + ".csv\"")
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    @Operation(summary = "List paginated campaign deliveries with filters")
    @GetMapping("/deliveries")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_VIEW', 'WHATSAPP_CONFIG_VIEW')")
    public ResponseEntity<ApiResponse<Page<WhatsAppCampaignDeliveryResponse>>> listDeliveries(
            @RequestParam(required = false) UUID eventId,
            @RequestParam(required = false) UUID campaignId,
            @RequestParam(required = false) WhatsAppCampaignType campaignType,
            @RequestParam(required = false) String templateName,
            @RequestParam(required = false) WhatsAppCampaignDeliveryStatus status,
            @RequestParam(required = false) String errorCode,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) Instant fromDate,
            @RequestParam(required = false) Instant toDate,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.min(100, Math.max(1, size)),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        return ResponseEntity.ok(ApiResponse.success(campaignService.listDeliveries(
                eventId, campaignId, campaignType, templateName, status, errorCode, search, fromDate, toDate, pageable)));
    }

    @Operation(summary = "Trigger reconciliation on an UNKNOWN campaign delivery")
    @PostMapping("/deliveries/{deliveryId}/reconcile")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_CONFIG_MANAGE', 'WHATSAPP_MESSAGE_RETRY')")
    public ResponseEntity<ApiResponse<WhatsAppCampaignDeliveryResponse>> reconcileDelivery(
            @PathVariable UUID deliveryId) {
        WhatsAppCampaignDelivery updated = retryService.reconcileSingleDelivery(deliveryId);
        if (updated == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(ApiResponse.success("Reconciliation completed",
                campaignService.toDeliveryResponse(updated)));
    }

    @Operation(summary = "Inspect live Botsense/Meta delivery status and local logs for a provider message ID without resending")
    @GetMapping("/messages/{providerMessageId}/status")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_VIEW', 'WHATSAPP_CONFIG_VIEW')")
    public ResponseEntity<ApiResponse<Map<String, Object>>> inspectProviderMessageStatus(
            @PathVariable String providerMessageId) {
        return ResponseEntity.ok(ApiResponse.success("Provider delivery inspection completed",
                retryService.inspectProviderMessageStatus(providerMessageId)));
    }

    @Operation(summary = "Preview a template test payload cleanly without sending")
    @PostMapping("/template-test/preview")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_SEND', 'WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<WhatsAppTemplateTestResponse>> previewTemplateTest(
            @Valid @RequestBody WhatsAppTemplateTestRequest request,
            @AuthenticationPrincipal UserDetails userDetails) {
        String operator = userDetails != null ? userDetails.getUsername() : "admin";
        return ResponseEntity.ok(ApiResponse.success(templateTestService.previewOrSendTest(request, operator, true)));
    }

    @Operation(summary = "Send an isolated WhatsApp template test message without side effects")
    @PostMapping("/template-test/send")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_SEND', 'WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<ApiResponse<WhatsAppTemplateTestResponse>> sendTemplateTest(
            @Valid @RequestBody WhatsAppTemplateTestRequest request,
            @AuthenticationPrincipal UserDetails userDetails) {
        String operator = userDetails != null ? userDetails.getUsername() : "admin";
        WhatsAppTemplateTestResponse res = templateTestService.previewOrSendTest(request, operator, false);
        if (res.isSuccess()) {
            return ResponseEntity.ok(ApiResponse.success("Test WhatsApp message sent", res));
        }
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(ApiResponse.<WhatsAppTemplateTestResponse>builder()
                        .success(false)
                        .message(res.getErrorMessage() != null ? res.getErrorMessage() : "Provider rejected test message")
                        .data(res)
                        .build());
    }

    @Operation(summary = "View campaign & template-test audit logs")
    @GetMapping("/audit-logs")
    @PreAuthorize("hasAnyAuthority('WHATSAPP_MESSAGE_VIEW', 'WHATSAPP_CONFIG_VIEW', 'AUDIT_LOG_VIEW')")
    public ResponseEntity<ApiResponse<Page<WhatsAppCampaignAuditLog>>> listAuditLogs(
            @RequestParam(required = false) UUID eventId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.min(100, Math.max(1, size)));
        Page<WhatsAppCampaignAuditLog> res = eventId != null
                ? auditLogRepository.findByEventIdOrderByCreatedAtDesc(eventId, pageable)
                : auditLogRepository.findAllByOrderByCreatedAtDesc(pageable);
        return ResponseEntity.ok(ApiResponse.success(res));
    }
}
