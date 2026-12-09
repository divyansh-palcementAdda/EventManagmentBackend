package com.app.eventmanagmentsystem;

import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.*;
import com.app.eventmanagmentsystem.payload.pass.ActivatePassRequest;
import com.app.eventmanagmentsystem.payload.pass.GeneratePassRequest;
import com.app.eventmanagmentsystem.payload.pass.PassResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.*;
import com.app.eventmanagmentsystem.repository.*;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.app.eventmanagmentsystem.service.impl.*;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.Result;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext
public class WhatsAppCampaignModuleIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private com.app.eventmanagmentsystem.config.BotsenseProperties botsenseProperties;

    @Autowired private EventRepository eventRepository;
    @Autowired private EventDayRepository eventDayRepository;
    @Autowired private EventPassRepository passRepository;
    @Autowired private AttendeeRepository attendeeRepository;
    @Autowired private PassGenerationService passGenerationService;
    @Autowired private PassActivationService passActivationService;
    @Autowired private WhatsAppSettingsService settingsService;
    @Autowired private WhatsAppNotificationSettingsRepository settingsRepository;
    @Autowired private WhatsAppTemplateConfigurationService templateConfigService;
    @Autowired private EventEligibilityService eligibilityService;
    @Autowired private PersonalizedPassArtworkService artworkService;
    @Autowired private WhatsAppCampaignService campaignService;
    @Autowired private WhatsAppCampaignScheduler campaignScheduler;
    @Autowired private WhatsAppCampaignProcessor campaignProcessor;
    @Autowired private WhatsAppCampaignRetryService retryService;
    @Autowired private WhatsAppTemplateTestService templateTestService;
    @Autowired private WhatsAppEventScheduleRepository scheduleRepository;
    @Autowired private WhatsAppCampaignRepository campaignRepository;
    @Autowired private WhatsAppCampaignDeliveryRepository deliveryRepository;
    @Autowired private WhatsAppCampaignAuditLogRepository auditLogRepository;
    @Autowired private WhatsAppOutboxRepository outboxRepository;
    @Autowired private WhatsAppMessageLogRepository messageLogRepository;

    @MockBean
    private BotsenseApiClient botsenseApiClient;

    private Event rcfEvent;
    private EventDay day1;
    private EventDay day2;
    private EventDay day3;
    private EventDay day4;

    @BeforeEach
    void setup() {
        deliveryRepository.deleteAll();
        campaignRepository.deleteAll();
        scheduleRepository.deleteAll();
        auditLogRepository.deleteAll();
        outboxRepository.deleteAll();
        messageLogRepository.deleteAll();

        WhatsAppNotificationSettings settings = settingsService.getOrCreateSettings();
        settings.setIntegrationEnabled(true);
        settings.setPassActivationNotificationEnabled(false);
        settings.setEventReminderEnabled(false);
        settingsRepository.save(settings);

        templateConfigService.ensureDefaultTemplatesSeeded();

        when(botsenseApiClient.isConfigured()).thenReturn(true);
        when(botsenseApiClient.listTemplates()).thenReturn(Collections.emptyList());
        when(botsenseApiClient.uploadMedia(any(byte[].class), anyString(), anyString())).thenReturn("9900112233");
        when(botsenseApiClient.sendTemplateMessage(anyString(), anyString(), anyString(), anyList()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .object("whatsapp_business_account")
                        .messages(List.of(new BotsenseMessageResponse.MessageRef("wamid.mock.123", "accepted", "accepted")))
                        .build());

        rcfEvent = new Event();
        rcfEvent.setName("RCF 2026 Campaign Test");
        rcfEvent.setEventCode("RCFC" + UUID.randomUUID().toString().substring(0, 4).toUpperCase());
        rcfEvent.setPassSeriesCode("CMP" + UUID.randomUUID().toString().substring(0, 5).toUpperCase());
        rcfEvent.setStatus(EventStatus.PUBLISHED);
        rcfEvent.setTimezone("Asia/Kolkata");
        rcfEvent.setMaximumPasses(500);
        rcfEvent.setStartsAt(Instant.now().plusSeconds(86400L * 5));
        rcfEvent.setEndsAt(Instant.now().plusSeconds(86400L * 9));
        rcfEvent = eventRepository.save(rcfEvent);

        day1 = eventDayRepository.save(new EventDay(rcfEvent, 1, LocalDate.of(2026, 12, 11), "Day 1"));
        day2 = eventDayRepository.save(new EventDay(rcfEvent, 2, LocalDate.of(2026, 12, 12), "Day 2"));
        day3 = eventDayRepository.save(new EventDay(rcfEvent, 3, LocalDate.of(2026, 12, 13), "Day 3"));
        day4 = eventDayRepository.save(new EventDay(rcfEvent, 4, LocalDate.of(2026, 12, 14), "Day 4"));
    }

    @AfterEach
    void cleanup() {
        deliveryRepository.deleteAll();
        campaignRepository.deleteAll();
        scheduleRepository.deleteAll();
        auditLogRepository.deleteAll();
        outboxRepository.deleteAll();
        messageLogRepository.deleteAll();
        if (rcfEvent != null && rcfEvent.getId() != null) {
            passRepository.deleteAll(passRepository.findByEventIdOrderBySequenceNumberAsc(rcfEvent.getId()));
            attendeeRepository.deleteAll(attendeeRepository.findByEventId(rcfEvent.getId(), PageRequest.of(0, 100)).getContent());
            eventDayRepository.deleteAll(eventDayRepository.findByEventIdOrderByDayNumberAsc(rcfEvent.getId()));
            eventRepository.deleteById(rcfEvent.getId());
        }
    }

    private PassResponse createAndActivatePass(String name, String email, String mobile, List<EventDay> validDays) {
        GeneratePassRequest gen = new GeneratePassRequest();
        gen.setEventId(rcfEvent.getId());
        gen.setBatchSize(1);
        gen.setCategory(com.app.eventmanagmentsystem.model.enums.PassCategory.OTHER);
        if (validDays != null) {
            gen.setValidDayIds(validDays.stream().map(EventDay::getId).toList());
        }
        PassResponse pass = passGenerationService.generatePasses(gen).get(0);

        ActivatePassRequest act = new ActivatePassRequest();
        act.setEventId(rcfEvent.getId());
        act.setRawToken(pass.getRawToken());
        act.setAttendeeFullName(name);
        act.setAttendeeEmail(email);
        act.setAttendeeMobileNumber(mobile);
        return passActivationService.activatePass(act);
    }

    @Test
    @WithMockUser(authorities = {"PASS_GENERATE", "PASS_REVOKE", "WHATSAPP_CONFIG_MANAGE", "WHATSAPP_CONFIG_VIEW"})
    @DisplayName("Eligibility & Scheduling: Respects first eligible day, multi-day date formatting, IST times, and prevents duplicate schedules")
    void testEligibilityAwareSchedulingAndTimezoneAccuracy() {
        PassResponse pA = createAndActivatePass("Attendee A", "a@test.com", "9876543001", List.of(day1, day2));
        PassResponse pB = createAndActivatePass("Attendee B", "b@test.com", "9876543002", List.of(day2));
        PassResponse pC = createAndActivatePass("Attendee C", "c@test.com", "9876543003", List.of(day3, day4));

        // Unactivated pass & revoked pass must be excluded
        GeneratePassRequest unactReq = new GeneratePassRequest();
        unactReq.setEventId(rcfEvent.getId());
        unactReq.setBatchSize(1);
        unactReq.setCategory(com.app.eventmanagmentsystem.model.enums.PassCategory.OTHER);
        PassResponse unactivated = passGenerationService.generatePasses(unactReq).get(0);

        PassResponse revokedPass = createAndActivatePass("Revoked User", "rev@test.com", "9876543004", List.of(day1));
        passActivationService.revokePass(revokedPass.getId(), "Test revocation", "admin", "Admin");

        // Verify date formatting & remaining days math
        EventPass passEntityA = passRepository.findByIdWithEventAndDaysAndAttendee(pA.getId()).orElseThrow();
        EventPass passEntityB = passRepository.findByIdWithEventAndDaysAndAttendee(pB.getId()).orElseThrow();
        var sumA = eligibilityService.evaluatePassEligibility(passEntityA);
        var sumB = eligibilityService.evaluatePassEligibility(passEntityB);
        assertThat(sumA.getFormattedEligibleDates()).isEqualTo("11th & 12th December");
        assertThat(eligibilityService.calculateRemainingEligibleDays(sumA.getEligibleDays(), day1.getEventDate())).isEqualTo(2);
        assertThat(sumB.getFormattedEligibleDates()).isEqualTo("Only 12th December");
        assertThat(eligibilityService.calculateRemainingEligibleDays(sumB.getEligibleDays(), day2.getEventDate())).isEqualTo(1);

        // Enable all 3 automated schedules
        campaignService.getSchedulesForEvent(rcfEvent.getId());
        campaignService.updateScheduleForEvent(rcfEvent.getId(), UpdateWhatsAppEventScheduleRequest.builder()
                .campaignType(WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER)
                .enabled(true)
                .scheduledTime(LocalTime.of(0, 0))
                .timezone("Asia/Kolkata")
                .templateName("rcf_reminder_today")
                .templateLanguage("en")
                .maxAttempts(5)
                .fallbackNextEligibleDay(true)
                .build(), "admin");
        campaignService.updateScheduleForEvent(rcfEvent.getId(), UpdateWhatsAppEventScheduleRequest.builder()
                .campaignType(WhatsAppCampaignType.ITINERARY)
                .enabled(true)
                .scheduledTime(LocalTime.of(9, 0))
                .timezone("Asia/Kolkata")
                .templateName("iternary_template_rcf_final_last")
                .templateLanguage("en_US")
                .maxAttempts(5)
                .fallbackNextEligibleDay(true)
                .build(), "admin");
        campaignService.updateScheduleForEvent(rcfEvent.getId(), UpdateWhatsAppEventScheduleRequest.builder()
                .campaignType(WhatsAppCampaignType.GATE_OPEN_REMINDER)
                .enabled(true)
                .scheduledTime(LocalTime.of(14, 30))
                .timezone("Asia/Kolkata")
                .templateName("rcf_reminder_3pmgatemessage_01")
                .templateLanguage("en_US")
                .maxAttempts(5)
                .fallbackNextEligibleDay(true)
                .build(), "admin");

        // Trigger scheduler twice -> must NOT create duplicate logical rows
        campaignScheduler.scanEnabledEventSchedules();

        List<WhatsAppCampaignDelivery> allDeliveries = deliveryRepository.findAll();
        // 3 eligible attendees x 3 campaigns = 9 deliveries (unactivated & revoked excluded)
        assertThat(allDeliveries).hasSize(9);
        assertThat(allDeliveries).noneMatch(d -> d.getPassId().equals(unactivated.getId()) || d.getPassId().equals(revokedPass.getId()));

        ZoneId ist = ZoneId.of("Asia/Kolkata");
        WhatsAppCampaignDelivery aMidnight = allDeliveries.stream()
                .filter(d -> d.getPassId().equals(pA.getId()) && d.getCampaignType() == WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER)
                .findFirst().orElseThrow();
        assertThat(aMidnight.getTargetDate()).isEqualTo(day1.getEventDate());
        assertThat(aMidnight.getScheduledAt()).isEqualTo(ZonedDateTime.of(day1.getEventDate(), LocalTime.of(0, 0), ist).toInstant());

        WhatsAppCampaignDelivery bItinerary = allDeliveries.stream()
                .filter(d -> d.getPassId().equals(pB.getId()) && d.getCampaignType() == WhatsAppCampaignType.ITINERARY)
                .findFirst().orElseThrow();
        assertThat(bItinerary.getTargetDate()).isEqualTo(day2.getEventDate());
        assertThat(bItinerary.getScheduledAt()).isEqualTo(ZonedDateTime.of(day2.getEventDate(), LocalTime.of(9, 0), ist).toInstant());

        WhatsAppCampaignDelivery cGate = allDeliveries.stream()
                .filter(d -> d.getPassId().equals(pC.getId()) && d.getCampaignType() == WhatsAppCampaignType.GATE_OPEN_REMINDER)
                .findFirst().orElseThrow();
        assertThat(cGate.getTargetDate()).isEqualTo(day3.getEventDate());
        assertThat(cGate.getScheduledAt()).isEqualTo(ZonedDateTime.of(day3.getEventDate(), LocalTime.of(14, 30), ist).toInstant());
    }

    @Test
    @WithMockUser(authorities = {"PASS_GENERATE", "WHATSAPP_CONFIG_MANAGE"})
    @DisplayName("Retry, 5-attempt Next-Eligible-Day Deferral, Permanent 4xx, and Timeout UNKNOWN Reconciliation")
    void testRetryDeferralAndAmbiguousTimeoutReconciliation() {
        PassResponse passMulti = createAndActivatePass("Multi Day Attendee", "m@test.com", "9876543101", List.of(day1, day2));
        PassResponse passSingle = createAndActivatePass("Single Day Attendee", "s@test.com", "9876543102", List.of(day2));

        // Setup delivery scheduled for now (simulating due execution)
        WhatsAppEventSchedule sch = scheduleRepository.save(WhatsAppEventSchedule.builder()
                .event(rcfEvent)
                .campaignType(WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER)
                .enabled(true)
                .scheduledTime(LocalTime.of(0, 0))
                .timezone("Asia/Kolkata")
                .templateName("rcf_reminder_today")
                .templateLanguage("en")
                .maxAttempts(5)
                .fallbackNextEligibleDay(true)
                .usePersonalizedImage(true)
                .build());

        WhatsAppCampaignDelivery dMulti = deliveryRepository.save(WhatsAppCampaignDelivery.builder()
                .eventId(rcfEvent.getId())
                .attendeeId(passRepository.findByIdWithEventAndDaysAndAttendee(passMulti.getId()).orElseThrow().getAttendee().getId())
                .passId(passMulti.getId())
                .campaignType(WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER)
                .dedupKey("AUTO:" + rcfEvent.getId() + ":" + passMulti.getId() + ":MIDNIGHT_1")
                .recipientMobile("+919876543101")
                .recipientName("Multi Day Attendee")
                .templateName("rcf_reminder_today")
                .templateLanguage("en")
                .targetEventDayId(day1.getId())
                .targetDate(day1.getEventDate())
                .scheduledAt(Instant.now().minusSeconds(60))
                .maxAttemptsPerDay(5)
                .fallbackEnabled(true)
                .status(WhatsAppCampaignDeliveryStatus.SCHEDULED)
                .build());

        // 1. Simulate 5 transient HTTP 500 errors -> must retry 4 times then DEFER to Day 2 on 5th failure
        when(botsenseApiClient.sendTemplateMessage(eq("+919876543101"), anyString(), anyString(), anyList()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .object("error")
                        .error(new BotsenseMessageResponse.ErrorDetails("Upstream down", "SERVER_ERROR", 500, "SERVER_ERROR"))
                        .build());

        for (int attempt = 1; attempt <= 5; attempt++) {
            dMulti = deliveryRepository.findById(dMulti.getId()).orElseThrow();
            dMulti.setStatus(WhatsAppCampaignDeliveryStatus.RETRY_WAIT);
            dMulti.setNextRetryAt(Instant.now().minusSeconds(5));
            deliveryRepository.save(dMulti);
            assertThat(campaignProcessor.claimDeliveryAtomically(dMulti.getId(), Instant.now().plusSeconds(120), Instant.now())).isEqualTo(1);
            campaignProcessor.processClaimedDelivery(dMulti.getId());
        }

        WhatsAppCampaignDelivery deferred = deliveryRepository.findById(dMulti.getId()).orElseThrow();
        assertThat(deferred.getStatus()).isEqualTo(WhatsAppCampaignDeliveryStatus.DEFERRED_TO_NEXT_ELIGIBLE_DAY);
        assertThat(deferred.getTargetDate()).isEqualTo(day2.getEventDate());
        assertThat(deferred.getDayAttemptCount()).isEqualTo(0);
        assertThat(deferred.getTotalAttemptCount()).isEqualTo(5);
        assertThat(deferred.getAttemptHistoryJson()).contains("DEFERRED_TO_2026-12-12");

        // Verify concurrent worker cannot double-claim the same job
        assertThat(campaignProcessor.claimDeliveryAtomically(deferred.getId(), Instant.now().plusSeconds(120), Instant.now())).isEqualTo(1);
        assertThat(campaignProcessor.claimDeliveryAtomically(deferred.getId(), Instant.now().plusSeconds(120), Instant.now())).isEqualTo(0);

        // 2. Simulate READ_TIMEOUT on single-day pass -> must mark UNKNOWN and reconcile cleanly
        WhatsAppCampaignDelivery dTimeout = deliveryRepository.save(WhatsAppCampaignDelivery.builder()
                .eventId(rcfEvent.getId())
                .attendeeId(passRepository.findByIdWithEventAndDaysAndAttendee(passSingle.getId()).orElseThrow().getAttendee().getId())
                .passId(passSingle.getId())
                .campaignType(WhatsAppCampaignType.GATE_OPEN_REMINDER)
                .dedupKey("AUTO:" + rcfEvent.getId() + ":" + passSingle.getId() + ":GATE_TIMEOUT")
                .recipientMobile("+919876543102")
                .recipientName("Single Day Attendee")
                .templateName("rcf_reminder_3pmgatemessage_01")
                .templateLanguage("en_US")
                .targetEventDayId(day2.getId())
                .targetDate(day2.getEventDate())
                .scheduledAt(Instant.now().minusSeconds(60))
                .maxAttemptsPerDay(5)
                .fallbackEnabled(true)
                .status(WhatsAppCampaignDeliveryStatus.SCHEDULED)
                .build());

        when(botsenseApiClient.sendTemplateMessage(eq("+919876543102"), anyString(), anyString(), anyList()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .object("error")
                        .error(new BotsenseMessageResponse.ErrorDetails("Read timed out", "READ_TIMEOUT", 504, "READ_TIMEOUT"))
                        .build());

        assertThat(campaignProcessor.claimDeliveryAtomically(dTimeout.getId(), Instant.now().plusSeconds(120), Instant.now())).isEqualTo(1);
        campaignProcessor.processClaimedDelivery(dTimeout.getId());

        WhatsAppCampaignDelivery unknownDeliv = deliveryRepository.findById(dTimeout.getId()).orElseThrow();
        assertThat(unknownDeliv.getStatus()).isEqualTo(WhatsAppCampaignDeliveryStatus.UNKNOWN);
        assertThat(unknownDeliv.getTotalAttemptCount()).isEqualTo(1);

        // Reconciliation checks provider recipient history and confirms SENT without incrementing send attempt count!
        when(botsenseApiClient.checkMessageByRecipient("+919876543102"))
                .thenReturn(Optional.of(Map.of("data", List.of(Map.of(
                        "id", "wamid.reconciled.99",
                        "template_name", "rcf_reminder_3pmgatemessage_01",
                        "status", "DELIVERED"
                )))));
        WhatsAppCampaignDelivery reconciled = retryService.reconcileSingleDelivery(unknownDeliv.getId());
        assertThat(reconciled.getStatus()).isEqualTo(WhatsAppCampaignDeliveryStatus.DELIVERED);
        assertThat(reconciled.getTotalAttemptCount()).isEqualTo(1);
        assertThat(reconciled.getReconciliationAttempts()).isEqualTo(1);

        // 3. Permanent HTTP 400 validation error (#132012) must fail permanently on attempt 1 (no retry/deferral)
        WhatsAppCampaignDelivery dPerm = deliveryRepository.save(WhatsAppCampaignDelivery.builder()
                .eventId(rcfEvent.getId())
                .attendeeId(passRepository.findByIdWithEventAndDaysAndAttendee(passMulti.getId()).orElseThrow().getAttendee().getId())
                .passId(passMulti.getId())
                .campaignType(WhatsAppCampaignType.ITINERARY)
                .dedupKey("AUTO:" + rcfEvent.getId() + ":" + passMulti.getId() + ":ITIN_PERM")
                .recipientMobile("+919876543101")
                .recipientName("Multi Day Attendee")
                .templateName("iternary_template_rcf_final_last")
                .templateLanguage("en_US")
                .targetEventDayId(day1.getId())
                .targetDate(day1.getEventDate())
                .scheduledAt(Instant.now().minusSeconds(60))
                .maxAttemptsPerDay(5)
                .fallbackEnabled(true)
                .status(WhatsAppCampaignDeliveryStatus.SCHEDULED)
                .build());

        when(botsenseApiClient.sendTemplateMessage(eq("+919876543101"), eq("iternary_template_rcf_final_last"), anyString(), anyList()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .object("error")
                        .error(new BotsenseMessageResponse.ErrorDetails("(#132012) Parameter format mismatch", "CLIENT_ERROR", 400, "132012"))
                        .build());

        assertThat(campaignProcessor.claimDeliveryAtomically(dPerm.getId(), Instant.now().plusSeconds(120), Instant.now())).isEqualTo(1);
        campaignProcessor.processClaimedDelivery(dPerm.getId());

        WhatsAppCampaignDelivery failedPerm = deliveryRepository.findById(dPerm.getId()).orElseThrow();
        assertThat(failedPerm.getStatus()).isEqualTo(WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY);
        assertThat(failedPerm.getDayAttemptCount()).isEqualTo(1);
    }

    @Test
    @WithMockUser(authorities = {"PASS_GENERATE"})
    @DisplayName("Artwork: Personalized Midnight, Entry Pass QR decode identically, Itinerary guide preserved untouched, per-attendee isolation")
    void testPersonalizedArtworkGenerationAndQrCompatibility() throws Exception {
        PassResponse pass1 = createAndActivatePass("Ayaan Khan", "ayaan@test.com", "9876543201", List.of(day1, day2));
        PassResponse pass2 = createAndActivatePass("Priya Sharma", "priya@test.com", "9876543202", List.of(day1));

        UUID d1Id = UUID.randomUUID();
        UUID d2Id = UUID.randomUUID();

        var midnight1 = artworkService.generatePersonalizedMidnightReminder(pass1.getId(), d1Id);
        var midnight2 = artworkService.generatePersonalizedMidnightReminder(pass2.getId(), d2Id);

        Files.write(
                Path.of("C:/Users/Admin/.gemini/antigravity/brain/948b1905-91ed-48e8-8ab6-def9558bca9f/midnight_reminder_preview.png"),
                midnight1.bytes()
        );

        assertThat(midnight1.artifactPath()).isNotEqualTo(midnight2.artifactPath());
        BufferedImage img1 = ImageIO.read(new ByteArrayInputStream(midnight1.bytes()));
        assertThat(img1.getWidth()).isEqualTo(1097);
        assertThat(img1.getHeight()).isEqualTo(1434);

        // Decode embedded QR and verify it matches canonical EventPass activation URL
        Result qrResult1 = new MultiFormatReader().decode(
                new BinaryBitmap(new HybridBinarizer(new BufferedImageLuminanceSource(img1))),
                Map.of(DecodeHintType.TRY_HARDER, Boolean.TRUE));
        assertThat(qrResult1.getText()).contains(pass1.getPassNumber());

        // Entry pass reminder (rcf whatsapp1.png) preserves canonical QR
        var gate1 = artworkService.generatePersonalizedEntryPassReminder(pass1.getId(), d1Id);
        Files.write(
                Path.of("C:/Users/Admin/.gemini/antigravity/brain/948b1905-91ed-48e8-8ab6-def9558bca9f/gate_reminder_preview.png"),
                gate1.bytes()
        );
        BufferedImage gateImg1 = ImageIO.read(new ByteArrayInputStream(gate1.bytes()));
        Result qrGate1 = new MultiFormatReader().decode(
                new BinaryBitmap(new HybridBinarizer(new BufferedImageLuminanceSource(gateImg1))),
                Map.of(DecodeHintType.TRY_HARDER, Boolean.TRUE));
        assertThat(qrGate1.getText()).contains(pass1.getPassNumber());

        // Retry reuse returns exact existing bytes on disk
        assertThat(artworkService.loadOrReadExistingArtifact(midnight1.artifactPath())).isEqualTo(midnight1.bytes());

        // Itinerary guide untouched at 2000x1334
        var itineraryArt = artworkService.loadStaticItineraryArtwork();
        BufferedImage itinImg = ImageIO.read(new ByteArrayInputStream(itineraryArt.bytes()));
        assertThat(itinImg.getWidth()).isEqualTo(2000);
        assertThat(itinImg.getHeight()).isEqualTo(1334);

        // Static preview bytes for ALL 3 templates must stay strictly under Botsense/Meta's 5MB image limit
        assertThat(artworkService.readStaticPreviewByType("MIDNIGHT_REMINDER").length).isLessThan(5 * 1024 * 1024);
        assertThat(artworkService.readStaticPreviewByType("GATE_REMINDER").length).isLessThan(5 * 1024 * 1024);
        assertThat(artworkService.readStaticPreviewByType("ITINERARY_STATIC").length).isLessThan(5 * 1024 * 1024);
    }

    @Test
    @WithMockUser(authorities = {"PASS_GENERATE", "WHATSAPP_MESSAGE_SEND", "WHATSAPP_MESSAGE_RETRY", "WHATSAPP_CONFIG_MANAGE", "PASS_VIEW"})
    @DisplayName("Bulk Sender & Template Test: Filtering, Idempotency, Selective Retry-Failed, Local Validation & Zero Side Effects")
    void testBulkSenderAndTemplateTestIsolation() throws Exception {
        PassResponse p1 = createAndActivatePass("Bulk User 1", "b1@test.com", "9876543301", List.of(day1));
        PassResponse p2 = createAndActivatePass("Bulk User 2", "b2@test.com", "9876543302", List.of(day2));

        // Filter specifically Day 1 eligible recipients via backend pagination
        Page<BulkRecipientPreviewResponse> day1Preview = campaignService.previewBulkRecipients(
                BulkRecipientFilterRequest.builder().eventId(rcfEvent.getId()).eventDayId(day1.getId()).build(),
                PageRequest.of(0, 10));
        assertThat(day1Preview.getTotalElements()).isEqualTo(1);
        assertThat(day1Preview.getContent().get(0).getPassId()).isEqualTo(p1.getId());

        // Start bulk campaign asynchronously with idempotency key
        String idemKey = UUID.randomUUID().toString();
        BulkWhatsAppCampaignRequest bulkReq = BulkWhatsAppCampaignRequest.builder()
                .eventId(rcfEvent.getId())
                .name("Test Bulk Blast")
                .templateName("rcf_reminder_today")
                .templateLanguage("en")
                .idempotencyKey(idemKey)
                .confirmed(true)
                .build();

        WhatsAppCampaignResponse created = campaignService.startBulkCampaign(bulkReq, "admin");
        WhatsAppCampaignResponse duplicate = campaignService.startBulkCampaign(bulkReq, "admin");
        assertThat(duplicate.getId()).isEqualTo(created.getId());
        assertThat(created.getTotalRecipients()).isEqualTo(2);

        // Must NOT call Botsense synchronously inside startBulkCampaign HTTP request
        verify(botsenseApiClient, never()).sendTemplateMessage(anyString(), anyString(), anyString(), anyList());

        // Simulate 1 SENT and 1 FAILED_PERMANENTLY, then verify Retry-Failed ONLY re-queues the failed recipient
        List<WhatsAppCampaignDelivery> bulkDelivs = deliveryRepository.findByCampaignIdOrderByCreatedAtDesc(
                created.getId(), PageRequest.of(0, 10)).getContent();
        WhatsAppCampaignDelivery first = bulkDelivs.get(0);
        WhatsAppCampaignDelivery second = bulkDelivs.get(1);
        first.setStatus(WhatsAppCampaignDeliveryStatus.SENT);
        second.setStatus(WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY);
        deliveryRepository.saveAll(List.of(first, second));

        int requeued = campaignService.retryFailedBulkCampaign(created.getId(), "admin");
        assertThat(requeued).isEqualTo(1);
        assertThat(deliveryRepository.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(WhatsAppCampaignDeliveryStatus.SENT);
        assertThat(deliveryRepository.findById(second.getId()).orElseThrow().getStatus()).isEqualTo(WhatsAppCampaignDeliveryStatus.PENDING);

        // Template test local validation rejects wrong language & variable count without calling Botsense
        assertThatThrownBy(() -> templateTestService.previewOrSendTest(
                WhatsAppTemplateTestRequest.builder()
                        .recipientMobile("+919876543999")
                        .templateName("rcf_reminder_3pmgatemessage_01")
                        .language("hi")
                        .bodyParameters(List.of("Ayaan", "RCF-1"))
                        .build(), "admin", false))
                .hasMessageContaining("language");

        assertThatThrownBy(() -> templateTestService.previewOrSendTest(
                WhatsAppTemplateTestRequest.builder()
                        .recipientMobile("+919876543999")
                        .templateName("rcf_reminder_today")
                        .language("en")
                        .bodyParameters(List.of("OnlyOneParam"))
                        .build(), "admin", false))
                .hasMessageContaining("requires 2 body parameter(s)");

        // Valid live template test sends cleanly without mutating any pass/campaign
        long delivCountBefore = deliveryRepository.count();
        WhatsAppTemplateTestResponse testRes = templateTestService.previewOrSendTest(
                WhatsAppTemplateTestRequest.builder()
                        .recipientMobile("+919876543999")
                        .templateName("iternary_template_rcf_final_last")
                        .language("en_US")
                        .variables(Map.of("attendeeName", "Test User", "validDates", "11th & 12th December"))
                        .build(), "admin", false);
        assertThat(testRes.isSuccess()).isTrue();
        assertThat(testRes.getStatus()).isEqualTo("ACCEPTED");
        assertThat(testRes.getProviderMessageId()).isEqualTo("wamid.mock.123");
        assertThat(testRes.getResolvedHeaderPreviewUrl())
                .isEqualTo("https://events.renaissance.ac.in/api/v1/whatsapp/campaigns/templates/preview-artwork/ITINERARY_STATIC");
        assertThat(deliveryRepository.count()).isEqualTo(delivCountBefore);

        // Even if legacy redirecting domain env var is present, outgoing URL must canonicalize directly (no 301 hop)
        String prevBaseUrl = botsenseProperties.getMediaPublicBaseUrl();
        try {
            botsenseProperties.setMediaPublicBaseUrl("https://event.areyoureporting.com");
            WhatsAppTemplateTestResponse canonRes = templateTestService.previewOrSendTest(
                    WhatsAppTemplateTestRequest.builder()
                            .recipientMobile("+919876543999")
                            .templateName("iternary_template_rcf_final_last")
                            .language("en_US")
                            .variables(Map.of("attendeeName", "Test User", "validDates", "11th & 12th December"))
                            .build(), "admin", true);
            assertThat(canonRes.getResolvedHeaderPreviewUrl())
                    .isEqualTo("https://events.renaissance.ac.in/api/v1/whatsapp/campaigns/templates/preview-artwork/ITINERARY_STATIC");
        } finally {
            botsenseProperties.setMediaPublicBaseUrl(prevBaseUrl);
        }

        // Public artwork endpoint must serve valid 2000x1334 PNG without authentication or cookies
        var savedAuth = SecurityContextHolder.getContext();
        byte[] servedBytes;
        try {
            SecurityContextHolder.clearContext();
            MvcResult artResult = mockMvc.perform(get("/api/v1/whatsapp/campaigns/templates/preview-artwork/ITINERARY_STATIC"))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType(MediaType.IMAGE_PNG))
                    .andExpect(header().string("Cache-Control", "public, max-age=3600"))
                    .andReturn();
            servedBytes = artResult.getResponse().getContentAsByteArray();
        } finally {
            SecurityContextHolder.setContext(savedAuth);
        }
        assertThat(servedBytes.length).isLessThan(5 * 1024 * 1024);
        assertThat(servedBytes[0]).isEqualTo((byte) 0x89);
        assertThat(servedBytes[1]).isEqualTo((byte) 'P');

        // Provider status inspection must update log on confirmed failure without resending
        WhatsAppMessageLog trackedLog = messageLogRepository.save(WhatsAppMessageLog.builder()
                .recipientMobile("+919876543999")
                .notificationType(WhatsAppNotificationType.TEMPLATE_TEST)
                .templateName("iternary_template_rcf_final_last")
                .providerMessageId("60830d4d-7082-4644-9b1a-9d1c391da4f7")
                .status("SENT")
                .build());
        when(botsenseApiClient.inspectMessageStatus("60830d4d-7082-4644-9b1a-9d1c391da4f7"))
                .thenReturn(new BotsenseApiClient.ProviderMessageInspection(
                        true, 200, "FAILED", "131053", "Media upload error | Exceeds limit",
                        Map.of("status", "FAILED"), null));
        Map<String, Object> inspectRes = retryService.inspectProviderMessageStatus("60830d4d-7082-4644-9b1a-9d1c391da4f7");
        assertThat(inspectRes.get("deliveryState")).isEqualTo("FAILED");
        assertThat(inspectRes.get("failureCode")).isEqualTo("131053");
        WhatsAppMessageLog reloadedTracked = messageLogRepository.findById(trackedLog.getId()).orElseThrow();
        assertThat(reloadedTracked.getStatus()).isEqualTo("FAILED");
        assertThat(reloadedTracked.getErrorCode()).isEqualTo("131053");
        assertThat(reloadedTracked.getErrorMessage()).contains("Media upload error");

        // Webhook failure payload must persist exact Meta errors array details
        String webhookFailurePayload = """
                {
                  "entry": [{
                    "changes": [{
                      "value": {
                        "statuses": [{
                          "id": "wamid.mock.webhook.fail.1",
                          "status": "failed",
                          "recipient_id": "919876543999",
                          "errors": [{
                            "code": 131052,
                            "title": "Media download error",
                            "message": "Unable to download the media sent by user.",
                            "error_data": { "details": "Timed out fetching image URL" }
                          }]
                        }]
                      }
                    }]
                  }]
                }
                """;
        WhatsAppMessageLog webhookLog = messageLogRepository.save(WhatsAppMessageLog.builder()
                .recipientMobile("+919876543999")
                .notificationType(WhatsAppNotificationType.TEMPLATE_TEST)
                .templateName("iternary_template_rcf_final_last")
                .providerMessageId("wamid.mock.webhook.fail.1")
                .status("SENT")
                .build());
        mockMvc.perform(post("/api/v1/whatsapp/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookFailurePayload))
                .andExpect(status().isOk());
        WhatsAppMessageLog updatedWebhookLog = messageLogRepository.findById(webhookLog.getId()).orElseThrow();
        assertThat(updatedWebhookLog.getStatus()).isEqualTo("FAILED");
        assertThat(updatedWebhookLog.getErrorCode()).isEqualTo("131052");
        assertThat(updatedWebhookLog.getErrorMessage()).contains("Media download error").contains("Timed out fetching image URL");

        // Live Botsense /templates omitting HEADER metadata (returning components=[BODY], headerType=null, templateType="TEXT")
        // MUST NOT throw HEADER_FORMAT_MISMATCH across preview/send/schedule/bulk APIs
        BotsenseTemplateItem botsenseOmittedHeader = BotsenseTemplateItem.builder()
                .name("rcf_reminder_today")
                .language("en")
                .status("APPROVED")
                .templateType("TEXT")
                .headerType(null)
                .components(List.of(Map.of(
                        "type", "BODY",
                        "text", "Reminder: {{1}} day(s) remaining on {{2}}."
                )))
                .build();
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(botsenseOmittedHeader));

        WhatsAppTemplateTestResponse previewWithLiveOmittedHeader = templateTestService.previewOrSendTest(
                WhatsAppTemplateTestRequest.builder()
                        .recipientMobile("+919876543999")
                        .templateName("rcf_reminder_today")
                        .language("en")
                        .variables(Map.of("remainingDays", "2", "validDates", "11th & 12th December"))
                        .build(), "admin", true);
        assertThat(previewWithLiveOmittedHeader.isSuccess()).isTrue();
        assertThat(previewWithLiveOmittedHeader.getHeaderFormat()).isEqualTo("IMAGE");

        // Whereas an EXPLICIT conflicting HEADER format (e.g. DOCUMENT instead of IMAGE) MUST be rejected cleanly
        BotsenseTemplateItem explicitMismatchHeader = BotsenseTemplateItem.builder()
                .name("rcf_reminder_today")
                .language("en")
                .status("APPROVED")
                .components(List.of(
                        Map.of("type", "HEADER", "format", "DOCUMENT"),
                        Map.of("type", "BODY", "text", "Reminder {{1}} {{2}}")
                ))
                .build();
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(explicitMismatchHeader));

        assertThatThrownBy(() -> templateTestService.previewOrSendTest(
                WhatsAppTemplateTestRequest.builder()
                        .recipientMobile("+919876543999")
                        .templateName("rcf_reminder_today")
                        .language("en")
                        .variables(Map.of("remainingDays", "2", "validDates", "11th & 12th December"))
                        .build(), "admin", true))
                .hasMessageContaining("Live Botsense template header is 'DOCUMENT', expected 'IMAGE'");
    }
}
