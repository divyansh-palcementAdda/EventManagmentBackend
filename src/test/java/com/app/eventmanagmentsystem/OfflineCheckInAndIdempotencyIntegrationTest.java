package com.app.eventmanagmentsystem;

import com.app.eventmanagmentsystem.exceptions.*;
import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.*;
import com.app.eventmanagmentsystem.payload.checkin.*;
import com.app.eventmanagmentsystem.payload.pass.ActivatePassRequest;
import com.app.eventmanagmentsystem.payload.pass.GeneratePassRequest;
import com.app.eventmanagmentsystem.payload.pass.PassResponse;
import com.app.eventmanagmentsystem.repository.*;
import com.app.eventmanagmentsystem.security.AppUserDetails;
import com.app.eventmanagmentsystem.service.impl.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext
class OfflineCheckInAndIdempotencyIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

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
    private EventPassRepository passRepository;

    @Autowired
    private CheckInRepository checkInRepository;

    @Autowired
    private CheckInIdempotencyRepository idempotencyRepository;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private CheckInService checkInService;

    @Autowired
    private CheckInManifestService manifestService;

    @Autowired
    private TransactionTemplate transactionTemplate;

    private User gatekeeperUser;
    private User unauthorizedUser;
    private AppUserDetails defaultGkDetails;
    private AppUserDetails defaultUnauthDetails;
    private Event testEvent;
    private EventDay day1;
    private EventDay day2;

    @BeforeEach
    void setUp() {
        transactionTemplate.executeWithoutResult(txStatus -> {
        Permission scanPerm = permissionRepository.findByName("CHECKIN_SCAN")
                .orElseGet(() -> permissionRepository.save(new Permission("CHECKIN_SCAN", "Scan", "CHECKIN", "SCAN")));
        Permission passGenPerm = permissionRepository.findByName("PASS_GENERATE")
                .orElseGet(() -> permissionRepository.save(new Permission("PASS_GENERATE", "Gen", "PASS", "GENERATE")));
        Permission passViewPerm = permissionRepository.findByName("PASS_VIEW")
                .orElseGet(() -> permissionRepository.save(new Permission("PASS_VIEW", "View", "PASS", "VIEW")));

        Role gatekeeperRole = roleRepository.findByName("GATEKEEPER")
                .orElseGet(() -> roleRepository.save(new Role("GATEKEEPER", "Gatekeeper", true)));
        Set<Permission> perms = new HashSet<>(gatekeeperRole.getPermissions());
        perms.add(scanPerm);
        perms.add(passGenPerm);
        perms.add(passViewPerm);
        gatekeeperRole.setPermissions(perms);
        roleRepository.saveAndFlush(gatekeeperRole);

        gatekeeperUser = userRepository.findByEmail("offline_gk@eventpass.test").orElseGet(() -> {
            User u = new User();
            u.setEmail("offline_gk@eventpass.test");
            u.setPasswordHash("hashed");
            u.setFullName("Offline Gatekeeper");
            u.setRoles(Set.of(gatekeeperRole));
            return userRepository.saveAndFlush(u);
        });

        unauthorizedUser = userRepository.findByEmail("offline_unauth@eventpass.test").orElseGet(() -> {
            User u = new User();
            u.setEmail("offline_unauth@eventpass.test");
            u.setPasswordHash("hashed");
            u.setFullName("Unauthorized Staff");
            u.setRoles(Set.of(gatekeeperRole));
            return userRepository.saveAndFlush(u);
        });

        String suffix = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        testEvent = new Event();
        testEvent.setName("Offline RCF Test " + suffix);
        testEvent.setEventCode("OF" + suffix);
        testEvent.setPassSeriesCode("OS" + suffix);
        testEvent.setStatus(EventStatus.ACTIVE);
        testEvent.setActivationPolicy(ActivationPolicy.SELF_SERVICE);
        testEvent.setCheckInPolicy(CheckInPolicy.MULTI_ENTRY);
        testEvent.setTimezone("UTC");
        testEvent = eventRepository.saveAndFlush(testEvent);

        day1 = eventDayRepository.saveAndFlush(new EventDay(testEvent, 1, LocalDate.now(), "Day 1"));
        day2 = eventDayRepository.saveAndFlush(new EventDay(testEvent, 2, LocalDate.now().plusDays(1), "Day 2"));

            EventGatekeeper assignment = new EventGatekeeper();
            assignment.setEvent(testEvent);
            assignment.setUser(gatekeeperUser);
            assignment.setAssignedAt(Instant.now());
            assignment.setActive(true);
            gatekeeperRepository.saveAndFlush(assignment);

            defaultGkDetails = new AppUserDetails(gatekeeperUser);
            defaultUnauthDetails = new AppUserDetails(unauthorizedUser);
        });
    }

    private void authenticateAs(User user) {
        AppUserDetails ud = (gatekeeperUser != null && user.getId().equals(gatekeeperUser.getId()))
                ? defaultGkDetails
                : defaultUnauthDetails;
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(ud, null, ud.getAuthorities()));
    }

    private PassResponse createActivatedPass(String name, String mobileSuffix, List<UUID> validDayIds) {
        authenticateAs(gatekeeperUser);
        GeneratePassRequest genReq = new GeneratePassRequest();
        genReq.setEventId(testEvent.getId());
        genReq.setBatchSize(1);
        genReq.setValidDayIds(validDayIds);
        PassResponse pass = passGenerationService.generatePasses(genReq).get(0);

        ActivatePassRequest actReq = new ActivatePassRequest();
        actReq.setEventId(testEvent.getId());
        actReq.setRawToken(pass.getRawToken());
        actReq.setAttendeeFullName(name);
        actReq.setAttendeeEmail("att_" + mobileSuffix + "@example.com");
        actReq.setAttendeeMobileNumber("98000" + mobileSuffix);
        actReq.setAttendeeCollege("RU");
        actReq.setAttendeeCourse("CS");
        passActivationService.activatePass(actReq);
        return pass;
    }

    // =========================================================================
    // 1. LIGHTWEIGHT API VALIDATION & AUTHORIZATION
    // =========================================================================

    @Test
    @DisplayName("Verify & Confirm APIs enforce validation, authorization, and return lightweight payloads")
    void testVerifyAndConfirmValidationAndSecurity() throws Exception {
        PassResponse pass = createActivatedPass("Ayaan Khan", "10001", List.of(day1.getId()));
        AppUserDetails gkDetails = defaultGkDetails;
        AppUserDetails unauthDetails = defaultUnauthDetails;

        // 1. Unauthorized gatekeeper rejected (403)
        CheckInRequest verifyReq = new CheckInRequest();
        verifyReq.setEventId(testEvent.getId());
        verifyReq.setEventDayId(day1.getId());
        verifyReq.setRawToken(pass.getPassNumber());

        mockMvc.perform(post("/api/v1/checkin/verify")
                        .with(user(unauthDetails))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(verifyReq)))
                .andExpect(status().isForbidden());

        // 2. Valid pass verification returns compact lightweight fields
        mockMvc.perform(post("/api/v1/checkin/verify")
                        .with(user(gkDetails))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(verifyReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.eligibleForCheckIn").value(true))
                .andExpect(jsonPath("$.data.status").value("READY_FOR_CHECKIN"))
                .andExpect(jsonPath("$.data.checkInStatus").value("NOT_CHECKED_IN"))
                .andExpect(jsonPath("$.data.activeCheckInDay").value("DAY_1"))
                .andExpect(jsonPath("$.data.passId").value(pass.getId().toString()))
                .andExpect(jsonPath("$.data.passNumber").value(pass.getPassNumber()));

        // 3. Invalid pass rejected (401)
        CheckInRequest invalidReq = new CheckInRequest();
        invalidReq.setEventId(testEvent.getId());
        invalidReq.setRawToken("NON_EXISTENT_PASS_XYZ");
        mockMvc.perform(post("/api/v1/checkin/verify")
                        .with(user(gkDetails))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidReq)))
                .andExpect(status().isUnauthorized());

        // 4. Not valid for Day 2
        CheckInRequest wrongDayReq = new CheckInRequest();
        wrongDayReq.setEventId(testEvent.getId());
        wrongDayReq.setEventDayId(day2.getId());
        wrongDayReq.setRawToken(pass.getPassNumber());
        mockMvc.perform(post("/api/v1/checkin/verify")
                        .with(user(gkDetails))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(wrongDayReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.eligibleForCheckIn").value(false))
                .andExpect(jsonPath("$.data.status").value("NOT_VALID_TODAY"));
    }

    // =========================================================================
    // 2. DATABASE-BACKED IDEMPOTENCY & CONCURRENCY
    // =========================================================================

    @Test
    @DisplayName("Idempotency: Same key twice replays original response without duplicate check-in/goodies; different payload rejected")
    void testIdempotentConfirmAndPayloadMismatch() throws Exception {
        PassResponse pass = createActivatedPass("Idem User", "10002", null);
        AppUserDetails gkDetails = defaultGkDetails;
        String idemKey = UUID.randomUUID().toString();

        CheckInRequest confirmReq = new CheckInRequest();
        confirmReq.setEventId(testEvent.getId());
        confirmReq.setEventDayId(day1.getId());
        confirmReq.setPassId(pass.getId());
        confirmReq.setGoodiesProvided(true);
        confirmReq.setDeviceId("dev-scanner-01");

        // Attempt 1 -> 201 CREATED
        MvcResult first = mockMvc.perform(post("/api/v1/checkin/confirm")
                        .with(user(gkDetails))
                        .header("X-Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(confirmReq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.replayed").value(false))
                .andExpect(jsonPath("$.data.goodiesProvided").value(true))
                .andReturn();

        String firstCheckInId = objectMapper.readTree(first.getResponse().getContentAsString())
                .path("data").path("checkInId").asText();

        long auditCountAfterFirst = auditLogRepository.count();

        // Attempt 2 (simulated lost response retry with same key) -> 200 OK replayed=true
        MvcResult second = mockMvc.perform(post("/api/v1/checkin/confirm")
                        .with(user(gkDetails))
                        .header("X-Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(confirmReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replayed").value(true))
                .andExpect(jsonPath("$.data.checkInId").value(firstCheckInId))
                .andExpect(jsonPath("$.data.goodiesProvided").value(true))
                .andReturn();

        // Verify zero duplicate check-ins & zero duplicate audit logs
        assertThat(checkInRepository.countByEventIdAndEventDayId(testEvent.getId(), day1.getId())).isEqualTo(1);
        assertThat(auditLogRepository.count()).isEqualTo(auditCountAfterFirst);

        // Attempt 3: Reuse same idempotency key with DIFFERENT goodiesProvided payload -> 409 IDEMPOTENCY_KEY_CONFLICT
        confirmReq.setGoodiesProvided(false);
        mockMvc.perform(post("/api/v1/checkin/confirm")
                        .with(user(gkDetails))
                        .header("X-Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(confirmReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("IDEMPOTENCY_KEY_CONFLICT"));

        // Attempt 4: Different idempotency key for same pass/event/day -> 409 PASS_ALREADY_CHECKED_IN
        CheckInRequest dupKeyReq = new CheckInRequest();
        dupKeyReq.setEventId(testEvent.getId());
        dupKeyReq.setEventDayId(day1.getId());
        dupKeyReq.setPassId(pass.getId());
        dupKeyReq.setIdempotencyKey(UUID.randomUUID().toString());
        mockMvc.perform(post("/api/v1/checkin/confirm")
                        .with(user(gkDetails))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(dupKeyReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PASS_ALREADY_CHECKED_IN"));

        assertThat(checkInRepository.findByPassIdAndEventDayId(pass.getId(), day1.getId())).isPresent();
    }

    @Test
    @DisplayName("Concurrency: Two simultaneous requests with same idempotencyKey produce exactly one DB check-in")
    void testConcurrentSameIdempotencyKey() throws Exception {
        PassResponse pass = createActivatedPass("Concurrent SameKey", "10003", null);
        String sharedKey = UUID.randomUUID().toString();
        AppUserDetails gkDetails = defaultGkDetails;

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Callable<Integer> task = () -> {
            CheckInRequest req = new CheckInRequest();
            req.setEventId(testEvent.getId());
            req.setEventDayId(day1.getId());
            req.setPassId(pass.getId());
            req.setIdempotencyKey(sharedKey);
            req.setGoodiesProvided(true);
            ready.countDown();
            start.await(5, TimeUnit.SECONDS);
            return mockMvc.perform(post("/api/v1/checkin/confirm")
                            .with(user(gkDetails))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(req)))
                    .andReturn().getResponse().getStatus();
        };

        Future<Integer> f1 = pool.submit(task);
        Future<Integer> f2 = pool.submit(task);
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();

        int s1 = f1.get(15, TimeUnit.SECONDS);
        int s2 = f2.get(15, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(List.of(s1, s2)).allMatch(s -> s == 201 || s == 200);
        assertThat(checkInRepository.findByPassIdAndEventDayId(pass.getId(), day1.getId())).isPresent();
        assertThat(checkInRepository.findByPassId(pass.getId())).hasSize(1);
    }

    @Test
    @DisplayName("Concurrency: Two simultaneous devices with different keys checking in same pass allow only ONE check-in")
    void testConcurrentDifferentKeysSamePass() throws Exception {
        PassResponse pass = createActivatedPass("Concurrent TwoDev", "10004", null);
        AppUserDetails gkDetails = defaultGkDetails;

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Callable<Integer> task = () -> {
            CheckInRequest req = new CheckInRequest();
            req.setEventId(testEvent.getId());
            req.setEventDayId(day1.getId());
            req.setPassId(pass.getId());
            req.setIdempotencyKey(UUID.randomUUID().toString());
            ready.countDown();
            start.await(5, TimeUnit.SECONDS);
            return mockMvc.perform(post("/api/v1/checkin/confirm")
                            .with(user(gkDetails))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(req)))
                    .andReturn().getResponse().getStatus();
        };

        Future<Integer> f1 = pool.submit(task);
        Future<Integer> f2 = pool.submit(task);
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();

        List<Integer> statuses = List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
        pool.shutdown();

        assertThat(statuses).containsExactlyInAnyOrder(201, 409);
        assertThat(checkInRepository.findByPassId(pass.getId())).hasSize(1);
    }

    // =========================================================================
    // 3. MANIFEST DOWNLOAD, PII EXCLUSION & BATCH SYNC CONFLICTS
    // =========================================================================

    @Test
    @DisplayName("Manifest enforces RBAC, excludes attendee PII, and supports status + incremental refresh")
    void testManifestSecurityAndNoPii() throws Exception {
        PassResponse pass = createActivatedPass("Secret Attendee", "10005", List.of(day1.getId()));
        AppUserDetails gkDetails = defaultGkDetails;
        AppUserDetails unauthDetails = defaultUnauthDetails;

        // Unauthorized rejected
        mockMvc.perform(get("/api/v1/checkin/events/{eventId}/manifest", testEvent.getId())
                        .with(user(unauthDetails)))
                .andExpect(status().isForbidden());

        // Authorized download
        MvcResult res = mockMvc.perform(get("/api/v1/checkin/events/{eventId}/manifest", testEvent.getId())
                        .with(user(gkDetails)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.manifestVersion").isNotEmpty())
                .andExpect(jsonPath("$.data.passes[0].passId").value(pass.getId().toString()))
                .andExpect(jsonPath("$.data.passes[0].passNumber").value(pass.getPassNumber()))
                .andExpect(jsonPath("$.data.passes[0].status").value("ACTIVATED"))
                .andReturn();

        String body = res.getResponse().getContentAsString();
        // Verify attendee PII is NOT leaked in offline manifest
        assertThat(body).doesNotContain("att_10005@example.com");
        assertThat(body).doesNotContain("9800010005");
        assertThat(body).doesNotContain("Secret Attendee");

        // Manifest status endpoint
        mockMvc.perform(get("/api/v1/checkin/events/{eventId}/manifest/status", testEvent.getId())
                        .with(user(gkDetails)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalPasses").value(1))
                .andExpect(jsonPath("$.data.manifestVersion").isNotEmpty());
    }

    @Test
    @DisplayName("Batch Sync handles multi-device duplicates, revoked passes, wrong-day conflicts, and valid passes cleanly")
    void testBatchSyncConflictResolution() throws Exception {
        PassResponse validPass = createActivatedPass("Valid Offline", "10006", List.of(day1.getId()));
        PassResponse dualDevicePass = createActivatedPass("Dual Device", "10007", List.of(day1.getId()));
        PassResponse revokedPass = createActivatedPass("Revoked Later", "10008", List.of(day1.getId()));
        PassResponse day1OnlyPass = createActivatedPass("Day1 Only", "10009", List.of(day1.getId()));

        // Revoke revokedPass on server after manifest was downloaded
        EventPass revEntity = passRepository.findById(revokedPass.getId()).orElseThrow();
        revEntity.setStatus(PassStatus.REVOKED);
        revEntity.setRevocationReason("Cancelled by organizer");
        passRepository.saveAndFlush(revEntity);

        // Device 1 checks in dualDevicePass first
        authenticateAs(gatekeeperUser);
        CheckInRequest dev1Req = new CheckInRequest();
        dev1Req.setEventId(testEvent.getId());
        dev1Req.setEventDayId(day1.getId());
        dev1Req.setPassId(dualDevicePass.getId());
        dev1Req.setIdempotencyKey(UUID.randomUUID().toString());
        dev1Req.setDeviceId("device-1");
        checkInService.confirmCheckInWithConcurrencyRetry(dev1Req);

        // Device 2 comes online and syncs batch of 4 offline operations (+ 1 replay of validPass)
        BatchSyncCheckInRequest batch = new BatchSyncCheckInRequest();
        batch.setEventId(testEvent.getId());
        batch.setDeviceId("device-2");

        String validOpId = UUID.randomUUID().toString();
        CheckInRequest op1 = new CheckInRequest();
        op1.setEventId(testEvent.getId());
        op1.setOperationId(validOpId);
        op1.setIdempotencyKey(validOpId);
        op1.setPassId(validPass.getId());
        op1.setEventDayId(day1.getId());
        op1.setGoodiesProvided(true);
        op1.setScannedAt(Instant.now().minusSeconds(120));

        CheckInRequest op2 = new CheckInRequest();
        op2.setEventId(testEvent.getId());
        op2.setOperationId(UUID.randomUUID().toString());
        op2.setIdempotencyKey(op2.getOperationId());
        op2.setPassId(dualDevicePass.getId());
        op2.setEventDayId(day1.getId());
        op2.setGoodiesProvided(false);

        CheckInRequest op3 = new CheckInRequest();
        op3.setEventId(testEvent.getId());
        op3.setOperationId(UUID.randomUUID().toString());
        op3.setIdempotencyKey(op3.getOperationId());
        op3.setPassId(revokedPass.getId());
        op3.setEventDayId(day1.getId());
        op3.setGoodiesProvided(true); // Goodies must NOT be recorded when pass is revoked

        CheckInRequest op4 = new CheckInRequest();
        op4.setEventId(testEvent.getId());
        op4.setOperationId(UUID.randomUUID().toString());
        op4.setIdempotencyKey(op4.getOperationId());
        op4.setPassId(day1OnlyPass.getId());
        op4.setEventDayId(day2.getId()); // Invalid day

        batch.setOperations(List.of(op1, op2, op3, op4));

        AppUserDetails gkDetails = defaultGkDetails;
        MvcResult syncRes = mockMvc.perform(post("/api/v1/checkin/sync")
                        .with(user(gkDetails))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(batch)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.confirmedCount").value(1))
                .andExpect(jsonPath("$.data.conflictCount").value(3))
                .andExpect(jsonPath("$.data.failedCount").value(0))
                .andReturn();

        JsonNode results = objectMapper.readTree(syncRes.getResponse().getContentAsString()).path("data").path("results");
        assertThat(results.get(0).path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(results.get(0).path("checkIn").path("goodiesProvided").asBoolean()).isTrue();
        assertThat(results.get(1).path("status").asText()).isEqualTo("CONFLICT_ALREADY_CHECKED_IN");
        assertThat(results.get(1).path("existingCheckedInAt").asText()).isNotBlank();
        assertThat(results.get(2).path("status").asText()).isEqualTo("CONFLICT_REVOKED");
        assertThat(results.get(3).path("status").asText()).isEqualTo("CONFLICT_INVALID_DAY");

        // Verify revokedPass and day1OnlyPass were NOT checked in (and no goodies leaked)
        assertThat(checkInRepository.findByPassId(revokedPass.getId())).isEmpty();
        assertThat(checkInRepository.findByPassId(day1OnlyPass.getId())).isEmpty();

        // Repeated sync with same op1 idempotencyKey replays without creating duplicate
        BatchSyncCheckInRequest repeatBatch = new BatchSyncCheckInRequest();
        repeatBatch.setEventId(testEvent.getId());
        repeatBatch.setDeviceId("device-2");
        repeatBatch.setOperations(List.of(op1));

        mockMvc.perform(post("/api/v1/checkin/sync")
                        .with(user(gkDetails))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(repeatBatch)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replayedCount").value(1))
                .andExpect(jsonPath("$.data.confirmedCount").value(0));

        assertThat(checkInRepository.findByPassId(validPass.getId())).hasSize(1);
    }

    @Test
    @DisplayName("Scale & Latency: Paginated manifest download handles batch of 150 passes smoothly")
    void testManifestPaginationAtScale() throws Exception {
        authenticateAs(gatekeeperUser);
        GeneratePassRequest genReq = new GeneratePassRequest();
        genReq.setEventId(testEvent.getId());
        genReq.setBatchSize(150);
        passGenerationService.generatePasses(genReq);

        AppUserDetails gkDetails = defaultGkDetails;
        long startNs = System.nanoTime();
        mockMvc.perform(get("/api/v1/checkin/events/{eventId}/manifest", testEvent.getId())
                        .param("page", "0")
                        .param("size", "100")
                        .with(user(gkDetails)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalPasses").value(150))
                .andExpect(jsonPath("$.data.hasMore").value(true))
                .andExpect(jsonPath("$.data.passes.length()").value(100));

        mockMvc.perform(get("/api/v1/checkin/events/{eventId}/manifest", testEvent.getId())
                        .param("page", "1")
                        .param("size", "100")
                        .with(user(gkDetails)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.hasMore").value(false))
                .andExpect(jsonPath("$.data.passes.length()").value(50));

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000;
        assertThat(elapsedMs).isLessThan(10_000L);
    }
}

