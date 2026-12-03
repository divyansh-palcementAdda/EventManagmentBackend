package com.app.eventmanagmentsystem;

import com.app.eventmanagmentsystem.exceptions.InvalidRequestException;
import com.app.eventmanagmentsystem.model.Attendee;
import com.app.eventmanagmentsystem.model.Event;
import com.app.eventmanagmentsystem.model.EventDay;
import com.app.eventmanagmentsystem.model.EventPass;
import com.app.eventmanagmentsystem.model.enums.ActivationPolicy;
import com.app.eventmanagmentsystem.model.enums.CheckInPolicy;
import com.app.eventmanagmentsystem.model.enums.EventStatus;
import com.app.eventmanagmentsystem.model.enums.PassStatus;
import com.app.eventmanagmentsystem.payload.pass.*;
import com.app.eventmanagmentsystem.repository.AttendeeRepository;
import com.app.eventmanagmentsystem.repository.EmailOutboxRepository;
import com.app.eventmanagmentsystem.repository.EventDayRepository;
import com.app.eventmanagmentsystem.repository.EventPassRepository;
import com.app.eventmanagmentsystem.repository.EventRepository;
import com.app.eventmanagmentsystem.service.impl.BulkPassService;
import com.app.eventmanagmentsystem.service.impl.PassGenerationService;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class BulkPassServiceTest {

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private EventPassRepository eventPassRepository;

    @Autowired
    private AttendeeRepository attendeeRepository;

    @Autowired
    private EmailOutboxRepository emailOutboxRepository;

    @Autowired
    private com.app.eventmanagmentsystem.repository.WhatsAppOutboxRepository whatsAppOutboxRepository;

    @Autowired
    private com.app.eventmanagmentsystem.repository.WhatsAppNotificationSettingsRepository whatsAppSettingsRepository;

    @Autowired
    private com.app.eventmanagmentsystem.service.impl.WhatsAppSettingsService whatsAppSettingsService;

    @Autowired
    private BulkPassService bulkPassService;

    @Autowired
    private EventDayRepository eventDayRepository;

    @Autowired
    private PassGenerationService passGenerationService;

    private Event testEvent;
    private List<EventPass> testPasses;

    @BeforeEach
    void setUp() {
        testEvent = new Event();
        testEvent.setName("Tech Conference 2026");
        testEvent.setEventCode("TC26");
        testEvent.setPassSeriesCode("MAIN");
        testEvent.setStatus(EventStatus.ACTIVE);
        testEvent.setStartsAt(Instant.now().plusSeconds(86400));
        testEvent.setEndsAt(Instant.now().plusSeconds(172800));
        testEvent.setMaximumPasses(100);
        testEvent.setCheckInPolicy(CheckInPolicy.SINGLE_ENTRY);
        testEvent.setActivationPolicy(ActivationPolicy.SELF_SERVICE);
        testEvent = eventRepository.save(testEvent);

        testPasses = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            EventPass p = new EventPass();
            p.setEvent(testEvent);
            p.setPassNumber(String.format("TC26-MAIN-%04d", i));
            p.setSequenceNumber((long) i);
            p.setTokenHash("dummyhash" + i + UUID.randomUUID().toString().replace("-", ""));
            p.setStatus(PassStatus.NOT_ACTIVATED);
            p.setGeneratedAt(Instant.now());
            testPasses.add(eventPassRepository.save(p));
        }
    }

    private byte[] createTestExcel(List<String[]> rows) throws IOException {
        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("Attendees");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("Full Name");
            header.createCell(1).setCellValue("Email");
            header.createCell(2).setCellValue("Mobile Number");
            header.createCell(3).setCellValue("Organization");
            header.createCell(4).setCellValue("Designation");

            for (int r = 0; r < rows.size(); r++) {
                Row row = sheet.createRow(r + 1);
                String[] data = rows.get(r);
                for (int c = 0; c < data.length; c++) {
                    row.createCell(c).setCellValue(data[c]);
                }
            }
            workbook.write(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("Sample template generation returns non-empty Excel workbook")
    void testGenerateExcelTemplate() {
        byte[] bytes = bulkPassService.generateExcelTemplate();
        assertThat(bytes).isNotEmpty();
    }

    @Test
    @WithMockUser(authorities = {"PASS_VIEW"})
    @DisplayName("getPassStats calculates live pass counts")
    void testGetPassStats() {
        // Mark one as activated, one as revoked
        testPasses.get(0).setStatus(PassStatus.ACTIVATED);
        eventPassRepository.save(testPasses.get(0));

        testPasses.get(1).setStatus(PassStatus.REVOKED);
        eventPassRepository.save(testPasses.get(1));

        PassStatsResponse stats = bulkPassService.getPassStats(testEvent.getId());
        assertThat(stats.getTotalPasses()).isEqualTo(5);
        assertThat(stats.getActivatedPasses()).isEqualTo(1);
        assertThat(stats.getRevokedPasses()).isEqualTo(1);
        assertThat(stats.getAvailablePasses()).isEqualTo(3);
    }

    @Test
    @WithMockUser(authorities = {"PASS_VIEW"})
    @DisplayName("getPassStats computes dynamic per-day, all day-combination permutations, and category-wise breakdowns")
    void testGetPassStatsDayCombinationsAndCategories() {
        Event multiEvent = new Event();
        multiEvent.setName("Multi-Day Breakdown Fest");
        multiEvent.setEventCode("MD26");
        multiEvent.setPassSeriesCode("S1");
        multiEvent.setStatus(EventStatus.ACTIVE);
        multiEvent.setStartsAt(Instant.now().plusSeconds(86400));
        multiEvent.setEndsAt(Instant.now().plusSeconds(259200));
        multiEvent.setMaximumPasses(200);
        multiEvent.setCheckInPolicy(CheckInPolicy.MULTI_ENTRY);
        multiEvent.setActivationPolicy(ActivationPolicy.SELF_SERVICE);
        multiEvent = eventRepository.save(multiEvent);

        EventDay day1 = eventDayRepository.save(new EventDay(multiEvent, 1, LocalDate.of(2026, 12, 3), "Day 1"));
        EventDay day2 = eventDayRepository.save(new EventDay(multiEvent, 2, LocalDate.of(2026, 12, 4), "Day 2"));

        // Create 10 passes matching user's scaled example:
        // Day 1 Only = 3 (2 STUDENT [1 ACTIVATED, 1 NOT_ACTIVATED], 1 VIP [1 ACTIVATED])
        // Day 2 Only = 5 (3 STUDENT [1 ACTIVATED, 2 NOT_ACTIVATED], 2 VIP [1 ACTIVATED, 1 NOT_ACTIVATED])
        // Both Days = 2 (1 STUDENT [ACTIVATED], 1 VIP [NOT_ACTIVATED with empty validDays defaulting to All Days])
        int seq = 1;
        createDayPass(multiEvent, seq++, "STUDENT", PassStatus.ACTIVATED, Set.of(day1));
        createDayPass(multiEvent, seq++, "STUDENT", PassStatus.NOT_ACTIVATED, Set.of(day1));
        createDayPass(multiEvent, seq++, "VIP", PassStatus.ACTIVATED, Set.of(day1));

        createDayPass(multiEvent, seq++, "STUDENT", PassStatus.ACTIVATED, Set.of(day2));
        createDayPass(multiEvent, seq++, "STUDENT", PassStatus.NOT_ACTIVATED, Set.of(day2));
        createDayPass(multiEvent, seq++, "STUDENT", PassStatus.NOT_ACTIVATED, Set.of(day2));
        createDayPass(multiEvent, seq++, "VIP", PassStatus.ACTIVATED, Set.of(day2));
        createDayPass(multiEvent, seq++, "VIP", PassStatus.NOT_ACTIVATED, Set.of(day2));

        createDayPass(multiEvent, seq++, "STUDENT", PassStatus.ACTIVATED, Set.of(day1, day2));
        createDayPass(multiEvent, seq++, "VIP", PassStatus.NOT_ACTIVATED, Set.of());

        PassStatsResponse stats = bulkPassService.getPassStats(multiEvent.getId());

        assertThat(stats.getTotalPasses()).isEqualTo(10);
        assertThat(stats.getActivatedPasses()).isEqualTo(5);
        assertThat(stats.getAvailablePasses()).isEqualTo(5);

        // Expect 2^2 - 1 = 3 combinations: Day 1 Only, Day 2 Only, Both Days
        assertThat(stats.getDayCombinationStats()).hasSize(3);
        PassStatsResponse.DayCombinationStats d1Only = stats.getDayCombinationStats().get(0);
        PassStatsResponse.DayCombinationStats d2Only = stats.getDayCombinationStats().get(1);
        PassStatsResponse.DayCombinationStats bothDays = stats.getDayCombinationStats().get(2);

        assertThat(d1Only.getLabel()).isEqualTo("Day 1 Only");
        assertThat(d1Only.getDateLabel()).contains("3rd December, 2026");
        assertThat(d1Only.getTotal()).isEqualTo(3);
        assertThat(d1Only.getActivated()).isEqualTo(2);
        assertThat(d1Only.getAvailable()).isEqualTo(1);
        assertThat(d1Only.getCategories()).hasSize(2);

        assertThat(d2Only.getLabel()).isEqualTo("Day 2 Only");
        assertThat(d2Only.getDateLabel()).contains("4th December, 2026");
        assertThat(d2Only.getTotal()).isEqualTo(5);
        assertThat(d2Only.getActivated()).isEqualTo(2);
        assertThat(d2Only.getAvailable()).isEqualTo(3);

        assertThat(bothDays.isAllDays()).isTrue();
        assertThat(bothDays.getDateLabel()).contains("3rd – 4th December, 2026");
        assertThat(bothDays.getTotal()).isEqualTo(2);
        assertThat(bothDays.getActivated()).isEqualTo(1);
        assertThat(bothDays.getAvailable()).isEqualTo(1);

        // Sum invariant across combinations
        long sumTotal = stats.getDayCombinationStats().stream().mapToLong(PassStatsResponse.DayCombinationStats::getTotal).sum();
        long sumActive = stats.getDayCombinationStats().stream().mapToLong(PassStatsResponse.DayCombinationStats::getActivated).sum();
        assertThat(sumTotal).isEqualTo(stats.getTotalPasses());
        assertThat(sumActive).isEqualTo(stats.getActivatedPasses());

        // Per-event-date validity counts (Day 1 = 3+2 = 5, Day 2 = 5+2 = 7)
        assertThat(stats.getDayStats()).hasSize(2);
        assertThat(stats.getDayStats().get(0).getTotal()).isEqualTo(5);
        assertThat(stats.getDayStats().get(0).getActivated()).isEqualTo(3);
        assertThat(stats.getDayStats().get(1).getTotal()).isEqualTo(7);
        assertThat(stats.getDayStats().get(1).getActivated()).isEqualTo(3);

        // Per-category day combinations
        PassStatsResponse.CategoryStats studentCat = stats.getCategoryStats().get("STUDENT");
        assertThat(studentCat.getTotal()).isEqualTo(6);
        assertThat(studentCat.getDayCombinations()).hasSize(3);
        assertThat(studentCat.getDayCombinations().get(0).getTotal()).isEqualTo(2); // Day 1 Only
        assertThat(studentCat.getDayCombinations().get(1).getTotal()).isEqualTo(3); // Day 2 Only
        assertThat(studentCat.getDayCombinations().get(2).getTotal()).isEqualTo(1); // Both Days

        // Exact day combination table filtering returns exact partitions
        var pageD1 = passGenerationService.searchPassesByEvent(
                multiEvent.getId(), null, null, null, null, null,
                List.of(day1.getId()), null, null,
                org.springframework.data.domain.PageRequest.of(0, 20));
        assertThat(pageD1.getTotalElements()).isEqualTo(3);

        var pageBoth = passGenerationService.searchPassesByEvent(
                multiEvent.getId(), null, null, null, null, null,
                List.of(day1.getId(), day2.getId()), null, null,
                org.springframework.data.domain.PageRequest.of(0, 20));
        assertThat(pageBoth.getTotalElements()).isEqualTo(2);

        // Dynamic 3-day check -> 2^3 - 1 = 7 combinations generated automatically
        eventDayRepository.save(new EventDay(multiEvent, 3, LocalDate.of(2026, 12, 5), "Day 3"));
        PassStatsResponse threeDayStats = bulkPassService.getPassStats(multiEvent.getId());
        assertThat(threeDayStats.getDayCombinationStats()).hasSize(7);
    }

    private EventPass createDayPass(Event ev, int seq, String category, PassStatus status, Set<EventDay> days) {
        EventPass p = new EventPass();
        p.setEvent(ev);
        p.setPassNumber(String.format("%s-%s-%04d", ev.getEventCode(), ev.getPassSeriesCode(), seq));
        p.setSequenceNumber((long) seq);
        p.setTokenHash("hash" + seq + UUID.randomUUID().toString().replace("-", ""));
        p.setCategory(category);
        p.setStatus(status);
        p.setGeneratedAt(Instant.now());
        p.setValidDays(new HashSet<>(days));
        return eventPassRepository.save(p);
    }

    @Test
    @WithMockUser(authorities = {"PASS_VIEW"})
    @DisplayName("Scenario A: Successful preview with 5 eligible passes and 5 attendees")
    void testPreviewSuccessful() throws Exception {
        List<String[]> rows = List.of(
                new String[]{"John Doe", "john@example.com", "9876543210", "Tech Corp", "Dev"},
                new String[]{"Jane Smith", "jane@example.com", "9876543211", "Tech Corp", "Lead"},
                new String[]{"Bob Brown", "bob@example.com", "9876543212", "Dev Inc", "QA"},
                new String[]{"Alice White", "alice@example.com", "9876543213", "Cloud Co", "Architect"},
                new String[]{"Charlie Green", "charlie@example.com", "9876543214", "Data Lab", "Scientist"}
        );
        byte[] excelBytes = createTestExcel(rows);
        MockMultipartFile file = new MockMultipartFile("file", "attendees.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", excelBytes);

        BulkActivationPreviewResponse preview = bulkPassService.previewBulkActivation(
                testEvent.getId(), file, "RANGE", 1L, 5L, null);

        assertThat(preview.isCanConfirm()).isTrue();
        assertThat(preview.getEligibleCount()).isEqualTo(5);
        assertThat(preview.getInvalidRowCount()).isEqualTo(0);
        assertThat(preview.getConflictActivatedCount()).isEqualTo(0);
        assertThat(preview.getItems()).hasSize(5);
        assertThat(preview.getItems().get(0).getResultStatus()).isEqualTo("ELIGIBLE");
        assertThat(preview.getItems().get(0).getPassNumber()).isEqualTo("TC26-MAIN-0001");
    }

    @Test
    @WithMockUser(authorities = {"PASS_VIEW"})
    @DisplayName("Scenario B: Pass already activated in range is flagged as conflict")
    void testPreviewWithAlreadyActivatedConflict() throws Exception {
        // Activate pass 2
        Attendee existingAttendee = new Attendee();
        existingAttendee.setEvent(testEvent);
        existingAttendee.setFullName("Existing User");
        existingAttendee.setEmail("existing@example.com");
        existingAttendee.setRegisteredAt(Instant.now());
        existingAttendee.setRegistrationStatus(com.app.eventmanagmentsystem.model.enums.RegistrationStatus.CONFIRMED);
        existingAttendee = attendeeRepository.save(existingAttendee);

        EventPass pass2 = testPasses.get(1);
        pass2.setStatus(PassStatus.ACTIVATED);
        pass2.setAttendee(existingAttendee);
        eventPassRepository.save(pass2);

        List<String[]> rows = List.of(
                new String[]{"User One", "user1@example.com", "9876543210", "Org", "Role"},
                new String[]{"User Two", "user2@example.com", "9876543211", "Org", "Role"}
        );
        byte[] excelBytes = createTestExcel(rows);
        MockMultipartFile file = new MockMultipartFile("file", "attendees.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", excelBytes);

        BulkActivationPreviewResponse preview = bulkPassService.previewBulkActivation(
                testEvent.getId(), file, "RANGE", 1L, 2L, null);

        assertThat(preview.isCanConfirm()).isFalse();
        assertThat(preview.getConflictActivatedCount()).isEqualTo(1);
        assertThat(preview.getItems().get(1).getResultStatus()).isEqualTo("CONFLICT_ALREADY_ACTIVATED");
        assertThat(preview.getItems().get(1).getExistingAttendeeName()).isEqualTo("Existing User");
    }

    @Test
    @WithMockUser(authorities = {"PASS_VIEW"})
    @DisplayName("Scenario C: Revoked pass in range is flagged as conflict")
    void testPreviewWithRevokedPassConflict() throws Exception {
        EventPass pass2 = testPasses.get(1);
        pass2.setStatus(PassStatus.REVOKED);
        eventPassRepository.save(pass2);

        List<String[]> rows = List.of(
                new String[]{"User One", "user1@example.com", "9876543210", "Org", "Role"},
                new String[]{"User Two", "user2@example.com", "9876543211", "Org", "Role"}
        );
        byte[] excelBytes = createTestExcel(rows);
        MockMultipartFile file = new MockMultipartFile("file", "attendees.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", excelBytes);

        BulkActivationPreviewResponse preview = bulkPassService.previewBulkActivation(
                testEvent.getId(), file, "RANGE", 1L, 2L, null);

        assertThat(preview.isCanConfirm()).isFalse();
        assertThat(preview.getConflictRevokedCount()).isEqualTo(1);
        assertThat(preview.getItems().get(1).getResultStatus()).isEqualTo("CONFLICT_REVOKED");
    }

    @Test
    @WithMockUser(authorities = {"PASS_VIEW"})
    @DisplayName("Scenario D: Mismatch between uploaded attendees and selected series size")
    void testPreviewCountMismatch() throws Exception {
        // Upload 3 attendees for range of 5 passes
        List<String[]> rows = List.of(
                new String[]{"User One", "user1@example.com", "9876543210", "Org", "Role"},
                new String[]{"User Two", "user2@example.com", "9876543211", "Org", "Role"},
                new String[]{"User Three", "user3@example.com", "9876543212", "Org", "Role"}
        );
        byte[] excelBytes = createTestExcel(rows);
        MockMultipartFile file = new MockMultipartFile("file", "attendees.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", excelBytes);

        BulkActivationPreviewResponse preview = bulkPassService.previewBulkActivation(
                testEvent.getId(), file, "RANGE", 1L, 5L, null);

        assertThat(preview.isCanConfirm()).isFalse();
        assertThat(preview.getRejectionReason()).contains("Count mismatch");
    }

    @Test
    @WithMockUser(authorities = {"PASS_VIEW"})
    @DisplayName("Scenario E: Duplicate mobile in spreadsheet is flagged as invalid row")
    void testPreviewDuplicateMobileInSpreadsheet() throws Exception {
        List<String[]> rows = List.of(
                new String[]{"User One", "user1@example.com", "9876543210", "Org", "Role"},
                new String[]{"User Duplicate", "user2@example.com", "+91 9876543210", "Org", "Role"}
        );
        byte[] excelBytes = createTestExcel(rows);
        MockMultipartFile file = new MockMultipartFile("file", "attendees.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", excelBytes);

        BulkActivationPreviewResponse preview = bulkPassService.previewBulkActivation(
                testEvent.getId(), file, "RANGE", 1L, 2L, null);

        assertThat(preview.isCanConfirm()).isFalse();
        assertThat(preview.getInvalidRowCount()).isEqualTo(1);
        assertThat(preview.getItems().get(1).getResultStatus()).isEqualTo("INVALID_DATA");
        assertThat(preview.getItems().get(1).getConflictReason()).contains("Duplicate mobile number");
    }

    @Test
    @WithMockUser(authorities = {"PASS_ACTIVATE"})
    @DisplayName("Scenario F: Successful transactional bulk activation enqueues emails and persists attendees")
    void testConfirmBulkActivationSuccess() {
        BulkActivationAssignmentDto a1 = BulkActivationAssignmentDto.builder()
                .passId(testPasses.get(0).getId())
                .attendeeFullName("Alice Wonder")
                .attendeeEmail("alice@example.com")
                .attendeeMobileNumber("9876543210")
                .attendeeOrganization("Wonderland")
                .build();

        BulkActivationAssignmentDto a2 = BulkActivationAssignmentDto.builder()
                .passId(testPasses.get(1).getId())
                .attendeeFullName("Bob Hope")
                .attendeeEmail("bob@example.com")
                .attendeeMobileNumber("9876543211")
                .attendeeOrganization("Hope Ltd")
                .build();

        BulkActivationConfirmRequest request = BulkActivationConfirmRequest.builder()
                .eventId(testEvent.getId())
                .batchId("BATCH-TEST-001")
                .assignments(List.of(a1, a2))
                .build();

        BulkActivationConfirmResponse response = bulkPassService.confirmBulkActivation(request);

        assertThat(response.getActivatedCount()).isEqualTo(2);
        assertThat(response.getEmailsQueued()).isEqualTo(2);

        EventPass p1 = eventPassRepository.findById(testPasses.get(0).getId()).orElseThrow();
        assertThat(p1.getStatus()).isEqualTo(PassStatus.ACTIVATED);
        assertThat(p1.getAttendee()).isNotNull();
        assertThat(p1.getAttendee().getFullName()).isEqualTo("Alice Wonder");

        EventPass p2 = eventPassRepository.findById(testPasses.get(1).getId()).orElseThrow();
        assertThat(p2.getStatus()).isEqualTo(PassStatus.ACTIVATED);
        assertThat(p2.getAttendee().getFullName()).isEqualTo("Bob Hope");
    }

    @Test
    @WithMockUser(authorities = {"PASS_ACTIVATE"})
    @DisplayName("Scenario G: Confirm rolls back completely if any pass in batch is already activated")
    void testConfirmBulkActivationAllOrNothingRollback() {
        // Pre-activate pass 1
        testPasses.get(0).setStatus(PassStatus.ACTIVATED);
        eventPassRepository.save(testPasses.get(0));

        BulkActivationAssignmentDto a1 = BulkActivationAssignmentDto.builder()
                .passId(testPasses.get(0).getId())
                .attendeeFullName("Alice Wonder")
                .attendeeEmail("alice@example.com")
                .attendeeMobileNumber("9876543210")
                .build();

        BulkActivationAssignmentDto a2 = BulkActivationAssignmentDto.builder()
                .passId(testPasses.get(1).getId())
                .attendeeFullName("Bob Hope")
                .attendeeEmail("bob@example.com")
                .attendeeMobileNumber("9876543211")
                .build();

        BulkActivationConfirmRequest request = BulkActivationConfirmRequest.builder()
                .eventId(testEvent.getId())
                .assignments(List.of(a1, a2))
                .build();

        assertThatThrownBy(() -> bulkPassService.confirmBulkActivation(request))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("already activated");

        // Pass 2 must remain NOT_ACTIVATED due to transactional rollback
        EventPass p2 = eventPassRepository.findById(testPasses.get(1).getId()).orElseThrow();
        assertThat(p2.getStatus()).isEqualTo(PassStatus.NOT_ACTIVATED);
        assertThat(p2.getAttendee()).isNull();
    }

    @Test
    @WithMockUser(authorities = {"PASS_VIEW"})
    @DisplayName("Scenario H: Preview rejects batches exceeding 50 attendees")
    void testPreviewRejectsOver50Attendees() throws Exception {
        List<String[]> rows = new ArrayList<>();
        for (int i = 1; i <= 51; i++) {
            rows.add(new String[]{"User " + i, "user" + i + "@example.com", "98765432" + (10 + (i % 80)), "Org", "Role"});
        }
        byte[] excelBytes = createTestExcel(rows);
        MockMultipartFile file = new MockMultipartFile("file", "attendees.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", excelBytes);

        assertThatThrownBy(() -> bulkPassService.previewBulkActivation(
                testEvent.getId(), file, "AUTO", null, null, null, null))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("Maximum batch size is 50 attendees");
    }

    @Test
    @WithMockUser(authorities = {"PASS_VIEW"})
    @DisplayName("Scenario I: Preview rejects range exceeding 50 passes")
    void testPreviewRejectsRangeOver50() throws Exception {
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"User 1", "user1@example.com", "9876543210", "Org", "Role"});
        byte[] excelBytes = createTestExcel(rows);
        MockMultipartFile file = new MockMultipartFile("file", "attendees.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", excelBytes);

        assertThatThrownBy(() -> bulkPassService.previewBulkActivation(
                testEvent.getId(), file, "RANGE", null, 1L, 52L, null))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("Maximum sequence range is 50 passes");
    }

    @Test
    @WithMockUser(authorities = {"PASS_ACTIVATE"})
    @DisplayName("Scenario J: Confirm rejects assignments exceeding 50 passes")
    void testConfirmRejectsOver50Assignments() {
        List<BulkActivationAssignmentDto> assignments = new ArrayList<>();
        for (int i = 1; i <= 51; i++) {
            assignments.add(BulkActivationAssignmentDto.builder()
                    .passId(UUID.randomUUID())
                    .attendeeFullName("User " + i)
                    .attendeeEmail("user" + i + "@example.com")
                    .attendeeMobileNumber("98765432" + (10 + (i % 80)))
                    .build());
        }

        BulkActivationConfirmRequest request = BulkActivationConfirmRequest.builder()
                .eventId(testEvent.getId())
                .assignments(assignments)
                .build();

        assertThatThrownBy(() -> bulkPassService.confirmBulkActivation(request))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("Maximum batch size is 50 passes");
    }

    @Test
    @WithMockUser(authorities = {"PASS_ACTIVATE"})
    @DisplayName("Scenario K: Confirm enqueues WhatsApp messages when WhatsApp integration is enabled")
    void testConfirmEnqueuesWhatsAppWhenEnabled() {
        // Enable WhatsApp integration & pass activation toggle
        com.app.eventmanagmentsystem.model.WhatsAppNotificationSettings settings = whatsAppSettingsService.getOrCreateSettings();
        settings.setIntegrationEnabled(true);
        settings.setPassActivationNotificationEnabled(true);
        whatsAppSettingsRepository.save(settings);

        BulkActivationAssignmentDto a1 = BulkActivationAssignmentDto.builder()
                .passId(testPasses.get(0).getId())
                .attendeeFullName("WA Attendee")
                .attendeeEmail("wa@example.com")
                .attendeeMobileNumber("9876543210")
                .build();

        BulkActivationConfirmRequest request = BulkActivationConfirmRequest.builder()
                .eventId(testEvent.getId())
                .assignments(List.of(a1))
                .build();

        BulkActivationConfirmResponse response = bulkPassService.confirmBulkActivation(request);

        assertThat(response.getActivatedCount()).isEqualTo(1);
        assertThat(response.getEmailsQueued()).isEqualTo(1);
        assertThat(response.getWhatsAppQueued()).isEqualTo(1);

        // Verify outbox record
        boolean exists = whatsAppOutboxRepository.existsByReferenceIdAndNotificationType(
                testPasses.get(0).getId().toString(),
                com.app.eventmanagmentsystem.model.enums.WhatsAppNotificationType.PASS_ACTIVATION
        );
        assertThat(exists).isTrue();
    }
}
