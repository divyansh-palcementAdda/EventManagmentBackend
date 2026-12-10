package com.app.eventmanagmentsystem.service.impl;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.app.eventmanagmentsystem.exceptions.DuplicateResourceException;
import com.app.eventmanagmentsystem.exceptions.InvalidRequestException;
import com.app.eventmanagmentsystem.exceptions.ResourceNotFoundException;
import com.app.eventmanagmentsystem.model.Attendee;
import com.app.eventmanagmentsystem.model.EmailOutbox;
import com.app.eventmanagmentsystem.model.Event;
import com.app.eventmanagmentsystem.model.EventDay;
import com.app.eventmanagmentsystem.model.EventPass;
import com.app.eventmanagmentsystem.model.EventPassCategory;
import com.app.eventmanagmentsystem.model.PassCategory;
import com.app.eventmanagmentsystem.model.enums.AuditOutcome;
import com.app.eventmanagmentsystem.model.enums.EmailOutboxStatus;
import com.app.eventmanagmentsystem.model.enums.EventStatus;
import com.app.eventmanagmentsystem.model.enums.NotificationType;
import com.app.eventmanagmentsystem.model.enums.PassStatus;
import com.app.eventmanagmentsystem.model.enums.RegistrationStatus;
import com.app.eventmanagmentsystem.payload.event.EventDayResponse;
import com.app.eventmanagmentsystem.payload.pass.AssignmentPreviewItem;
import com.app.eventmanagmentsystem.payload.pass.BulkActivationAssignmentDto;
import com.app.eventmanagmentsystem.payload.pass.BulkActivationConfirmRequest;
import com.app.eventmanagmentsystem.payload.pass.BulkActivationConfirmResponse;
import com.app.eventmanagmentsystem.payload.pass.BulkActivationPreviewResponse;
import com.app.eventmanagmentsystem.payload.pass.PassExportItemResponse;
import com.app.eventmanagmentsystem.payload.pass.PassStatsResponse;
import com.app.eventmanagmentsystem.repository.AttendeeRepository;
import com.app.eventmanagmentsystem.repository.CheckInRepository;
import com.app.eventmanagmentsystem.repository.EmailOutboxRepository;
import com.app.eventmanagmentsystem.repository.EventDayRepository;
import com.app.eventmanagmentsystem.repository.EventGoodiesRepository;
import com.app.eventmanagmentsystem.repository.EventPassCategoryRepository;
import com.app.eventmanagmentsystem.repository.EventPassRepository;
import com.app.eventmanagmentsystem.repository.EventRepository;
import com.app.eventmanagmentsystem.repository.specification.PassSpecification;
import com.app.eventmanagmentsystem.service.interfaces.AuditLogService;
import com.app.eventmanagmentsystem.util.PassDateFormatter;
import com.app.eventmanagmentsystem.util.PhoneNumberUtil;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class BulkPassService {

    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");

    private final EventRepository eventRepository;
    private final EventPassRepository passRepository;
    private final AttendeeRepository attendeeRepository;
    private final CheckInRepository checkInRepository;
    private final EmailOutboxRepository emailOutboxRepository;
    private final EventDayRepository eventDayRepository;
    private final AuditLogService auditLogService;
    private final WhatsAppNotificationService whatsAppNotificationService;
    private final EventPassCategoryRepository eventPassCategoryRepository;
    private final EventGoodiesRepository eventGoodiesRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PassImageService passImageService;

    @PreAuthorize("hasAuthority('PASS_VIEW')")
    @Transactional(readOnly = true)
    public PassStatsResponse getPassStats(UUID eventId) {
        return getPassStats(eventId, null, null, null, null, null, null, null);
    }

    @PreAuthorize("hasAuthority('PASS_VIEW')")
    @Transactional(readOnly = true)
    public PassStatsResponse getPassStats(
            UUID eventId,
            String search,
            PassStatus status,
            String categoryCode,
            String checkInStatus,
            UUID eventDayId,
            Long fromSequence,
            Long toSequence) {
        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new ResourceNotFoundException("Event", eventId.toString()));

        boolean hasFilter = (search != null && !search.trim().isEmpty())
                || status != null
                || (categoryCode != null && !categoryCode.trim().isEmpty()
                        && !"ALL".equalsIgnoreCase(categoryCode.trim()))
                || (checkInStatus != null && !checkInStatus.isBlank() && !"ALL".equalsIgnoreCase(checkInStatus))
                || eventDayId != null
                || fromSequence != null
                || toSequence != null;

        long total;
        long activated;
        long available;
        long revoked;
        long checkedIn;

        if (!hasFilter) {
            total = passRepository.countByEventId(eventId);
            activated = passRepository.countByEventIdAndStatus(eventId, PassStatus.ACTIVATED);
            available = passRepository.countByEventIdAndStatus(eventId, PassStatus.NOT_ACTIVATED);
            revoked = passRepository.countByEventIdAndStatus(eventId, PassStatus.REVOKED);
            checkedIn = checkInRepository.countByEventId(eventId);
        } else {
            EventDay eventDay = null;
            if (eventDayId != null) {
                eventDay = eventDayRepository.findById(eventDayId).orElse(null);
            }

            Set<UUID> checkedInPassIds = null;
            if (checkInStatus != null && !checkInStatus.isBlank() && !"ALL".equalsIgnoreCase(checkInStatus)) {
                checkedInPassIds = checkInRepository.findCheckedInPassIdsByEventId(eventId);
            }

            Specification<EventPass> baseSpec = PassSpecification.filterPasses(
                    eventId, search, status, categoryCode, fromSequence, toSequence, eventDay, checkInStatus,
                    checkedInPassIds);
            total = passRepository.count(baseSpec);

            if (status != null) {
                if (status == PassStatus.ACTIVATED) {
                    activated = total;
                    available = 0;
                    revoked = 0;
                } else if (status == PassStatus.NOT_ACTIVATED) {
                    available = total;
                    activated = 0;
                    revoked = 0;
                } else if (status == PassStatus.REVOKED) {
                    revoked = total;
                    available = 0;
                    activated = 0;
                } else {
                    activated = 0;
                    available = 0;
                    revoked = 0;
                }
            } else {
                Specification<EventPass> availSpec = PassSpecification.filterPasses(
                        eventId, search, PassStatus.NOT_ACTIVATED, categoryCode, fromSequence, toSequence, eventDay,
                        checkInStatus, checkedInPassIds);
                available = passRepository.count(availSpec);

                Specification<EventPass> actSpec = PassSpecification.filterPasses(
                        eventId, search, PassStatus.ACTIVATED, categoryCode, fromSequence, toSequence, eventDay,
                        checkInStatus, checkedInPassIds);
                activated = passRepository.count(actSpec);

                Specification<EventPass> revSpec = PassSpecification.filterPasses(
                        eventId, search, PassStatus.REVOKED, categoryCode, fromSequence, toSequence, eventDay,
                        checkInStatus, checkedInPassIds);
                revoked = passRepository.count(revSpec);
            }

            if ("NOT_CHECKED_IN".equalsIgnoreCase(checkInStatus)) {
                checkedIn = 0;
            } else {
                Set<UUID> allCheckedInIds = checkedInPassIds != null ? checkedInPassIds
                        : checkInRepository.findCheckedInPassIdsByEventId(eventId);
                Specification<EventPass> chkSpec = PassSpecification.filterPasses(
                        eventId, search, status, categoryCode, fromSequence, toSequence, eventDay, "CHECKED_IN",
                        allCheckedInIds);
                checkedIn = passRepository.count(chkSpec);
            }
        }

        Map<String, PassStatsResponse.CategoryStats> categoryStats = new LinkedHashMap<>();
        List<PassStatsResponse.CategoryStats> orderedCategories = new ArrayList<>();
        if (eventPassCategoryRepository != null) {
            List<EventPassCategory> eventCats = eventPassCategoryRepository.findByEventIdOrderByDisplayOrderAsc(eventId);
            if (eventCats != null) {
                for (EventPassCategory epc : eventCats) {
                    PassCategory pc = epc.getCategory();
                    String code = pc != null && pc.getCode() != null ? pc.getCode() : "OTHER";
                    String name = pc != null && pc.getName() != null ? pc.getName() : code;
                    UUID catId = pc != null ? pc.getId() : epc.getId();

                    PassStatsResponse.CategoryStats cs = PassStatsResponse.CategoryStats.builder()
                            .categoryId(catId)
                            .categoryCode(code)
                            .categoryName(name)
                            .total(0)
                            .available(0)
                            .activated(0)
                            .revoked(0)
                            .build();

                    orderedCategories.add(cs);
                    registerCategoryAliases(categoryStats, cs, code, name, catId, epc.getId());
                }
            }
        }

        List<EventDay> sortedEventDays = eventDayRepository.findByEventIdOrderByDayNumberAsc(eventId).stream()
                .sorted(Comparator.comparingInt(EventDay::getDayNumber)
                        .thenComparing(EventDay::getEventDate, Comparator.nullsLast(Comparator.naturalOrder())))
                .collect(Collectors.toList());

        Map<UUID, EventDay> eventDayById = new LinkedHashMap<>();
        Map<UUID, Integer> dayIndexById = new HashMap<>();
        for (int i = 0; i < sortedEventDays.size(); i++) {
            EventDay d = sortedEventDays.get(i);
            eventDayById.put(d.getId(), d);
            dayIndexById.put(d.getId(), i);
        }

        List<Object[]> passRows = passRepository.findPassStatsRowsByEventId(eventId);
        Map<UUID, Set<UUID>> validDaysByPassId = new HashMap<>();
        if (!sortedEventDays.isEmpty() && passRows != null && !passRows.isEmpty()) {
            List<Object[]> dayMappings = passRepository.findValidDayMappingsByEventId(eventId);
            if (dayMappings != null) {
                for (Object[] mapping : dayMappings) {
                    UUID passId = (UUID) mapping[0];
                    UUID dayId = (UUID) mapping[1];
                    if (passId != null && dayId != null && eventDayById.containsKey(dayId)) {
                        validDaysByPassId.computeIfAbsent(passId, k -> new HashSet<>()).add(dayId);
                    }
                }
            }
        }

        Map<UUID, Long> checkInsByDayId = new HashMap<>();
        if (!sortedEventDays.isEmpty()) {
            List<Object[]> checkInDayRows = checkInRepository.countCheckInsGroupedByEventDayId(eventId);
            if (checkInDayRows != null) {
                for (Object[] r : checkInDayRows) {
                    if (r[0] != null && r[1] != null) {
                        checkInsByDayId.put((UUID) r[0], ((Number) r[1]).longValue());
                    }
                }
            }
        }

        // Track per-day and exact-combination accumulators
        Map<UUID, DayAccumulator> dayAccumulators = new LinkedHashMap<>();
        for (EventDay d : sortedEventDays) {
            dayAccumulators.put(d.getId(), new DayAccumulator(List.of(d)));
        }

        Map<String, DayAccumulator> comboAccumulators = new LinkedHashMap<>();
        if (!sortedEventDays.isEmpty() && sortedEventDays.size() <= 5) {
            for (List<EventDay> combo : generateAllDayCombinations(sortedEventDays)) {
                String key = buildCombinationKey(combo);
                comboAccumulators.put(key, new DayAccumulator(combo));
            }
        }

        if (passRows != null && !passRows.isEmpty()) {
            for (Object[] row : passRows) {
                UUID passId = (UUID) row[0];
                PassStatus st = (PassStatus) row[1];
                String catRaw = row[2] != null ? row[2].toString().trim() : null;
                String pcCode = row[3] != null ? row[3].toString().trim() : null;
                UUID pcId = (UUID) row[4];
                UUID epcId = (UUID) row[5];

                PassStatsResponse.CategoryStats cs = resolveOrCreateCategoryStats(
                        categoryStats, orderedCategories, catRaw, pcCode, pcId, epcId);
                incrementCategoryCounts(cs, st, 1);

                if (!sortedEventDays.isEmpty()) {
                    Set<UUID> assigned = validDaysByPassId.get(passId);
                    List<EventDay> resolvedDays;
                    if (assigned == null || assigned.isEmpty()) {
                        resolvedDays = sortedEventDays;
                    } else {
                        resolvedDays = assigned.stream()
                                .map(eventDayById::get)
                                .filter(d -> d != null)
                                .sorted(Comparator.comparingInt(day -> dayIndexById.getOrDefault(day.getId(), Integer.MAX_VALUE)))
                                .collect(Collectors.toList());
                        if (resolvedDays.isEmpty()) {
                            resolvedDays = sortedEventDays;
                        }
                    }

                    final List<EventDay> effectiveDays = resolvedDays;
                    for (EventDay d : effectiveDays) {
                        DayAccumulator dayAcc = dayAccumulators.get(d.getId());
                        if (dayAcc != null) {
                            dayAcc.record(cs, st);
                        }
                    }

                    String comboKey = buildCombinationKey(effectiveDays);
                    DayAccumulator comboAcc = comboAccumulators.computeIfAbsent(
                            comboKey, k -> new DayAccumulator(effectiveDays));
                    comboAcc.record(cs, st);
                }
            }
        } else {
            List<Object[]> catGroups = passRepository.countByEventIdGroupByCategoryDetailsAndStatus(eventId);
            if (catGroups != null) {
                for (Object[] row : catGroups) {
                    String catRaw = row[0] != null ? row[0].toString().trim() : null;
                    String pcCode = row[1] != null ? row[1].toString().trim() : null;
                    UUID pcId = (UUID) row[2];
                    UUID epcId = (UUID) row[3];
                    PassStatus st = (PassStatus) row[4];
                    long count = ((Number) row[5]).longValue();

                    PassStatsResponse.CategoryStats cs = resolveOrCreateCategoryStats(
                            categoryStats, orderedCategories, catRaw, pcCode, pcId, epcId);
                    incrementCategoryCounts(cs, st, count);
                }
            }
        }

        // Ensure single-day and all-days entries exist even if sortedEventDays.size() > 5
        if (sortedEventDays.size() > 5) {
            for (EventDay d : sortedEventDays) {
                List<EventDay> single = List.of(d);
                comboAccumulators.putIfAbsent(buildCombinationKey(single), new DayAccumulator(single));
            }
            comboAccumulators.putIfAbsent(buildCombinationKey(sortedEventDays), new DayAccumulator(sortedEventDays));
        }

        List<DayAccumulator> orderedCombos = comboAccumulators.values().stream()
                .sorted(Comparator.comparingInt((DayAccumulator a) -> a.days.size())
                        .thenComparing((a, b) -> compareDayLists(a.days, b.days, dayIndexById)))
                .collect(Collectors.toList());

        List<PassStatsResponse.DayCombinationStats> dayCombinationStats = orderedCombos.stream()
                .map(acc -> acc.toCombinationStats(sortedEventDays.size(), orderedCategories))
                .collect(Collectors.toList());

        List<PassStatsResponse.EventDayStats> dayStatsList = sortedEventDays.stream()
                .map(d -> {
                    DayAccumulator acc = dayAccumulators.get(d.getId());
                    long dayCheckIns = checkInsByDayId.getOrDefault(d.getId(), 0L);
                    return acc.toEventDayStats(d, dayCheckIns, orderedCategories);
                })
                .collect(Collectors.toList());

        for (PassStatsResponse.CategoryStats cs : orderedCategories) {
            List<PassStatsResponse.CategoryDayCombinationStats> catCombos = orderedCombos.stream()
                    .map(acc -> acc.toCategoryComboStats(cs, sortedEventDays.size()))
                    .collect(Collectors.toList());
            cs.setDayCombinations(catCombos);
        }

        List<PassStatsResponse.CategoryStats> categoriesList = new ArrayList<>(orderedCategories);

        long uniqueCheckedInAttendees = checkInRepository.countUniqueCheckedInAttendeesByEvent(eventId);
        long uniqueGoodiesProvided = eventGoodiesRepository.countUniqueAttendeesWithGoodiesByEventId(eventId)
                + checkInRepository.countUniqueNoAttendeeGoodiesByEvent(eventId);
        long uniqueGoodiesNotProvided = Math.max(0, uniqueCheckedInAttendees - uniqueGoodiesProvided);

        long goodiesProvided = eventDayId != null
                ? checkInRepository.countGoodiesProvidedByEventIdAndEventDayId(eventId, eventDayId)
                : uniqueGoodiesProvided;
        long goodiesNotProvided = eventDayId != null
                ? Math.max(0, checkedIn - goodiesProvided)
                : uniqueGoodiesNotProvided;

        return PassStatsResponse.builder()
                .eventId(event.getId())
                .eventCode(event.getEventCode())
                .eventName(event.getName())
                .totalPasses(total)
                .activatedPasses(activated)
                .availablePasses(available)
                .revokedPasses(revoked)
                .checkedInCount(checkedIn)
                .goodiesProvidedCount(goodiesProvided)
                .goodiesNotProvidedCount(goodiesNotProvided)
                .totalUniqueAttendeesCheckedIn(uniqueCheckedInAttendees)
                .uniqueAttendeesWithGoodies(uniqueGoodiesProvided)
                .uniqueAttendeesWithoutGoodies(uniqueGoodiesNotProvided)
                .categoryStats(categoryStats)
                .categories(categoriesList)
                .dayStats(dayStatsList)
                .dayCombinationStats(dayCombinationStats)
                .build();
    }

    private void registerCategoryAliases(
            Map<String, PassStatsResponse.CategoryStats> categoryStats,
            PassStatsResponse.CategoryStats cs,
            String code,
            String name,
            UUID catId,
            UUID epcId) {
        categoryStats.put(code.toUpperCase(), cs);
        categoryStats.put(code, cs);
        if (name != null) {
            categoryStats.put(name.toUpperCase(), cs);
        }
        String cleanCode = code.replaceAll("[^A-Za-z0-9]", "").toUpperCase();
        if (!cleanCode.isEmpty()) {
            categoryStats.put(cleanCode, cs);
        }
        if (catId != null) {
            categoryStats.put(catId.toString(), cs);
        }
        if (epcId != null) {
            categoryStats.put(epcId.toString(), cs);
        }
    }

    private PassStatsResponse.CategoryStats resolveOrCreateCategoryStats(
            Map<String, PassStatsResponse.CategoryStats> categoryStats,
            List<PassStatsResponse.CategoryStats> orderedCategories,
            String catRaw,
            String pcCode,
            UUID pcId,
            UUID epcId) {
        PassStatsResponse.CategoryStats cs = null;
        if (epcId != null) cs = categoryStats.get(epcId.toString());
        if (cs == null && pcId != null) cs = categoryStats.get(pcId.toString());
        if (cs == null && pcCode != null) cs = categoryStats.get(pcCode.toUpperCase());
        if (cs == null && catRaw != null) cs = categoryStats.get(catRaw.toUpperCase());
        if (cs == null && catRaw != null) {
            String clean = catRaw.replaceAll("[^A-Za-z0-9]", "").toUpperCase();
            cs = categoryStats.get(clean);
        }

        if (cs == null) {
            String finalCode = pcCode != null ? pcCode : (catRaw != null ? catRaw : "OTHER");
            cs = PassStatsResponse.CategoryStats.builder()
                    .categoryCode(finalCode)
                    .categoryName(finalCode)
                    .total(0)
                    .available(0)
                    .activated(0)
                    .revoked(0)
                    .build();
            orderedCategories.add(cs);
            categoryStats.put(finalCode.toUpperCase(), cs);
            String clean = finalCode.replaceAll("[^A-Za-z0-9]", "").toUpperCase();
            if (!clean.isEmpty()) {
                categoryStats.put(clean, cs);
            }
        }
        return cs;
    }

    private static void incrementCategoryCounts(PassStatsResponse.CategoryStats cs, PassStatus st, long delta) {
        cs.setTotal(cs.getTotal() + delta);
        if (st == PassStatus.ACTIVATED) {
            cs.setActivated(cs.getActivated() + delta);
        } else if (st == PassStatus.NOT_ACTIVATED) {
            cs.setAvailable(cs.getAvailable() + delta);
        } else if (st == PassStatus.REVOKED) {
            cs.setRevoked(cs.getRevoked() + delta);
        }
    }

    private static List<List<EventDay>> generateAllDayCombinations(List<EventDay> days) {
        int n = days.size();
        int totalMasks = 1 << n;
        List<List<EventDay>> combos = new ArrayList<>(totalMasks - 1);
        for (int mask = 1; mask < totalMasks; mask++) {
            List<EventDay> subset = new ArrayList<>();
            for (int bit = 0; bit < n; bit++) {
                if ((mask & (1 << bit)) != 0) {
                    subset.add(days.get(bit));
                }
            }
            combos.add(subset);
        }
        return combos;
    }

    private static String buildCombinationKey(List<EventDay> days) {
        return days.stream()
                .map(d -> d.getId().toString())
                .collect(Collectors.joining("|"));
    }

    private static int compareDayLists(List<EventDay> a, List<EventDay> b, Map<UUID, Integer> dayIndexById) {
        int min = Math.min(a.size(), b.size());
        for (int i = 0; i < min; i++) {
            int idxA = dayIndexById.getOrDefault(a.get(i).getId(), Integer.MAX_VALUE);
            int idxB = dayIndexById.getOrDefault(b.get(i).getId(), Integer.MAX_VALUE);
            if (idxA != idxB) {
                return Integer.compare(idxA, idxB);
            }
        }
        return Integer.compare(a.size(), b.size());
    }

    private static String buildCombinationLabel(List<EventDay> comboDays, int totalEventDays) {
        if (comboDays.isEmpty()) {
            return "No Days";
        }
        if (totalEventDays == 1) {
            return "Day " + comboDays.get(0).getDayNumber();
        }
        if (comboDays.size() == 1) {
            return "Day " + comboDays.get(0).getDayNumber() + " Only";
        }
        if (comboDays.size() == totalEventDays) {
            if (totalEventDays == 2) {
                return "Both Days (Day " + comboDays.get(0).getDayNumber() + " & Day " + comboDays.get(1).getDayNumber() + ")";
            }
            return "All " + totalEventDays + " Days";
        }
        List<String> labels = comboDays.stream()
                .map(d -> "Day " + d.getDayNumber())
                .collect(Collectors.toList());
        if (labels.size() == 2) {
            return labels.get(0) + " & " + labels.get(1);
        }
        return String.join(", ", labels.subList(0, labels.size() - 1)) + " & " + labels.get(labels.size() - 1);
    }

    private static final class DayAccumulator {
        private final List<EventDay> days;
        private long total;
        private long available;
        private long activated;
        private long revoked;
        private final Map<PassStatsResponse.CategoryStats, PassStatsResponse.CategoryStats> perCategory =
                new java.util.IdentityHashMap<>();

        private DayAccumulator(List<EventDay> days) {
            this.days = days;
        }

        private void record(PassStatsResponse.CategoryStats masterCat, PassStatus st) {
            total++;
            if (st == PassStatus.ACTIVATED) {
                activated++;
            } else if (st == PassStatus.NOT_ACTIVATED) {
                available++;
            } else if (st == PassStatus.REVOKED) {
                revoked++;
            }

            PassStatsResponse.CategoryStats catAcc = perCategory.computeIfAbsent(masterCat, k ->
                    PassStatsResponse.CategoryStats.builder()
                            .categoryId(k.getCategoryId())
                            .categoryCode(k.getCategoryCode())
                            .categoryName(k.getCategoryName())
                            .total(0)
                            .available(0)
                            .activated(0)
                            .revoked(0)
                            .build());
            incrementCategoryCounts(catAcc, st, 1);
        }

        private List<PassStatsResponse.CategoryStats> buildCategoryList(List<PassStatsResponse.CategoryStats> orderedMasters) {
            List<PassStatsResponse.CategoryStats> list = new ArrayList<>();
            for (PassStatsResponse.CategoryStats master : orderedMasters) {
                PassStatsResponse.CategoryStats acc = perCategory.get(master);
                if (acc != null && acc.getTotal() > 0) {
                    list.add(acc);
                }
            }
            return list;
        }

        private PassStatsResponse.EventDayStats toEventDayStats(
                EventDay day, long checkedInCount, List<PassStatsResponse.CategoryStats> orderedMasters) {
            List<java.time.LocalDate> singleDate = day.getEventDate() != null
                    ? List.of(day.getEventDate()) : Collections.emptyList();
            return PassStatsResponse.EventDayStats.builder()
                    .dayId(day.getId())
                    .dayNumber(day.getDayNumber())
                    .eventDate(day.getEventDate())
                    .formattedDate(singleDate.isEmpty() ? "" : PassDateFormatter.formatDates(singleDate))
                    .label(day.getLabel())
                    .total(total)
                    .available(available)
                    .activated(activated)
                    .revoked(revoked)
                    .checkedInCount(checkedInCount)
                    .categories(buildCategoryList(orderedMasters))
                    .build();
        }

        private PassStatsResponse.DayCombinationStats toCombinationStats(
                int totalEventDays, List<PassStatsResponse.CategoryStats> orderedMasters) {
            List<java.time.LocalDate> dates = PassDateFormatter.extractSortedDates(days);
            String dateLabel = dates.isEmpty() ? "" : PassDateFormatter.formatDates(dates);
            return PassStatsResponse.DayCombinationStats.builder()
                    .combinationKey(buildCombinationKey(days))
                    .label(buildCombinationLabel(days, totalEventDays))
                    .dateLabel(dateLabel)
                    .dayIds(days.stream().map(EventDay::getId).collect(Collectors.toList()))
                    .dayNumbers(days.stream().map(EventDay::getDayNumber).collect(Collectors.toList()))
                    .eventDates(dates)
                    .dayCount(days.size())
                    .allDays(days.size() == totalEventDays)
                    .total(total)
                    .available(available)
                    .activated(activated)
                    .revoked(revoked)
                    .categories(buildCategoryList(orderedMasters))
                    .build();
        }

        private PassStatsResponse.CategoryDayCombinationStats toCategoryComboStats(
                PassStatsResponse.CategoryStats masterCat, int totalEventDays) {
            PassStatsResponse.CategoryStats acc = perCategory.get(masterCat);
            List<java.time.LocalDate> dates = PassDateFormatter.extractSortedDates(days);
            String dateLabel = dates.isEmpty() ? "" : PassDateFormatter.formatDates(dates);
            return PassStatsResponse.CategoryDayCombinationStats.builder()
                    .combinationKey(buildCombinationKey(days))
                    .label(buildCombinationLabel(days, totalEventDays))
                    .dateLabel(dateLabel)
                    .dayIds(days.stream().map(EventDay::getId).collect(Collectors.toList()))
                    .dayNumbers(days.stream().map(EventDay::getDayNumber).collect(Collectors.toList()))
                    .eventDates(dates)
                    .dayCount(days.size())
                    .allDays(days.size() == totalEventDays)
                    .total(acc != null ? acc.getTotal() : 0)
                    .available(acc != null ? acc.getAvailable() : 0)
                    .activated(acc != null ? acc.getActivated() : 0)
                    .revoked(acc != null ? acc.getRevoked() : 0)
                    .build();
        }
    }

    @PreAuthorize("hasAuthority('PASS_VIEW')")
    @Transactional(readOnly = true)
    public List<PassExportItemResponse> exportPasses(
            UUID eventId,
            PassStatus status,
            Long fromSequence,
            Long toSequence,
            UUID dayId) {
        return exportPasses(eventId, status, (String) null, fromSequence, toSequence, dayId);
    }

    @PreAuthorize("hasAuthority('PASS_VIEW')")
    @Transactional(readOnly = true)
    public List<PassExportItemResponse> exportPasses(
            UUID eventId,
            PassStatus status,
            PassCategory category,
            Long fromSequence,
            Long toSequence,
            UUID dayId) {
        return exportPasses(eventId, status, category != null ? category.getName() : null, fromSequence, toSequence,
                dayId);
    }

    @PreAuthorize("hasAuthority('PASS_VIEW')")
    @Transactional(readOnly = true)
    public List<PassExportItemResponse> exportPasses(
            UUID eventId,
            PassStatus status,
            String category,
            Long fromSequence,
            Long toSequence,
            UUID dayId) {

        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new ResourceNotFoundException("Event", eventId.toString()));

        List<EventPass> passes;
        if (fromSequence != null && toSequence != null) {
            passes = passRepository.findByEventIdAndSequenceNumberBetweenOrderBySequenceNumberAsc(eventId, fromSequence,
                    toSequence);
        } else if (status != null) {
            passes = passRepository.findByEventIdAndStatusOrderBySequenceNumberAsc(eventId, status);
        } else {
            passes = passRepository.findByEventIdOrderBySequenceNumberAsc(eventId);
        }

        // Apply filters if needed
        return passes.stream()
                .filter(p -> status == null || p.getStatus() == status)
                .filter(p -> matchesCategory(p, category))
                .filter(p -> dayId == null || p.getValidDays().isEmpty()
                        || p.getValidDays().stream().anyMatch(d -> d.getId().equals(dayId)))
                .map(p -> toExportItem(p, event))
                .collect(Collectors.toList());
    }

    private PassExportItemResponse toExportItem(EventPass pass, Event event) {
        String attendeeName = pass.getAttendee() != null ? pass.getAttendee().getFullName() : null;
        String attendeeEmail = pass.getAttendee() != null ? pass.getAttendee().getEmail() : null;
        String attendeeMobile = pass.getAttendee() != null ? pass.getAttendee().getMobileNumber() : null;

        List<EventDayResponse> validDays = pass.getValidDays() == null ? Collections.emptyList()
                : pass.getValidDays().stream()
                        .sorted(Comparator.comparingInt(EventDay::getDayNumber))
                        .map(d -> EventDayResponse.builder()
                                .id(d.getId())
                                .dayNumber(d.getDayNumber())
                                .eventDate(d.getEventDate())
                                .label(d.getLabel())
                                .build())
                        .collect(Collectors.toList());

        String catName = pass.getPassCategory() != null ? pass.getPassCategory().getName()
                : (pass.getEventCategory() != null && pass.getEventCategory().getCategory() != null
                        ? pass.getEventCategory().getCategory().getName()
                        : pass.getCategory());
        boolean noQr = isNoQrPass(pass);
        boolean qrReq = !noQr;
        var actMode = noQr ? com.app.eventmanagmentsystem.model.enums.ActivationMode.NO_QR_WALK_IN
                : (pass.getEventCategory() != null ? pass.getEventCategory().getActivationMode()
                        : com.app.eventmanagmentsystem.model.enums.ActivationMode.SELF_SERVICE);

        // Standard QR data payload pointing to pass activation / inspection
        String qrData = qrReq ? pass.getPassNumber() : null;

        return PassExportItemResponse.builder()
                .passId(pass.getId())
                .passNumber(pass.getPassNumber())
                .sequenceNumber(pass.getSequenceNumber())
                .category(pass.getCategory())
                .categoryName(catName)
                .activationMode(actMode != null ? actMode.name() : null)
                .qrRequired(qrReq)
                .status(pass.getStatus())
                .eventId(event.getId())
                .eventName(event.getName())
                .eventCode(event.getEventCode())
                .venue(event.getVenue())
                .startsAt(event.getStartsAt())
                .endsAt(event.getEndsAt())
                .validDays(validDays)
                .attendeeName(attendeeName)
                .attendeeEmail(attendeeEmail)
                .attendeeMobileNumber(attendeeMobile)
                .qrData(qrData)
                .build();
    }

    public boolean matchesCategory(EventPass p, String category) {
        if (category == null || category.isBlank() || "ALL".equalsIgnoreCase(category)) {
            return true;
        }
        if (category.equalsIgnoreCase(p.getCategory())) {
            return true;
        }
        if (p.getPassCategory() != null && (category.equalsIgnoreCase(p.getPassCategory().getCode())
                || category.equalsIgnoreCase(p.getPassCategory().getName()))) {
            return true;
        }
        if (p.getEventCategory() != null && p.getEventCategory().getCategory() != null) {
            if (category.equalsIgnoreCase(p.getEventCategory().getCategory().getCode())
                    || category.equalsIgnoreCase(p.getEventCategory().getCategory().getName())) {
                return true;
            }
        }
        if ("VIP".equalsIgnoreCase(category)) {
            if ((p.getCategory() != null && p.getCategory().toUpperCase().contains("VIP"))
                    || (p.getPassNumber() != null && p.getPassNumber().toUpperCase().contains("VIP"))
                    || (p.getEventCategory() != null && p.getEventCategory().getCategory() != null
                            && p.getEventCategory().getCategory().getName() != null
                            && p.getEventCategory().getCategory().getName().toUpperCase().contains("VIP"))
                    || (p.getEventCategory() != null && p.getEventCategory().getCategory() != null
                            && p.getEventCategory().getCategory().getCode() != null
                            && p.getEventCategory().getCategory().getCode().toUpperCase().contains("VIP"))) {
                return true;
            }
        }
        return false;
    }

    public boolean isNoQrPass(EventPass pass) {
        if (pass == null) {
            return false;
        }
        if ("VIP".equalsIgnoreCase(pass.getCategory())
                || (pass.getPassCategory() != null && "VIP".equalsIgnoreCase(pass.getPassCategory().getCode()))
                || (pass.getCategory() != null && pass.getCategory().toUpperCase().contains("VIP"))
                || (pass.getPassNumber() != null && pass.getPassNumber().toUpperCase().contains("VIP"))
                || (pass.getEventCategory() != null && pass.getEventCategory().getCategory() != null
                        && pass.getEventCategory().getCategory().getName() != null
                        && pass.getEventCategory().getCategory().getName().toUpperCase().contains("VIP"))
                || (pass.getEventCategory() != null && pass.getEventCategory().getCategory() != null
                        && pass.getEventCategory().getCategory().getCode() != null
                        && pass.getEventCategory().getCategory().getCode().toUpperCase().contains("VIP"))) {
            return true;
        }
        if (pass.getEventCategory() != null) {
            if (pass.getEventCategory()
                    .getActivationMode() == com.app.eventmanagmentsystem.model.enums.ActivationMode.NO_QR_WALK_IN
                    || !pass.getEventCategory().isQrRequired()) {
                return true;
            }
        }
        return pass.getTokenHash() == null;
    }

    public byte[] generateExcelTemplate() {
        try (Workbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.createSheet("Attendees");

            // Header Style
            Font headerFont = workbook.createFont();
            headerFont.setBold(true);
            headerFont.setColor(IndexedColors.WHITE.getIndex());

            CellStyle headerStyle = workbook.createCellStyle();
            headerStyle.setFont(headerFont);
            headerStyle.setFillForegroundColor(IndexedColors.DARK_BLUE.getIndex());
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerStyle.setAlignment(HorizontalAlignment.LEFT);

            // Row 0: Headers
            Row headerRow = sheet.createRow(0);
            String[] columns = { "Full Name", "Email", "Mobile Number", "Organization", "Designation" };
            for (int i = 0; i < columns.length; i++) {
                Cell cell = headerRow.createCell(i);
                cell.setCellValue(columns[i]);
                cell.setCellStyle(headerStyle);
            }

            // Sample Data Rows
            String[][] sampleData = {
                    { "Rahul Sharma", "rahul.sharma@example.com", "9876543210", "Acme Tech Pvt Ltd",
                            "Senior Engineer" },
                    { "Priya Verma", "priya.verma@example.com", "9876543211", "Global Cloud Corp", "Product Manager" },
                    { "Amit Singh", "amit.singh@example.com", "9876543212", "Innovate Design", "UI/UX Designer" }
            };

            CellStyle dataStyle = workbook.createCellStyle();
            dataStyle.setAlignment(HorizontalAlignment.LEFT);

            for (int r = 0; r < sampleData.length; r++) {
                Row row = sheet.createRow(r + 1);
                for (int c = 0; c < sampleData[r].length; c++) {
                    Cell cell = row.createCell(c);
                    cell.setCellValue(sampleData[r][c]);
                    cell.setCellStyle(dataStyle);
                }
            }

            for (int i = 0; i < columns.length; i++) {
                sheet.autoSizeColumn(i);
            }

            workbook.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            log.error("Failed to generate Excel template: {}", e.getMessage(), e);
            throw new InvalidRequestException("Failed to generate Excel template: " + e.getMessage());
        }
    }

    @PreAuthorize("hasAuthority('PASS_VIEW')")
    @Transactional(readOnly = true)
    public BulkActivationPreviewResponse previewBulkActivation(
            UUID eventId,
            MultipartFile file,
            String selectionMode,
            Long fromSequence,
            Long toSequence,
            List<UUID> selectedPassIds) {
        return previewBulkActivation(eventId, file, selectionMode, null, fromSequence, toSequence, selectedPassIds);
    }

    @PreAuthorize("hasAuthority('PASS_VIEW')")
    @Transactional(readOnly = true)
    public BulkActivationPreviewResponse previewBulkActivation(
            UUID eventId,
            MultipartFile file,
            String selectionMode,
            String category,
            Long fromSequence,
            Long toSequence,
            List<UUID> selectedPassIds) {

        Event event = eventRepository.findById(eventId)
                .orElseThrow(() -> new ResourceNotFoundException("Event", eventId.toString()));

        if (event.getStatus() == EventStatus.CANCELLED) {
            throw new InvalidRequestException("Cannot activate passes for a cancelled event.");
        }

        if (file == null || file.isEmpty()) {
            throw new InvalidRequestException("Please upload an Excel spreadsheet (.xlsx or .xls).");
        }

        String filename = file.getOriginalFilename();
        if (filename == null
                || (!filename.toLowerCase().endsWith(".xlsx") && !filename.toLowerCase().endsWith(".xls"))) {
            throw new InvalidRequestException("Unsupported file type. Please upload an Excel file (.xlsx or .xls).");
        }

        // 1. Parse Excel file
        List<ParsedRow> parsedRows = parseExcelRows(file);
        if (parsedRows.isEmpty()) {
            throw new InvalidRequestException("Uploaded spreadsheet is empty. Please provide attendee data rows.");
        }
        if (parsedRows.size() > 50) {
            throw new InvalidRequestException("Maximum batch size is 50 attendees per bulk activation.");
        }

        // 2. Fetch target passes according to selectionMode
        String effectiveMode = selectionMode != null ? selectionMode.toUpperCase() : "AUTO";
        List<EventPass> targetPasses;

        if ("RANGE".equals(effectiveMode)) {
            if (fromSequence == null || toSequence == null) {
                throw new InvalidRequestException("fromSequence and toSequence are required for RANGE selection.");
            }
            if (fromSequence > toSequence) {
                throw new InvalidRequestException("fromSequence cannot be greater than toSequence.");
            }
            if ((toSequence - fromSequence + 1) > 50) {
                throw new InvalidRequestException("Maximum sequence range is 50 passes per bulk activation.");
            }
            targetPasses = passRepository.findByEventIdAndSequenceNumberBetweenOrderBySequenceNumberAsc(eventId,
                    fromSequence, toSequence);
            if (category != null && !category.isBlank() && !"ALL".equalsIgnoreCase(category)) {
                targetPasses = targetPasses.stream()
                        .filter(p -> matchesCategory(p, category))
                        .collect(Collectors.toList());
            }
        } else if ("INDIVIDUAL".equals(effectiveMode)) {
            if (selectedPassIds == null || selectedPassIds.isEmpty()) {
                throw new InvalidRequestException("selectedPassIds cannot be empty for INDIVIDUAL selection.");
            }
            if (selectedPassIds.size() > 50) {
                throw new InvalidRequestException("Maximum selection is 50 passes per bulk activation.");
            }
            targetPasses = passRepository.findByEventIdAndIdIn(eventId, selectedPassIds);
            targetPasses.sort(Comparator.comparing(p -> p.getSequenceNumber() != null ? p.getSequenceNumber() : 0L));
            if (category != null && !category.isBlank() && !"ALL".equalsIgnoreCase(category)) {
                targetPasses = targetPasses.stream()
                        .filter(p -> matchesCategory(p, category))
                        .collect(Collectors.toList());
            }
        } else { // AUTO mode: grab earliest unactivated passes or sequential passes
            List<EventPass> unactivated = passRepository.findByEventIdAndStatusOrderBySequenceNumberAsc(eventId,
                    PassStatus.NOT_ACTIVATED);
            if (category != null && !category.isBlank() && !"ALL".equalsIgnoreCase(category)) {
                unactivated = unactivated.stream()
                        .filter(p -> matchesCategory(p, category))
                        .collect(Collectors.toList());
            }
            if (unactivated.size() > parsedRows.size()) {
                targetPasses = unactivated.subList(0, parsedRows.size());
            } else {
                targetPasses = unactivated;
            }
        }

        // 3. Match rows to passes and analyze conflicts
        List<AssignmentPreviewItem> previewItems = new ArrayList<>();
        Set<String> seenMobilesInSpreadsheet = new HashSet<>();
        int eligibleCount = 0;
        int conflictActivatedCount = 0;
        int conflictRevokedCount = 0;
        int conflictAttendeeExistsCount = 0;
        int invalidRowCount = 0;

        int maxRows = Math.max(parsedRows.size(), targetPasses.size());

        for (int i = 0; i < maxRows; i++) {
            ParsedRow attendeeRow = i < parsedRows.size() ? parsedRows.get(i) : null;
            EventPass pass = i < targetPasses.size() ? targetPasses.get(i) : null;

            int rowNumber = attendeeRow != null ? attendeeRow.rowNumber : (i + 1);
            String resultStatus = "ELIGIBLE";
            String conflictReason = null;

            // Check if attendee row exists
            if (attendeeRow == null) {
                resultStatus = "UNMATCHED_PASS";
                conflictReason = "Pass in selected series has no corresponding attendee in upload.";
            } else if (pass == null) {
                resultStatus = "INVALID_DATA";
                conflictReason = "No pass available in the selected range for this attendee.";
                invalidRowCount++;
            } else {
                // Check row validity
                if (attendeeRow.fullName == null || attendeeRow.fullName.trim().isEmpty()) {
                    resultStatus = "INVALID_DATA";
                    conflictReason = "Attendee Full Name is required.";
                    invalidRowCount++;
                } else if (attendeeRow.email == null || !EMAIL_PATTERN.matcher(attendeeRow.email).matches()) {
                    resultStatus = "INVALID_DATA";
                    conflictReason = "Valid email address is required.";
                    invalidRowCount++;
                } else if (attendeeRow.mobileNumber == null || !PhoneNumberUtil.isValid(attendeeRow.mobileNumber)) {
                    resultStatus = "INVALID_DATA";
                    conflictReason = "Valid mobile number is required.";
                    invalidRowCount++;
                } else {
                    String normMobile = PhoneNumberUtil.normalize(attendeeRow.mobileNumber);
                    if (seenMobilesInSpreadsheet.contains(normMobile)) {
                        resultStatus = "INVALID_DATA";
                        conflictReason = "Duplicate mobile number within uploaded spreadsheet.";
                        invalidRowCount++;
                    } else {
                        seenMobilesInSpreadsheet.add(normMobile);

                        // Check Pass Status
                        if (pass.getStatus() == PassStatus.REVOKED) {
                            resultStatus = "CONFLICT_REVOKED";
                            conflictReason = "Pass is revoked and cannot be activated.";
                            conflictRevokedCount++;
                        } else if (pass.getStatus() == PassStatus.ACTIVATED) {
                            resultStatus = "CONFLICT_ALREADY_ACTIVATED";
                            String existingHolder = pass.getAttendee() != null ? pass.getAttendee().getFullName()
                                    : "another attendee";
                            conflictReason = "Pass is already activated for " + existingHolder + ".";
                            conflictActivatedCount++;
                        } else if (attendeeRepository.existsByEventIdAndNormalizedMobileNumber(eventId, normMobile)) {
                            resultStatus = "CONFLICT_ATTENDEE_EXISTS";
                            conflictReason = "Attendee with mobile number " + attendeeRow.mobileNumber
                                    + " is already registered for this event.";
                            conflictAttendeeExistsCount++;
                        } else {
                            resultStatus = "ELIGIBLE";
                            eligibleCount++;
                        }
                    }
                }
            }

            AssignmentPreviewItem item = AssignmentPreviewItem.builder()
                    .rowNumber(rowNumber)
                    .passId(pass != null ? pass.getId() : null)
                    .passNumber(pass != null ? pass.getPassNumber() : null)
                    .sequenceNumber(pass != null ? pass.getSequenceNumber() : null)
                    .currentPassStatus(pass != null ? pass.getStatus() : null)
                    .existingAttendeeName(
                            pass != null && pass.getAttendee() != null ? pass.getAttendee().getFullName() : null)
                    .attendeeFullName(attendeeRow != null ? attendeeRow.fullName : null)
                    .attendeeEmail(attendeeRow != null ? attendeeRow.email : null)
                    .attendeeMobileNumber(attendeeRow != null ? attendeeRow.mobileNumber : null)
                    .attendeeOrganization(attendeeRow != null ? attendeeRow.organization : null)
                    .attendeeDesignation(attendeeRow != null ? attendeeRow.designation : null)
                    .resultStatus(resultStatus)
                    .conflictReason(conflictReason)
                    .build();

            previewItems.add(item);
        }

        boolean countMismatch = parsedRows.size() != targetPasses.size();
        boolean canConfirm = !countMismatch && invalidRowCount == 0 && conflictActivatedCount == 0
                && conflictRevokedCount == 0 && conflictAttendeeExistsCount == 0 && eligibleCount == parsedRows.size();

        String rejectionReason = null;
        if (!canConfirm) {
            if (countMismatch) {
                rejectionReason = String.format(
                        "Count mismatch: %d attendees uploaded but %d passes selected in series.",
                        parsedRows.size(), targetPasses.size());
            } else if (conflictActivatedCount > 0) {
                rejectionReason = conflictActivatedCount + " pass(es) in the selected series are already activated.";
            } else if (conflictRevokedCount > 0) {
                rejectionReason = conflictRevokedCount + " pass(es) in the selected series are revoked.";
            } else if (conflictAttendeeExistsCount > 0) {
                rejectionReason = conflictAttendeeExistsCount + " attendee(s) are already registered for this event.";
            } else if (invalidRowCount > 0) {
                rejectionReason = invalidRowCount + " spreadsheet row(s) contain validation errors.";
            }
        }

        String batchId = "BATCH-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();

        return BulkActivationPreviewResponse.builder()
                .batchId(batchId)
                .eventId(event.getId())
                .eventName(event.getName())
                .eventCode(event.getEventCode())
                .selectionMode(effectiveMode)
                .fromSequence(fromSequence)
                .toSequence(toSequence)
                .totalUploadedRows(parsedRows.size())
                .totalTargetPasses(targetPasses.size())
                .eligibleCount(eligibleCount)
                .conflictActivatedCount(conflictActivatedCount)
                .conflictRevokedCount(conflictRevokedCount)
                .conflictAttendeeExistsCount(conflictAttendeeExistsCount)
                .invalidRowCount(invalidRowCount)
                .canConfirm(canConfirm)
                .rejectionReason(rejectionReason)
                .items(previewItems)
                .generatedAt(Instant.now())
                .build();
    }

    @PreAuthorize("hasAuthority('PASS_ACTIVATE')")
    @Transactional
    public BulkActivationConfirmResponse confirmBulkActivation(BulkActivationConfirmRequest request) {
        Event event = eventRepository.findById(request.getEventId())
                .orElseThrow(() -> new ResourceNotFoundException("Event", request.getEventId().toString()));

        if (event.getStatus() == EventStatus.CANCELLED) {
            throw new InvalidRequestException("Cannot activate passes for a cancelled event.");
        }

        Instant now = Instant.now();
        if (event.getActivationStartsAt() != null && now.isBefore(event.getActivationStartsAt())) {
            throw new InvalidRequestException("Pass activation window has not opened yet.");
        }
        if (event.getActivationEndsAt() != null && now.isAfter(event.getActivationEndsAt())) {
            throw new InvalidRequestException("Pass activation window has closed.");
        }

        List<BulkActivationAssignmentDto> assignments = request.getAssignments();
        if (assignments == null || assignments.isEmpty()) {
            throw new InvalidRequestException("Assignments list cannot be empty.");
        }
        if (assignments.size() > 50) {
            throw new InvalidRequestException("Maximum batch size is 50 passes per bulk activation.");
        }

        // Check for duplicate mobile numbers within the request batch
        Set<String> mobilesInBatch = new HashSet<>();
        for (BulkActivationAssignmentDto a : assignments) {
            if (a.getAttendeeMobileNumber() == null || !PhoneNumberUtil.isValid(a.getAttendeeMobileNumber())) {
                throw new InvalidRequestException(
                        "Valid mobile number is required for attendee " + a.getAttendeeFullName());
            }
            String norm = PhoneNumberUtil.normalize(a.getAttendeeMobileNumber());
            if (!mobilesInBatch.add(norm)) {
                throw new DuplicateResourceException(
                        "Duplicate mobile number in activation batch: " + a.getAttendeeMobileNumber());
            }
        }

        // Collect pass IDs to lock
        List<UUID> passIds = assignments.stream().map(BulkActivationAssignmentDto::getPassId)
                .collect(Collectors.toList());

        // Pessimistic Write Lock on all target passes to prevent concurrent state
        // changes
        List<EventPass> lockedPasses = passRepository.findAllByIdForUpdate(passIds);
        Map<UUID, EventPass> passMap = lockedPasses.stream().collect(Collectors.toMap(EventPass::getId, p -> p));

        if (lockedPasses.size() != passIds.size()) {
            throw new InvalidRequestException("One or more requested passes could not be found.");
        }

        // Strict All-or-Nothing re-validation under lock
        for (BulkActivationAssignmentDto a : assignments) {
            EventPass pass = passMap.get(a.getPassId());
            if (pass == null) {
                throw new InvalidRequestException("Pass " + a.getPassId() + " not found.");
            }
            if (!pass.getEvent().getId().equals(event.getId())) {
                throw new InvalidRequestException("Pass " + pass.getPassNumber() + " belongs to a different event.");
            }
            if (pass.getStatus() == PassStatus.REVOKED) {
                throw new InvalidRequestException("Cannot activate revoked pass " + pass.getPassNumber() + ".");
            }
            if (pass.getStatus() == PassStatus.ACTIVATED) {
                throw new InvalidRequestException("Pass " + pass.getPassNumber() + " is already activated.");
            }

            String normMobile = PhoneNumberUtil.normalize(a.getAttendeeMobileNumber());
            if (attendeeRepository.existsByEventIdAndNormalizedMobileNumber(event.getId(), normMobile)) {
                throw new DuplicateResourceException(
                        "This mobile number is already registered for this event. Please use the registered attendee's existing pass or contact the event organizer.");
            }
        }

        // Apply all activations transactionally
        List<String> activatedPassNumbers = new ArrayList<>(assignments.size());
        int emailsQueued = 0;
        int whatsAppQueued = 0;

        for (BulkActivationAssignmentDto a : assignments) {
            EventPass pass = passMap.get(a.getPassId());

            Attendee attendee = new Attendee();
            attendee.setEvent(event);
            attendee.setFullName(a.getAttendeeFullName().trim());
            attendee.setEmail(a.getAttendeeEmail().toLowerCase().trim());
            attendee.setMobileNumber(a.getAttendeeMobileNumber());
            attendee.setOrganization(a.getAttendeeOrganization());
            attendee.setDesignation(a.getAttendeeDesignation());
            attendee.setRegistrationStatus(RegistrationStatus.CONFIRMED);
            attendee.setRegisteredAt(now);
            Attendee savedAttendee = attendeeRepository.save(attendee);

            pass.setAttendee(savedAttendee);
            pass.setStatus(PassStatus.ACTIVATED);
            pass.setActivatedAt(now);
            EventPass savedPass = passRepository.save(pass);

            if (passImageService != null) {
                passImageService.invalidateWhatsAppPassImage(savedPass.getId());
            }

            // Enqueue transactional outbox email
            if (enqueueActivationEmail(savedPass, savedAttendee)) {
                emailsQueued++;
            }

            // Enqueue WhatsApp pass activation confirmation (same transaction, independent
            // of email)
            try {
                if (whatsAppNotificationService.enqueuePassActivation(savedPass, savedAttendee)) {
                    whatsAppQueued++;
                }
            } catch (Exception e) {
                log.error("Failed to enqueue WhatsApp pass activation notification for pass {}: {}", savedPass.getId(),
                        e.getMessage());
            }

            activatedPassNumbers.add(savedPass.getPassNumber());
        }

        String batchReference = request.getBatchId() != null ? request.getBatchId()
                : "BATCH-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();

        auditLogService.log("PASS_BULK_ACTIVATE", "EventPass", batchReference,
                event.getId().toString(), AuditOutcome.SUCCESS, null,
                "Bulk activated " + assignments.size() + " passes for event " + event.getEventCode());

        return BulkActivationConfirmResponse.builder()
                .batchReference(batchReference)
                .eventId(event.getId())
                .eventName(event.getName())
                .activatedCount(assignments.size())
                .emailsQueued(emailsQueued)
                .whatsAppQueued(whatsAppQueued)
                .completedAt(now)
                .activatedPassNumbers(activatedPassNumbers)
                .build();
    }

    private boolean enqueueActivationEmail(EventPass pass, Attendee attendee) {
        try {
            EmailOutbox outbox = new EmailOutbox();
            outbox.setRecipientEmail(attendee.getEmail());
            outbox.setRecipientName(attendee.getFullName());
            outbox.setNotificationType(NotificationType.PASS_ACTIVATION);
            outbox.setReferenceId(pass.getId().toString());
            outbox.setStatus(EmailOutboxStatus.PENDING);
            outbox.setMaxAttempts(5);
            String catName = pass.getPassCategory() != null ? pass.getPassCategory().getName()
                    : (pass.getCategory() != null ? pass.getCategory() : "STUDENT");
            String safeEventName = pass.getEvent() != null && pass.getEvent().getName() != null
                    ? pass.getEvent().getName().replace("\"", "\\\"")
                    : "";
            String safeAttendeeName = attendee.getFullName() != null
                    ? attendee.getFullName().replace("\"", "\\\"")
                    : "";
            outbox.setPayload(String.format(
                    "{\"passNumber\":\"%s\",\"category\":\"%s\",\"eventId\":\"%s\",\"eventName\":\"%s\",\"attendeeName\":\"%s\"}",
                    pass.getPassNumber(), catName, pass.getEvent().getId(), safeEventName, safeAttendeeName));
            emailOutboxRepository.save(outbox);
            return true;
        } catch (Exception e) {
            log.error("Failed to enqueue activation email for pass {}: {}", pass.getId(), e.getMessage());
            return false;
        }
    }

    private List<ParsedRow> parseExcelRows(MultipartFile file) {
        List<ParsedRow> rows = new ArrayList<>();
        try (InputStream is = file.getInputStream(); Workbook workbook = WorkbookFactory.create(is)) {
            Sheet sheet = workbook.getSheetAt(0);
            if (sheet == null) {
                return rows;
            }

            int headerRowIndex = 0;
            Row headerRow = sheet.getRow(headerRowIndex);
            if (headerRow == null) {
                return rows;
            }

            // Map header column names to indexes
            Map<String, Integer> colMap = new HashMap<>();
            for (Cell cell : headerRow) {
                String val = getCellStringValue(cell).toLowerCase().replaceAll("[^a-z]", "");
                if (val.contains("name"))
                    colMap.put("name", cell.getColumnIndex());
                else if (val.contains("email") || val.contains("mail"))
                    colMap.put("email", cell.getColumnIndex());
                else if (val.contains("mobile") || val.contains("phone") || val.contains("contact"))
                    colMap.put("mobile", cell.getColumnIndex());
                else if (val.contains("org") || val.contains("company"))
                    colMap.put("org", cell.getColumnIndex());
                else if (val.contains("desig") || val.contains("role") || val.contains("title"))
                    colMap.put("desig", cell.getColumnIndex());
            }

            int nameCol = colMap.getOrDefault("name", 0);
            int emailCol = colMap.getOrDefault("email", 1);
            int mobileCol = colMap.getOrDefault("mobile", 2);
            int orgCol = colMap.getOrDefault("org", 3);
            int desigCol = colMap.getOrDefault("desig", 4);

            int lastRow = sheet.getLastRowNum();
            for (int r = headerRowIndex + 1; r <= lastRow; r++) {
                Row row = sheet.getRow(r);
                if (row == null)
                    continue;

                String name = getCellStringValue(row.getCell(nameCol));
                String email = getCellStringValue(row.getCell(emailCol));
                String mobile = getCellStringValue(row.getCell(mobileCol));
                String org = getCellStringValue(row.getCell(orgCol));
                String desig = getCellStringValue(row.getCell(desigCol));

                // Skip completely blank rows
                if (name.isEmpty() && email.isEmpty() && mobile.isEmpty()) {
                    continue;
                }

                rows.add(new ParsedRow(r + 1, name, email, mobile, org, desig));
            }
        } catch (Exception e) {
            log.error("Failed to read Excel workbook: {}", e.getMessage(), e);
            throw new InvalidRequestException(
                    "Failed to read Excel file. Please ensure it is a valid .xlsx or .xls file.");
        }
        return rows;
    }

    private String getCellStringValue(Cell cell) {
        if (cell == null)
            return "";
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) {
            type = cell.getCachedFormulaResultType();
        }
        switch (type) {
            case STRING:
                return cell.getStringCellValue().trim();
            case NUMERIC:
                // If it's a mobile number or integer
                double num = cell.getNumericCellValue();
                if (num == Math.floor(num)) {
                    return String.format("%.0f", num);
                }
                return String.valueOf(num);
            case BOOLEAN:
                return String.valueOf(cell.getBooleanCellValue());
            default:
                return "";
        }
    }

    private static class ParsedRow {
        final int rowNumber;
        final String fullName;
        final String email;
        final String mobileNumber;
        final String organization;
        final String designation;

        ParsedRow(int rowNumber, String fullName, String email, String mobileNumber, String organization,
                String designation) {
            this.rowNumber = rowNumber;
            this.fullName = fullName;
            this.email = email;
            this.mobileNumber = mobileNumber;
            this.organization = organization;
            this.designation = designation;
        }
    }
}
