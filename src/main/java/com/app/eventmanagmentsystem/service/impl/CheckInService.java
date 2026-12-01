package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.exceptions.*;
import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.AuditOutcome;
import com.app.eventmanagmentsystem.model.enums.PassStatus;
import com.app.eventmanagmentsystem.payload.checkin.*;
import com.app.eventmanagmentsystem.payload.event.EventDayResponse;
import com.app.eventmanagmentsystem.repository.*;
import com.app.eventmanagmentsystem.security.AppUserDetails;
import com.app.eventmanagmentsystem.service.interfaces.AuditLogService;
import com.app.eventmanagmentsystem.util.PassLookupUtil;
import com.app.eventmanagmentsystem.util.QrTokenUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Transactional, high-performance, idempotent check-in service supporting multi-day event entry
 * and offline batch synchronization.
 *
 * <p>Concurrency &amp; Idempotency safety:
 * <ul>
 *   <li>Every logical check-in operation may carry a stable {@code idempotencyKey} backed by a unique DB constraint in {@code checkin_idempotency}.</li>
 *   <li>The EventPass row is locked via {@code PESSIMISTIC_WRITE} before state checks.</li>
 *   <li>A unique DB constraint on {@code check_ins (pass_id, event_day_id)} prevents duplicate check-ins for the same day across concurrent devices.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CheckInService {

    private final EventPassRepository passRepository;
    private final CheckInRepository checkInRepository;
    private final CheckInIdempotencyRepository idempotencyRepository;
    private final EventGatekeeperRepository gatekeeperRepository;
    private final EventRepository eventRepository;
    private final EventDayRepository eventDayRepository;
    private final QrTokenUtil qrTokenUtil;
    private final PassLookupUtil passLookupUtil;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final CheckInTransactionHelper transactionHelper;

    @PreAuthorize("hasAuthority('CHECKIN_SCAN')")
    @Transactional(readOnly = true)
    public CheckInVerificationResponse verifyPass(CheckInRequest request) {
        AppUserDetails actor = currentUser();

        // 1. Authorize actor for this event (SUPER_ADMIN bypasses, GATEKEEPER requires active assignment)
        validateCheckInAccess(request.getEventId(), actor);

        // 2. Single-query optimized pass fetch (pre-fetches event, attendee, validDays)
        EventPass pass = passLookupUtil.findPassForCheckInVerify(request.getPassId(), request.getRawToken())
                .orElseThrow(InvalidQrTokenException::new);

        // 3. Ensure pass belongs to the requested event
        Event event = pass.getEvent();
        if (!event.getId().equals(request.getEventId())) {
            log.warn("Pass event mismatch: pass {} belongs to event {}, but verification requested for event {}",
                    pass.getPassNumber(), event.getId(), request.getEventId());
            throw new PassEventMismatchException();
        }

        List<EventDay> allEventDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());
        EventDay eventDay = resolveEventDayReadOnly(event, allEventDays, request.getEventDayId());

        List<EventDayResponse> validDays = pass.getValidDays() != null && !pass.getValidDays().isEmpty()
                ? pass.getValidDays().stream()
                        .sorted(Comparator.comparingInt(EventDay::getDayNumber))
                        .map(d -> EventDayResponse.builder()
                                .id(d.getId())
                                .dayNumber(d.getDayNumber())
                                .eventDate(d.getEventDate())
                                .label(d.getLabel())
                                .build())
                        .collect(Collectors.toList())
                : allEventDays.stream()
                        .map(d -> EventDayResponse.builder()
                                .id(d.getId())
                                .dayNumber(d.getDayNumber())
                                .eventDate(d.getEventDate())
                                .label(d.getLabel())
                                .build())
                        .collect(Collectors.toList());

        Attendee attendee = pass.getAttendee();
        String attendeeName = attendee != null ? attendee.getFullName()
                : (pass.getStatus() == PassStatus.ACTIVATED ? "No Identity (Auto-Activated)" : null);
        String attendeeEmail = attendee != null ? attendee.getEmail() : null;
        String attendeeOrg = attendee != null ? attendee.getOrganization() : null;
        String attendeeDesig = attendee != null ? attendee.getDesignation() : null;
        UUID attendeeId = attendee != null ? attendee.getId() : null;

        CheckInVerificationResponse.CheckInVerificationResponseBuilder builder =
                CheckInVerificationResponse.builder()
                        .passId(pass.getId())
                        .passNumber(pass.getPassNumber())
                        .category(pass.getCategory())
                        .eventId(event.getId())
                        .eventName(event.getName())
                        .eventCode(event.getEventCode())
                        .venue(event.getVenue())
                        .eventDayId(eventDay != null ? eventDay.getId() : null)
                        .dayNumber(eventDay != null ? eventDay.getDayNumber() : null)
                        .activeCheckInDay(eventDay != null ? "DAY_" + eventDay.getDayNumber() : "DAY_1")
                        .eventDate(eventDay != null && eventDay.getEventDate() != null ? eventDay.getEventDate().toString() : null)
                        .eventDayLabel(eventDay != null ? eventDay.getLabel() : "Day 1")
                        .attendeeId(attendeeId)
                        .attendeeName(attendeeName)
                        .attendeeEmail(attendeeEmail)
                        .attendeeOrganization(attendeeOrg)
                        .attendeeDesignation(attendeeDesig)
                        .validDays(validDays);

        // Check REVOKED
        if (pass.getStatus() == PassStatus.REVOKED) {
            return builder
                    .valid(false)
                    .eligibleForCheckIn(false)
                    .status("REVOKED")
                    .checkInStatus("REVOKED")
                    .message("Pass has been revoked: " + (pass.getRevocationReason() != null ? pass.getRevocationReason() : "Revoked by administrator"))
                    .build();
        }

        // Check NOT_ACTIVATED
        if (pass.getStatus() == PassStatus.NOT_ACTIVATED) {
            return builder
                    .valid(true)
                    .eligibleForCheckIn(false)
                    .status("NOT_ACTIVATED")
                    .checkInStatus("NOT_ACTIVATED")
                    .message("This pass has not been activated yet. The attendee must activate the pass before entry.")
                    .build();
        }

        // Check Day validity
        if (eventDay != null && pass.getValidDays() != null && !pass.getValidDays().isEmpty()) {
            boolean validForDay = pass.getValidDays().stream()
                    .anyMatch(d -> d.getId().equals(eventDay.getId()));
            if (!validForDay) {
                return builder
                        .valid(true)
                        .eligibleForCheckIn(false)
                        .status("NOT_VALID_TODAY")
                        .checkInStatus("NOT_CHECKED_IN")
                        .message("Pass is not valid for " + eventDay.getLabel() + " (Day " + eventDay.getDayNumber() + ").")
                        .build();
            }
        }

        // Check Existing Check-In for this event day
        if (eventDay != null) {
            Optional<CheckIn> existingCheckIn = checkInRepository.findByPassIdAndEventDayId(pass.getId(), eventDay.getId());
            if (existingCheckIn.isPresent()) {
                CheckIn ci = existingCheckIn.get();
                return builder
                        .valid(true)
                        .eligibleForCheckIn(false)
                        .status("ALREADY_CHECKED_IN")
                        .checkInStatus("CHECKED_IN")
                        .alreadyCheckedIn(true)
                        .checkedInAt(ci.getCheckedInAt())
                        .checkedInByName(ci.getCheckedInByName())
                        .goodiesProvided(ci.isGoodiesProvided())
                        .goodiesProvidedAt(ci.getGoodiesProvidedAt())
                        .goodiesProvidedByName(ci.getGoodiesProvidedByName())
                        .message("Pass has already been checked in for " + eventDay.getLabel() + ".")
                        .build();
            }
        }

        // All checks passed!
        return builder
                .valid(true)
                .eligibleForCheckIn(true)
                .status("READY_FOR_CHECKIN")
                .checkInStatus("NOT_CHECKED_IN")
                .alreadyCheckedIn(false)
                .goodiesProvided(false)
                .message("Pass is valid and ready for check-in.")
                .build();
    }

    /**
     * Controller-facing entry point for check-in confirmation with safe retry if two concurrent
     * HTTP requests attempt to claim the exact same idempotency key simultaneously.
     */
    @PreAuthorize("hasAuthority('CHECKIN_SCAN')")
    public CheckInResponse confirmCheckInWithConcurrencyRetry(CheckInRequest request) {
        String idemKey = normalizeKey(request.getIdempotencyKey());
        try {
            return transactionHelper.runInNewTransaction(() -> performCheckIn(request));
        } catch (DataIntegrityViolationException | PessimisticLockingFailureException ex) {
            if (idemKey != null) {
                // Concurrent thread with the same idempotency key just committed or is finishing
                for (int attempt = 0; attempt < 3; attempt++) {
                    try {
                        Thread.sleep(40L * (attempt + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    try {
                        return transactionHelper.runInNewTransaction(() -> performCheckIn(request));
                    } catch (PessimisticLockingFailureException ignored) {
                        // Retry briefly until the competing transaction finishes
                    }
                }
            }
            if (ex instanceof DataIntegrityViolationException) {
                throw new PassAlreadyCheckedInException("Pass has already been checked in for this event day.");
            }
            throw ex;
        }
    }

    @PreAuthorize("hasAuthority('CHECKIN_SCAN')")
    @Transactional
    public CheckInResponse performCheckIn(CheckInRequest request) {
        AppUserDetails actor = currentUser();

        // 1. Authorize actor for this event
        validateCheckInAccess(request.getEventId(), actor);

        if (request.getPassId() == null && (request.getRawToken() == null || request.getRawToken().isBlank())) {
            throw new InvalidQrTokenException();
        }

        String idemKey = normalizeKey(request.getIdempotencyKey());
        String requestHash = computeRequestHash(request);
        CheckInIdempotency idemRecord = null;

        // 2. Database-backed Idempotency Verification
        if (idemKey != null) {
            Optional<CheckInIdempotency> existingOpt = idempotencyRepository.findByIdempotencyKeyForUpdate(idemKey);
            if (existingOpt.isPresent()) {
                CheckInIdempotency existing = existingOpt.get();
                if (!existing.getActorUserId().equals(actor.getUserId())
                        || !existing.getEventId().equals(request.getEventId())
                        || !existing.getRequestHash().equals(requestHash)) {
                    throw new IdempotencyConflictException(
                            "Idempotency key cannot be reused with a different event, staff identity, or check-in payload.");
                }
                if ("COMPLETED".equals(existing.getStatus()) && existing.getResponsePayload() != null) {
                    CheckInResponse replayed = deserializeCheckInResponse(existing.getResponsePayload());
                    if (replayed != null) {
                        log.info("Idempotent replay for key {} (pass {})", idemKey, replayed.getPassNumber());
                        return replayed.toBuilder()
                                .replayed(true)
                                .status("CHECKED_IN")
                                .idempotencyKey(idemKey)
                                .build();
                    }
                } else if ("CONFLICT".equals(existing.getStatus())) {
                    throw new PassAlreadyCheckedInException("Check-in operation previously resulted in a duplicate conflict.");
                }
                idemRecord = existing;
            } else {
                idemRecord = CheckInIdempotency.builder()
                        .idempotencyKey(idemKey)
                        .eventId(request.getEventId())
                        .passId(request.getPassId())
                        .eventDayId(request.getEventDayId())
                        .actorUserId(actor.getUserId())
                        .deviceId(trimToMax(request.getDeviceId(), 120))
                        .requestHash(requestHash)
                        .status("PROCESSING")
                        .httpStatus(201)
                        .createdAt(Instant.now())
                        .build();
                idemRecord = idempotencyRepository.saveAndFlush(idemRecord);
            }
        }

        // 3. Single-query pessimistic write lock on EventPass
        EventPass pass = passLookupUtil.findPassForCheckInConfirmWithLock(request.getPassId(), request.getRawToken())
                .orElseThrow(InvalidQrTokenException::new);

        // If both passId and rawToken were provided, verify they correspond to the same pass
        if (request.getPassId() != null && request.getRawToken() != null && !request.getRawToken().isBlank()) {
            String extracted = passLookupUtil.extractIdentifier(request.getRawToken());
            if (!matchesPassIdentifier(pass, extracted)) {
                throw new InvalidQrTokenException();
            }
        }

        // 4. Ensure pass belongs to the requested event
        if (!pass.getEvent().getId().equals(request.getEventId())) {
            log.warn("Pass event mismatch: pass {} belongs to event {}, but check-in requested for event {}",
                    pass.getPassNumber(), pass.getEvent().getId(), request.getEventId());
            throw new PassEventMismatchException();
        }

        // 5. State checks under pessimistic lock
        if (pass.getStatus() == PassStatus.REVOKED) {
            throw new PassRevokedException();
        }
        if (pass.getStatus() == PassStatus.NOT_ACTIVATED) {
            throw new PassNotActivatedException();
        }

        Attendee attendee = pass.getAttendee();

        // 6. Resolve EventDay and validate multi-day validity
        EventDay eventDay = resolveEventDay(pass.getEvent(), request.getEventDayId());

        if (pass.getValidDays() != null && !pass.getValidDays().isEmpty()) {
            boolean validForDay = pass.getValidDays().stream()
                    .anyMatch(d -> d.getId().equals(eventDay.getId()));
            if (!validForDay) {
                throw new PassNotValidForDayException(
                        "Pass is not valid for " + eventDay.getLabel() + " (Day " + eventDay.getDayNumber() + ")");
            }
        }

        // 7. Business-level uniqueness check (pass + eventDay)
        if (checkInRepository.existsByPassIdAndEventDayId(pass.getId(), eventDay.getId())) {
            throw new PassAlreadyCheckedInException("Pass has already been checked in for " + eventDay.getLabel());
        }

        // 8. Commit CheckIn record using authoritative server timestamp & authenticated actor
        Instant now = Instant.now();
        CheckIn checkIn = new CheckIn();
        checkIn.setEvent(pass.getEvent());
        checkIn.setPass(pass);
        checkIn.setAttendee(attendee);
        checkIn.setEventDay(eventDay);
        checkIn.setCheckedInById(actor.getUserId().toString());
        checkIn.setCheckedInByName(actor.getFullName());
        checkIn.setCheckedInAt(now);
        checkIn.setRequestId(trimToMax(request.getRequestId(), 100));
        checkIn.setDeviceId(trimToMax(request.getDeviceId(), 120));
        checkIn.setOfflineOperationId(trimToMax(request.getOperationId() != null ? request.getOperationId() : idemKey, 100));
        checkIn.setScannedAt(request.getScannedAt());

        boolean goodies = Boolean.TRUE.equals(request.getGoodiesProvided());
        checkIn.setGoodiesProvided(goodies);
        if (goodies) {
            checkIn.setGoodiesProvidedAt(now);
            checkIn.setGoodiesProvidedById(actor.getUserId().toString());
            checkIn.setGoodiesProvidedByName(actor.getFullName());
        } else {
            checkIn.setGoodiesProvidedAt(null);
            checkIn.setGoodiesProvidedById(null);
            checkIn.setGoodiesProvidedByName(null);
        }

        CheckIn saved;
        try {
            saved = checkInRepository.saveAndFlush(checkIn);
        } catch (DataIntegrityViolationException dive) {
            throw new PassAlreadyCheckedInException("Pass has already been checked in for " + eventDay.getLabel());
        }

        auditLogService.log("CHECKIN", "CheckIn", saved.getId().toString(),
                pass.getEvent().getId().toString(), AuditOutcome.SUCCESS,
                request.getRequestId() != null ? request.getRequestId() : idemKey,
                "Pass checked in: " + pass.getPassNumber() + " for " + eventDay.getLabel()
                        + (saved.isGoodiesProvided() ? " (Goodies Provided)" : " (No Goodies)")
                        + (request.getScannedAt() != null ? " [Offline Synced]" : ""));

        CheckInResponse response = toCheckInResponse(saved, pass, attendee, eventDay, actor, idemKey, false);

        if (idemRecord != null) {
            idemRecord.setPassId(pass.getId());
            idemRecord.setEventDayId(eventDay.getId());
            idemRecord.setStatus("COMPLETED");
            idemRecord.setHttpStatus(201);
            idemRecord.setResponsePayload(serializeCheckInResponse(response));
            idemRecord.setCompletedAt(now);
            idempotencyRepository.save(idemRecord);
        }

        return response;
    }

    /**
     * Synchronizes a batch of offline-queued check-in operations.
     * Each item executes in its own isolated REQUIRES_NEW transaction so one conflict/failure
     * never rolls back other valid operations in the batch.
     */
    @PreAuthorize("hasAuthority('CHECKIN_SCAN')")
    public BatchSyncCheckInResponse syncBatch(BatchSyncCheckInRequest batchRequest) {
        AppUserDetails actor = currentUser();
        validateCheckInAccess(batchRequest.getEventId(), actor);

        List<BatchSyncCheckInResponse.SyncOperationResult> results = new ArrayList<>();
        int confirmed = 0;
        int replayed = 0;
        int conflicts = 0;
        int failed = 0;

        for (CheckInRequest op : batchRequest.getOperations()) {
            if (op.getEventId() == null) {
                op.setEventId(batchRequest.getEventId());
            }
            if ((op.getDeviceId() == null || op.getDeviceId().isBlank()) && batchRequest.getDeviceId() != null) {
                op.setDeviceId(batchRequest.getDeviceId());
            }
            if ((op.getIdempotencyKey() == null || op.getIdempotencyKey().isBlank())
                    && op.getOperationId() != null && !op.getOperationId().isBlank()) {
                op.setIdempotencyKey(op.getOperationId());
            }

            String opId = op.getOperationId() != null ? op.getOperationId() : op.getIdempotencyKey();
            if (!batchRequest.getEventId().equals(op.getEventId())) {
                conflicts++;
                results.add(BatchSyncCheckInResponse.SyncOperationResult.builder()
                        .operationId(opId)
                        .idempotencyKey(op.getIdempotencyKey())
                        .passId(op.getPassId())
                        .eventDayId(op.getEventDayId())
                        .status("CONFLICT_EVENT_MISMATCH")
                        .errorCode("PASS_EVENT_MISMATCH")
                        .message("Operation event ID does not match batch event ID.")
                        .build());
                continue;
            }

            try {
                CheckInResponse resp = confirmCheckInWithConcurrencyRetry(op);
                if (resp.isReplayed()) {
                    replayed++;
                    results.add(BatchSyncCheckInResponse.SyncOperationResult.builder()
                            .operationId(opId)
                            .idempotencyKey(op.getIdempotencyKey())
                            .passId(resp.getPassId())
                            .eventDayId(resp.getEventDayId())
                            .status("REPLAYED")
                            .message("Already synchronized earlier; returned original confirmation.")
                            .checkIn(resp)
                            .build());
                } else {
                    confirmed++;
                    results.add(BatchSyncCheckInResponse.SyncOperationResult.builder()
                            .operationId(opId)
                            .idempotencyKey(op.getIdempotencyKey())
                            .passId(resp.getPassId())
                            .eventDayId(resp.getEventDayId())
                            .status("CONFIRMED")
                            .message("Check-in confirmed by server.")
                            .checkIn(resp)
                            .build());
                }
            } catch (PassAlreadyCheckedInException ex) {
                conflicts++;
                results.add(buildAlreadyCheckedInConflictResult(op, opId, ex.getMessage()));
            } catch (PassRevokedException ex) {
                conflicts++;
                results.add(BatchSyncCheckInResponse.SyncOperationResult.builder()
                        .operationId(opId)
                        .idempotencyKey(op.getIdempotencyKey())
                        .passId(op.getPassId())
                        .eventDayId(op.getEventDayId())
                        .status("CONFLICT_REVOKED")
                        .errorCode(ex.getErrorCode())
                        .message("Pass was revoked on the server after manifest download.")
                        .build());
            } catch (PassNotActivatedException ex) {
                conflicts++;
                results.add(BatchSyncCheckInResponse.SyncOperationResult.builder()
                        .operationId(opId)
                        .idempotencyKey(op.getIdempotencyKey())
                        .passId(op.getPassId())
                        .eventDayId(op.getEventDayId())
                        .status("CONFLICT_NOT_ACTIVATED")
                        .errorCode(ex.getErrorCode())
                        .message(ex.getMessage())
                        .build());
            } catch (PassNotValidForDayException | InvalidRequestException ex) {
                conflicts++;
                results.add(BatchSyncCheckInResponse.SyncOperationResult.builder()
                        .operationId(opId)
                        .idempotencyKey(op.getIdempotencyKey())
                        .passId(op.getPassId())
                        .eventDayId(op.getEventDayId())
                        .status("CONFLICT_INVALID_DAY")
                        .errorCode(ex.getErrorCode())
                        .message(ex.getMessage())
                        .build());
            } catch (PassEventMismatchException ex) {
                conflicts++;
                results.add(BatchSyncCheckInResponse.SyncOperationResult.builder()
                        .operationId(opId)
                        .idempotencyKey(op.getIdempotencyKey())
                        .passId(op.getPassId())
                        .eventDayId(op.getEventDayId())
                        .status("CONFLICT_EVENT_MISMATCH")
                        .errorCode(ex.getErrorCode())
                        .message(ex.getMessage())
                        .build());
            } catch (InvalidQrTokenException ex) {
                conflicts++;
                results.add(BatchSyncCheckInResponse.SyncOperationResult.builder()
                        .operationId(opId)
                        .idempotencyKey(op.getIdempotencyKey())
                        .passId(op.getPassId())
                        .eventDayId(op.getEventDayId())
                        .status("INVALID_PASS")
                        .errorCode(ex.getErrorCode())
                        .message(ex.getMessage())
                        .build());
            } catch (IdempotencyConflictException ex) {
                conflicts++;
                results.add(BatchSyncCheckInResponse.SyncOperationResult.builder()
                        .operationId(opId)
                        .idempotencyKey(op.getIdempotencyKey())
                        .passId(op.getPassId())
                        .eventDayId(op.getEventDayId())
                        .status("IDEMPOTENCY_MISMATCH")
                        .errorCode(ex.getErrorCode())
                        .message(ex.getMessage())
                        .build());
            } catch (EventAccessDeniedException ex) {
                throw ex;
            } catch (Exception ex) {
                failed++;
                log.error("Transient/unexpected error syncing offline operation {}: {}", opId, ex.getMessage(), ex);
                results.add(BatchSyncCheckInResponse.SyncOperationResult.builder()
                        .operationId(opId)
                        .idempotencyKey(op.getIdempotencyKey())
                        .passId(op.getPassId())
                        .eventDayId(op.getEventDayId())
                        .status("FAILED_RETRYABLE")
                        .errorCode("SYNC_TRANSIENT_ERROR")
                        .message("Temporary server error while syncing operation; safe to retry.")
                        .build());
            }
        }

        return BatchSyncCheckInResponse.builder()
                .eventId(batchRequest.getEventId())
                .processedAt(Instant.now())
                .totalReceived(batchRequest.getOperations().size())
                .confirmedCount(confirmed)
                .replayedCount(replayed)
                .conflictCount(conflicts)
                .failedCount(failed)
                .results(results)
                .build();
    }

    private BatchSyncCheckInResponse.SyncOperationResult buildAlreadyCheckedInConflictResult(
            CheckInRequest op, String opId, String defaultMessage) {
        try {
            return transactionHelper.runInNewReadOnlyTransaction(() -> {
                UUID passId = op.getPassId();
                if (passId == null && op.getRawToken() != null) {
                    passId = passLookupUtil.findPassForCheckInVerify(null, op.getRawToken())
                            .map(EventPass::getId).orElse(null);
                }
                Optional<CheckIn> existingCi = (passId != null && op.getEventDayId() != null)
                        ? checkInRepository.findByPassIdAndEventDayId(passId, op.getEventDayId())
                        : Optional.empty();
                if (existingCi.isEmpty() && passId != null) {
                    List<CheckIn> list = checkInRepository.findByPassId(passId);
                    if (!list.isEmpty()) {
                        existingCi = Optional.of(list.get(0));
                    }
                }
                CheckIn ci = existingCi.orElse(null);
                return BatchSyncCheckInResponse.SyncOperationResult.builder()
                        .operationId(opId)
                        .idempotencyKey(op.getIdempotencyKey())
                        .passId(passId != null ? passId : op.getPassId())
                        .eventDayId(ci != null && ci.getEventDay() != null ? ci.getEventDay().getId() : op.getEventDayId())
                        .status("CONFLICT_ALREADY_CHECKED_IN")
                        .errorCode("PASS_ALREADY_CHECKED_IN")
                        .message(defaultMessage != null ? defaultMessage : "Pass was already checked in on another device or session.")
                        .existingCheckedInAt(ci != null ? ci.getCheckedInAt() : null)
                        .existingCheckedInByName(ci != null ? ci.getCheckedInByName() : null)
                        .existingGoodiesProvided(ci != null ? ci.isGoodiesProvided() : null)
                        .build();
            });
        } catch (Exception e) {
            return BatchSyncCheckInResponse.SyncOperationResult.builder()
                    .operationId(opId)
                    .idempotencyKey(op.getIdempotencyKey())
                    .passId(op.getPassId())
                    .eventDayId(op.getEventDayId())
                    .status("CONFLICT_ALREADY_CHECKED_IN")
                    .errorCode("PASS_ALREADY_CHECKED_IN")
                    .message(defaultMessage != null ? defaultMessage : "Pass was already checked in.")
                    .build();
        }
    }

    @PreAuthorize("hasAuthority('CHECKIN_SCAN')")
    @Transactional
    public CheckInResponse updateGoodiesStatus(UUID checkInId, boolean goodiesProvided) {
        AppUserDetails actor = currentUser();
        CheckIn checkIn = checkInRepository.findById(checkInId)
                .orElseThrow(() -> new ResourceNotFoundException("CheckIn", checkInId.toString()));
        validateCheckInAccess(checkIn.getEvent().getId(), actor);

        checkIn.setGoodiesProvided(goodiesProvided);
        if (goodiesProvided) {
            checkIn.setGoodiesProvidedAt(Instant.now());
            checkIn.setGoodiesProvidedById(actor.getUserId().toString());
            checkIn.setGoodiesProvidedByName(actor.getFullName());
        } else {
            checkIn.setGoodiesProvidedAt(null);
            checkIn.setGoodiesProvidedById(null);
            checkIn.setGoodiesProvidedByName(null);
        }
        CheckIn saved = checkInRepository.save(checkIn);

        auditLogService.log("CHECKIN_GOODIES_UPDATE", "CheckIn", saved.getId().toString(),
                saved.getEvent().getId().toString(), AuditOutcome.SUCCESS, null,
                "Updated goodies status to " + (goodiesProvided ? "PROVIDED" : "NOT_PROVIDED") + " for pass " + saved.getPass().getPassNumber());

        return toCheckInResponse(saved, saved.getPass(), saved.getAttendee(), saved.getEventDay(), actor, null, false);
    }

    @PreAuthorize("hasAuthority('CHECKIN_SCAN') or hasAuthority('PASS_VIEW')")
    @Transactional(readOnly = true)
    public CheckInStatsResponse getCheckInStats(UUID eventId, UUID eventDayId) {
        AppUserDetails actor = currentUser();
        validateCheckInAccess(eventId, actor);

        long totalCheckedIn;
        long goodiesProvided;

        if (eventDayId != null) {
            totalCheckedIn = checkInRepository.countByEventIdAndEventDayId(eventId, eventDayId);
            goodiesProvided = checkInRepository.countGoodiesProvidedByEventIdAndEventDayId(eventId, eventDayId);
        } else {
            totalCheckedIn = checkInRepository.countByEventId(eventId);
            goodiesProvided = checkInRepository.countGoodiesProvidedByEventId(eventId);
        }

        long goodiesNotProvided = Math.max(0, totalCheckedIn - goodiesProvided);

        return CheckInStatsResponse.builder()
                .eventId(eventId)
                .eventDayId(eventDayId)
                .totalCheckedIn(totalCheckedIn)
                .goodiesProvided(goodiesProvided)
                .goodiesNotProvided(goodiesNotProvided)
                .build();
    }

    private CheckInResponse toCheckInResponse(CheckIn saved, EventPass pass, Attendee attendee, EventDay eventDay,
                                              AppUserDetails actor, String idempotencyKey, boolean replayed) {
        Event event = pass.getEvent();
        return CheckInResponse.builder()
                .checkInId(saved.getId())
                .passId(pass.getId())
                .passNumber(pass.getPassNumber())
                .category(pass.getCategory())
                .attendeeId(attendee != null ? attendee.getId() : null)
                .attendeeName(attendee != null ? attendee.getFullName() : "No Identity (Auto-Activated)")
                .attendeeEmail(attendee != null ? attendee.getEmail() : null)
                .eventId(event.getId())
                .eventName(event.getName())
                .eventDayId(eventDay.getId())
                .dayNumber(eventDay.getDayNumber())
                .eventDate(eventDay.getEventDate() != null ? eventDay.getEventDate().toString() : null)
                .eventDayLabel(eventDay.getLabel())
                .checkedInAt(saved.getCheckedInAt())
                .checkedInByName(saved.getCheckedInByName() != null ? saved.getCheckedInByName() : actor.getFullName())
                .goodiesProvided(saved.isGoodiesProvided())
                .goodiesProvidedAt(saved.getGoodiesProvidedAt())
                .goodiesProvidedById(saved.getGoodiesProvidedById())
                .goodiesProvidedByName(saved.getGoodiesProvidedByName() != null
                        ? saved.getGoodiesProvidedByName()
                        : (saved.isGoodiesProvided() ? actor.getFullName() : null))
                .idempotencyKey(idempotencyKey)
                .status("CHECKED_IN")
                .replayed(replayed)
                .build();
    }

    private EventDay resolveEventDayReadOnly(Event event, List<EventDay> days, UUID requestedDayId) {
        if (days == null || days.isEmpty()) {
            if (requestedDayId != null) {
                throw new InvalidRequestException("Event day not found for event " + event.getEventCode());
            }
            return null;
        }
        return pickEventDay(event, days, requestedDayId);
    }

    private EventDay resolveEventDay(Event event, UUID requestedDayId) {
        List<EventDay> days = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());
        if (days.isEmpty()) {
            if (requestedDayId != null) {
                throw new InvalidRequestException("Event day not found for event " + event.getEventCode());
            }
            LocalDate today = LocalDate.now(ZoneId.of("UTC"));
            EventDay day = new EventDay(event, 1, today, "Day 1 — " + today);
            return eventDayRepository.save(day);
        }
        return pickEventDay(event, days, requestedDayId);
    }

    private EventDay pickEventDay(Event event, List<EventDay> days, UUID requestedDayId) {
        if (requestedDayId != null) {
            return days.stream()
                    .filter(d -> d.getId().equals(requestedDayId))
                    .findFirst()
                    .orElseThrow(() -> new InvalidRequestException("Event day not found for event " + event.getEventCode()));
        }

        ZoneId zone = ZoneId.of("UTC");
        try {
            if (event.getTimezone() != null && !event.getTimezone().isBlank()) {
                zone = ZoneId.of(event.getTimezone());
            }
        } catch (Exception ignored) {}

        LocalDate today = LocalDate.now(zone);
        return days.stream()
                .filter(d -> d.getEventDate() != null && d.getEventDate().equals(today))
                .findFirst()
                .orElse(days.get(0));
    }

    private boolean matchesPassIdentifier(EventPass pass, String extracted) {
        if (extracted == null || extracted.isBlank()) return true;
        if (extracted.equalsIgnoreCase(pass.getPassNumber())) return true;
        if (pass.getUniqueCode() != null && extracted.equalsIgnoreCase(pass.getUniqueCode())) return true;
        if (pass.getId().toString().equalsIgnoreCase(extracted)) return true;
        if (pass.getTokenHash() != null) {
            if (pass.getTokenHash().equalsIgnoreCase(extracted)) return true;
            if (pass.getTokenHash().equalsIgnoreCase(qrTokenUtil.hashToken(extracted))) return true;
        }
        return false;
    }

    private String computeRequestHash(CheckInRequest request) {
        String target = request.getPassId() != null
                ? request.getPassId().toString()
                : passLookupUtil.extractIdentifier(request.getRawToken());
        String canonical = (request.getEventId() != null ? request.getEventId().toString() : "")
                + "|" + (target != null ? target.trim().toUpperCase() : "")
                + "|" + (request.getEventDayId() != null ? request.getEventDayId().toString() : "AUTO")
                + "|" + Boolean.TRUE.equals(request.getGoodiesProvided());
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return String.valueOf(canonical.hashCode());
        }
    }

    private String serializeCheckInResponse(CheckInResponse response) {
        try {
            return objectMapper.writeValueAsString(response);
        } catch (Exception e) {
            log.warn("Failed to serialize CheckInResponse for idempotency cache: {}", e.getMessage());
            return null;
        }
    }

    private CheckInResponse deserializeCheckInResponse(String json) {
        try {
            return objectMapper.readValue(json, CheckInResponse.class);
        } catch (Exception e) {
            log.warn("Failed to deserialize cached CheckInResponse: {}", e.getMessage());
            return null;
        }
    }

    private String normalizeKey(String key) {
        if (key == null || key.isBlank()) return null;
        return trimToMax(key.trim(), 100);
    }

    private String trimToMax(String val, int max) {
        if (val == null) return null;
        String trimmed = val.trim();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    private void validateCheckInAccess(UUID eventId, AppUserDetails actor) {
        if (eventId == null || !eventRepository.existsById(eventId)) {
            throw new ResourceNotFoundException("Event", String.valueOf(eventId));
        }

        if (actor.isSuperAdmin() || actor.hasRole("SUPER_ADMIN")) {
            log.info("Check-in access granted globally for SUPER_ADMIN: {} on event: {}",
                    actor.getEmail(), eventId);
            return;
        }

        if (!gatekeeperRepository.existsActiveAssignment(eventId, actor.getUserId())) {
            log.warn("Check-in access denied: user {} does not have active gatekeeper assignment for event: {}",
                    actor.getEmail(), eventId);
            throw new EventAccessDeniedException();
        }
    }

    private AppUserDetails currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AppUserDetails ud)) {
            throw new AppException("UNAUTHENTICATED", "Authentication required",
                    org.springframework.http.HttpStatus.UNAUTHORIZED);
        }
        return ud;
    }
}
