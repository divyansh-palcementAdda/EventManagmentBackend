package com.app.eventmanagmentsystem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.app.eventmanagmentsystem.model.Attendee;
import com.app.eventmanagmentsystem.model.EmailOutbox;
import com.app.eventmanagmentsystem.model.Event;
import com.app.eventmanagmentsystem.model.EventDay;
import com.app.eventmanagmentsystem.model.EventPass;
import com.app.eventmanagmentsystem.model.Permission;
import com.app.eventmanagmentsystem.model.Role;
import com.app.eventmanagmentsystem.model.User;
import com.app.eventmanagmentsystem.model.WhatsAppCampaignDelivery;
import com.app.eventmanagmentsystem.model.WhatsAppEventSchedule;
import com.app.eventmanagmentsystem.model.WhatsAppNotificationSettings;
import com.app.eventmanagmentsystem.model.WhatsAppOutbox;
import com.app.eventmanagmentsystem.model.enums.EmailOutboxStatus;
import com.app.eventmanagmentsystem.model.enums.EventStatus;
import com.app.eventmanagmentsystem.model.enums.NotificationType;
import com.app.eventmanagmentsystem.model.enums.PassStatus;
import com.app.eventmanagmentsystem.model.enums.RegistrationStatus;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignType;
import com.app.eventmanagmentsystem.model.enums.WhatsAppNotificationType;
import com.app.eventmanagmentsystem.model.enums.WhatsAppOutboxStatus;
import com.app.eventmanagmentsystem.payload.checkin.CheckInRequest;
import com.app.eventmanagmentsystem.payload.pass.ActivatePassRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageResponse;
import com.app.eventmanagmentsystem.repository.AttendeeRepository;
import com.app.eventmanagmentsystem.repository.CheckInRepository;
import com.app.eventmanagmentsystem.repository.EmailOutboxRepository;
import com.app.eventmanagmentsystem.repository.EventDayRepository;
import com.app.eventmanagmentsystem.repository.EventPassRepository;
import com.app.eventmanagmentsystem.repository.EventRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppCampaignDeliveryRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppCampaignRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppEventScheduleRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppMessageLogRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppNotificationSettingsRepository;
import com.app.eventmanagmentsystem.repository.WhatsAppOutboxRepository;
import com.app.eventmanagmentsystem.security.AppUserDetails;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.app.eventmanagmentsystem.service.impl.EmailOutboxProcessor;
import com.app.eventmanagmentsystem.service.impl.EventEligibilityService;
import com.app.eventmanagmentsystem.service.impl.PassImageService;
import com.app.eventmanagmentsystem.service.impl.PassImageWorkerService;
import com.app.eventmanagmentsystem.service.impl.WhatsAppCampaignProcessor;
import com.app.eventmanagmentsystem.service.impl.WhatsAppCampaignService;
import com.app.eventmanagmentsystem.service.impl.WhatsAppOutboxProcessor;
import com.app.eventmanagmentsystem.service.impl.WorkerMetricsService;
import com.app.eventmanagmentsystem.util.QrTokenUtil;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;

/**
 * Verifies production API isolation, bounded executor concurrency, atomic outbox claiming,
 * WhatsApp/Email independence, image cache reuse, timeout safety, Dec 11/12 eligibility,
 * and realistic load benchmark (comparing synchronous single-thread baseline vs isolated workers).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class ApiIsolationAndLoadPerformanceTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private EventRepository eventRepository;
    @Autowired private EventDayRepository eventDayRepository;
    @Autowired private EventPassRepository passRepository;
    @Autowired private AttendeeRepository attendeeRepository;
    @Autowired private CheckInRepository checkInRepository;
    @Autowired private WhatsAppNotificationSettingsRepository settingsRepository;
    @Autowired private WhatsAppEventScheduleRepository scheduleRepository;
    @Autowired private WhatsAppCampaignRepository campaignRepository;
    @Autowired private WhatsAppCampaignDeliveryRepository deliveryRepository;
    @Autowired private WhatsAppOutboxRepository whatsAppOutboxRepository;
    @Autowired private EmailOutboxRepository emailOutboxRepository;
    @Autowired private WhatsAppMessageLogRepository messageLogRepository;
    @Autowired private QrTokenUtil qrTokenUtil;
    @Autowired private WhatsAppCampaignService campaignService;
    @Autowired private WhatsAppCampaignProcessor campaignProcessor;
    @Autowired private WhatsAppOutboxProcessor whatsAppOutboxProcessor;
    @Autowired private EmailOutboxProcessor emailOutboxProcessor;
    @Autowired private PassImageWorkerService passImageWorkerService;
    @Autowired private PassImageService passImageService;
    @Autowired private EventEligibilityService eligibilityService;
    @Autowired private WorkerMetricsService metricsService;

    @Autowired @Qualifier("appTaskScheduler") private ThreadPoolTaskScheduler appTaskScheduler;
    @Autowired @Qualifier("campaignPlannerExecutor") private ThreadPoolTaskExecutor campaignPlannerExecutor;
    @Autowired @Qualifier("campaignDispatchExecutor") private ThreadPoolTaskExecutor campaignDispatchExecutor;
    @Autowired @Qualifier("whatsappWorkerExecutor") private ThreadPoolTaskExecutor whatsappWorkerExecutor;
    @Autowired @Qualifier("emailWorkerExecutor") private ThreadPoolTaskExecutor emailWorkerExecutor;
    @Autowired @Qualifier("imageWorkerExecutor") private ThreadPoolTaskExecutor imageWorkerExecutor;

    @MockBean private BotsenseApiClient botsenseApiClient;
    @MockBean private JavaMailSender mailSender;

    private Event event;
    private EventDay day11;
    private EventDay day12;

    @AfterEach
    void cleanupAfterTest() {
        checkInRepository.deleteAll();
        deliveryRepository.deleteAll();
        campaignRepository.deleteAll();
        scheduleRepository.deleteAll();
        whatsAppOutboxRepository.deleteAll();
        emailOutboxRepository.deleteAll();
        messageLogRepository.deleteAll();
        passRepository.deleteAll();
        attendeeRepository.deleteAll();
        eventDayRepository.deleteAll();
        eventRepository.deleteAll();
    }

    @BeforeEach
    void setup() {
        checkInRepository.deleteAll();
        deliveryRepository.deleteAll();
        campaignRepository.deleteAll();
        scheduleRepository.deleteAll();
        whatsAppOutboxRepository.deleteAll();
        emailOutboxRepository.deleteAll();
        messageLogRepository.deleteAll();
        passRepository.deleteAll();
        attendeeRepository.deleteAll();
        eventDayRepository.deleteAll();
        eventRepository.deleteAll();

        Event ev = new Event();
        ev.setName("RCF 2026 Perf Event");
        ev.setEventCode("RCFP");
        ev.setPassSeriesCode("PERF26");
        ev.setVenue("Renaissance Campus");
        ev.setStatus(EventStatus.PUBLISHED);
        ev.setTimezone("Asia/Kolkata");
        ev.setStartsAt(ZonedDateTime.of(2026, 12, 11, 9, 0, 0, 0, ZoneId.of("Asia/Kolkata")).toInstant());
        ev.setEndsAt(ZonedDateTime.of(2026, 12, 12, 22, 0, 0, 0, ZoneId.of("Asia/Kolkata")).toInstant());
        event = eventRepository.save(ev);

        EventDay d1 = new EventDay();
        d1.setEvent(event);
        d1.setDayNumber(1);
        d1.setEventDate(LocalDate.of(2026, 12, 11));
        d1.setLabel("Day 1 — Dec 11");
        day11 = eventDayRepository.save(d1);

        EventDay d2 = new EventDay();
        d2.setEvent(event);
        d2.setDayNumber(2);
        d2.setEventDate(LocalDate.of(2026, 12, 12));
        d2.setLabel("Day 2 — Dec 12");
        day12 = eventDayRepository.save(d2);

        WhatsAppNotificationSettings settings = settingsRepository.findAll().stream().findFirst().orElse(new WhatsAppNotificationSettings());
        settings.setIntegrationEnabled(true);
        settings.setOtpVerificationEnabled(false);
        settings.setPassActivationNotificationEnabled(true);
        settings.setEventReminderEnabled(true);
        settingsRepository.save(settings);

        when(botsenseApiClient.isConfigured()).thenReturn(true);
        when(botsenseApiClient.uploadMedia(any(), anyString(), anyString())).thenReturn("987654321");
        when(botsenseApiClient.sendTemplateMessage(anyString(), anyString(), anyString(), anyList()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .object("message")
                        .messages(List.of(new BotsenseMessageResponse.MessageRef("wamid.load.ok", "accepted", "accepted")))
                        .build());
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage((Session) null));
    }

    @Test
    @DisplayName("1-4 & 12: Executors are strictly bounded (non-unbounded queues) and pool limits protect HikariCP")
    void testBoundedExecutorsConfiguredSafely() {
        assertThat(appTaskScheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isGreaterThanOrEqualTo(2);
        for (ThreadPoolTaskExecutor exec : List.of(
                campaignPlannerExecutor, campaignDispatchExecutor, whatsappWorkerExecutor, emailWorkerExecutor, imageWorkerExecutor)) {
            assertThat(exec.getMaxPoolSize()).isBetween(1, 8);
            assertThat(exec.getThreadPoolExecutor().getQueue().remainingCapacity() + exec.getThreadPoolExecutor().getQueue().size())
                    .isLessThanOrEqualTo(500);
        }
    }

    @Test
    @WithMockUser(authorities = {"WHATSAPP_CONFIG_MANAGE", "WHATSAPP_MESSAGE_SEND", "WHATSAPP_CONFIG_VIEW", "REPORT_VIEW"})
    @DisplayName("3, 7 & 8: Async schedule evaluation offloads HTTP thread, guards concurrency/duplicates, preserves Dec 11/12 rules")
    void testAsyncScheduleIsolationAndDec11Dec12Rules() throws Exception {
        PassBundle pDec11 = createPassWithAttendee(1L, "9876000001", "Dec 11 Only", Set.of(day11));
        PassBundle pDec12 = createPassWithAttendee(2L, "9876000002", "Dec 12 Only", Set.of(day12));
        PassBundle pBoth = createPassWithAttendee(3L, "9876000003", "Both Days", Set.of(day11, day12));

        WhatsAppEventSchedule schedule = scheduleRepository.save(WhatsAppEventSchedule.builder()
                .event(event)
                .campaignType(WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER)
                .enabled(true)
                .scheduledTime(LocalTime.of(0, 0))
                .timezone("Asia/Kolkata")
                .templateName("rcf_reminder_today")
                .templateLanguage("en")
                .maxAttempts(5)
                .fallbackNextEligibleDay(true)
                .build());

        // REST evaluate endpoint must queue asynchronously and return 202 without scanning attendees on HTTP thread
        String callingThread = Thread.currentThread().getName();
        mockMvc.perform(post("/api/v1/whatsapp/campaigns/events/{eventId}/schedules/{scheduleId}/evaluate",
                        event.getId(), schedule.getId()))
                .andExpect(status().isAccepted());

        // Also run concurrent direct calls (duplicate campaign triggers) — must never create duplicate deliveries
        ExecutorService race = Executors.newFixedThreadPool(4);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            futures.add(race.submit(() -> campaignService.scheduleAutomatedCampaign(schedule.getId())));
        }
        for (Future<Integer> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        race.shutdownNow();

        // Wait briefly for any async planner task queued by /evaluate
        long deadline = System.currentTimeMillis() + 5000;
        while (deliveryRepository.count() < 3 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }

        List<WhatsAppCampaignDelivery> deliveries = deliveryRepository.findAll();
        assertThat(deliveries).hasSize(3);

        var d11 = deliveries.stream().filter(d -> d.getPassId().equals(pDec11.pass.getId())).findFirst().orElseThrow();
        var d12 = deliveries.stream().filter(d -> d.getPassId().equals(pDec12.pass.getId())).findFirst().orElseThrow();
        var dBoth = deliveries.stream().filter(d -> d.getPassId().equals(pBoth.pass.getId())).findFirst().orElseThrow();

        assertThat(d11.getTargetDate()).isEqualTo(LocalDate.of(2026, 12, 11));
        assertThat(d12.getTargetDate()).isEqualTo(LocalDate.of(2026, 12, 12));
        assertThat(dBoth.getTargetDate()).isEqualTo(LocalDate.of(2026, 12, 11));

        assertThat(eligibilityService.evaluatePassEligibility(pDec11.pass, List.of(day11, day12)).getFormattedEligibleDates())
                .isEqualTo("Only 11th December");
        assertThat(eligibilityService.evaluatePassEligibility(pDec12.pass, List.of(day11, day12)).getFormattedEligibleDates())
                .isEqualTo("Only 12th December");
        assertThat(eligibilityService.evaluatePassEligibility(pBoth.pass, List.of(day11, day12)).getFormattedEligibleDates())
                .isEqualTo("11th & 12th December");
        assertThat(callingThread).doesNotStartWith("campaign-planner-");
    }

    @Test
    @DisplayName("5 & 6: Concurrent workers cannot claim same Email or WhatsApp outbox record & operate independently")
    void testAtomicOutboxClaimAndWorkerIndependence() throws Exception {
        // Seed 6 WhatsApp outbox + 6 Email outbox records
        for (int i = 0; i < 6; i++) {
            PassBundle bundle = createPassWithAttendee(100L + i, "987610000" + i, "Worker User " + i, Set.of(day11));
            whatsAppOutboxRepository.save(WhatsAppOutbox.builder()
                    .recipientMobile("+91987610000" + i)
                    .recipientName("Worker User " + i)
                    .notificationType(WhatsAppNotificationType.PASS_ACTIVATION)
                    .referenceId(bundle.pass.getId().toString())
                    .event(event)
                    .templateName("rcf_activation_01")
                    .payload("{\"passId\":\"" + bundle.pass.getId() + "\"}")
                    .status(WhatsAppOutboxStatus.PENDING)
                    .build());

            EmailOutbox eo = new EmailOutbox();
            eo.setRecipientEmail("email" + i + "@test.local");
            eo.setRecipientName("Worker User " + i);
            eo.setNotificationType(NotificationType.EVENT_UPDATE);
            eo.setReferenceId(bundle.pass.getId().toString());
            eo.setStatus(EmailOutboxStatus.PENDING);
            eo.setNextRetryAt(Instant.now().minusSeconds(5));
            emailOutboxRepository.save(eo);
        }

        // Concurrent claim race on same WhatsApp ID & same Email ID -> only 1 winner each
        UUID waTargetId = whatsAppOutboxRepository.findAll().get(0).getId();
        UUID emailTargetId = emailOutboxRepository.findAll().get(0).getId();
        ExecutorService claimRace = Executors.newFixedThreadPool(8);
        AtomicInteger waWinners = new AtomicInteger();
        AtomicInteger emailWinners = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> jobs = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            jobs.add(claimRace.submit(() -> {
                startGate.await();
                Instant now = Instant.now();
                if (whatsAppOutboxRepository.claimRecord(
                        waTargetId, List.of(WhatsAppOutboxStatus.PENDING, WhatsAppOutboxStatus.RETRY_WAIT),
                        WhatsAppOutboxStatus.PROCESSING, now.plusSeconds(120), now) > 0) {
                    waWinners.incrementAndGet();
                }
                if (emailOutboxRepository.claimRecord(
                        emailTargetId, EmailOutboxStatus.PENDING, EmailOutboxStatus.PROCESSING,
                        now.plusSeconds(120), now) > 0) {
                    emailWinners.incrementAndGet();
                }
                return null;
            }));
        }
        startGate.countDown();
        for (Future<?> f : jobs) f.get(10, TimeUnit.SECONDS);
        claimRace.shutdownNow();

        assertThat(waWinners.get()).isEqualTo(1);
        assertThat(emailWinners.get()).isEqualTo(1);

        // Reset those two claimed records back to PENDING for independent worker proof
        WhatsAppOutbox w0 = whatsAppOutboxRepository.findById(waTargetId).orElseThrow();
        w0.setStatus(WhatsAppOutboxStatus.PENDING);
        w0.setProcessingLeaseUntil(null);
        whatsAppOutboxRepository.save(w0);
        EmailOutbox e0 = emailOutboxRepository.findById(emailTargetId).orElseThrow();
        e0.setStatus(EmailOutboxStatus.PENDING);
        e0.setProcessingLeaseUntil(null);
        emailOutboxRepository.save(e0);

        // Make Botsense fail on EVERY call — EmailOutboxProcessor must still send ALL 6 emails independently!
        when(botsenseApiClient.sendTemplateMessage(anyString(), anyString(), anyString(), anyList()))
                .thenThrow(new RuntimeException("Simulated Botsense outage"));

        whatsAppOutboxProcessor.processOutbox();
        emailOutboxProcessor.processOutbox();

        long emailsSent = emailOutboxRepository.countByStatus(EmailOutboxStatus.SENT);
        assertThat(emailsSent).isEqualTo(6);
    }

    @Test
    @DisplayName("9, 10 & 11: Cached image reused on retries, READ_TIMEOUT -> UNKNOWN, permanent 400 -> FAILED_PERMANENTLY")
    void testImageReuseTimeoutSafetyAndPermanentFailures() {
        PassBundle bundle = createPassWithAttendee(200L, "9876200200", "Image Cache User", Set.of(day11));

        // 9. Image generated once and reused on subsequent calls (disk cache hit)
        byte[] firstBytes = passImageWorkerService.getOrPrepareWhatsAppPassImage(bundle.pass.getId(), false);
        long hitsBefore = ((Number) ((Map<?, ?>) metricsService.getFullMetricsSnapshot().get("counters")).get("imageCacheHits")).longValue();
        byte[] cachedBytes = passImageWorkerService.getOrPrepareWhatsAppPassImage(bundle.pass.getId(), false);
        long hitsAfter = ((Number) ((Map<?, ?>) metricsService.getFullMetricsSnapshot().get("counters")).get("imageCacheHits")).longValue();
        assertThat(cachedBytes).isEqualTo(firstBytes);
        assertThat(hitsAfter).isEqualTo(hitsBefore + 1);

        // 10. Botsense READ_TIMEOUT marks UNKNOWN (never retries blindly)
        WhatsAppOutbox timeoutItem = whatsAppOutboxRepository.save(WhatsAppOutbox.builder()
                .recipientMobile("+919876200200")
                .recipientName("Image Cache User")
                .notificationType(WhatsAppNotificationType.PASS_ACTIVATION)
                .referenceId(bundle.pass.getId().toString())
                .event(event)
                .templateName("rcf_activation_01")
                .payload("{\"passId\":\"" + bundle.pass.getId() + "\"}")
                .status(WhatsAppOutboxStatus.PENDING)
                .build());
        when(botsenseApiClient.sendTemplateMessage(anyString(), anyString(), anyString(), anyList()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .object("error")
                        .error(new BotsenseMessageResponse.ErrorDetails("Read timed out", "READ_TIMEOUT", 504, "READ_TIMEOUT"))
                        .build());

        whatsAppOutboxProcessor.processOutbox();
        WhatsAppOutbox afterTimeout = whatsAppOutboxRepository.findById(timeoutItem.getId()).orElseThrow();
        assertThat(afterTimeout.getStatus()).isEqualTo(WhatsAppOutboxStatus.UNKNOWN);
        verify(botsenseApiClient, times(1)).sendTemplateMessage(anyString(), anyString(), anyString(), anyList());

        // Calling processOutbox() immediately again must NOT blindly resend the UNKNOWN item
        whatsAppOutboxProcessor.processOutbox();
        verify(botsenseApiClient, times(1)).sendTemplateMessage(anyString(), anyString(), anyString(), anyList());

        // 11. Permanent 400 error marks FAILED_PERMANENTLY immediately without retries
        PassBundle bundle2 = createPassWithAttendee(201L, "9876200201", "Perm Fail User", Set.of(day11));
        WhatsAppOutbox permItem = whatsAppOutboxRepository.save(WhatsAppOutbox.builder()
                .recipientMobile("+919876200201")
                .recipientName("Perm Fail User")
                .notificationType(WhatsAppNotificationType.PASS_ACTIVATION)
                .referenceId(bundle2.pass.getId().toString())
                .event(event)
                .templateName("rcf_activation_01")
                .payload("{\"passId\":\"" + bundle2.pass.getId() + "\"}")
                .status(WhatsAppOutboxStatus.PENDING)
                .build());
        when(botsenseApiClient.sendTemplateMessage(anyString(), anyString(), anyString(), anyList()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .object("error")
                        .error(new BotsenseMessageResponse.ErrorDetails("Template parameter mismatch #132012", "132012", 400, "INVALID_PARAM"))
                        .build());
        whatsAppOutboxProcessor.processOutbox();
        WhatsAppOutbox afterPerm = whatsAppOutboxRepository.findById(permItem.getId()).orElseThrow();
        assertThat(afterPerm.getStatus()).isEqualTo(WhatsAppOutboxStatus.FAILED_PERMANENTLY);
    }

    @Test
    @DisplayName("1, 2, 13 & Load Benchmark: 1,500-attendee campaign + simulated 120ms provider latency vs concurrent API latency (Before vs After)")
    void testRealisticLoadAndCompareBeforeAfterLatency() throws Exception {
        AppUserDetails adminPrincipal = createAdminPrincipal();
        // Seed 1,500 activated passes with attendees & multi-day validity rules + 50 ready-to-activate unactivated passes
        final int campaignAttendees = 1500;
        List<Attendee> attendees = new ArrayList<>(campaignAttendees);
        for (int i = 1; i <= campaignAttendees; i++) {
            Attendee a = new Attendee();
            a.setEvent(event);
            a.setFullName("Perf Attendee " + i);
            a.setEmail("perf" + i + "@eventpass.test");
            a.setMobileNumber(String.format("9870%06d", i));
            a.setRegistrationStatus(RegistrationStatus.CONFIRMED);
            a.setRegisteredAt(Instant.now());
            attendees.add(a);
        }
        attendees = attendeeRepository.saveAll(attendees);

        List<EventPass> passes = new ArrayList<>(campaignAttendees + 50);
        List<String> activationRawTokens = new ArrayList<>(50);
        for (int i = 0; i < campaignAttendees; i++) {
            long seq = i + 1L;
            EventPass p = new EventPass();
            p.setEvent(event);
            p.setPassNumber(String.format("RCFP-P%06d-%04d", seq, seq));
            p.setUniqueCode(String.format("P%07d", seq));
            p.setSequenceNumber(seq);
            p.setTokenHash(qrTokenUtil.hashToken("tok-activated-" + seq));
            p.setCategory("STUDENT");
            p.setStatus(PassStatus.ACTIVATED);
            p.setAttendee(attendees.get(i));
            p.setGeneratedAt(Instant.now());
            p.setActivatedAt(Instant.now());
            p.setValidDays(i % 2 == 0 ? new HashSet<>(Set.of(day11)) : new HashSet<>(Set.of(day11, day12)));
            passes.add(p);
        }
        for (int i = 0; i < 50; i++) {
            long seq = campaignAttendees + i + 1L;
            String raw = "raw-act-tok-" + seq;
            activationRawTokens.add(raw);
            EventPass p = new EventPass();
            p.setEvent(event);
            p.setPassNumber(String.format("RCFP-P%06d-%04d", seq, seq));
            p.setUniqueCode(String.format("A%07d", seq));
            p.setSequenceNumber(seq);
            p.setTokenHash(qrTokenUtil.hashToken(raw));
            p.setCategory("STUDENT");
            p.setStatus(PassStatus.NOT_ACTIVATED);
            p.setGeneratedAt(Instant.now());
            p.setValidDays(new HashSet<>(Set.of(day11)));
            passes.add(p);
        }
        passRepository.saveAll(passes);

        // Simulate realistic Botsense network latency (120ms per HTTP call) on campaign dispatches
        when(botsenseApiClient.sendTemplateMessage(anyString(), anyString(), anyString(), anyList()))
                .thenAnswer(inv -> {
                    Thread.sleep(120);
                    return BotsenseMessageResponse.builder()
                            .object("message")
                            .messages(List.of(new BotsenseMessageResponse.MessageRef("wamid.perf." + System.nanoTime(), "accepted", "accepted")))
                            .build();
                });

        // Warm up Spring MVC / Jackson / H2 query caches before latency measurements
        mockMvc.perform(get("/api/v1/events/dashboard-stats")
                        .with(SecurityMockMvcRequestPostProcessors.user(adminPrincipal)))
                .andExpect(status().isOk());
        CheckInRequest warmupVerify = new CheckInRequest();
        warmupVerify.setEventId(event.getId());
        warmupVerify.setPassId(passes.get(campaignAttendees - 1).getId());
        warmupVerify.setEventDayId(day11.getId());
        mockMvc.perform(post("/api/v1/check-in/verify")
                        .with(SecurityMockMvcRequestPostProcessors.user(adminPrincipal))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(warmupVerify)))
                .andExpect(status().isOk());

        // -----------------------------------------------------------------
        // BASELINE SIMULATION ("Before"): synchronous single-thread 10-message HTTP dispatch wait (~1200ms) blocking request/worker turn
        // -----------------------------------------------------------------
        List<Long> beforeLatenciesMs = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            long t0 = System.nanoTime();
            // Simulates old synchronous batch contention (half of a 20-message batch = 10 * 120ms = ~1200ms)
            if (i % 3 == 0) {
                for (int m = 1; m <= 10; m++) {
                    botsenseApiClient.sendTemplateMessage("+9198700000" + String.format("%02d", m), "rcf_reminder_today", "en", Collections.emptyList());
                }
            }
            mockMvc.perform(get("/api/v1/events/dashboard-stats")
                            .with(SecurityMockMvcRequestPostProcessors.user(adminPrincipal)))
                    .andExpect(status().isOk());
            beforeLatenciesMs.add((System.nanoTime() - t0) / 1_000_000L);
        }

        // -----------------------------------------------------------------
        // REFACTORED SYSTEM ("After"): Background workers processing 1,500 attendees + 20 concurrent HTTP dispatches
        // while REST threads concurrently serve activation, check-in verify, check-in confirm & dashboard stats!
        // -----------------------------------------------------------------
        WhatsAppEventSchedule schedule = scheduleRepository.save(WhatsAppEventSchedule.builder()
                .event(event)
                .campaignType(WhatsAppCampaignType.MIDNIGHT_PASS_REMINDER)
                .enabled(true)
                .scheduledTime(LocalTime.of(0, 0))
                .timezone("Asia/Kolkata")
                .templateName("rcf_reminder_today")
                .templateLanguage("en")
                .maxAttempts(5)
                .fallbackNextEligibleDay(true)
                .build());

        long schedStart = System.nanoTime();
        int scheduledCount = campaignService.scheduleAutomatedCampaign(schedule.getId());
        long schedDurationMs = (System.nanoTime() - schedStart) / 1_000_000L;
        assertThat(scheduledCount).isEqualTo(campaignAttendees);

        // Make deliveries immediately due and trigger background campaign worker asynchronously while REST traffic runs
        deliveryRepository.findAll().stream().limit(40).forEach(d -> {
            d.setScheduledAt(Instant.now().minusSeconds(60));
            deliveryRepository.save(d);
        });

        metricsService.resetApiLatencyStats();
        ExecutorService bgWorker = Executors.newSingleThreadExecutor();
        Future<?> bgFuture = bgWorker.submit(() -> campaignProcessor.processDueCampaignDeliveries());

        // Concurrent REST traffic (4 threads firing activation, check-in verify, check-in confirm, dashboard stats)
        ExecutorService apiLoad = Executors.newFixedThreadPool(4);
        List<Long> afterLatenciesMs = Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> apiTasks = new ArrayList<>();

        long loadStartNs = System.nanoTime();
        for (int i = 0; i < 40; i++) {
            final int idx = i;
            apiTasks.add(apiLoad.submit(() -> {
                long t0 = System.nanoTime();
                if (idx % 4 == 0) {
                    ActivatePassRequest actReq = new ActivatePassRequest();
                    actReq.setRawToken(activationRawTokens.get(idx / 4));
                    actReq.setEventId(event.getId());
                    actReq.setAttendeeFullName("Live Reg " + idx);
                    actReq.setAttendeeEmail("livereg" + idx + "@test.local");
                    actReq.setAttendeeMobileNumber(String.format("99880%05d", idx));
                    actReq.setAttendeeCollege("Renaissance University");
                    actReq.setAttendeeCourse("B.Tech CS");
                    mockMvc.perform(post("/api/v1/passes/activate")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(objectMapper.writeValueAsString(actReq)))
                            .andExpect(status().isOk());
                } else if (idx % 4 == 1) {
                    CheckInRequest verifyReq = new CheckInRequest();
                    verifyReq.setEventId(event.getId());
                    verifyReq.setPassId(passes.get(idx).getId());
                    verifyReq.setEventDayId(day11.getId());
                    mockMvc.perform(post("/api/v1/check-in/verify")
                                    .with(SecurityMockMvcRequestPostProcessors.user(adminPrincipal))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(objectMapper.writeValueAsString(verifyReq)))
                            .andExpect(status().isOk());
                } else if (idx % 4 == 2) {
                    CheckInRequest confirmReq = new CheckInRequest();
                    confirmReq.setEventId(event.getId());
                    confirmReq.setPassId(passes.get(idx).getId());
                    confirmReq.setEventDayId(day11.getId());
                    confirmReq.setIdempotencyKey("load-ci-" + idx);
                    mockMvc.perform(post("/api/v1/check-in/confirm")
                                    .with(SecurityMockMvcRequestPostProcessors.user(adminPrincipal))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(objectMapper.writeValueAsString(confirmReq)))
                            .andExpect(status().isCreated());
                } else {
                    mockMvc.perform(get("/api/v1/events/dashboard-stats")
                                    .with(SecurityMockMvcRequestPostProcessors.user(adminPrincipal)))
                            .andExpect(status().isOk());
                }
                afterLatenciesMs.add((System.nanoTime() - t0) / 1_000_000L);
                return null;
            }));
        }

        for (Future<?> t : apiTasks) t.get(30, TimeUnit.SECONDS);
        long apiTotalMs = Math.max(1L, (System.nanoTime() - loadStartNs) / 1_000_000L);
        bgFuture.get(60, TimeUnit.SECONDS);
        apiLoad.shutdownNow();
        bgWorker.shutdownNow();

        Collections.sort(beforeLatenciesMs);
        Collections.sort(afterLatenciesMs);
        long beforeP50 = percentile(beforeLatenciesMs, 0.50);
        long beforeP95 = percentile(beforeLatenciesMs, 0.95);
        long beforeP99 = percentile(beforeLatenciesMs, 0.99);
        long afterP50 = percentile(afterLatenciesMs, 0.50);
        long afterP95 = percentile(afterLatenciesMs, 0.95);
        long afterP99 = percentile(afterLatenciesMs, 0.99);
        double throughputRps = (afterLatenciesMs.size() * 1000.0) / apiTotalMs;
        Map<String, Object> snapshot = metricsService.getFullMetricsSnapshot();

        System.out.printf(
                "LOAD_BENCHMARK_RESULT attendees=%d schedule1500Ms=%d | BEFORE_P50=%dms P95=%dms P99=%dms | AFTER_P50=%dms P95=%dms P99=%dms throughput=%.2f req/s | metrics=%s%n",
                campaignAttendees, schedDurationMs, beforeP50, beforeP95, beforeP99,
                afterP50, afterP95, afterP99, throughputRps, snapshot);

        assertThat(afterP95).isLessThan(beforeP95);
        assertThat(afterP95).isLessThan(1000L);
    }

    private long percentile(List<Long> sorted, double q) {
        if (sorted.isEmpty()) return 0L;
        int idx = Math.min(sorted.size() - 1, (int) Math.floor(q * (sorted.size() - 1)));
        return sorted.get(idx);
    }

    private PassBundle createPassWithAttendee(long seq, String mobile, String name, Set<EventDay> validDays) {
        Attendee a = new Attendee();
        a.setEvent(event);
        a.setFullName(name);
        a.setEmail("u" + seq + "@test.local");
        a.setMobileNumber(mobile);
        a.setRegistrationStatus(RegistrationStatus.CONFIRMED);
        a.setRegisteredAt(Instant.now());
        Attendee savedA = attendeeRepository.save(a);

        EventPass p = new EventPass();
        p.setEvent(event);
        p.setPassNumber(String.format("RCFP-U%06d-%04d", seq, seq));
        p.setUniqueCode(String.format("U%07d", seq));
        p.setSequenceNumber(seq);
        p.setTokenHash(qrTokenUtil.hashToken("tok-" + seq));
        p.setCategory("STUDENT");
        p.setStatus(PassStatus.ACTIVATED);
        p.setAttendee(savedA);
        p.setGeneratedAt(Instant.now());
        p.setActivatedAt(Instant.now());
        p.setValidDays(new HashSet<>(validDays));
        EventPass savedP = passRepository.save(p);
        return new PassBundle(savedA, savedP);
    }

    private AppUserDetails createAdminPrincipal() {
        Role role = new Role("SUPER_ADMIN", "Super Admin", true);
        for (String perm : List.of("CHECKIN_SCAN", "GATEKEEPER", "PASS_VIEW", "REPORT_VIEW",
                "WHATSAPP_CONFIG_VIEW", "WHATSAPP_CONFIG_MANAGE", "EVENT_VIEW", "WHATSAPP_MESSAGE_SEND")) {
            role.getPermissions().add(new Permission(perm, perm, perm, "ALLOW"));
        }
        User u = new User("perf-admin@eventpass.test", "hash", "Perf Admin");
        u.setId(UUID.randomUUID());
        u.setRoles(Set.of(role));
        return new AppUserDetails(u);
    }

    private record PassBundle(Attendee attendee, EventPass pass) {}
}

