package com.app.eventmanagmentsystem.controller;

import com.app.eventmanagmentsystem.payload.ApiResponse;
import com.app.eventmanagmentsystem.payload.checkin.*;
import com.app.eventmanagmentsystem.service.impl.CheckInManifestService;
import com.app.eventmanagmentsystem.service.impl.CheckInService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.UUID;

@Tag(name = "Check-In", description = "Endpoints for gatekeeper check-in scan, idempotent confirmation, offline manifest, and sync")
@RestController
@RequestMapping({"/api/v1/checkin", "/api/v1/check-in"})
@RequiredArgsConstructor
public class CheckInController {

    private final CheckInService checkInService;
    private final CheckInManifestService manifestService;

    @Operation(
            summary = "Verify pass for check-in",
            description = "Lightweight verification of pass status, day validity, and check-in history without recording check-in. Requires CHECKIN_SCAN permission."
    )
    @PostMapping("/verify")
    public ResponseEntity<ApiResponse<CheckInVerificationResponse>> verifyPass(
            @Valid @RequestBody CheckInRequest request) {
        CheckInVerificationResponse response = checkInService.verifyPass(request);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @Operation(
            summary = "Perform idempotent check-in entry scan",
            description = "Validates the QR token/passId, ensures the pass is ACTIVATED and not revoked, verifies gatekeeper access, and commits an idempotent CheckIn entry. Requires CHECKIN_SCAN permission."
    )
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "Check-in successful"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "Idempotent replay of existing check-in"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "Invalid QR token or pass belongs to different event"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "Gatekeeper is not assigned to this event"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "Pass already checked in or idempotency key mismatch"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "410", description = "Pass has been revoked"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "422", description = "Pass has not been activated yet")
    })
    @PostMapping({"", "/confirm"})
    public ResponseEntity<ApiResponse<CheckInResponse>> checkIn(
            @Valid @RequestBody CheckInRequest request,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String headerIdempotencyKey) {
        if ((request.getIdempotencyKey() == null || request.getIdempotencyKey().isBlank())
                && headerIdempotencyKey != null && !headerIdempotencyKey.isBlank()) {
            request.setIdempotencyKey(headerIdempotencyKey.trim());
        }
        CheckInResponse response = checkInService.confirmCheckInWithConcurrencyRetry(request);
        HttpStatus status = response.isReplayed() ? HttpStatus.OK : HttpStatus.CREATED;
        String msg = response.isReplayed() ? "Check-in already confirmed (idempotent replay)" : "Check-in successful";
        return ResponseEntity.status(status)
                .body(ApiResponse.success(msg, response));
    }

    @Operation(
            summary = "Download paginated offline check-in manifest for an authorized event",
            description = "Returns compact pass verification snapshots (without unnecessary attendee PII) for offline IndexedDB caching. Requires CHECKIN_SCAN permission."
    )
    @GetMapping("/events/{eventId}/manifest")
    public ResponseEntity<ApiResponse<CheckInManifestResponse>> getEventManifest(
            @PathVariable UUID eventId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant since,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "1000") int size) {
        CheckInManifestResponse manifest = manifestService.getEventManifest(eventId, since, page, size);
        return ResponseEntity.ok(ApiResponse.success(manifest));
    }

    @Operation(
            summary = "Check offline manifest version and update status",
            description = "Lightweight metadata endpoint allowing devices to verify whether their local manifest cache is current. Requires CHECKIN_SCAN permission."
    )
    @GetMapping("/events/{eventId}/manifest/status")
    public ResponseEntity<ApiResponse<CheckInManifestStatusResponse>> getEventManifestStatus(
            @PathVariable UUID eventId) {
        CheckInManifestStatusResponse status = manifestService.getManifestStatus(eventId);
        return ResponseEntity.ok(ApiResponse.success(status));
    }

    @Operation(
            summary = "Synchronize offline check-in batch",
            description = "Processes queued offline check-in operations idempotently in isolated transactions and returns per-operation confirmations or conflict statuses. Requires CHECKIN_SCAN permission."
    )
    @PostMapping("/sync")
    public ResponseEntity<ApiResponse<BatchSyncCheckInResponse>> syncCheckIns(
            @Valid @RequestBody BatchSyncCheckInRequest request) {
        BatchSyncCheckInResponse response = checkInService.syncBatch(request);
        return ResponseEntity.ok(ApiResponse.success("Sync batch processed", response));
    }

    @Operation(
            summary = "Get check-in and goodies distribution stats",
            description = "Retrieves total checked-in attendees, goodies provided, and goodies not provided counts for an event."
    )
    @GetMapping("/stats")
    public ResponseEntity<ApiResponse<CheckInStatsResponse>> getStats(
            @RequestParam UUID eventId,
            @RequestParam(required = false) UUID eventDayId) {
        CheckInStatsResponse response = checkInService.getCheckInStats(eventId, eventDayId);
        return ResponseEntity.ok(ApiResponse.success(response));
    }

    @Operation(
            summary = "Update goodies distribution status for check-in record",
            description = "Authorized correction of goodies status for a specific check-in record. Resetting goodies is restricted to administrators."
    )
    @PatchMapping("/{checkInId}/goodies")
    public ResponseEntity<ApiResponse<CheckInResponse>> updateGoodies(
            @PathVariable UUID checkInId,
            @RequestParam boolean goodiesProvided) {
        CheckInResponse response = checkInService.updateGoodiesStatus(checkInId, goodiesProvided);
        return ResponseEntity.ok(ApiResponse.success("Goodies status updated successfully", response));
    }

    @Operation(
            summary = "Get unique attendee goodies distribution report for an event",
            description = "Returns unique checked-in attendee counts, deduplicated goodies distributed count, and per-attendee issuance details."
    )
    @GetMapping("/goodies/report")
    public ResponseEntity<ApiResponse<EventGoodiesReportResponse>> getGoodiesReport(
            @RequestParam UUID eventId) {
        return ResponseEntity.ok(ApiResponse.success(checkInService.getEventGoodiesReport(eventId)));
    }
}
