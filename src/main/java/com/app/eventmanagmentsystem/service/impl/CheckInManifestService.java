package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.exceptions.EventAccessDeniedException;
import com.app.eventmanagmentsystem.exceptions.ResourceNotFoundException;
import com.app.eventmanagmentsystem.model.Event;
import com.app.eventmanagmentsystem.model.EventDay;
import com.app.eventmanagmentsystem.model.EventGoodiesIssuance;
import com.app.eventmanagmentsystem.model.EventPass;
import com.app.eventmanagmentsystem.payload.checkin.CheckInManifestResponse;
import com.app.eventmanagmentsystem.payload.checkin.CheckInManifestStatusResponse;
import com.app.eventmanagmentsystem.payload.event.EventDayResponse;
import com.app.eventmanagmentsystem.repository.*;
import com.app.eventmanagmentsystem.security.AppUserDetails;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Provides authorized, paginated, PII-free offline verification manifests
 * and lightweight manifest status checks for gatekeeper devices.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CheckInManifestService {

    public static final long MAX_OFFLINE_AGE_SECONDS = Duration.ofHours(12).toSeconds();
    private static final int DEFAULT_PAGE_SIZE = 1000;
    private static final int MAX_PAGE_SIZE = 5000;

    private final EventRepository eventRepository;
    private final EventDayRepository eventDayRepository;
    private final EventPassRepository passRepository;
    private final CheckInRepository checkInRepository;
    private final EventGoodiesRepository eventGoodiesRepository;
    private final EventGatekeeperRepository gatekeeperRepository;

    @PreAuthorize("hasAuthority('CHECKIN_SCAN')")
    @Transactional(readOnly = true)
    public CheckInManifestStatusResponse getManifestStatus(UUID eventId) {
        AppUserDetails actor = currentUser();
        Event event = authorizeAndLoadEvent(eventId, actor);

        long totalPasses = passRepository.countByEventId(event.getId());
        long totalCheckedIn = checkInRepository.countByEventId(event.getId());
        Instant latestPassUpdatedAt = passRepository.findLatestUpdatedAtByEventId(event.getId()).orElse(null);
        Instant latestCheckInAt = checkInRepository.findLatestCheckInAtByEventId(event.getId()).orElse(null);

        String version = computeManifestVersion(event.getId(), totalPasses, totalCheckedIn, latestPassUpdatedAt, latestCheckInAt);

        return CheckInManifestStatusResponse.builder()
                .eventId(event.getId())
                .manifestVersion(version)
                .totalPasses(totalPasses)
                .totalCheckedIn(totalCheckedIn)
                .latestPassUpdatedAt(latestPassUpdatedAt)
                .latestCheckInAt(latestCheckInAt)
                .serverTime(Instant.now())
                .build();
    }

    @PreAuthorize("hasAuthority('CHECKIN_SCAN')")
    @Transactional(readOnly = true)
    public CheckInManifestResponse getEventManifest(UUID eventId, Instant since, int page, int size) {
        AppUserDetails actor = currentUser();
        Event event = authorizeAndLoadEvent(eventId, actor);

        int safePage = Math.max(0, page);
        int safeSize = size <= 0 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE);
        PageRequest pageable = PageRequest.of(safePage, safeSize);

        List<EventDayResponse> eventDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(eventId).stream()
                .map(d -> EventDayResponse.builder()
                        .id(d.getId())
                        .dayNumber(d.getDayNumber())
                        .eventDate(d.getEventDate())
                        .label(d.getLabel())
                        .build())
                .collect(Collectors.toList());

        boolean incremental = since != null;
        Page<EventPass> passPage = incremental
                ? passRepository.findManifestPassesByEventIdSince(eventId, since, pageable)
                : passRepository.findManifestPassesByEventId(eventId, pageable);

        List<EventPass> passes = passPage.getContent();
        List<UUID> passIds = passes.stream().map(EventPass::getId).collect(Collectors.toList());

        Map<UUID, List<UUID>> validDaysByPass = new HashMap<>();
        Map<UUID, List<UUID>> checkedInDaysByPass = new HashMap<>();
        Map<UUID, List<UUID>> goodiesDaysByPass = new HashMap<>();
        Map<UUID, EventGoodiesIssuance> goodiesByAttendee = new HashMap<>();

        if (!passIds.isEmpty()) {
            for (Object[] row : passRepository.findValidDayMappingsByPassIds(passIds)) {
                UUID passId = (UUID) row[0];
                UUID dayId = (UUID) row[1];
                validDaysByPass.computeIfAbsent(passId, k -> new ArrayList<>()).add(dayId);
            }

            for (Object[] row : checkInRepository.findCheckInSummaryByPassIds(passIds)) {
                UUID passId = (UUID) row[0];
                UUID dayId = (UUID) row[1];
                boolean goodies = Boolean.TRUE.equals(row[2]);
                checkedInDaysByPass.computeIfAbsent(passId, k -> new ArrayList<>()).add(dayId);
                if (goodies) {
                    goodiesDaysByPass.computeIfAbsent(passId, k -> new ArrayList<>()).add(dayId);
                }
            }

            Set<UUID> attendeeIds = passes.stream()
                    .map(EventPass::getAttendee)
                    .filter(Objects::nonNull)
                    .map(com.app.eventmanagmentsystem.model.Attendee::getId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            if (!attendeeIds.isEmpty()) {
                for (EventGoodiesIssuance issuance : eventGoodiesRepository
                        .findAllProvidedByEventIdAndAttendeeIdIn(eventId, attendeeIds)) {
                    if (issuance.getAttendee() != null && issuance.getAttendee().getId() != null) {
                        goodiesByAttendee.put(issuance.getAttendee().getId(), issuance);
                    }
                }
            }
        }

        List<CheckInManifestResponse.ManifestPassItem> items = passes.stream()
                .map(p -> {
                    UUID attId = p.getAttendee() != null ? p.getAttendee().getId() : null;
                    EventGoodiesIssuance attGoodies = attId != null ? goodiesByAttendee.get(attId) : null;
                    boolean hasPassGoodies = !goodiesDaysByPass.getOrDefault(p.getId(), Collections.emptyList()).isEmpty();
                    boolean alreadyProvidedForAttendee = attGoodies != null || hasPassGoodies;
                    return CheckInManifestResponse.ManifestPassItem.builder()
                            .passId(p.getId())
                            .passNumber(p.getPassNumber())
                            .uniqueCode(p.getUniqueCode())
                            .tokenHash(p.getTokenHash())
                            .category(p.getCategory())
                            .status(p.getStatus() != null ? p.getStatus().name() : "NOT_ACTIVATED")
                            .qrRequired(p.getTokenHash() != null && !p.getTokenHash().isBlank())
                            .validDayIds(validDaysByPass.getOrDefault(p.getId(), Collections.emptyList()))
                            .checkedInDayIds(checkedInDaysByPass.getOrDefault(p.getId(), Collections.emptyList()))
                            .goodiesProvidedDayIds(goodiesDaysByPass.getOrDefault(p.getId(), Collections.emptyList()))
                            .goodiesAlreadyProvidedForAttendee(alreadyProvidedForAttendee)
                            .attendeeGoodiesProvidedAt(attGoodies != null ? attGoodies.getProvidedAt() : null)
                            .attendeeGoodiesProvidedByName(attGoodies != null ? attGoodies.getProvidedByName() : null)
                            .updatedAt(p.getUpdatedAt())
                            .build();
                })
                .collect(Collectors.toList());

        long totalEventPasses = passRepository.countByEventId(eventId);
        long totalCheckedIn = checkInRepository.countByEventId(eventId);
        Instant latestPassUpdatedAt = passRepository.findLatestUpdatedAtByEventId(eventId).orElse(null);
        Instant latestCheckInAt = checkInRepository.findLatestCheckInAtByEventId(eventId).orElse(null);

        String manifestVersion = computeManifestVersion(eventId, totalEventPasses, totalCheckedIn, latestPassUpdatedAt, latestCheckInAt);
        Instant now = Instant.now();

        return CheckInManifestResponse.builder()
                .manifestVersion(manifestVersion)
                .generatedAt(now)
                .expiresAt(now.plusSeconds(MAX_OFFLINE_AGE_SECONDS))
                .maxOfflineAgeSeconds(MAX_OFFLINE_AGE_SECONDS)
                .eventId(event.getId())
                .eventCode(event.getEventCode())
                .eventName(event.getName())
                .eventStatus(event.getStatus() != null ? event.getStatus().name() : null)
                .checkInPolicy(event.getCheckInPolicy() != null ? event.getCheckInPolicy().name() : null)
                .timezone(event.getTimezone())
                .venue(event.getVenue())
                .eventDays(eventDays)
                .page(passPage.getNumber())
                .size(passPage.getSize())
                .totalPasses(passPage.getTotalElements())
                .totalPages(passPage.getTotalPages())
                .hasMore(passPage.hasNext())
                .incremental(incremental)
                .passes(items)
                .build();
    }

    private Event authorizeAndLoadEvent(UUID eventId, AppUserDetails actor) {
        if (eventId == null) {
            throw new ResourceNotFoundException("Event", "null");
        }
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new ResourceNotFoundException("Event", eventId.toString()));

        if (!(actor.isSuperAdmin() || actor.hasRole("SUPER_ADMIN"))) {
            if (!gatekeeperRepository.existsActiveAssignment(eventId, actor.getUserId())) {
                log.warn("Manifest access denied: user {} has no active gatekeeper assignment for event {}",
                        actor.getEmail(), eventId);
                throw new EventAccessDeniedException();
            }
        }
        return event;
    }

    private String computeManifestVersion(UUID eventId, long totalPasses, long totalCheckedIn,
                                          Instant latestPassUpdatedAt, Instant latestCheckInAt) {
        String raw = eventId + "|" + totalPasses + "|" + totalCheckedIn + "|"
                + (latestPassUpdatedAt != null ? latestPassUpdatedAt.toEpochMilli() : 0) + "|"
                + (latestCheckInAt != null ? latestCheckInAt.toEpochMilli() : 0);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return "v1-" + hex;
        } catch (Exception e) {
            return "v1-" + totalPasses + "-" + totalCheckedIn;
        }
    }

    private AppUserDetails currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AppUserDetails ud)) {
            throw new com.app.eventmanagmentsystem.exceptions.AppException("UNAUTHENTICATED",
                    "Authentication required", org.springframework.http.HttpStatus.UNAUTHORIZED);
        }
        return ud;
    }
}
