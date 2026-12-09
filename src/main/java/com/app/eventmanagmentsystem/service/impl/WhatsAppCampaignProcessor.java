package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.config.BotsenseProperties;
import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.*;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageResponse;
import com.app.eventmanagmentsystem.repository.*;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Durable campaign worker processing due automated campaign reminders and bulk messages.
 * Uses atomic DB lease claiming and never holds a DB transaction open during external HTTP I/O.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WhatsAppCampaignProcessor {

    private static final int BATCH_SIZE = 20;
    private static final Duration LEASE_DURATION = Duration.ofMinutes(2);

    private final WhatsAppCampaignDeliveryRepository deliveryRepository;
    private final WhatsAppCampaignRepository campaignRepository;
    private final WhatsAppMessageLogRepository messageLogRepository;
    private final EventPassRepository passRepository;
    private final WhatsAppSettingsService settingsService;
    private final WhatsAppTemplateConfigurationService templateConfigService;
    private final EventEligibilityService eligibilityService;
    private final PersonalizedPassArtworkService artworkService;
    private final WhatsAppCampaignRetryService retryService;
    private final WhatsAppCampaignAuditService auditService;
    private final BotsenseApiClient botsenseApiClient;
    private final BotsenseProperties botsenseProperties;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;

    @Value("${app.whatsapp.campaign.rate-limit-delay-ms:60}")
    private long rateLimitDelayMs;

    @Scheduled(fixedDelayString = "${app.whatsapp.campaign.poll-delay-ms:15000}",
               initialDelayString = "${app.whatsapp.campaign.initial-delay-ms:25000}")
    public void processDueCampaignDeliveries() {
        WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();
        if (!settings.isIntegrationEnabled()) {
            return;
        }

        // 1. Recover crashed workers / expired leases safely into UNKNOWN
        retryService.recoverExpiredProcessingLeases();

        // 2. Reconcile any UNKNOWN deliveries before claiming new work
        retryService.reconcileUnknownDeliveries();

        // 3. Query due delivery IDs
        Instant now = Instant.now();
        List<UUID> dueIds = deliveryRepository.findDueDeliveryIds(
                now,
                List.of(
                        WhatsAppCampaignDeliveryStatus.PENDING,
                        WhatsAppCampaignDeliveryStatus.SCHEDULED,
                        WhatsAppCampaignDeliveryStatus.DEFERRED_TO_NEXT_ELIGIBLE_DAY
                ),
                WhatsAppCampaignDeliveryStatus.RETRY_WAIT,
                PageRequest.of(0, BATCH_SIZE)
        );

        if (dueIds == null || dueIds.isEmpty()) {
            return;
        }

        Set<UUID> touchedCampaignIds = new HashSet<>();
        for (int i = 0; i < dueIds.size(); i++) {
            UUID deliveryId = dueIds.get(i);
            Instant claimTime = Instant.now();
            Instant leaseUntil = claimTime.plus(LEASE_DURATION);
            int claimed = claimDeliveryAtomically(deliveryId, leaseUntil, claimTime);
            if (claimed > 0) {
                WhatsAppCampaignDelivery processed = processClaimedDelivery(deliveryId);
                if (processed != null && processed.getCampaignId() != null) {
                    touchedCampaignIds.add(processed.getCampaignId());
                }
                if (rateLimitDelayMs > 0 && i < dueIds.size() - 1) {
                    try {
                        Thread.sleep(rateLimitDelayMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        for (UUID campaignId : touchedCampaignIds) {
            refreshCampaignStatus(campaignId);
        }
    }

    @Transactional
    public int claimDeliveryAtomically(UUID id, Instant leaseUntil, Instant now) {
        return deliveryRepository.claimDeliveryAtomically(
                id,
                List.of(
                        WhatsAppCampaignDeliveryStatus.PENDING,
                        WhatsAppCampaignDeliveryStatus.SCHEDULED,
                        WhatsAppCampaignDeliveryStatus.DEFERRED_TO_NEXT_ELIGIBLE_DAY,
                        WhatsAppCampaignDeliveryStatus.RETRY_WAIT
                ),
                WhatsAppCampaignDeliveryStatus.PROCESSING,
                leaseUntil,
                now
        );
    }

    public WhatsAppCampaignDelivery processClaimedDelivery(UUID deliveryId) {
        WhatsAppCampaignDelivery d = deliveryRepository.findById(deliveryId).orElse(null);
        if (d == null) return null;

        auditService.logEvent("CAMPAIGN_JOB_CLAIMED", d.getEventId(), d.getCampaignId(), d.getId(),
                d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                d.getDayAttemptCount() + 1, null, null, d.getRecipientMobile(), null,
                "CLAIMED", null);

        // 1. Authoritative pass/event/day eligibility check & parameter resolution inside short read tx
        ResolvedDispatchData dispatchData = transactionTemplate.execute(tx -> resolveDispatchContext(d));
        if (dispatchData == null || !dispatchData.eligible) {
            String reason = dispatchData != null ? dispatchData.reason : "Delivery no longer eligible";
            markCancelled(deliveryId, reason);
            return deliveryRepository.findById(deliveryId).orElse(d);
        }

        // 2. Prepare or reuse media artwork OUTSIDE any DB transaction
        String mediaId = d.getMediaId();
        String artifactKey = d.getArtifactKey();
        String artifactPath = d.getArtifactPath();
        String imageLink = null;
        Long numericMediaId = BotsenseApiClient.parseNumericId(mediaId);

        boolean needsImage = "IMAGE".equalsIgnoreCase(dispatchData.headerFormat)
                && !"FIXED_IMAGE".equalsIgnoreCase(dispatchData.headerMediaBehavior);

        try {
            if (needsImage) {
                if (dispatchData.explicitHeaderMediaUrl != null && !dispatchData.explicitHeaderMediaUrl.isBlank()) {
                    imageLink = dispatchData.explicitHeaderMediaUrl.trim();
                } else {
                    byte[] imgBytes = null;
                    String uploadFilename = "campaign-" + d.getId() + ".png";
                    if (artifactPath != null && !artifactPath.isBlank()) {
                        imgBytes = artworkService.loadOrReadExistingArtifact(artifactPath);
                    }
                    if (imgBytes == null || imgBytes.length == 0) {
                        PersonalizedPassArtworkService.GeneratedArtifact gen = generateArtworkForDelivery(d, dispatchData);
                        if (gen != null) {
                            imgBytes = gen.bytes();
                            artifactKey = gen.artifactKey();
                            artifactPath = gen.artifactPath();
                            uploadFilename = gen.filename();
                            final String savedKey = artifactKey;
                            final String savedPath = artifactPath;
                            transactionTemplate.executeWithoutResult(tx -> {
                                WhatsAppCampaignDelivery locked = deliveryRepository.findById(deliveryId).orElse(null);
                                if (locked != null) {
                                    locked.setArtifactKey(savedKey);
                                    locked.setArtifactPath(savedPath);
                                    deliveryRepository.save(locked);
                                }
                            });
                            auditService.logEvent("PERSONALIZED_IMAGE_GENERATED", d.getEventId(), d.getCampaignId(), d.getId(),
                                    d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                                    d.getDayAttemptCount() + 1, null, null, d.getRecipientMobile(), null,
                                    "GENERATED", "artifactKey=" + artifactKey);
                        }
                    }

                    if (numericMediaId == null && imgBytes != null && imgBytes.length > 0 && botsenseApiClient.isConfigured()) {
                        try {
                            boolean isJpeg = PersonalizedPassArtworkService.isJpegBytes(imgBytes);
                            String effectiveFilename = isJpeg ? uploadFilename.replaceAll("\\.[^.]+$", ".jpg") : uploadFilename;
                            String effectiveMime = isJpeg ? "image/jpeg" : "image/png";
                            String uploadedRef = botsenseApiClient.uploadMedia(imgBytes, effectiveFilename, effectiveMime);
                            if (uploadedRef != null && !uploadedRef.isBlank()) {
                                mediaId = uploadedRef;
                                numericMediaId = BotsenseApiClient.parseNumericId(uploadedRef);
                                if (numericMediaId == null && uploadedRef.trim().toLowerCase().startsWith("https://")) {
                                    imageLink = uploadedRef.trim();
                                }
                                final String finalMediaId = mediaId;
                                transactionTemplate.executeWithoutResult(tx -> {
                                    WhatsAppCampaignDelivery locked = deliveryRepository.findById(deliveryId).orElse(null);
                                    if (locked != null) {
                                        locked.setMediaId(finalMediaId);
                                        deliveryRepository.save(locked);
                                    }
                                });
                                auditService.logEvent("WHATSAPP_MEDIA_UPLOADED", d.getEventId(), d.getCampaignId(), d.getId(),
                                        d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                                        d.getDayAttemptCount() + 1, null, null, d.getRecipientMobile(), null,
                                        "UPLOADED", "mediaRef=" + (numericMediaId != null ? numericMediaId : "HTTPS_URL"));
                            }
                        } catch (Exception uploadEx) {
                            log.warn("Botsense uploadMedia failed for delivery {} (falling back to HTTPS artifact URL): {}",
                                    d.getId(), uploadEx.getMessage());
                        }
                    }

                    if (numericMediaId == null && (imageLink == null || imageLink.isBlank()) && artifactKey != null) {
                        String baseUrl = WhatsAppNotificationService.resolveCanonicalMediaBaseUrl(
                                botsenseProperties.getMediaPublicBaseUrl());
                        if ("itinerary-guide-static".equalsIgnoreCase(artifactKey)) {
                            imageLink = baseUrl + "/api/v1/whatsapp/campaigns/templates/preview-artwork/ITINERARY_STATIC";
                        } else {
                            imageLink = baseUrl + "/api/v1/whatsapp/campaigns/media/" + artifactKey;
                        }
                    }
                }
            }
        } catch (Exception artEx) {
            recordAttemptIncrementBeforeResult(deliveryId, dispatchData.resolvedParamsJson);
            retryService.handleDispatchOutcome(deliveryId, null, artEx, false, null, null);
            return deliveryRepository.findById(deliveryId).orElse(d);
        }

        // 3. Validate template metadata & build exact schema-aligned components
        boolean mediaProvided = numericMediaId != null || (imageLink != null && !imageLink.isBlank());
        WhatsAppTemplateConfigurationService.ValidationResult validation =
                templateConfigService.validateTemplateForDispatch(
                        d.getTemplateName(),
                        d.getTemplateLanguage(),
                        dispatchData.bodyValues,
                        mediaProvided);

        if (!validation.valid()) {
            recordAttemptIncrementBeforeResult(deliveryId, dispatchData.resolvedParamsJson);
            retryService.handleDispatchOutcome(deliveryId, null, null, true, validation.errorCode(), validation.errorMessage());
            return deliveryRepository.findById(deliveryId).orElse(d);
        }

        auditService.logEvent("WHATSAPP_TEMPLATE_VALIDATED", d.getEventId(), d.getCampaignId(), d.getId(),
                d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                d.getDayAttemptCount() + 1, null, null, d.getRecipientMobile(), null,
                "VALID", "header=" + validation.headerFormat() + ",bodyParams=" + validation.expectedBodyCount());

        // 4. Persist attempt increment BEFORE external HTTP call so timeouts count accurately
        int attemptNum = recordAttemptIncrementBeforeResult(deliveryId, dispatchData.resolvedParamsJson);

        auditService.logEvent("WHATSAPP_DISPATCH_STARTED", d.getEventId(), d.getCampaignId(), d.getId(),
                d.getAttendeeId(), d.getPassId(), d.getTemplateName(), d.getTargetDate(),
                attemptNum, null, null, d.getRecipientMobile(), null, "DISPATCHING", null);

        BotsenseMessageResponse response;
        try {
            List<BotsenseMessageRequest.Component> components = templateConfigService.buildValidatedComponents(
                    validation, numericMediaId, imageLink, dispatchData.bodyValues);
            response = botsenseApiClient.sendTemplateMessage(
                    d.getRecipientMobile(), d.getTemplateName(), validation.language(), components);
        } catch (Exception sendEx) {
            retryService.handleDispatchOutcome(deliveryId, null, sendEx, false, null, null);
            return deliveryRepository.findById(deliveryId).orElse(d);
        }

        retryService.handleDispatchOutcome(deliveryId, response, null, false, null, null);
        WhatsAppCampaignDelivery updated = deliveryRepository.findById(deliveryId).orElse(d);
        logOutcomeToMessageLog(updated);
        return updated;
    }

    private PersonalizedPassArtworkService.GeneratedArtifact generateArtworkForDelivery(
            WhatsAppCampaignDelivery d, ResolvedDispatchData dispatchData) {
        if ("MIDNIGHT_REMINDER".equalsIgnoreCase(dispatchData.artworkType)
                || d.getCampaignType() == WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER) {
            return d.getPassId() != null ? artworkService.generatePersonalizedMidnightReminder(d.getPassId(), d.getId()) : null;
        }
        if ("GATE_REMINDER".equalsIgnoreCase(dispatchData.artworkType)
                || d.getCampaignType() == WhatsAppCampaignType.GATE_OPEN_REMINDER) {
            return d.getPassId() != null ? artworkService.generatePersonalizedEntryPassReminder(d.getPassId(), d.getId()) : null;
        }
        if ("ITINERARY_STATIC".equalsIgnoreCase(dispatchData.artworkType)
                || d.getCampaignType() == WhatsAppCampaignType.ITINERARY) {
            return artworkService.loadStaticItineraryArtwork();
        }
        return null;
    }

    private ResolvedDispatchData resolveDispatchContext(WhatsAppCampaignDelivery d) {
        WhatsAppTemplateConfig cfg = templateConfigService.findByNameAndLanguage(d.getTemplateName(), d.getTemplateLanguage())
                .orElse(null);

        String headerFormat = cfg != null ? cfg.getHeaderFormat() : "IMAGE";
        String headerBehavior = cfg != null ? cfg.getHeaderMediaBehavior() : "DYNAMIC_IMAGE";
        String artworkType = cfg != null ? cfg.getArtworkType() : "NONE";

        EventPass pass = d.getPassId() != null
                ? passRepository.findByIdWithEventAndDaysAndAttendee(d.getPassId()).orElse(null)
                : null;

        String attendeeName = d.getRecipientName() != null && !d.getRecipientName().isBlank() ? d.getRecipientName() : "Guest";
        String passNumber = "-";
        String validDatesText = "-";
        int remainingDays = 1;

        if (pass != null) {
            EventEligibilityService.EligibilitySummary summary = eligibilityService.evaluatePassEligibility(pass);
            if (!summary.isEligible()) {
                return ResolvedDispatchData.ineligible(summary.getIneligibilityReason());
            }
            if (d.getTargetDate() != null) {
                boolean validOnTargetDate = summary.getEligibleDays().stream()
                        .anyMatch(day -> d.getTargetDate().equals(day.getEventDate()));
                if (!validOnTargetDate) {
                    return ResolvedDispatchData.ineligible("Pass no longer valid for scheduled date " + d.getTargetDate());
                }
                remainingDays = eligibilityService.calculateRemainingEligibleDays(summary.getEligibleDays(), d.getTargetDate());
            } else {
                remainingDays = summary.getEligibleDays().size();
            }
            attendeeName = pass.getAttendee() != null && pass.getAttendee().getFullName() != null
                    ? pass.getAttendee().getFullName().trim() : attendeeName;
            passNumber = pass.getPassNumber() != null ? pass.getPassNumber() : "-";
            validDatesText = summary.getFormattedEligibleDates();
        }

        String explicitHeaderUrl = null;
        Map<String, String> overrides = Collections.emptyMap();
        if (d.getCampaignId() != null) {
            WhatsAppCampaign campaign = campaignRepository.findById(d.getCampaignId()).orElse(null);
            if (campaign != null) {
                if (campaign.getHeaderMediaRef() != null && !campaign.getHeaderMediaRef().isBlank()) {
                    explicitHeaderUrl = campaign.getHeaderMediaRef().trim();
                }
                if (campaign.getVariableMappingsJson() != null && !campaign.getVariableMappingsJson().isBlank()) {
                    try {
                        overrides = objectMapper.readValue(campaign.getVariableMappingsJson(), new TypeReference<>() {});
                    } catch (Exception ignored) {}
                }
            }
        }

        List<String> bodyValues = buildBodyValues(cfg, overrides, attendeeName, passNumber, validDatesText, remainingDays, pass);
        String paramsJson = null;
        try {
            paramsJson = objectMapper.writeValueAsString(bodyValues);
        } catch (Exception ignored) {}

        return new ResolvedDispatchData(true, null, headerFormat, headerBehavior, artworkType, explicitHeaderUrl, bodyValues, paramsJson);
    }

    private List<String> buildBodyValues(
            WhatsAppTemplateConfig cfg,
            Map<String, String> overrides,
            String attendeeName,
            String passNumber,
            String validDatesText,
            int remainingDays,
            EventPass pass) {

        if (cfg == null) {
            return Collections.emptyList();
        }
        List<com.app.eventmanagmentsystem.payload.whatsapp.TemplateParameterMetadata> params =
                templateConfigService.parseParameters(cfg.getBodyParametersJson());
        List<String> values = new ArrayList<>();
        String eventName = (pass != null && pass.getEvent() != null && pass.getEvent().getName() != null)
                ? pass.getEvent().getName() : "Event";
        String venue = (pass != null && pass.getEvent() != null && pass.getEvent().getVenue() != null)
                ? pass.getEvent().getVenue() : "Venue";

        for (var p : params) {
            String src = null;
            if (overrides != null && !overrides.isEmpty()) {
                src = overrides.get(String.valueOf(p.getIndex()));
                if (src == null) src = overrides.get(p.getKey());
            }
            if (src == null || src.isBlank()) {
                src = p.getSource();
            }
            String resolved = switch (src != null ? src : "") {
                case "AUTO_REMAINING_DAYS" -> String.valueOf(Math.max(1, remainingDays));
                case "AUTO_ELIGIBLE_DATES" -> validDatesText;
                case "AUTO_ATTENDEE_NAME" -> attendeeName;
                case "AUTO_PASS_NUMBER" -> passNumber;
                case "AUTO_EVENT_NAME" -> eventName;
                case "AUTO_VENUE" -> venue;
                default -> (src != null && !src.startsWith("AUTO_") ? src : (p.getSampleValue() != null ? p.getSampleValue() : "-"));
            };
            values.add(resolved);
        }
        return values;
    }

    private int recordAttemptIncrementBeforeResult(UUID deliveryId, String resolvedParamsJson) {
        return Boolean.TRUE.equals(transactionTemplate.execute(tx -> false)) ? 0 :
                Objects.requireNonNull(transactionTemplate.execute(tx -> {
                    WhatsAppCampaignDelivery locked = deliveryRepository.findById(deliveryId).orElse(null);
                    if (locked == null) return 0;
                    locked.setDayAttemptCount(locked.getDayAttemptCount() + 1);
                    locked.setTotalAttemptCount(locked.getTotalAttemptCount() + 1);
                    locked.setLastDispatchAt(Instant.now());
                    if (resolvedParamsJson != null) {
                        locked.setResolvedParamsJson(resolvedParamsJson);
                    }
                    deliveryRepository.save(locked);
                    return locked.getDayAttemptCount();
                }));
    }

    private void markCancelled(UUID deliveryId, String reason) {
        transactionTemplate.executeWithoutResult(tx -> {
            WhatsAppCampaignDelivery locked = deliveryRepository.findById(deliveryId).orElse(null);
            if (locked != null) {
                locked.setStatus(WhatsAppCampaignDeliveryStatus.CANCELLED);
                locked.setProcessingLeaseUntil(null);
                locked.setErrorCode("INELIGIBLE");
                locked.setErrorMessage(reason);
                locked.setCompletedAt(Instant.now());
                locked.setUpdatedAt(Instant.now());
                retryService.appendAttemptHistory(locked, "CANCELLED", null, "INELIGIBLE", reason);
                deliveryRepository.save(locked);
            }
        });
    }

    private void logOutcomeToMessageLog(WhatsAppCampaignDelivery d) {
        if (d == null) return;
        WhatsAppNotificationType type = switch (d.getCampaignType()) {
            case MIDNIGHT_PASS_REMINDER -> WhatsAppNotificationType.MIDNIGHT_REMINDER;
            case ITINERARY -> WhatsAppNotificationType.ITINERARY;
            case GATE_OPEN_REMINDER -> WhatsAppNotificationType.GATE_REMINDER;
            case BULK_CAMPAIGN -> WhatsAppNotificationType.BULK_CAMPAIGN;
        };
        if (d.getStatus() == WhatsAppCampaignDeliveryStatus.SENT
                || d.getStatus() == WhatsAppCampaignDeliveryStatus.DELIVERED
                || d.getStatus() == WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY
                || d.getStatus() == WhatsAppCampaignDeliveryStatus.UNKNOWN) {
            messageLogRepository.save(WhatsAppMessageLog.builder()
                    .recipientMobile(d.getRecipientMobile())
                    .notificationType(type)
                    .eventId(d.getEventId())
                    .passId(d.getPassId())
                    .attendeeId(d.getAttendeeId())
                    .templateName(d.getTemplateName())
                    .providerMessageId(d.getProviderMessageId())
                    .status(d.getStatus() == WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY ? "FAILED" : d.getStatus().name())
                    .errorCode(d.getErrorCode())
                    .errorMessage(d.getErrorMessage())
                    .retryCount(d.getTotalAttemptCount())
                    .sentAt(d.getSentAt())
                    .failedAt(d.getStatus() == WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY ? Instant.now() : null)
                    .build());
        }
    }

    @Transactional
    public void refreshCampaignStatus(UUID campaignId) {
        WhatsAppCampaign campaign = campaignRepository.findById(campaignId).orElse(null);
        if (campaign == null) return;
        List<Object[]> counts = deliveryRepository.countByCampaignIdGroupByStatus(campaignId);
        long open = 0;
        long failed = 0;
        for (Object[] row : counts) {
            WhatsAppCampaignDeliveryStatus st = (WhatsAppCampaignDeliveryStatus) row[0];
            long cnt = ((Number) row[1]).longValue();
            if (st == WhatsAppCampaignDeliveryStatus.PENDING
                    || st == WhatsAppCampaignDeliveryStatus.SCHEDULED
                    || st == WhatsAppCampaignDeliveryStatus.PROCESSING
                    || st == WhatsAppCampaignDeliveryStatus.RETRY_WAIT
                    || st == WhatsAppCampaignDeliveryStatus.DEFERRED_TO_NEXT_ELIGIBLE_DAY
                    || st == WhatsAppCampaignDeliveryStatus.UNKNOWN) {
                open += cnt;
            } else if (st == WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY) {
                failed += cnt;
            }
        }
        Instant now = Instant.now();
        if (campaign.getStartedAt() == null) {
            campaign.setStartedAt(now);
        }
        if (open > 0) {
            campaign.setStatus(WhatsAppCampaignJobStatus.IN_PROGRESS);
        } else {
            campaign.setStatus(failed > 0 ? WhatsAppCampaignJobStatus.COMPLETED_WITH_FAILURES : WhatsAppCampaignJobStatus.COMPLETED);
            campaign.setCompletedAt(now);
            auditService.logEvent("CAMPAIGN_COMPLETED", campaign.getEvent().getId(), campaign.getId(), null,
                    null, null, campaign.getTemplateName(), null, null, null, null, null, null,
                    campaign.getStatus().name(), "failed=" + failed);
        }
        campaign.setUpdatedAt(now);
        campaignRepository.save(campaign);
    }

    private record ResolvedDispatchData(
            boolean eligible,
            String reason,
            String headerFormat,
            String headerMediaBehavior,
            String artworkType,
            String explicitHeaderMediaUrl,
            List<String> bodyValues,
            String resolvedParamsJson
    ) {
        static ResolvedDispatchData ineligible(String reason) {
            return new ResolvedDispatchData(false, reason, null, null, null, null, Collections.emptyList(), null);
        }
    }
}
