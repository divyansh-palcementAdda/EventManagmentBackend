package com.app.eventmanagmentsystem;

import com.app.eventmanagmentsystem.controller.PassController;
import com.app.eventmanagmentsystem.exceptions.InvalidRequestException;
import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.*;
import com.app.eventmanagmentsystem.payload.whatsapp.*;
import com.app.eventmanagmentsystem.repository.*;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.app.eventmanagmentsystem.service.impl.EventReminderScheduler;
import com.app.eventmanagmentsystem.service.impl.PassImageService;
import com.app.eventmanagmentsystem.service.impl.WhatsAppNotificationService;
import com.app.eventmanagmentsystem.service.impl.WhatsAppOtpService;
import com.app.eventmanagmentsystem.service.impl.WhatsAppOutboxProcessor;
import com.app.eventmanagmentsystem.service.impl.WhatsAppSettingsService;
import com.app.eventmanagmentsystem.util.PassLookupUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest
@ActiveProfiles("test")
@DirtiesContext
public class WhatsAppIntegrationTest {

    @Autowired
    private WhatsAppSettingsService settingsService;

    @Autowired
    private WhatsAppOtpService otpService;

    @Autowired
    private WhatsAppNotificationService notificationService;

    @Autowired
    private WhatsAppOutboxProcessor outboxProcessor;

    @Autowired
    private EventReminderScheduler reminderScheduler;

    @Autowired
    private WhatsAppNotificationSettingsRepository settingsRepository;

    @Autowired
    private WhatsAppOtpVerificationRepository otpVerificationRepository;

    @Autowired
    private WhatsAppOutboxRepository outboxRepository;

    @Autowired
    private WhatsAppMessageLogRepository messageLogRepository;

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private EventPassRepository passRepository;

    @Autowired
    private AttendeeRepository attendeeRepository;

    @Autowired
    private PassImageService passImageService;

    @Autowired
    private PassController passController;

    @Autowired
    private PassLookupUtil passLookupUtil;

    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    @Autowired
    private com.app.eventmanagmentsystem.config.BotsenseProperties botsenseProperties;

    @Autowired
    private EventDayRepository eventDayRepository;

    @MockBean
    private BotsenseApiClient botsenseApiClient;

    private Event testEvent;
    private EventPass testPass;
    private Attendee testAttendee;

    @BeforeEach
    void setUp() {
        outboxRepository.deleteAll();
        messageLogRepository.deleteAll();
        otpVerificationRepository.deleteAll();

        // Default mock for BotsenseApiClient
        when(botsenseApiClient.isConfigured()).thenReturn(true);
        when(botsenseApiClient.uploadMedia(any(), anyString(), anyString())).thenReturn("mock.media.id.789");
        when(botsenseApiClient.sendOtpTemplate(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .messages(List.of(new BotsenseMessageResponse.MessageRef("wamid.mock.otp.123", "sent", "sent")))
                        .build());
        when(botsenseApiClient.sendTemplateMessage(anyString(), anyString(), anyString(), any()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .messages(List.of(new BotsenseMessageResponse.MessageRef("wamid.mock.tpl.456", "sent", "sent")))
                        .build());

        testEvent = new Event();
        testEvent.setName("WhatsApp Test Summit");
        testEvent.setEventCode("WATS" + System.currentTimeMillis() % 10000);
        testEvent.setPassSeriesCode("WS");
        testEvent.setStatus(EventStatus.PUBLISHED);
        testEvent.setStartsAt(Instant.now().plus(Duration.ofHours(12)));
        testEvent.setEndsAt(Instant.now().plus(Duration.ofHours(24)));
        testEvent.setVenue("Test Hall");
        testEvent = eventRepository.save(testEvent);

        testAttendee = new Attendee();
        testAttendee.setEvent(testEvent);
        testAttendee.setFullName("Rohan Sharma");
        testAttendee.setEmail("rohan" + System.currentTimeMillis() + "@test.com");
        testAttendee.setMobileNumber("9876543210");
        testAttendee.setRegisteredAt(Instant.now());
        testAttendee = attendeeRepository.save(testAttendee);

        testPass = new EventPass();
        testPass.setEvent(testEvent);
        testPass.setPassNumber("WATS-WS-" + UUID.randomUUID().toString().substring(0, 8));
        testPass.setSequenceNumber(System.currentTimeMillis() % 100000);
        testPass.setStatus(PassStatus.NOT_ACTIVATED);
        testPass.setGeneratedAt(Instant.now());
        testPass = passRepository.save(testPass);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void configureToggles(boolean master, boolean otp, boolean activation, boolean reminder) {
        WhatsAppNotificationSettings s = settingsService.getOrCreateSettings();
        s.setIntegrationEnabled(master);
        s.setOtpVerificationEnabled(otp);
        s.setPassActivationNotificationEnabled(activation);
        s.setEventReminderEnabled(reminder);
        settingsRepository.save(s);
    }

    @Test
    @DisplayName("Toggle Matrix 1: Master OFF suppresses all outbound activity")
    void testMasterOffSuppressesAll() {
        configureToggles(false, true, true, true);

        // 1. OTP check
        assertThat(otpService.isOtpRequired(testEvent.getId())).isFalse();
        SendOtpRequest otpReq = new SendOtpRequest();
        otpReq.setMobileNumber("9876543210");
        otpReq.setEventId(testEvent.getId());
        OtpVerificationResponse otpRes = otpService.sendOtp(otpReq);
        assertThat(otpRes.isVerified()).isTrue(); // Bypassed
        verify(botsenseApiClient, never()).sendOtpTemplate(anyString(), anyString(), anyString(), anyString());

        // 2. Pass activation enqueue
        notificationService.enqueuePassActivation(testPass, testAttendee);
        assertThat(outboxRepository.count()).isZero();

        // 3. Reminders
        reminderScheduler.scanAndEnqueueReminders();
        assertThat(outboxRepository.count()).isZero();
    }

    @Test
    @DisplayName("Toggle Matrix 2: Master ON, OTP ON, Pass Activation OFF, Reminder OFF")
    void testOtpOnlyEnabled() {
        configureToggles(true, true, false, false);

        // OTP is required
        assertThat(otpService.isOtpRequired(testEvent.getId())).isTrue();
        SendOtpRequest otpReq = new SendOtpRequest();
        otpReq.setMobileNumber("9876543210");
        otpReq.setEventId(testEvent.getId());
        OtpVerificationResponse otpRes = otpService.sendOtp(otpReq);
        assertThat(otpRes.isVerified()).isFalse();
        verify(botsenseApiClient, times(1)).sendOtpTemplate(anyString(), anyString(), anyString(), anyString());

        // Pass activation is bypassed
        notificationService.enqueuePassActivation(testPass, testAttendee);
        assertThat(outboxRepository.count()).isZero();

        // Reminder is bypassed
        reminderScheduler.scanAndEnqueueReminders();
        assertThat(outboxRepository.count()).isZero();
    }

    @Test
    @DisplayName("Toggle Matrix 3: Master ON, OTP OFF, Pass Activation ON, Reminder OFF")
    void testPassActivationOnlyEnabled() {
        configureToggles(true, false, true, false);

        // OTP is bypassed
        assertThat(otpService.isOtpRequired(testEvent.getId())).isFalse();

        // Pass activation is enqueued
        notificationService.enqueuePassActivation(testPass, testAttendee);
        assertThat(outboxRepository.count()).isEqualTo(1);
        WhatsAppOutbox item = outboxRepository.findAll().get(0);
        assertThat(item.getNotificationType()).isEqualTo(WhatsAppNotificationType.PASS_ACTIVATION);
        assertThat(item.getStatus()).isEqualTo(WhatsAppOutboxStatus.PENDING);

        // Process outbox
        outboxProcessor.processOutbox();

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<BotsenseMessageRequest.Component>> captor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(botsenseApiClient, times(1)).sendTemplateMessage(anyString(), anyString(), anyString(), captor.capture());

        List<BotsenseMessageRequest.Component> sentComponents = captor.getValue();
        assertThat(sentComponents).isNotNull();
        assertThat(sentComponents).hasSize(2);
        assertThat(sentComponents.get(0).getType()).isEqualTo("header");
        assertThat(sentComponents.get(0).getParameters().get(0).getType()).isEqualTo("image");
        assertThat(sentComponents.get(0).getParameters().get(0).getImage().getLink())
                .isEqualTo("https://events.renaissance.ac.in/api/v1/passes/" + testPass.getId() + "/whatsapp-pass-image");
        assertThat(sentComponents.get(0).getParameters().get(0).getImage().getId()).isNull();

        // Verify body component exists for {{1}} date parameter in rcf_activation_01
        assertThat(sentComponents.get(1).getType()).isEqualTo("body");
        assertThat(sentComponents.get(1).getParameters()).hasSize(1);
        assertThat(sentComponents.get(1).getParameters().get(0).getType()).isEqualTo("text");
        assertThat(sentComponents.get(1).getParameters().get(0).getText()).isNotBlank();

        WhatsAppOutbox processed = outboxRepository.findById(item.getId()).orElseThrow();
        assertThat(processed.getStatus()).isEqualTo(WhatsAppOutboxStatus.SENT);
    }

    @Test
    @DisplayName("Pass Activation with Public HTTPS Link: uses link in header IMAGE param with 0 body params")
    void testPassActivationWithPublicLinkImage() {
        configureToggles(true, false, true, false);

        // Enqueue with public image link in payload
        WhatsAppOutbox item = WhatsAppOutbox.builder()
                .recipientMobile("+919876543210")
                .recipientName("Link Attendee")
                .notificationType(WhatsAppNotificationType.PASS_ACTIVATION)
                .referenceId(testPass.getId().toString())
                .templateName("rcf_activation_pass")
                .payload("{\"passNumber\":\"" + testPass.getPassNumber() + "\",\"imageLink\":\"https://cdn.eventpass.io/passes/test.png\"}")
                .status(WhatsAppOutboxStatus.PENDING)
                .build();
        outboxRepository.save(item);

        outboxProcessor.processOutbox();

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<BotsenseMessageRequest.Component>> captor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(botsenseApiClient, atLeastOnce()).sendTemplateMessage(anyString(), anyString(), anyString(), captor.capture());

        List<BotsenseMessageRequest.Component> sentComponents = captor.getValue();
        assertThat(sentComponents).isNotNull();
        assertThat(sentComponents).hasSize(1);
        assertThat(sentComponents.get(0).getType()).isEqualTo("header");
        assertThat(sentComponents.get(0).getParameters().get(0).getType()).isEqualTo("image");
        assertThat(sentComponents.get(0).getParameters().get(0).getImage().getLink()).isEqualTo("https://cdn.eventpass.io/passes/test.png");
        assertThat(sentComponents.get(0).getParameters().get(0).getImage().getId()).isNull();

        // 0 body components
        assertThat(sentComponents.stream().noneMatch(c -> "body".equalsIgnoreCase(c.getType()))).isTrue();
    }

    @Test
    @DisplayName("Toggle Matrix 4: Master ON, OTP OFF, Pass Activation OFF, Reminder ON")
    void testReminderOnlyEnabled() {
        configureToggles(true, false, false, true);

        // Mark pass as activated so it is eligible for reminder
        testPass.setStatus(PassStatus.ACTIVATED);
        testPass.setAttendee(testAttendee);
        passRepository.save(testPass);

        reminderScheduler.scanAndEnqueueReminders();
        assertThat(outboxRepository.count()).isEqualTo(1);
        WhatsAppOutbox item = outboxRepository.findAll().get(0);
        assertThat(item.getNotificationType()).isEqualTo(WhatsAppNotificationType.EVENT_REMINDER);

        // Process reminder
        outboxProcessor.processOutbox();
        verify(botsenseApiClient, times(1)).sendTemplateMessage(anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("Runtime Safety: Toggle turned OFF after job is enqueued causes SUPPRESSION without sending")
    void testRuntimeToggleSuppression() {
        configureToggles(true, false, true, false);

        // Enqueue pass activation
        notificationService.enqueuePassActivation(testPass, testAttendee);
        assertThat(outboxRepository.count()).isEqualTo(1);

        // Administrator turns pass activation toggle OFF before processor runs!
        configureToggles(true, false, false, false);

        outboxProcessor.processOutbox();

        // Outbox item must be SUPPRESSED, and Botsense must NOT be called
        verify(botsenseApiClient, never()).sendTemplateMessage(anyString(), anyString(), anyString(), any());
        WhatsAppOutbox suppressed = outboxRepository.findAll().get(0);
        assertThat(suppressed.getStatus()).isEqualTo(WhatsAppOutboxStatus.SUPPRESSED);
    }

    @Test
    @DisplayName("OTP Lifecycle: Send, verify valid code, and enforce token validation")
    void testOtpVerificationLifecycle() {
        configureToggles(true, true, false, false);

        SendOtpRequest sendReq = new SendOtpRequest();
        sendReq.setMobileNumber("+919876543210");
        sendReq.setEventId(testEvent.getId());
        otpService.sendOtp(sendReq);

        WhatsAppOtpVerification verification = otpVerificationRepository.findAll().get(0);
        assertThat(verification.isVerified()).isFalse();

        // 1. Invalid code attempt
        VerifyOtpRequest badReq = new VerifyOtpRequest();
        badReq.setMobileNumber("+919876543210");
        badReq.setOtp("000000");
        badReq.setEventId(testEvent.getId());

        assertThatThrownBy(() -> otpService.verifyOtp(badReq))
                .isInstanceOf(RuntimeException.class);

        // 2. Dynamic toggle disabled while verification pending: attendee is NOT blocked
        configureToggles(true, false, false, false);
        boolean allowedWithoutToken = otpService.validateVerificationToken("9876543210", null, testEvent.getId());
        assertThat(allowedWithoutToken).isTrue();
    }

    @Test
    @DisplayName("Manual Template Send & Resend: Dispatches approved Botsense template with pass image header and logs every send")
    void testManualSendAndResendApprovedTemplate() {
        testPass.setStatus(PassStatus.ACTIVATED);
        testPass.setAttendee(testAttendee);
        testPass = passRepository.save(testPass);

        SendWhatsAppTemplateRequest req = SendWhatsAppTemplateRequest.builder()
                .recipientMobile("9876543210")
                .templateName("rcf_activation_01")
                .templateLanguage("en")
                .attendeeId(testAttendee.getId())
                .passId(testPass.getId())
                .eventId(testEvent.getId())
                .usePassImageHeader(true)
                .bodyParameters(List.of("14th – 16th November, 2026"))
                .build();

        // First send
        SendWhatsAppTemplateResponse first = notificationService.sendApprovedTemplateMessage(req, "admin@test.com");
        assertThat(first.isSuccess()).isTrue();
        assertThat(first.getStatus()).isEqualTo("SENT");
        assertThat(first.getProviderMessageId()).isEqualTo("wamid.mock.tpl.456");
        assertThat(first.getRecipientMobile()).isEqualTo("+919876543210");

        // Second send (Resend) must NOT be blocked by outbox deduplication
        SendWhatsAppTemplateResponse second = notificationService.sendApprovedTemplateMessage(req, "admin@test.com");
        assertThat(second.isSuccess()).isTrue();
        assertThat(second.getStatus()).isEqualTo("SENT");

        verify(botsenseApiClient, times(2)).sendTemplateMessage(
                eq("+919876543210"),
                eq("rcf_activation_01"),
                eq("en"),
                argThat(components -> components != null
                        && components.size() == 2
                        && "header".equals(components.get(0).getType())
                        && "image".equals(components.get(0).getParameters().get(0).getType())
                        && components.get(0).getParameters().get(0).getImage().getLink()
                                .endsWith("/api/v1/passes/" + testPass.getId() + "/whatsapp-pass-image")
                        && "body".equals(components.get(1).getType())
                        && "14th – 16th November, 2026".equals(components.get(1).getParameters().get(0).getText()))
        );

        List<WhatsAppMessageLog> logs = messageLogRepository.findAll();
        assertThat(logs).hasSize(2);
        assertThat(logs).allMatch(l -> "SENT".equals(l.getStatus()) && "rcf_activation_01".equals(l.getTemplateName()));
    }

    @Test
    @DisplayName("Manual Template Send Failure: Logs FAILED status and surfaces Botsense error details")
    void testManualSendApprovedTemplateBotsenseFailure() {
        when(botsenseApiClient.sendTemplateMessage(anyString(), anyString(), anyString(), any()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .object("error")
                        .error(new BotsenseMessageResponse.ErrorDetails("Template parameter mismatch", "VALIDATION_ERROR", 400, "INVALID_PARAMETER"))
                        .build());

        SendWhatsAppTemplateRequest req = SendWhatsAppTemplateRequest.builder()
                .recipientMobile("+919876543210")
                .templateName("custom_approved_tpl")
                .templateLanguage("en")
                .bodyParameters(List.of("Rohan", "Pass-001"))
                .build();

        SendWhatsAppTemplateResponse res = notificationService.sendApprovedTemplateMessage(req, "admin@test.com");
        assertThat(res.isSuccess()).isFalse();
        assertThat(res.getStatus()).isEqualTo("FAILED");
        assertThat(res.getErrorMessage()).isEqualTo("Template parameter mismatch");

        List<WhatsAppMessageLog> logs = messageLogRepository.findAll();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getStatus()).isEqualTo("FAILED");
        assertThat(logs.get(0).getErrorMessage()).isEqualTo("Template parameter mismatch");
    }

    @Test
    @DisplayName("Live Template Schema Alignment: Auto-attaches IMAGE header and named parameters to prevent #132012")
    void testLiveTemplateSchemaAlignmentForNamedAndImageHeaderTemplates() {
        testPass.setStatus(PassStatus.ACTIVATED);
        testPass.setAttendee(testAttendee);
        testPass = passRepository.save(testPass);

        BotsenseTemplateItem liveTpl = BotsenseTemplateItem.builder()
                .name("rcf_activation_new_direction")
                .language("en")
                .status("APPROVED")
                .templateType("IMAGE")
                .parameterFormat("NAMED")
                .body("Hi {{attendee_name}}, your pass is valid on {{event_date}}")
                .build();
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(liveTpl));

        SendWhatsAppTemplateRequest req = SendWhatsAppTemplateRequest.builder()
                .recipientMobile("9876543210")
                .templateName("rcf_activation_new_direction")
                .templateLanguage("en")
                .passId(testPass.getId())
                .usePassImageHeader(false) // Even if client omitted header flag, backend detects IMAGE header
                .bodyParameters(List.of("Rohan\nSharma", "Dec 11th 2026"))
                .build();

        SendWhatsAppTemplateResponse res = notificationService.sendApprovedTemplateMessage(
                req, "admin@test.com", "https://events.renaissance.ac.in:80");
        assertThat(res.isSuccess()).isTrue();

        verify(botsenseApiClient, times(1)).sendTemplateMessage(
                eq("+919876543210"),
                eq("rcf_activation_new_direction"),
                eq("en"),
                argThat(components -> components != null
                        && components.size() == 2
                        && "header".equals(components.get(0).getType())
                        && "image".equals(components.get(0).getParameters().get(0).getType())
                        && components.get(0).getParameters().get(0).getImage().getLink()
                                .startsWith("https://events.renaissance.ac.in/api/v1/passes/")
                        && !components.get(0).getParameters().get(0).getImage().getLink().contains(":80/")
                        && "body".equals(components.get(1).getType())
                        && "attendee_name".equals(components.get(1).getParameters().get(0).getParameterName())
                        && "Rohan Sharma".equals(components.get(1).getParameters().get(0).getText())
                        && "event_date".equals(components.get(1).getParameters().get(1).getParameterName())
                        && "Dec 11th 2026".equals(components.get(1).getParameters().get(1).getText()))
        );
    }

    @Test
    @DisplayName("Headerless Template (NONE): omits IMAGE header even when usePassImageHeader=true is sent")
    void testHeaderlessTemplateDoesNotAttachImageHeaderWhenLiveTemplateHasNoHeader() {
        testPass.setStatus(PassStatus.ACTIVATED);
        testPass.setAttendee(testAttendee);
        testPass = passRepository.save(testPass);

        BotsenseTemplateItem liveTpl = BotsenseTemplateItem.builder()
                .name("rcf_activation_08_dec")
                .language("en")
                .status("APPROVED")
                .templateType("TEXT")
                .headerType("NONE")
                .body("Your pass for {{1}} is activated.")
                .build();
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(liveTpl));

        SendWhatsAppTemplateRequest req = SendWhatsAppTemplateRequest.builder()
                .recipientMobile("9876543210")
                .templateName("rcf_activation_08_dec")
                .templateLanguage("en")
                .passId(testPass.getId())
                .usePassImageHeader(true)
                .bodyParameters(List.of("Dec 11-12, 2026"))
                .build();

        SendWhatsAppTemplateResponse res = notificationService.sendApprovedTemplateMessage(
                req, "admin@test.com", "https://events.renaissance.ac.in:80");
        assertThat(res.isSuccess()).isTrue();

        verify(botsenseApiClient, times(1)).sendTemplateMessage(
                eq("+919876543210"),
                eq("rcf_activation_08_dec"),
                eq("en"),
                argThat(components -> components != null
                        && components.size() == 1
                        && "body".equals(components.get(0).getType())
                        && components.get(0).getParameters().get(0).getParameterName() == null
                        && "Dec 11-12, 2026".equals(components.get(0).getParameters().get(0).getText()))
        );
    }

    @Test
    @DisplayName("Template Settings Validation: Rejects unapproved or missing template before dispatch")
    void testIncompatibleTemplateConfigRejectedBeforeDispatch() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "pw",
                        List.of(new SimpleGrantedAuthority("WHATSAPP_CONFIG_MANAGE"))));

        BotsenseTemplateItem pendingTpl = BotsenseTemplateItem.builder()
                .name("draft_template")
                .language("en")
                .status("PENDING")
                .templateType("IMAGE")
                .build();
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(pendingTpl));

        UpdateWhatsAppSettingsRequest unapprovedReq = UpdateWhatsAppSettingsRequest.builder()
                .integrationEnabled(true)
                .passActivationNotificationEnabled(true)
                .passActivationTemplateName("draft_template")
                .passActivationTemplateLanguage("en")
                .build();

        assertThatThrownBy(() -> settingsService.updateSettings(unapprovedReq, "admin"))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("not APPROVED");

        UpdateWhatsAppSettingsRequest missingReq = UpdateWhatsAppSettingsRequest.builder()
                .integrationEnabled(true)
                .passActivationNotificationEnabled(true)
                .passActivationTemplateName("nonexistent_tpl")
                .passActivationTemplateLanguage("en")
                .build();

        assertThatThrownBy(() -> settingsService.updateSettings(missingReq, "admin"))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("was not found");
    }

    @Test
    @DisplayName("Permanent 132012 Failure: Marks FAILED_PERMANENTLY, logs detailed error_data, never retries")
    void testPermanent132012FailureIsNotRetriedAndCapturesDiagnostics() {
        configureToggles(true, false, true, false);

        BotsenseMessageResponse.ErrorDetails err = BotsenseMessageResponse.ErrorDetails.builder()
                .message("(#132012) Parameter format does not match format in the created template")
                .type("OAuthException")
                .code("meta_error")
                .httpStatus(400)
                .fbtraceId("fb-trace-132012-xyz")
                .errorData(Map.of("details", "header: Format mismatch, expected IMAGE, received NONE"))
                .build();

        when(botsenseApiClient.sendTemplateMessage(anyString(), anyString(), anyString(), any()))
                .thenReturn(BotsenseMessageResponse.builder()
                        .object("error")
                        .error(err)
                        .build());

        notificationService.enqueuePassActivation(testPass, testAttendee);
        WhatsAppOutbox outbox = outboxRepository.findByReferenceIdAndNotificationType(
                testPass.getId().toString(), WhatsAppNotificationType.PASS_ACTIVATION).get(0);

        outboxProcessor.processOutbox();

        WhatsAppOutbox failed = outboxRepository.findById(outbox.getId()).orElseThrow();
        assertThat(failed.getStatus()).isEqualTo(WhatsAppOutboxStatus.FAILED_PERMANENTLY);
        assertThat(failed.getLastErrorCategory()).isEqualTo("VALIDATION_ERROR");
        assertThat(failed.getLastError()).contains("expected IMAGE, received NONE");
        assertThat(failed.getNextRetryAt()).isNull();

        List<WhatsAppMessageLog> logs = messageLogRepository.findAll();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getErrorMessage()).contains("expected IMAGE, received NONE");

        // Ensure permanent failure is never retried on subsequent outbox runs
        outboxProcessor.processOutbox();
        verify(botsenseApiClient, times(1)).sendTemplateMessage(anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("Duplicate Enqueue Guard: Multiple activation calls enqueue only one outbox record")
    void testDuplicateActivationDoesNotEnqueueDuplicateMessages() {
        configureToggles(true, false, true, false);

        boolean first = notificationService.enqueuePassActivation(testPass, testAttendee);
        boolean second = notificationService.enqueuePassActivation(testPass, testAttendee);

        assertThat(first).isTrue();
        assertThat(second).isFalse();
        assertThat(outboxRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("Individual WhatsApp Pass Image & Canonical QR: unique per pass and served via public PNG endpoint")
    void testIndividualPassImageQrUniquenessAndHttpEndpoint() {
        testPass.setStatus(PassStatus.ACTIVATED);
        testPass.setAttendee(testAttendee);
        testPass = passRepository.save(testPass);

        Attendee attendeeB = new Attendee();
        attendeeB.setEvent(testEvent);
        attendeeB.setFullName("Ananya Verma");
        attendeeB.setEmail("ananya" + System.currentTimeMillis() + "@test.com");
        attendeeB.setMobileNumber("9123456789");
        attendeeB.setRegisteredAt(Instant.now());
        attendeeB = attendeeRepository.save(attendeeB);

        EventPass passB = new EventPass();
        passB.setEvent(testEvent);
        passB.setPassNumber("WATS-WS-" + UUID.randomUUID().toString().substring(0, 8));
        passB.setSequenceNumber(testPass.getSequenceNumber() + 1);
        passB.setStatus(PassStatus.ACTIVATED);
        passB.setGeneratedAt(Instant.now());
        passB.setAttendee(attendeeB);
        passB = passRepository.save(passB);

        byte[] imgA = passImageService.getOrGenerateWhatsAppPassImage(testPass.getId(), true);
        byte[] imgB = passImageService.getOrGenerateWhatsAppPassImage(passB.getId(), true);

        assertThat(imgA).isNotEmpty();
        assertThat(imgB).isNotEmpty();
        assertThat(imgA).isNotEqualTo(imgB);

        String qrA = passImageService.buildActivationUrl(testPass.getPassNumber());
        String qrB = passImageService.buildActivationUrl(passB.getPassNumber());
        assertThat(qrA).endsWith("/activate/" + testPass.getPassNumber());
        assertThat(qrB).endsWith("/activate/" + passB.getPassNumber());
        assertThat(passLookupUtil.extractIdentifier(qrA)).isEqualTo(testPass.getPassNumber());
        assertThat(passLookupUtil.extractIdentifier(qrB)).isEqualTo(passB.getPassNumber());

        ResponseEntity<byte[]> httpImg = passController.getWhatsAppPassImage(testPass.getId());
        assertThat(httpImg.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(httpImg.getHeaders().getContentType()).isEqualTo(MediaType.IMAGE_PNG);
        assertThat(httpImg.getHeaders().getContentLength()).isEqualTo(imgA.length);
        assertThat(httpImg.getBody()).isEqualTo(imgA);
    }

    @Test
    @DisplayName("Sanitized Outbound Logging: Redacts complete recipient mobile, PII text, and URL query tokens")
    void testSanitizedOutboundPayloadRedactsSensitiveValues() throws Exception {
        BotsenseApiClient realClient = new BotsenseApiClient(new com.app.eventmanagmentsystem.config.BotsenseProperties());
        BotsenseMessageRequest req = BotsenseMessageRequest.builder()
                .to("+919826666609")
                .fromNumberId("f401f874-6837-4091-b6a9-76d5c8031b21")
                .type("template")
                .template(BotsenseMessageRequest.TemplateContent.builder()
                        .name("rcf_activation_01")
                        .language("en")
                        .components(List.of(
                                BotsenseMessageRequest.Component.builder()
                                        .type("header")
                                        .parameters(List.of(BotsenseMessageRequest.Parameter.builder()
                                                .type("image")
                                                .image(BotsenseMessageRequest.MediaContent.builder()
                                                        .link("https://events.renaissance.ac.in/api/v1/passes/123/whatsapp-pass-image?token=secret")
                                                        .build())
                                                .build()))
                                        .build(),
                                BotsenseMessageRequest.Component.builder()
                                        .type("body")
                                        .parameters(List.of(BotsenseMessageRequest.Parameter.builder()
                                                .type("text")
                                                .text("Sensitive Attendee Name")
                                                .build()))
                                        .build()
                        ))
                        .build())
                .build();

        Map<String, Object> sanitized = realClient.sanitizeRequestForLog(req);
        assertThat(sanitized.get("to")).isEqualTo("+91****609");
        String serialized = realClient.getObjectMapper().writeValueAsString(sanitized);
        assertThat(serialized).doesNotContain("9826666609");
        assertThat(serialized).doesNotContain("Sensitive Attendee Name");
        assertThat(serialized).doesNotContain("token=secret");
        assertThat(serialized).contains("rcf_activation_01");
        assertThat(serialized).contains("<redacted:len=23>");
    }

    @Test
    @DisplayName("Image Generation Failure: Classifies IMAGE_GENERATION_ERROR and schedules bounded RETRY_WAIT")
    void testImageGenerationFailureFollowsRetryPolicy() {
        configureToggles(true, false, true, false);
        notificationService.enqueuePassActivation(testPass, testAttendee);
        WhatsAppOutbox outbox = outboxRepository.findByReferenceIdAndNotificationType(
                testPass.getId().toString(), WhatsAppNotificationType.PASS_ACTIVATION).get(0);

        PassImageService failingImageService = mock(PassImageService.class);
        when(failingImageService.getOrGenerateWhatsAppPassImage(eq(testPass.getId()), anyBoolean()))
                .thenThrow(new RuntimeException("Temporary disk I/O error"));

        WhatsAppOutboxProcessor isolatedProcessor = new WhatsAppOutboxProcessor(
                outboxRepository,
                messageLogRepository,
                settingsService,
                botsenseApiClient,
                objectMapper,
                failingImageService,
                botsenseProperties,
                passRepository,
                eventDayRepository
        );

        isolatedProcessor.processClaimedItem(outbox.getId(), settingsService.getOrCreateSettings());

        WhatsAppOutbox updated = outboxRepository.findById(outbox.getId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(WhatsAppOutboxStatus.RETRY_WAIT);
        assertThat(updated.getLastErrorCategory()).isEqualTo("IMAGE_GENERATION_ERROR");
        assertThat(updated.getNextRetryAt()).isNotNull();
        assertThat(updated.getAttemptCount()).isEqualTo(1);
        verify(botsenseApiClient, never()).sendTemplateMessage(anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("Regression Guard: rcf_activation_01 keeps IMAGE header even when Botsense omits HEADER component")
    void testRcfActivation01RetainsImageHeaderWhenBotsenseOmitsHeaderMetadata() {
        configureToggles(true, false, true, false);
        testPass.setStatus(PassStatus.ACTIVATED);
        testPass.setAttendee(testAttendee);
        testPass = passRepository.save(testPass);

        BotsenseTemplateItem liveTplWithoutHeader = BotsenseTemplateItem.builder()
                .name("rcf_activation_01")
                .language("en")
                .status("APPROVED")
                .templateType("STANDARD")
                .body("Your RCF pass is valid for {{1}}.")
                .build();
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(liveTplWithoutHeader));

        boolean enqueued = notificationService.enqueuePassActivation(testPass, testAttendee);
        assertThat(enqueued).isTrue();
        outboxProcessor.processOutbox();

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<BotsenseMessageRequest.Component>> captor =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(botsenseApiClient, times(1)).sendTemplateMessage(
                eq("+919876543210"), eq("rcf_activation_01"), eq("en"), captor.capture());

        List<BotsenseMessageRequest.Component> sentComponents = captor.getValue();
        assertThat(sentComponents).hasSize(2);
        assertThat(sentComponents.get(0).getType()).isEqualTo("header");
        assertThat(sentComponents.get(0).getParameters().get(0).getType()).isEqualTo("image");
        assertThat(sentComponents.get(1).getType()).isEqualTo("body");
        assertThat(sentComponents.get(1).getParameters()).hasSize(1);
    }

    @Test
    @DisplayName("Env Override & Controlled Reprocessing: ENV_OVERRIDE selects new template for enqueue and retry, keeping OTP & reminders unchanged")
    void testEnvOverrideAndControlledReprocessingWithoutDuplicates() {
        configureToggles(true, true, true, true);
        String originalEnvTpl = botsenseProperties.getPassActivationTemplateName();
        String originalEnvHdr = botsenseProperties.getPassActivationHeaderType();

        try {
            // 1. Simulate legacy failed outbox record from old template snapshot
            WhatsAppOutbox oldFailed = outboxRepository.save(WhatsAppOutbox.builder()
                    .recipientMobile("+919876543210")
                    .recipientName("Rohan Sharma")
                    .notificationType(WhatsAppNotificationType.PASS_ACTIVATION)
                    .referenceId(testPass.getId().toString())
                    .event(testEvent)
                    .templateName("rcf_activation_01")
                    .payload("{\"passNumber\":\"" + testPass.getPassNumber() + "\",\"date\":\"12th December, 2026\"}")
                    .status(WhatsAppOutboxStatus.FAILED_PERMANENTLY)
                    .lastErrorCategory("VALIDATION_ERROR")
                    .attemptCount(1)
                    .build());

            // 2. Apply explicit ENV_OVERRIDE (without mutating OTP or Reminder templates)
            botsenseProperties.setPassActivationTemplateName("rcf_activation_08_dec");
            botsenseProperties.setPassActivationHeaderType("IMAGE");

            WhatsAppNotificationSettings effective = settingsService.getOrCreateSettings();
            assertThat(settingsService.resolvePassActivationTemplateName(effective)).isEqualTo("rcf_activation_08_dec");
            assertThat(effective.getOtpTemplateName()).isEqualTo("rcf");
            assertThat(effective.getEventReminderTemplateName()).isEqualTo("reminder_rcf");

            // 3. Controlled reprocessing upgrades failed snapshot to active template and prevents duplicates if already SENT
            int requeued = outboxProcessor.retryFailedMessages();
            assertThat(requeued).isEqualTo(1);

            WhatsAppOutbox upgraded = outboxRepository.findById(oldFailed.getId()).orElseThrow();
            assertThat(upgraded.getStatus()).isEqualTo(WhatsAppOutboxStatus.PENDING);
            assertThat(upgraded.getTemplateName()).isEqualTo("rcf_activation_08_dec");

            BotsenseTemplateItem approvedNewTpl = BotsenseTemplateItem.builder()
                    .name("rcf_activation_08_dec")
                    .language("en")
                    .status("APPROVED")
                    .headerType("IMAGE")
                    .body("Renaissance Coffee Festival Date: {{1}}")
                    .build();
            when(botsenseApiClient.listTemplates()).thenReturn(List.of(approvedNewTpl));

            outboxProcessor.processOutbox();

            verify(botsenseApiClient, times(1)).sendTemplateMessage(
                    eq("+919876543210"), eq("rcf_activation_08_dec"), eq("en"), anyList());

            // Running retryFailedMessages again does not resend because SENT log already exists
            assertThat(outboxProcessor.retryFailedMessages()).isZero();
        } finally {
            botsenseProperties.setPassActivationTemplateName(originalEnvTpl);
            botsenseProperties.setPassActivationHeaderType(originalEnvHdr);
        }
    }

    @Test
    @DisplayName("Compatibility Guard: Unapproved live template is blocked before hitting Botsense /messages")
    void testUnapprovedTemplateBlockedBeforeDispatch() {
        configureToggles(true, false, true, false);
        BotsenseTemplateItem pendingTpl = BotsenseTemplateItem.builder()
                .name("rcf_activation_01")
                .language("en")
                .status("PENDING")
                .headerType("IMAGE")
                .body("Date: {{1}}")
                .build();
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(pendingTpl));

        boolean enqueued = notificationService.enqueuePassActivation(testPass, testAttendee);
        assertThat(enqueued).isTrue();
        outboxProcessor.processOutbox();

        WhatsAppOutbox failed = outboxRepository.findByReferenceIdAndNotificationType(
                testPass.getId().toString(), WhatsAppNotificationType.PASS_ACTIVATION).get(0);
        assertThat(failed.getStatus()).isEqualTo(WhatsAppOutboxStatus.FAILED_PERMANENTLY);
        assertThat(failed.getLastError()).contains("not APPROVED");
        verify(botsenseApiClient, never()).sendTemplateMessage(anyString(), anyString(), anyString(), any());
    }
}
