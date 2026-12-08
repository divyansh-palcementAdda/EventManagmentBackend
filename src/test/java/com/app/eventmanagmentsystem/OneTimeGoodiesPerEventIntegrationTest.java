package com.app.eventmanagmentsystem;

import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.*;
import com.app.eventmanagmentsystem.payload.checkin.*;
import com.app.eventmanagmentsystem.payload.pass.ActivatePassRequest;
import com.app.eventmanagmentsystem.payload.pass.GeneratePassRequest;
import com.app.eventmanagmentsystem.payload.pass.PassResponse;
import com.app.eventmanagmentsystem.repository.*;
import com.app.eventmanagmentsystem.security.AppUserDetails;
import com.app.eventmanagmentsystem.service.impl.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
public class OneTimeGoodiesPerEventIntegrationTest {

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private EventDayRepository eventDayRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RoleRepository roleRepository;

    @Autowired
    private PermissionRepository permissionRepository;

    @Autowired
    private EventGatekeeperRepository gatekeeperRepository;

    @Autowired
    private PassGenerationService passGenerationService;

    @Autowired
    private PassActivationService passActivationService;

    @Autowired
    private CheckInService checkInService;

    @Autowired
    private CheckInManifestService manifestService;

    @Autowired
    private CheckInRepository checkInRepository;

    @Autowired
    private EventPassRepository passRepository;

    @Autowired
    private EventGoodiesRepository eventGoodiesRepository;

    @Autowired
    private EmailOutboxRepository emailOutboxRepository;

    @Autowired
    private WhatsAppOutboxRepository whatsAppOutboxRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    private User gatekeeperUser;
    private AppUserDetails gatekeeperDetails;
    private int seriesCounter = 1;

    @BeforeEach
    void setUp() {
        transactionTemplate.executeWithoutResult(status -> {
            Permission scanPerm = ensurePerm("CHECKIN_SCAN", "CHECKIN", "SCAN");
            Permission passGenPerm = ensurePerm("PASS_GENERATE", "PASS", "GENERATE");
            Permission passViewPerm = ensurePerm("PASS_VIEW", "PASS", "VIEW");

            Role gkRole = roleRepository.findByName("GOODIES_EVENT_GK")
                    .orElseGet(() -> roleRepository.save(new Role("GOODIES_EVENT_GK", "Goodies Event GK", true)));
            gkRole.setPermissions(new HashSet<>(Set.of(scanPerm, passGenPerm, passViewPerm)));
            roleRepository.saveAndFlush(gkRole);

            gatekeeperUser = userRepository.findByEmail("event_goodies_gk@eventpass.test").orElseGet(() -> {
                User u = new User();
                u.setEmail("event_goodies_gk@eventpass.test");
                u.setPasswordHash("pw");
                u.setFullName("Multi-Day Gatekeeper");
                u.setRoles(Set.of(gkRole));
                return userRepository.saveAndFlush(u);
            });

            gatekeeperDetails = new AppUserDetails(userRepository.findById(gatekeeperUser.getId()).orElseThrow());
        });
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        emailOutboxRepository.deleteAll();
        whatsAppOutboxRepository.deleteAll();
    }

    private Permission ensurePerm(String name, String resource, String action) {
        return permissionRepository.findByName(name)
                .orElseGet(() -> permissionRepository.save(new Permission(name, name, resource, action)));
    }

    private void authenticateAs(AppUserDetails ud) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(ud, null, ud.getAuthorities()));
    }

    private Event createMultiDayEvent() {
        String code = "GDY" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        Event ev = new Event();
        ev.setName("RCF Multi-Day Goodies Event");
        ev.setEventCode(code);
        ev.setPassSeriesCode("G" + seriesCounter++);
        ev.setStatus(EventStatus.ACTIVE);
        ev.setActivationPolicy(ActivationPolicy.SELF_SERVICE);
        ev.setCheckInPolicy(CheckInPolicy.SINGLE_ENTRY);
        ev.setTimezone("Asia/Kolkata");
        ev = eventRepository.saveAndFlush(ev);

        eventDayRepository.saveAndFlush(new EventDay(ev, 1, LocalDate.of(2026, 12, 12), "Day 1"));
        eventDayRepository.saveAndFlush(new EventDay(ev, 2, LocalDate.of(2026, 12, 13), "Day 2"));

        EventGatekeeper gk = new EventGatekeeper();
        gk.setEvent(ev);
        gk.setUser(gatekeeperUser);
        gk.setAssignedAt(Instant.now());
        gk.setActive(true);
        gatekeeperRepository.saveAndFlush(gk);

        return ev;
    }

    private PassResponse createAndActivatePass(Event event, String fullName, String email, String mobile) {
        authenticateAs(gatekeeperDetails);
        GeneratePassRequest genReq = new GeneratePassRequest();
        genReq.setEventId(event.getId());
        genReq.setBatchSize(1);
        PassResponse pass = passGenerationService.generatePasses(genReq).get(0);

        ActivatePassRequest actReq = new ActivatePassRequest();
        actReq.setEventId(event.getId());
        actReq.setRawToken(pass.getRawToken());
        actReq.setAttendeeFullName(fullName);
        actReq.setAttendeeEmail(email);
        actReq.setAttendeeMobileNumber(mobile);
        actReq.setAttendeeCollege("Renaissance University");
        actReq.setAttendeeCourse("Computer Science");
        passActivationService.activatePass(actReq);
        return pass;
    }

    @Test
    @DisplayName("1. Day 1 goodies -> Day 2 check-in succeeds without blocking, forces goodiesProvided=false, reports unique stats")
    void testOneTimeGoodiesAcrossMultipleDaysNonBlocking() {
        Event event = createMultiDayEvent();
        List<EventDay> days = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());
        PassResponse pass = createAndActivatePass(event, "Ananya Patel", "ananya@rcf.test", "9822200001");

        // Day 1: Check-in WITH goodies
        CheckInRequest day1Req = new CheckInRequest();
        day1Req.setEventId(event.getId());
        day1Req.setRawToken(pass.getRawToken());
        day1Req.setEventDayId(days.get(0).getId());
        day1Req.setGoodiesProvided(true);
        day1Req.setIdempotencyKey("gdy-d1-" + UUID.randomUUID());

        CheckInResponse day1Res = checkInService.confirmCheckInWithConcurrencyRetry(day1Req);
        assertThat(day1Res.isGoodiesProvided()).isTrue();
        assertThat(day1Res.isGoodiesAlreadyProvided()).isFalse();

        // Day 2 verification MUST show eligibleForCheckIn=true AND goodiesAlreadyProvided=true
        CheckInRequest day2Verify = new CheckInRequest();
        day2Verify.setEventId(event.getId());
        day2Verify.setRawToken(pass.getRawToken());
        day2Verify.setEventDayId(days.get(1).getId());

        CheckInVerificationResponse verifyRes = checkInService.verifyPass(day2Verify);
        assertThat(verifyRes.isEligibleForCheckIn()).isTrue();
        assertThat(verifyRes.getGoodiesAlreadyProvided()).isTrue();
        assertThat(verifyRes.getGoodiesProvided()).isFalse();
        assertThat(verifyRes.getGoodiesProvidedAt()).isNotNull();
        assertThat(verifyRes.getGoodiesProvidedByName()).isEqualTo("Multi-Day Gatekeeper");

        // Day 2 check-in attempts tampered goodiesProvided=true -> MUST NOT block check-in, MUST keep goodiesProvided=false
        CheckInRequest day2Req = new CheckInRequest();
        day2Req.setEventId(event.getId());
        day2Req.setRawToken(pass.getRawToken());
        day2Req.setEventDayId(days.get(1).getId());
        day2Req.setGoodiesProvided(true);
        day2Req.setIdempotencyKey("gdy-d2-" + UUID.randomUUID());

        CheckInResponse day2Res = checkInService.confirmCheckInWithConcurrencyRetry(day2Req);
        assertThat(day2Res.getStatus()).isEqualTo("CHECKED_IN");
        assertThat(day2Res.isGoodiesProvided()).isFalse();
        assertThat(day2Res.isGoodiesAlreadyProvided()).isTrue();
        assertThat(day2Res.getGoodiesProvidedAt()).isNotNull();
        assertThat(day2Res.getGoodiesProvidedByName()).isEqualTo("Multi-Day Gatekeeper");
        assertThat(day2Res.getMessage()).contains("already provided");

        // Stats and Goodies Report MUST deduplicate to 1 unique attendee with goodies despite 2 day check-ins
        CheckInStatsResponse stats = checkInService.getCheckInStats(event.getId(), null);
        assertThat(stats.getTotalCheckedIn()).isEqualTo(2);
        assertThat(stats.getTotalUniqueAttendeesCheckedIn()).isEqualTo(1);
        assertThat(stats.getUniqueAttendeesWithGoodies()).isEqualTo(1);
        assertThat(stats.getUniqueAttendeesWithoutGoodies()).isEqualTo(0);
        assertThat(stats.getGoodiesProvided()).isEqualTo(1);

        EventGoodiesReportResponse report = checkInService.getEventGoodiesReport(event.getId());
        assertThat(report.getTotalCheckInsAcrossDays()).isEqualTo(2);
        assertThat(report.getUniqueAttendeesWithGoodies()).isEqualTo(1);
        assertThat(report.getIssuances()).hasSize(1);
        assertThat(report.getIssuances().get(0).getAttendeeName()).isEqualTo("Ananya Patel");
    }

    @Test
    @DisplayName("2. Offline manifest exposes goodiesAlreadyProvidedForAttendee and offline sync enforces 1-time goodies")
    void testManifestAndOfflineSyncOneTimeGoodies() {
        Event event = createMultiDayEvent();
        List<EventDay> days = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());

        PassResponse pass = createAndActivatePass(event, "Devansh Joshi", "devansh@rcf.test", "9822200002");

        // Day 1 receives goodies
        CheckInRequest r1 = new CheckInRequest();
        r1.setEventId(event.getId());
        r1.setRawToken(pass.getRawToken());
        r1.setEventDayId(days.get(0).getId());
        r1.setGoodiesProvided(true);
        r1.setIdempotencyKey("multi-d1-" + UUID.randomUUID());
        assertThat(checkInService.confirmCheckInWithConcurrencyRetry(r1).isGoodiesProvided()).isTrue();

        // Manifest MUST mark goodiesAlreadyProvidedForAttendee = true
        CheckInManifestResponse manifest = manifestService.getEventManifest(event.getId(), null, 0, 100);
        CheckInManifestResponse.ManifestPassItem manifestPass = manifest.getPasses().stream()
                .filter(p -> p.getPassId().equals(pass.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(manifestPass.getGoodiesAlreadyProvidedForAttendee()).isTrue();
        assertThat(manifestPass.getAttendeeGoodiesProvidedAt()).isNotNull();
        assertThat(manifestPass.getAttendeeGoodiesProvidedByName()).isEqualTo("Multi-Day Gatekeeper");

        // Offline Day 2 sync attempting goodiesProvided=true -> sync SUCCEEDS, goodiesProvided forced false
        CheckInRequest offlineDay2 = new CheckInRequest();
        offlineDay2.setEventId(event.getId());
        offlineDay2.setRawToken(pass.getRawToken());
        offlineDay2.setEventDayId(days.get(1).getId());
        offlineDay2.setGoodiesProvided(true);
        offlineDay2.setOperationId("off-sync-" + UUID.randomUUID());
        offlineDay2.setIdempotencyKey(offlineDay2.getOperationId());

        BatchSyncCheckInRequest batchReq = new BatchSyncCheckInRequest();
        batchReq.setEventId(event.getId());
        batchReq.setDeviceId("dev-goodies-test");
        batchReq.setOperations(List.of(offlineDay2));

        BatchSyncCheckInResponse batchRes = checkInService.syncBatch(batchReq);
        assertThat(batchRes.getConfirmedCount()).isEqualTo(1);
        CheckInResponse syncedCheckIn = batchRes.getResults().get(0).getCheckIn();
        assertThat(syncedCheckIn.getStatus()).isEqualTo("CHECKED_IN");
        assertThat(syncedCheckIn.isGoodiesProvided()).isFalse();
        assertThat(syncedCheckIn.isGoodiesAlreadyProvided()).isTrue();
        assertThat(eventGoodiesRepository.countUniqueAttendeesWithGoodiesByEventId(event.getId())).isEqualTo(1L);
    }

    @Test
    @DisplayName("3. Concurrent gatekeeper scans across Day 1 and Day 2 for same attendee strictly allow at most 1 goodies issuance while both check-ins succeed")
    void testConcurrentGoodiesIssuanceEnforcesStrictlyOnePerAttendee() throws Exception {
        Event event = createMultiDayEvent();
        List<EventDay> days = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());

        PassResponse pass = createAndActivatePass(event, "Concurrent User", "conc@rcf.test", "9822200003");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Callable<CheckInResponse> scanTaskA = () -> {
            authenticateAs(gatekeeperDetails);
            ready.countDown();
            start.await(5, TimeUnit.SECONDS);
            CheckInRequest req = new CheckInRequest();
            req.setEventId(event.getId());
            req.setRawToken(pass.getRawToken());
            req.setEventDayId(days.get(0).getId());
            req.setGoodiesProvided(true);
            req.setIdempotencyKey("conc-a-" + UUID.randomUUID());
            return checkInService.confirmCheckInWithConcurrencyRetry(req);
        };

        Callable<CheckInResponse> scanTaskB = () -> {
            authenticateAs(gatekeeperDetails);
            ready.countDown();
            start.await(5, TimeUnit.SECONDS);
            CheckInRequest req = new CheckInRequest();
            req.setEventId(event.getId());
            req.setRawToken(pass.getRawToken());
            req.setEventDayId(days.get(1).getId());
            req.setGoodiesProvided(true);
            req.setIdempotencyKey("conc-b-" + UUID.randomUUID());
            return checkInService.confirmCheckInWithConcurrencyRetry(req);
        };

        Future<CheckInResponse> f1 = pool.submit(scanTaskA);
        Future<CheckInResponse> f2 = pool.submit(scanTaskB);

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();

        CheckInResponse r1 = f1.get(15, TimeUnit.SECONDS);
        CheckInResponse r2 = f2.get(15, TimeUnit.SECONDS);
        pool.shutdownNow();

        // Both check-ins MUST succeed
        assertThat(r1.getStatus()).isEqualTo("CHECKED_IN");
        assertThat(r2.getStatus()).isEqualTo("CHECKED_IN");

        // Strictly ONE of them issued goodies, the other got goodiesProvided=false & goodiesAlreadyProvided=true
        int grantedCount = (r1.isGoodiesProvided() ? 1 : 0) + (r2.isGoodiesProvided() ? 1 : 0);
        int blockedGoodiesCount = (r1.isGoodiesAlreadyProvided() ? 1 : 0) + (r2.isGoodiesAlreadyProvided() ? 1 : 0);
        assertThat(grantedCount).isEqualTo(1);
        assertThat(blockedGoodiesCount).isEqualTo(1);
        assertThat(eventGoodiesRepository.countUniqueAttendeesWithGoodiesByEventId(event.getId())).isEqualTo(1L);
        assertThat(checkInRepository.countByEventId(event.getId())).isEqualTo(2L);
    }
}
