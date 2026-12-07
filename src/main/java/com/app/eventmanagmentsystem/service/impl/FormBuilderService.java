package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.exceptions.InvalidRequestException;
import com.app.eventmanagmentsystem.exceptions.ResourceNotFoundException;
import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.FieldType;
import com.app.eventmanagmentsystem.payload.attendee.AttendeeFormDetailDto;
import com.app.eventmanagmentsystem.payload.category.FormFieldDto;
import com.app.eventmanagmentsystem.payload.category.FormSchemaResponse;
import com.app.eventmanagmentsystem.payload.category.FormVersionResponse;
import com.app.eventmanagmentsystem.payload.category.PublishFormVersionResponse;
import com.app.eventmanagmentsystem.repository.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class FormBuilderService {

    private final FormFieldConfigRepository formFieldConfigRepository;
    private final RegistrationFormVersionRepository registrationFormVersionRepository;
    private final EventPassCategoryRepository eventPassCategoryRepository;
    private final AttendeeRegistrationAnswerRepository attendeeRegistrationAnswerRepository;
    private final ObjectMapper objectMapper;

    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9+_.-]+@(.+)$");
    private static final Pattern PHONE_PATTERN = Pattern.compile("^[0-9+\\-()\\s]{7,20}$");

    @PreAuthorize("hasAuthority('REGISTRATION_FORM_VIEW') or hasAuthority('EVENT_VIEW') or hasAuthority('SUPER_ADMIN')")
    @Transactional(readOnly = true)
    public List<FormFieldDto> getDraftFields(UUID eventPassCategoryId) {
        EventPassCategory epc = eventPassCategoryRepository.findById(eventPassCategoryId)
                .orElseThrow(() -> new ResourceNotFoundException("EventPassCategory", eventPassCategoryId.toString()));

        List<FormFieldConfig> configs = formFieldConfigRepository.findByEventPassCategoryIdOrderByDisplayOrderAsc(eventPassCategoryId);
        if (configs.isEmpty()) {
            return getDefaultFieldsForCategory(epc.getPassCategory() != null ? epc.getPassCategory().getCode() : "OTHER");
        }

        return configs.stream().map(this::toDto).collect(Collectors.toList());
    }

    @PreAuthorize("hasAuthority('REGISTRATION_FORM_UPDATE') or hasAuthority('EVENT_UPDATE') or hasAuthority('SUPER_ADMIN')")
    @Transactional
    public List<FormFieldDto> saveDraftFields(UUID eventPassCategoryId, List<FormFieldDto> fieldDtos) {
        EventPassCategory epc = eventPassCategoryRepository.findById(eventPassCategoryId)
                .orElseThrow(() -> new ResourceNotFoundException("EventPassCategory", eventPassCategoryId.toString()));

        if (fieldDtos == null || fieldDtos.isEmpty()) {
            throw new InvalidRequestException("At least one form field must be defined.");
        }

        // Validate uniqueness of field keys
        Set<String> keys = new HashSet<>();
        for (FormFieldDto dto : fieldDtos) {
            String k = dto.getFieldKey() != null ? dto.getFieldKey().trim().toLowerCase() : "";
            if (k.isEmpty()) {
                throw new InvalidRequestException("Field key cannot be empty.");
            }
            if (!keys.add(k)) {
                throw new InvalidRequestException("Duplicate field key: " + dto.getFieldKey());
            }
        }

        // Clear existing draft configs and replace with new
        formFieldConfigRepository.deleteByEventPassCategoryId(eventPassCategoryId);

        List<FormFieldConfig> savedConfigs = new ArrayList<>();
        int order = 1;
        for (FormFieldDto dto : fieldDtos) {
            FormFieldConfig config = new FormFieldConfig();
            config.setEventPassCategory(epc);
            config.setFieldKey(dto.getFieldKey().trim());
            config.setLabel(dto.getLabel().trim());
            config.setDescription(dto.getDescription());
            config.setPlaceholder(dto.getPlaceholder());
            config.setFieldType(dto.getFieldType() != null ? dto.getFieldType() : FieldType.TEXT);
            config.setRequired(dto.isRequired());
            config.setVisible(dto.isVisible());
            config.setDisplayOrder(dto.getDisplayOrder() > 0 ? dto.getDisplayOrder() : order++);
            config.setDefaultValue(dto.getDefaultValue());

            if (dto.getValidationRules() != null) {
                if (dto.getValidationRules().isTextual()) {
                    config.setValidationRules(dto.getValidationRules().asText());
                } else {
                    config.setValidationRules(dto.getValidationRules().toString());
                }
            } else {
                config.setValidationRules(null);
            }

            if (dto.getOptions() != null && !dto.getOptions().isEmpty()) {
                config.setOptions(String.join(", ", dto.getOptions()));
            } else {
                config.setOptions(null);
            }

            config.setActive(dto.isActive());
            savedConfigs.add(formFieldConfigRepository.save(config));
        }

        log.info("Saved {} draft form fields for EventPassCategory {}", savedConfigs.size(), eventPassCategoryId);
        return savedConfigs.stream().map(this::toDto).collect(Collectors.toList());
    }

    @PreAuthorize("hasAuthority('REGISTRATION_FORM_UPDATE') or hasAuthority('EVENT_UPDATE') or hasAuthority('SUPER_ADMIN')")
    @Transactional
    public void deleteField(UUID fieldConfigId) {
        if (!formFieldConfigRepository.existsById(fieldConfigId)) {
            throw new ResourceNotFoundException("FormFieldConfig", fieldConfigId.toString());
        }
        formFieldConfigRepository.deleteById(fieldConfigId);
    }

    @PreAuthorize("hasAuthority('REGISTRATION_FORM_PUBLISH') or hasAuthority('EVENT_UPDATE') or hasAuthority('SUPER_ADMIN')")
    @Transactional
    public PublishFormVersionResponse publishFormVersion(UUID eventPassCategoryId, String changelog) {
        EventPassCategory epc = eventPassCategoryRepository.findById(eventPassCategoryId)
                .orElseThrow(() -> new ResourceNotFoundException("EventPassCategory", eventPassCategoryId.toString()));

        List<FormFieldDto> draftFields = getDraftFields(eventPassCategoryId);
        if (draftFields.isEmpty()) {
            throw new InvalidRequestException("Cannot publish an empty form. Add at least one field.");
        }

        int maxVersion = registrationFormVersionRepository.findMaxVersionNumberByEventPassCategoryId(eventPassCategoryId);
        int nextVersion = maxVersion + 1;

        String schemaJson;
        try {
            schemaJson = objectMapper.writeValueAsString(draftFields);
        } catch (Exception e) {
            throw new InvalidRequestException("Failed to serialize form schema: " + e.getMessage());
        }

        RegistrationFormVersion version = new RegistrationFormVersion();
        version.setEventPassCategory(epc);
        version.setVersionNumber(nextVersion);
        version.setPublished(true);
        version.setSchemaSnapshot(schemaJson);

        RegistrationFormVersion savedVersion = registrationFormVersionRepository.save(version);

        epc.setPublishedFormVersion(savedVersion);
        eventPassCategoryRepository.save(epc);

        log.info("Published form version {} for EventPassCategory {}", nextVersion, eventPassCategoryId);

        return PublishFormVersionResponse.builder()
                .versionId(savedVersion.getId())
                .eventPassCategoryId(eventPassCategoryId)
                .versionNumber(savedVersion.getVersionNumber())
                .published(savedVersion.isPublished())
                .fieldCount(draftFields.size())
                .changelog(changelog)
                .publishedAt(savedVersion.getCreatedAt())
                .build();
    }

    @Transactional(readOnly = true)
    public FormSchemaResponse getPublishedFormSchema(UUID eventPassCategoryId) {
        EventPassCategory epc = eventPassCategoryRepository.findById(eventPassCategoryId)
                .orElseThrow(() -> new ResourceNotFoundException("EventPassCategory", eventPassCategoryId.toString()));

        RegistrationFormVersion version = epc.getPublishedFormVersion();
        if (version == null) {
            version = registrationFormVersionRepository
                    .findTopByEventPassCategoryIdAndPublishedTrueOrderByVersionNumberDesc(eventPassCategoryId)
                    .orElse(null);
        }

        if (version == null) {
            // Fallback to default fields
            List<FormFieldDto> defaultFields = getDefaultFieldsForCategory(
                    epc.getPassCategory() != null ? epc.getPassCategory().getCode() : "OTHER");
            return FormSchemaResponse.builder()
                    .eventPassCategoryId(eventPassCategoryId)
                    .versionNumber(0)
                    .published(false)
                    .fields(defaultFields)
                    .build();
        }

        List<FormFieldDto> fields = parseSchemaSnapshot(version.getSchemaSnapshot());
        return FormSchemaResponse.builder()
                .versionId(version.getId())
                .eventPassCategoryId(eventPassCategoryId)
                .versionNumber(version.getVersionNumber())
                .published(version.isPublished())
                .schemaSnapshot(version.getSchemaSnapshot())
                .fields(fields)
                .build();
    }

    @Transactional(readOnly = true)
    public List<FormVersionResponse> getVersionHistory(UUID eventPassCategoryId) {
        List<RegistrationFormVersion> versions = registrationFormVersionRepository
                .findByEventPassCategoryIdOrderByVersionNumberDesc(eventPassCategoryId);
        return versions.stream().map(v -> {
            List<FormFieldDto> fields = parseSchemaSnapshot(v.getSchemaSnapshot());
            return FormVersionResponse.builder()
                    .id(v.getId())
                    .versionId(v.getId())
                    .eventPassCategoryId(eventPassCategoryId)
                    .versionNumber(v.getVersionNumber())
                    .published(v.isPublished())
                    .publishedAt(v.getCreatedAt())
                    .createdAt(v.getCreatedAt())
                    .fields(fields)
                    .fieldCount(fields != null ? fields.size() : 0)
                    .schemaSnapshot(v.getSchemaSnapshot())
                    .build();
        }).collect(Collectors.toList());
    }

    public List<FormFieldDto> parseSchemaSnapshot(String schemaJson) {
        if (schemaJson == null || schemaJson.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(schemaJson, new TypeReference<List<FormFieldDto>>() {});
        } catch (Exception e) {
            log.error("Failed to parse schema snapshot JSON: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    public void validateAnswersAgainstSchema(RegistrationFormVersion version, Map<String, Object> answers) {
        if (version == null || version.getSchemaSnapshot() == null) {
            return;
        }

        List<FormFieldDto> fields = parseSchemaSnapshot(version.getSchemaSnapshot());
        Map<String, Object> safeAnswers = answers != null ? answers : Collections.emptyMap();

        for (FormFieldDto field : fields) {
            if (!field.isVisible() || !field.isActive()) {
                continue;
            }

            Object value = safeAnswers.get(field.getFieldKey());
            String strVal = value != null ? String.valueOf(value).trim() : "";

            if (field.isRequired() && strVal.isEmpty()) {
                throw new InvalidRequestException(field.getLabel() + " is required.");
            }

            if (!strVal.isEmpty()) {
                validateFieldValue(field, strVal);
            }
        }
    }

    public void validateFieldValue(FormFieldDto field, String strVal) {
        switch (field.getFieldType()) {
            case EMAIL:
                if (!EMAIL_PATTERN.matcher(strVal).matches()) {
                    throw new InvalidRequestException(field.getLabel() + " must be a valid email address.");
                }
                break;
            case PHONE:
                if (!PHONE_PATTERN.matcher(strVal).matches()) {
                    throw new InvalidRequestException(field.getLabel() + " must be a valid phone number.");
                }
                break;
            case NUMBER:
                try {
                    Double.parseDouble(strVal);
                } catch (NumberFormatException e) {
                    throw new InvalidRequestException(field.getLabel() + " must be a numeric value.");
                }
                break;
            case SELECT:
            case RADIO:
                if (field.getOptions() != null && !field.getOptions().isEmpty()) {
                    List<String> validOptions = field.getOptions().stream()
                            .map(String::trim)
                            .map(String::toLowerCase)
                            .collect(Collectors.toList());
                    if (!validOptions.contains(strVal.toLowerCase())) {
                        throw new InvalidRequestException("Selected option for " + field.getLabel() + " is invalid.");
                    }
                }
                break;
            default:
                break;
        }
    }

    @Transactional
    public void saveAttendeeAnswers(Attendee attendee, EventPass pass, RegistrationFormVersion version, Map<String, Object> answers) {
        if (answers == null || answers.isEmpty()) {
            return;
        }

        List<AttendeeRegistrationAnswer> toSave = new ArrayList<>();
        answers.forEach((key, val) -> {
            if (val != null) {
                AttendeeRegistrationAnswer answer = new AttendeeRegistrationAnswer();
                answer.setPass(pass);
                answer.setAttendee(attendee);
                answer.setFormVersion(version);
                answer.setFieldKey(key);
                answer.setFieldValue(String.valueOf(val));
                toSave.add(answer);
            }
        });

        if (!toSave.isEmpty()) {
            attendeeRegistrationAnswerRepository.saveAll(toSave);
        }
    }

    private FormFieldDto toDto(FormFieldConfig config) {
        List<String> optionsList = null;
        if (config.getOptions() != null && !config.getOptions().isBlank()) {
            optionsList = Arrays.stream(config.getOptions().split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
        }

        JsonNode valRulesNode = null;
        if (config.getValidationRules() != null && !config.getValidationRules().isBlank()) {
            try {
                valRulesNode = objectMapper.readTree(config.getValidationRules());
            } catch (Exception e) {
                valRulesNode = new TextNode(config.getValidationRules());
            }
        }

        return FormFieldDto.builder()
                .id(config.getId())
                .fieldKey(config.getFieldKey())
                .label(config.getLabel())
                .description(config.getDescription())
                .placeholder(config.getPlaceholder())
                .fieldType(config.getFieldType())
                .required(config.isRequired())
                .visible(config.isVisible())
                .displayOrder(config.getDisplayOrder())
                .defaultValue(config.getDefaultValue())
                .validationRules(valRulesNode)
                .options(optionsList)
                .active(config.isActive())
                .build();
    }

    public List<FormFieldDto> getDefaultFieldsForCategory(String categoryCode) {
        List<FormFieldDto> list = new ArrayList<>();
        int order = 1;

        list.add(FormFieldDto.builder()
                .fieldKey("fullName")
                .label("Full Name")
                .placeholder("Enter your full name")
                .fieldType(FieldType.TEXT)
                .required(true)
                .visible(true)
                .displayOrder(order++)
                .active(true)
                .build());

        list.add(FormFieldDto.builder()
                .fieldKey("email")
                .label("Email Address")
                .placeholder("e.g. name@example.com")
                .fieldType(FieldType.EMAIL)
                .required(true)
                .visible(true)
                .displayOrder(order++)
                .active(true)
                .build());

        list.add(FormFieldDto.builder()
                .fieldKey("mobileNumber")
                .label("Mobile Number")
                .placeholder("e.g. +91 9876543210")
                .fieldType(FieldType.PHONE)
                .required(false)
                .visible(true)
                .displayOrder(order++)
                .active(true)
                .build());

        if ("STUDENT".equalsIgnoreCase(categoryCode)) {
            list.add(FormFieldDto.builder()
                    .fieldKey("college")
                    .label("College or institution")
                    .placeholder("Enter your institution name")
                    .fieldType(FieldType.TEXT)
                    .required(true)
                    .visible(true)
                    .displayOrder(order++)
                    .active(true)
                    .build());

            list.add(FormFieldDto.builder()
                    .fieldKey("course")
                    .label("Course / Degree")
                    .placeholder("e.g. B.Tech Computer Science")
                    .fieldType(FieldType.TEXT)
                    .required(true)
                    .visible(true)
                    .displayOrder(order++)
                    .active(true)
                    .build());

            list.add(FormFieldDto.builder()
                    .fieldKey("yearSemester")
                    .label("Year / Semester")
                    .placeholder("e.g. 3rd Year / 5th Sem")
                    .fieldType(FieldType.TEXT)
                    .required(false)
                    .visible(true)
                    .displayOrder(order++)
                    .active(true)
                    .build());

            list.add(FormFieldDto.builder()
                    .fieldKey("studentId")
                    .label("Student ID / Roll No")
                    .placeholder("e.g. CS2024-042")
                    .fieldType(FieldType.TEXT)
                    .required(false)
                    .visible(true)
                    .displayOrder(order++)
                    .active(true)
                    .build());
        } else {
            list.add(FormFieldDto.builder()
                    .fieldKey("organization")
                    .label("Organization / Company")
                    .placeholder("e.g. Acme Corp or Self-employed")
                    .fieldType(FieldType.TEXT)
                    .required(false)
                    .visible(true)
                    .displayOrder(order++)
                    .active(true)
                    .build());

            list.add(FormFieldDto.builder()
                    .fieldKey("designation")
                    .label("Designation / Title")
                    .placeholder("e.g. Software Engineer")
                    .fieldType(FieldType.TEXT)
                    .required(false)
                    .visible(true)
                    .displayOrder(order++)
                    .active(true)
                    .build());
        }

        return list;
    }

    /**
     * Resolved dynamic registration form answers along with human-readable field metadata.
     */
    public record ResolvedAttendeeFormDetails(
            List<AttendeeFormDetailDto> formDetails,
            Map<String, String> dynamicAnswers
    ) {}

    /**
     * Resolves all registration form fields filled by an attendee, combining persisted
     * {@link AttendeeRegistrationAnswer} rows, published/draft form schema metadata for labels & order,
     * and structured {@link Attendee} profile columns without duplicates.
     */
    @Transactional(readOnly = true)
    public ResolvedAttendeeFormDetails resolveAttendeeFormDetails(
            Attendee attendee,
            EventPass pass,
            List<AttendeeRegistrationAnswer> answers,
            Map<UUID, List<FormFieldDto>> categorySchemaCache) {

        List<AttendeeRegistrationAnswer> safeAnswers = answers != null ? answers : Collections.emptyList();
        if (safeAnswers.isEmpty() && attendee == null) {
            return new ResolvedAttendeeFormDetails(Collections.emptyList(), Collections.emptyMap());
        }

        List<FormFieldDto> schemaFields = resolveSchemaFieldsForAnswers(pass, safeAnswers, categorySchemaCache);

        // Index answers by lower-cased fieldKey, preserving original case and insertion order
        Map<String, AttendeeRegistrationAnswer> answerByLowerKey = new LinkedHashMap<>();
        for (AttendeeRegistrationAnswer ans : safeAnswers) {
            if (ans.getFieldKey() == null || ans.getFieldKey().isBlank()) {
                continue;
            }
            String lk = ans.getFieldKey().trim().toLowerCase();
            AttendeeRegistrationAnswer existing = answerByLowerKey.get(lk);
            if (existing == null || ((existing.getFieldValue() == null || existing.getFieldValue().isBlank())
                    && ans.getFieldValue() != null && !ans.getFieldValue().isBlank())) {
                answerByLowerKey.put(lk, ans);
            }
        }

        List<AttendeeFormDetailDto> details = new ArrayList<>();
        Map<String, String> dynamicAnswers = new LinkedHashMap<>();
        Set<String> consumedLowerKeys = new HashSet<>();

        List<FormFieldDto> sortedSchema = schemaFields.stream()
                .sorted(Comparator.comparingInt(FormFieldDto::getDisplayOrder))
                .collect(Collectors.toList());

        for (FormFieldDto field : sortedSchema) {
            String origKey = field.getFieldKey() != null ? field.getFieldKey().trim() : "";
            if (origKey.isEmpty()) {
                continue;
            }
            String lk = origKey.toLowerCase();

            AttendeeRegistrationAnswer matched = answerByLowerKey.get(lk);
            String val = matched != null ? matched.getFieldValue() : null;
            if (val == null || val.isBlank()) {
                val = resolveAttendeeColumnByKey(attendee, lk);
            }

            // Skip redundant organization fallback when it merely mirrors college already captured
            if ("organization".equals(lk) && matched == null && attendee != null
                    && consumedLowerKeys.contains("college")
                    && Objects.equals(trimToNull(attendee.getCollege()), trimToNull(val))) {
                continue;
            }

            if (val != null && !val.isBlank()) {
                String trimmedVal = val.trim();
                String label = (field.getLabel() != null && !field.getLabel().isBlank())
                        ? field.getLabel().trim()
                        : humanizeFieldKey(origKey);
                String type = field.getFieldType() != null ? field.getFieldType().name() : FieldType.TEXT.name();

                details.add(AttendeeFormDetailDto.builder()
                        .fieldKey(origKey)
                        .label(label)
                        .fieldType(type)
                        .value(trimmedVal)
                        .displayOrder(field.getDisplayOrder())
                        .build());
                dynamicAnswers.put(origKey, trimmedVal);
                consumedLowerKeys.add(lk);
            }
        }

        int nextOrder = details.stream()
                .map(AttendeeFormDetailDto::getDisplayOrder)
                .filter(Objects::nonNull)
                .max(Integer::compareTo)
                .orElse(0) + 1;

        // Append any submitted dynamic answers whose keys are not in the current/resolved schema
        for (Map.Entry<String, AttendeeRegistrationAnswer> entry : answerByLowerKey.entrySet()) {
            String lk = entry.getKey();
            if (consumedLowerKeys.contains(lk)) {
                continue;
            }
            AttendeeRegistrationAnswer ans = entry.getValue();
            String val = ans.getFieldValue();
            if (val != null && !val.isBlank()) {
                String origKey = ans.getFieldKey().trim();
                String trimmedVal = val.trim();
                details.add(AttendeeFormDetailDto.builder()
                        .fieldKey(origKey)
                        .label(humanizeFieldKey(origKey))
                        .fieldType(FieldType.TEXT.name())
                        .value(trimmedVal)
                        .displayOrder(nextOrder++)
                        .build());
                dynamicAnswers.put(origKey, trimmedVal);
                consumedLowerKeys.add(lk);
            }
        }

        // Ensure core structured Attendee columns are also surfaced if not already captured above
        if (attendee != null) {
            nextOrder = appendFallbackColumn(details, dynamicAnswers, consumedLowerKeys,
                    "fullName", "Full Name", FieldType.TEXT.name(), attendee.getFullName(),
                    Set.of("fullname", "name", "attendeename"), nextOrder);
            nextOrder = appendFallbackColumn(details, dynamicAnswers, consumedLowerKeys,
                    "email", "Email Address", FieldType.EMAIL.name(), attendee.getEmail(),
                    Set.of("email", "attendeeemail", "emailaddress"), nextOrder);
            nextOrder = appendFallbackColumn(details, dynamicAnswers, consumedLowerKeys,
                    "mobileNumber", "Mobile Number", FieldType.PHONE.name(), attendee.getMobileNumber(),
                    Set.of("mobilenumber", "mobile", "phone", "phonenumber", "contactnumber"), nextOrder);
            boolean collegeMirrorsConsumedOrg = consumedLowerKeys.contains("organization")
                    && Objects.equals(trimToNull(attendee.getCollege()), trimToNull(attendee.getOrganization()));
            if (!collegeMirrorsConsumedOrg) {
                nextOrder = appendFallbackColumn(details, dynamicAnswers, consumedLowerKeys,
                        "college", "College / Institution", FieldType.TEXT.name(), attendee.getCollege(),
                        Set.of("college", "collegename", "institution", "institute"), nextOrder);
            }
            boolean orgMirrorsCollege = attendee.getCollege() != null
                    && Objects.equals(trimToNull(attendee.getCollege()), trimToNull(attendee.getOrganization()));
            if (!orgMirrorsCollege) {
                nextOrder = appendFallbackColumn(details, dynamicAnswers, consumedLowerKeys,
                        "organization", "Organization / Company", FieldType.TEXT.name(), attendee.getOrganization(),
                        Set.of("organization", "organisation", "company"), nextOrder);
            }
            nextOrder = appendFallbackColumn(details, dynamicAnswers, consumedLowerKeys,
                    "course", "Course / Degree", FieldType.TEXT.name(), attendee.getCourse(),
                    Set.of("course", "degree", "program"), nextOrder);
            nextOrder = appendFallbackColumn(details, dynamicAnswers, consumedLowerKeys,
                    "yearSemester", "Year / Semester", FieldType.TEXT.name(), attendee.getYearSemester(),
                    Set.of("yearsemester", "year", "semester"), nextOrder);
            nextOrder = appendFallbackColumn(details, dynamicAnswers, consumedLowerKeys,
                    "studentId", "Student ID / Roll No", FieldType.TEXT.name(), attendee.getStudentId(),
                    Set.of("studentid", "rollno", "rollnumber"), nextOrder);
            appendFallbackColumn(details, dynamicAnswers, consumedLowerKeys,
                    "designation", "Designation / Title", FieldType.TEXT.name(), attendee.getDesignation(),
                    Set.of("designation", "title", "role"), nextOrder);
        }

        return new ResolvedAttendeeFormDetails(details, dynamicAnswers);
    }

    private List<FormFieldDto> resolveSchemaFieldsForAnswers(
            EventPass pass,
            List<AttendeeRegistrationAnswer> answers,
            Map<UUID, List<FormFieldDto>> categorySchemaCache) {

        for (AttendeeRegistrationAnswer ans : answers) {
            if (ans.getFormVersion() != null && ans.getFormVersion().getSchemaSnapshot() != null
                    && !ans.getFormVersion().getSchemaSnapshot().isBlank()) {
                List<FormFieldDto> parsed = parseSchemaSnapshot(ans.getFormVersion().getSchemaSnapshot());
                if (!parsed.isEmpty()) {
                    return parsed;
                }
            }
        }

        if (pass != null) {
            UUID epcId = pass.getEventCategory() != null ? pass.getEventCategory().getId() : null;
            String code = pass.getPassCategory() != null ? pass.getPassCategory().getCode() : pass.getCategory();
            if (epcId == null && pass.getEvent() != null && code != null && !code.isBlank()) {
                EventPassCategory epc = eventPassCategoryRepository
                        .findByEventIdAndCategoryCode(pass.getEvent().getId(), code)
                        .orElse(null);
                if (epc != null) {
                    epcId = epc.getId();
                }
            }
            if (epcId != null) {
                if (categorySchemaCache != null && categorySchemaCache.containsKey(epcId)) {
                    return categorySchemaCache.get(epcId);
                }
                List<FormFieldDto> resolved = Collections.emptyList();
                RegistrationFormVersion published = registrationFormVersionRepository
                        .findTopByEventPassCategoryIdAndPublishedTrueOrderByVersionNumberDesc(epcId)
                        .orElse(null);
                if (published != null && published.getSchemaSnapshot() != null && !published.getSchemaSnapshot().isBlank()) {
                    resolved = parseSchemaSnapshot(published.getSchemaSnapshot());
                }
                if (resolved.isEmpty()) {
                    List<FormFieldConfig> drafts = formFieldConfigRepository.findByEventPassCategoryIdOrderByDisplayOrderAsc(epcId);
                    if (!drafts.isEmpty()) {
                        resolved = drafts.stream().map(this::toDto).collect(Collectors.toList());
                    }
                }
                if (resolved.isEmpty()) {
                    resolved = getDefaultFieldsForCategory(code != null ? code : "OTHER");
                }
                if (categorySchemaCache != null) {
                    categorySchemaCache.put(epcId, resolved);
                }
                return resolved;
            }
            return getDefaultFieldsForCategory(code != null ? code : "OTHER");
        }
        return Collections.emptyList();
    }

    private int appendFallbackColumn(
            List<AttendeeFormDetailDto> details,
            Map<String, String> dynamicAnswers,
            Set<String> consumedLowerKeys,
            String fieldKey,
            String label,
            String fieldType,
            String rawValue,
            Set<String> aliasLowerKeys,
            int nextOrder) {

        if (rawValue == null || rawValue.isBlank()) {
            return nextOrder;
        }
        for (String alias : aliasLowerKeys) {
            if (consumedLowerKeys.contains(alias)) {
                return nextOrder;
            }
        }
        String trimmed = rawValue.trim();
        details.add(AttendeeFormDetailDto.builder()
                .fieldKey(fieldKey)
                .label(label)
                .fieldType(fieldType)
                .value(trimmed)
                .displayOrder(nextOrder)
                .build());
        dynamicAnswers.put(fieldKey, trimmed);
        consumedLowerKeys.add(fieldKey.toLowerCase());
        return nextOrder + 1;
    }

    private String resolveAttendeeColumnByKey(Attendee attendee, String lowerKey) {
        if (attendee == null || lowerKey == null) {
            return null;
        }
        return switch (lowerKey) {
            case "fullname", "name", "attendeename" -> attendee.getFullName();
            case "email", "attendeeemail", "emailaddress" -> attendee.getEmail();
            case "mobilenumber", "mobile", "phone", "phonenumber", "contactnumber" -> attendee.getMobileNumber();
            case "college", "collegename", "institution", "institute" -> attendee.getCollege();
            case "organization", "organisation", "company" -> attendee.getOrganization();
            case "course", "degree", "program" -> attendee.getCourse();
            case "yearsemester", "year", "semester" -> attendee.getYearSemester();
            case "studentid", "rollno", "rollnumber" -> attendee.getStudentId();
            case "designation", "title", "role" -> attendee.getDesignation();
            default -> null;
        };
    }

    private String humanizeFieldKey(String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        String spaced = key.trim()
                .replaceAll("[_\\-]+", " ")
                .replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .trim();
        if (spaced.isEmpty()) {
            return key;
        }
        return Arrays.stream(spaced.split("\\s+"))
                .filter(w -> !w.isEmpty())
                .map(w -> Character.toUpperCase(w.charAt(0)) + (w.length() > 1 ? w.substring(1) : ""))
                .collect(Collectors.joining(" "));
    }

    private String trimToNull(String val) {
        if (val == null) return null;
        String trimmed = val.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
