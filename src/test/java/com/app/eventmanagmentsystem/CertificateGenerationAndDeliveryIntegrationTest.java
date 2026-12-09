package com.app.eventmanagmentsystem;

import com.app.eventmanagmentsystem.model.*;
import com.app.eventmanagmentsystem.model.enums.*;
import com.app.eventmanagmentsystem.payload.checkin.CheckInRequest;
import com.app.eventmanagmentsystem.payload.checkin.CheckInResponse;
import com.app.eventmanagmentsystem.payload.checkin.CheckInVerificationResponse;
import com.app.eventmanagmentsystem.payload.pass.ActivatePassRequest;
import com.app.eventmanagmentsystem.payload.pass.GeneratePassRequest;
import com.app.eventmanagmentsystem.payload.pass.PassResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseTemplateItem;
import com.app.eventmanagmentsystem.repository.*;
import com.app.eventmanagmentsystem.security.AppUserDetails;
import com.app.eventmanagmentsystem.service.BotsenseApiClient;
import com.app.eventmanagmentsystem.service.impl.*;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfReader;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext
@TestPropertySource(properties = {
        "app.upload.dir=target/test-cert-uploads",
        "app.certificate.delay-minutes=60"
})
public class CertificateGenerationAndDeliveryIntegrationTest {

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
    private EventPassRepository passRepository;

    @Autowired
    private CertificateGenerationService certificateGenerationService;

    @Autowired
    private CertificateDeliveryRepository certificateRepository;

    @Autowired
    private CertificateDeliveryService certificateDeliveryService;

    @Autowired
    private CertificateDeliveryProcessor certificateProcessor;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WhatsAppNotificationSettingsRepository settingsRepository;

    @Autowired
    private WhatsAppSettingsService settingsService;

    @Autowired
    private WhatsAppMessageLogRepository whatsAppLogRepository;

    @Autowired
    private EmailOutboxRepository emailOutboxRepository;

    @Autowired
    private WhatsAppOutboxRepository whatsAppOutboxRepository;

    @MockBean
    private BotsenseApiClient botsenseApiClient;

    @MockBean
    private JavaMailSender mailSender;

    private User gatekeeperUser;
    private User superAdminUser;
    private AppUserDetails gatekeeperDetails;
    private AppUserDetails superAdminDetails;
    private int seqCounter = 1;

    @BeforeEach
    void setUp() {
        reset(botsenseApiClient, mailSender);
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage((Session) null));
        when(botsenseApiClient.isConfigured()).thenReturn(true);

        Permission scanPerm = ensurePerm("CHECKIN_SCAN", "CHECKIN", "SCAN");
        Permission passGenPerm = ensurePerm("PASS_GENERATE", "PASS", "GENERATE");
        Permission passViewPerm = ensurePerm("PASS_VIEW", "PASS", "VIEW");
        Permission waViewPerm = ensurePerm("WHATSAPP_CONFIG_VIEW", "WHATSAPP", "VIEW");
        Permission waManagePerm = ensurePerm("WHATSAPP_CONFIG_MANAGE", "WHATSAPP", "MANAGE");

        transactionTemplate.executeWithoutResult(status -> {
            Role gkRole = roleRepository.findByName("CERT_GK")
                    .orElseGet(() -> roleRepository.save(new Role("CERT_GK", "Cert Gatekeeper", true)));
            gkRole.setPermissions(new HashSet<>(Set.of(scanPerm, passGenPerm, passViewPerm)));
            roleRepository.saveAndFlush(gkRole);

            Role adminRole = roleRepository.findByName("SUPER_ADMIN")
                    .orElseGet(() -> roleRepository.save(new Role("SUPER_ADMIN", "Super Admin", true)));
            Set<Permission> saPerms = new HashSet<>(adminRole.getPermissions());
            saPerms.addAll(Set.of(scanPerm, passGenPerm, passViewPerm, waViewPerm, waManagePerm));
            adminRole.setPermissions(saPerms);
            roleRepository.saveAndFlush(adminRole);

            gatekeeperUser = userRepository.findByEmail("cert_gk@eventpass.test").orElseGet(() -> {
                User u = new User();
                u.setEmail("cert_gk@eventpass.test");
                u.setPasswordHash("pw");
                u.setFullName("Cert Gatekeeper");
                u.setRoles(Set.of(gkRole));
                return userRepository.saveAndFlush(u);
            });

            superAdminUser = userRepository.findByEmail("cert_admin@eventpass.test").orElseGet(() -> {
                User u = new User();
                u.setEmail("cert_admin@eventpass.test");
                u.setPasswordHash("pw");
                u.setFullName("Cert Admin");
                u.setRoles(Set.of(adminRole));
                return userRepository.saveAndFlush(u);
            });

            gatekeeperDetails = new AppUserDetails(userRepository.findById(gatekeeperUser.getId()).orElseThrow());
            superAdminDetails = new AppUserDetails(userRepository.findById(superAdminUser.getId()).orElseThrow());

            certificateRepository.deleteAll();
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

    private Event createEventWithDays(int dayCount) {
        String code = "CERT" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        Event ev = new Event();
        ev.setName("Renaissance Coffee Festival 2026");
        ev.setEventCode(code);
        ev.setPassSeriesCode("S" + seqCounter++);
        ev.setStatus(EventStatus.ACTIVE);
        ev.setActivationPolicy(ActivationPolicy.SELF_SERVICE);
        ev.setCheckInPolicy(CheckInPolicy.SINGLE_ENTRY);
        ev.setTimezone("Asia/Kolkata");
        ev = eventRepository.saveAndFlush(ev);

        for (int i = 1; i <= dayCount; i++) {
            eventDayRepository.saveAndFlush(new EventDay(
                    ev, i, LocalDate.of(2026, 12, 11 + i), "Day " + i));
        }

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

    private BotsenseTemplateItem approvedImageTemplate(String name) {
        return approvedImageTemplate(name, "en");
    }

    private BotsenseTemplateItem approvedImageTemplate(String name, String language) {
        return BotsenseTemplateItem.builder()
                .name(name)
                .language(language)
                .category("UTILITY")
                .status("APPROVED")
                .headerType("IMAGE")
                .components(List.of(
                        Map.of("type", "HEADER", "format", "IMAGE"),
                        Map.of("type", "BODY", "text", "Hello {{1}}, Pass {{2}} on {{3}}")
                ))
                .build();
    }

    private BotsenseMessageResponse successMessage(String wamid) {
        BotsenseMessageResponse.MessageRef ref = new BotsenseMessageResponse.MessageRef();
        ref.setId(wamid);
        BotsenseMessageResponse res = new BotsenseMessageResponse();
        res.setMessages(List.of(ref));
        return res;
    }

    private void enableCertificateWhatsApp(String templateName) {
        WhatsAppNotificationSettings s = settingsRepository.findActiveSettings()
                .orElseGet(() -> WhatsAppNotificationSettings.builder()
                        .otpTemplateName("rcf")
                        .otpTemplateLanguage("en")
                        .passActivationTemplateName("rcf_activation_01")
                        .passActivationTemplateLanguage("en")
                        .eventReminderTemplateName("reminder_rcf")
                        .eventReminderTemplateLanguage("en")
                        .build());
        s.setIntegrationEnabled(true);
        s.setCertificateNotificationEnabled(true);
        s.setCertificateTemplateName(templateName);
        s.setCertificateTemplateLanguage("en");
        settingsRepository.saveAndFlush(s);
    }

    @Test
    @DisplayName("1. Static artwork overlay preserves exact 3508x2481 dimensions, leaves pixels outside name line untouched, and outputs crisp PDF")
    void testCertificateOverlayAndPdfIntegrity() throws Exception {
        UUID eventId = UUID.randomUUID();

        // Standard, Long & Unicode names
        List<String> names = List.of(
                "Aarav Sharma",
                "Dr. Venkatanarasimharajuvaripeta Subramanyam Krishnamurthy",
                "José Álvarez-Núñez"
        );

        BufferedImage baselineTemplate;
        try (InputStream is = getClass().getResourceAsStream(CertificateGenerationService.CERTIFICATE_RESOURCE_PATH)) {
            assertThat(is).isNotNull();
            baselineTemplate = ImageIO.read(is);
        }

        for (String name : names) {
            UUID passId = UUID.randomUUID();
            CertificateGenerationService.CertificateArtifact artifact =
                    certificateGenerationService.getOrGenerateCertificate(eventId, passId, name, true);

            assertThat(artifact.getRenderedLines()).isNotEmpty();
            assertThat(artifact.getRenderedFontSize()).isGreaterThan(0);
            assertThat(artifact.getPdfBytes()).isNotEmpty();
            assertThat(Files.exists(Path.of(artifact.getPdfPath()))).isTrue();
            assertThat(Path.of(artifact.getPdfPath()).getFileName().toString()).isEqualTo(passId + ".pdf");

            // Validate generated PDF parses cleanly with iText and preserves aspect ratio
            try (PdfDocument pdf = new PdfDocument(new PdfReader(new ByteArrayInputStream(artifact.getPdfBytes())))) {
                assertThat(pdf.getNumberOfPages()).isEqualTo(1);
                var pageBox = pdf.getFirstPage().getPageSize();
                float expectedRatio = 3508f / 2481f;
                float actualRatio = pageBox.getWidth() / pageBox.getHeight();
                assertThat(Math.abs(actualRatio - expectedRatio)).isLessThan(0.01f);
            }

            // Pixel-diff outside name zone must be zero (background artwork/signatures/logos untouched)
            BufferedImage rendered = ImageIO.read(new ByteArrayInputStream(artifact.getPngBytes()));
            assertThat(rendered.getWidth()).isEqualTo(3508);
            assertThat(rendered.getHeight()).isEqualTo(2481);

            int changedPixelsInside = 0;
            int changedPixelsOutside = 0;
            for (int y = 0; y < rendered.getHeight(); y += 4) {
                for (int x = 0; x < rendered.getWidth(); x += 4) {
                    if (rendered.getRGB(x, y) != baselineTemplate.getRGB(x, y)) {
                        boolean inNameZone = x >= 1780 && x <= 3095 && y >= 1668 && y < 1843;
                        if (inNameZone) {
                            changedPixelsInside++;
                        } else {
                            changedPixelsOutside++;
                        }
                    }
                }
            }
            assertThat(changedPixelsInside).isGreaterThan(0);
            assertThat(changedPixelsOutside).isZero();
        }
    }

    @Test
    @DisplayName("2. Pass verify/activation do not schedule certificate; genuine check-in schedules once at +1h; Day 2 does not duplicate")
    void testSchedulingOnlyOnGenuineCheckInWithOneHourDelay() {
        Event event = createEventWithDays(2);
        List<EventDay> days = eventDayRepository.findByEventIdOrderByDayNumberAsc(event.getId());
        PassResponse pass = createAndActivatePass(event, "Riya Kulkarni", "riya@rcf.test", "9811100001");

        // Activation alone must NOT schedule certificate
        assertThat(certificateRepository.findAll()).isEmpty();

        // Verification alone must NOT schedule certificate
        CheckInRequest verifyReq = new CheckInRequest();
        verifyReq.setEventId(event.getId());
        verifyReq.setRawToken(pass.getRawToken());
        verifyReq.setEventDayId(days.get(0).getId());
        CheckInVerificationResponse verifyRes = checkInService.verifyPass(verifyReq);
        assertThat(verifyRes.isEligibleForCheckIn()).isTrue();
        assertThat(certificateRepository.findAll()).isEmpty();

        // Genuine Day-1 check-in MUST schedule 1 job at checkedInAt + 60m
        CheckInRequest ci1 = new CheckInRequest();
        ci1.setEventId(event.getId());
        ci1.setRawToken(pass.getRawToken());
        ci1.setEventDayId(days.get(0).getId());
        ci1.setIdempotencyKey("idem-cert-day1");
        CheckInResponse res1 = checkInService.confirmCheckInWithConcurrencyRetry(ci1);
        assertThat(res1.getCheckInId()).isNotNull();

        List<CertificateDeliveryJob> jobs = certificateRepository.findAll();
        assertThat(jobs).hasSize(1);
        CertificateDeliveryJob job = jobs.get(0);
        assertThat(job.getAttendeeName()).isEqualTo("Riya Kulkarni");
        assertThat(Duration.between(job.getCheckedInAt(), job.getScheduledAt()).toMinutes()).isEqualTo(60L);
        assertThat(job.getOverallStatus()).isEqualTo(CertificateDeliveryStatus.SCHEDULED);

        // Before 1h elapses, processor must NOT process it
        certificateProcessor.processDueCertificates();
        verify(mailSender, never()).send(any(MimeMessage.class));
        assertThat(certificateRepository.findById(job.getId()).orElseThrow().getOverallStatus())
                .isEqualTo(CertificateDeliveryStatus.SCHEDULED);

        // Day-2 check-in must NOT create a second certificate job for the same (attendee, event)
        CheckInRequest ci2 = new CheckInRequest();
        ci2.setEventId(event.getId());
        ci2.setRawToken(pass.getRawToken());
        ci2.setEventDayId(days.get(1).getId());
        ci2.setIdempotencyKey("idem-cert-day2");
        checkInService.confirmCheckInWithConcurrencyRetry(ci2);

        assertThat(certificateRepository.findAll()).hasSize(1);
    }

    @Test
    @DisplayName("3. Dual-channel delivery sends PDF email attachment and Botsense IMAGE certificate template once due, keeping channels independent")
    void testIndependentEmailAndWhatsAppDelivery() throws Exception {
        Event event = createEventWithDays(1);
        PassResponse pass = createAndActivatePass(event, "Kabir Mehta", "kabir@rcf.test", "9811100002");

        CheckInRequest ci = new CheckInRequest();
        ci.setEventId(event.getId());
        ci.setRawToken(pass.getRawToken());
        ci.setIdempotencyKey("idem-dual-channel");
        checkInService.confirmCheckInWithConcurrencyRetry(ci);

        CertificateDeliveryJob job = certificateRepository.findAll().get(0);
        // Simulate 1 hour elapsed
        job.setScheduledAt(Instant.now().minusSeconds(30));
        certificateRepository.saveAndFlush(job);

        // First poll: WhatsApp toggle DISABLED -> Email MUST still send, job becomes PARTIALLY_SENT
        certificateProcessor.processDueCertificates();

        ArgumentCaptor<MimeMessage> mailCaptor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, times(1)).send(mailCaptor.capture());
        MimeMessage sentEmail = mailCaptor.getValue();
        assertThat(sentEmail.getSubject()).isEqualTo("Your Renaissance Coffee Festival 2026 Participation Certificate");

        Multipart mp = (Multipart) sentEmail.getContent();
        boolean foundPdfAttachment = false;
        for (int i = 0; i < mp.getCount(); i++) {
            MimeBodyPart part = (MimeBodyPart) mp.getBodyPart(i);
            if (CertificateGenerationService.CERTIFICATE_FILENAME.equals(part.getFileName())) {
                foundPdfAttachment = true;
            }
        }
        assertThat(foundPdfAttachment).isTrue();

        CertificateDeliveryJob afterEmailOnly = certificateRepository.findById(job.getId()).orElseThrow();
        assertThat(afterEmailOnly.getEmailStatus()).isEqualTo(ChannelDeliveryStatus.SENT);
        assertThat(afterEmailOnly.getWhatsappStatus()).isEqualTo(ChannelDeliveryStatus.PENDING);
        assertThat(afterEmailOnly.getOverallStatus()).isEqualTo(CertificateDeliveryStatus.PARTIALLY_SENT);

        // Now enable WhatsApp certificate toggle + approved IMAGE template
        enableCertificateWhatsApp("rcf_checkin_certificate_0812");
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(approvedImageTemplate("rcf_checkin_certificate_0812")));
        when(botsenseApiClient.uploadMedia(any(), eq("certificate.png"), eq("image/png")))
                .thenReturn("999001");

        when(botsenseApiClient.sendTemplateMessage(anyString(), eq("rcf_checkin_certificate_0812"), eq("en"), anyList()))
                .thenReturn(successMessage("wamid.cert.777"));

        // Next poll sends ONLY WhatsApp without duplicating Email
        certificateProcessor.processDueCertificates();

        verify(mailSender, times(1)).send(any(MimeMessage.class)); // Still 1!
        verify(botsenseApiClient, times(1)).uploadMedia(any(), eq("certificate.png"), eq("image/png"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<BotsenseMessageRequest.Component>> compCaptor = ArgumentCaptor.forClass(List.class);
        verify(botsenseApiClient, times(1)).sendTemplateMessage(
                eq("+919811100002"), eq("rcf_checkin_certificate_0812"), eq("en"), compCaptor.capture());

        List<BotsenseMessageRequest.Component> sentComps = compCaptor.getValue();
        assertThat(sentComps.get(0).getType()).isEqualTo("header");
        assertThat(sentComps.get(0).getParameters().get(0).getType()).isEqualTo("image");
        assertThat(sentComps.get(0).getParameters().get(0).getDocument()).isNull();
        assertThat(sentComps.get(0).getParameters().get(0).getImage().getId()).isEqualTo(999001L);
        assertThat(sentComps.get(0).getParameters().get(0).getImage().getLink()).isNull();
        assertThat(sentComps.get(1).getType()).isEqualTo("body");
        assertThat(sentComps.get(1).getParameters()).hasSize(3);

        CertificateDeliveryJob completed = certificateRepository.findById(job.getId()).orElseThrow();
        assertThat(completed.getOverallStatus()).isEqualTo(CertificateDeliveryStatus.COMPLETED);
        assertThat(completed.getWhatsappStatus()).isEqualTo(ChannelDeliveryStatus.SENT);
        assertThat(completed.getWhatsappMediaId()).isEqualTo("999001");
        assertThat(completed.getWhatsappProviderMessageId()).isEqualTo("wamid.cert.777");
        assertThat(whatsAppLogRepository.findAll()).anyMatch(l -> l.getNotificationType() == WhatsAppNotificationType.CERTIFICATE);
    }

    @Test
    @DisplayName("4. Rejects sending PNG image to DOCUMENT template, marks timeout as UNKNOWN without auto-resend, and recovers expired lease")
    void testTemplateSafetyTimeoutUnknownAndAdminResend() {
        Event event = createEventWithDays(1);
        PassResponse pass = createAndActivatePass(event, "Meera Nair", "meera@rcf.test", "9811100003");

        CheckInRequest ci = new CheckInRequest();
        ci.setEventId(event.getId());
        ci.setRawToken(pass.getRawToken());
        ci.setIdempotencyKey("idem-safety");
        checkInService.confirmCheckInWithConcurrencyRetry(ci);

        CertificateDeliveryJob job = certificateRepository.findAll().get(0);
        job.setScheduledAt(Instant.now().minusSeconds(60));
        certificateRepository.saveAndFlush(job);

        enableCertificateWhatsApp("rcf_doc_cert_01");

        // Incompatible DOCUMENT header template MUST NOT receive WhatsApp image upload/send
        BotsenseTemplateItem docTpl = BotsenseTemplateItem.builder()
                .name("rcf_doc_cert_01")
                .language("en")
                .status("APPROVED")
                .headerType("DOCUMENT")
                .components(List.of(Map.of("type", "HEADER", "format", "DOCUMENT")))
                .build();
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(docTpl));

        certificateProcessor.processDueCertificates();
        verify(botsenseApiClient, never()).uploadMedia(any(), any(), any());
        verify(botsenseApiClient, never()).sendTemplateMessage(any(), any(), any(), any());

        CertificateDeliveryJob afterConfigErr = certificateRepository.findById(job.getId()).orElseThrow();
        assertThat(afterConfigErr.getEmailStatus()).isEqualTo(ChannelDeliveryStatus.SENT);
        assertThat(afterConfigErr.getWhatsappStatus()).isEqualTo(ChannelDeliveryStatus.FAILED);
        assertThat(afterConfigErr.getWhatsappError()).contains("headerType=DOCUMENT");

        // Fix template to APPROVED IMAGE + simulate Botsense READ_TIMEOUT
        enableCertificateWhatsApp("rcf_checkin_certificate_0812");
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(approvedImageTemplate("rcf_checkin_certificate_0812")));
        when(botsenseApiClient.uploadMedia(any(), eq("certificate.png"), eq("image/png")))
                .thenReturn("888001");
        BotsenseMessageResponse timeoutErr = BotsenseMessageResponse.builder()
                .error(BotsenseMessageResponse.ErrorDetails.builder()
                        .code("READ_TIMEOUT")
                        .type("READ_TIMEOUT")
                        .message("Socket read timed out")
                        .build())
                .build();
        when(botsenseApiClient.sendTemplateMessage(anyString(), eq("rcf_checkin_certificate_0812"), eq("en"), anyList()))
                .thenReturn(timeoutErr);

        // Admin triggers manual resend -> encounters timeout -> must lock as UNKNOWN
        authenticateAs(superAdminDetails);
        certificateDeliveryService.adminResendCertificate(job.getId(), false, "cert_admin@eventpass.test");
        certificateProcessor.processDueCertificates();

        CertificateDeliveryJob afterTimeout = certificateRepository.findById(job.getId()).orElseThrow();
        assertThat(afterTimeout.getWhatsappStatus()).isEqualTo(ChannelDeliveryStatus.UNKNOWN);
        assertThat(afterTimeout.getOverallStatus()).isEqualTo(CertificateDeliveryStatus.UNKNOWN);

        // Polling again MUST NOT auto-resend UNKNOWN
        certificateProcessor.processDueCertificates();
        verify(botsenseApiClient, times(1)).sendTemplateMessage(anyString(), eq("rcf_checkin_certificate_0812"), eq("en"), anyList());

        // Email failure isolation test (transient mail exception -> retryable while WhatsApp succeeds)
        PassResponse pass2 = createAndActivatePass(event, "Arjun Bose", "arjun@rcf.test", "9811100004");
        CheckInRequest ci2 = new CheckInRequest();
        ci2.setEventId(event.getId());
        ci2.setRawToken(pass2.getRawToken());
        ci2.setIdempotencyKey("idem-email-fail");
        checkInService.confirmCheckInWithConcurrencyRetry(ci2);

        UUID pass2AttendeeId = passRepository.findById(pass2.getId()).orElseThrow().getAttendee().getId();
        CertificateDeliveryJob job2 = certificateRepository.findByAttendeeIdAndEventId(
                pass2AttendeeId, event.getId()).orElseThrow();
        job2.setScheduledAt(Instant.now().minusSeconds(60));
        job2.setProcessingLeaseUntil(Instant.now().minusSeconds(300));
        job2.setOverallStatus(CertificateDeliveryStatus.PROCESSING);
        certificateRepository.saveAndFlush(job2);

        // Recover expired PROCESSING lease -> safely detects ambiguous WhatsApp before crash
        certificateProcessor.recoverExpiredProcessingLeases();
        CertificateDeliveryJob recovered = certificateRepository.findById(job2.getId()).orElseThrow();
        assertThat(recovered.getProcessingLeaseUntil()).isNull();
        assertThat(recovered.getWhatsappStatus()).isEqualTo(ChannelDeliveryStatus.UNKNOWN);

        // Force email failure then verify independent WA success if WA pending
        doThrow(new MailSendException("SMTP timeout")).when(mailSender).send(any(MimeMessage.class));
        recovered.setWhatsappStatus(ChannelDeliveryStatus.PENDING);
        recovered.setOverallStatus(CertificateDeliveryStatus.RETRY_WAIT);
        recovered.setNextRetryAt(Instant.now().minusSeconds(10));
        certificateRepository.saveAndFlush(recovered);

        when(botsenseApiClient.sendTemplateMessage(eq("+919811100004"), eq("rcf_checkin_certificate_0812"), eq("en"), anyList()))
                .thenReturn(successMessage("wamid.ok.2"));

        certificateProcessor.processDueCertificates();
        CertificateDeliveryJob partial = certificateRepository.findById(job2.getId()).orElseThrow();
        assertThat(partial.getWhatsappStatus()).isEqualTo(ChannelDeliveryStatus.SENT);
        assertThat(partial.getEmailStatus()).isEqualTo(ChannelDeliveryStatus.FAILED);
        assertThat(partial.getOverallStatus()).isEqualTo(CertificateDeliveryStatus.RETRY_WAIT);
    }

    @Test
    @DisplayName("5. Admin panel dynamically updates certificate delay minutes and new check-ins immediately honor the configured delay")
    void testDynamicAdminConfiguredCertificateDelayMinutes() {
        Event event = createEventWithDays(1);
        PassResponse pass15Min = createAndActivatePass(event, "Dynamic Delay", "delay15@rcf.test", "9811100005");

        authenticateAs(superAdminDetails);
        // Simulate live Botsense catalog containing rcf_activation_01 (IMAGE), rcf_doc_cert_01 (DOCUMENT), and rcf_checkin_certificate_0812 without explicit HEADER metadata
        BotsenseTemplateItem omittedMetaCertTpl = BotsenseTemplateItem.builder()
                .name("rcf_checkin_certificate_0812")
                .language("en")
                .status("APPROVED")
                .build();
        assertThat(WhatsAppNotificationService.resolveTemplateHeaderType(omittedMetaCertTpl)).isEqualTo("IMAGE");

        when(botsenseApiClient.listTemplates()).thenReturn(List.of(
                BotsenseTemplateItem.builder()
                        .name("rcf_activation_01")
                        .language("en")
                        .status("APPROVED")
                        .headerType("IMAGE")
                        .build(),
                BotsenseTemplateItem.builder()
                        .name("rcf_doc_cert_01")
                        .language("en")
                        .status("APPROVED")
                        .headerType("DOCUMENT")
                        .build(),
                omittedMetaCertTpl
        ));
        com.app.eventmanagmentsystem.payload.whatsapp.UpdateWhatsAppSettingsRequest updateReq =
                com.app.eventmanagmentsystem.payload.whatsapp.UpdateWhatsAppSettingsRequest.builder()
                        .integrationEnabled(true)
                        .certificateNotificationEnabled(true)
                        .otpTemplateName("rcf")
                        .otpTemplateLanguage("en")
                        .passActivationTemplateName("rcf_activation_01")
                        .passActivationTemplateLanguage("en")
                        .eventReminderTemplateName("reminder_rcf")
                        .eventReminderTemplateLanguage("en")
                        .certificateTemplateName("rcf_checkin_certificate_0812")
                        .certificateTemplateLanguage("en")
                        .certificateDelayMinutes(15)
                        .reminderLeadHours(24)
                        .build();

        var updatedSettings = settingsService.updateSettings(updateReq, "cert_admin@eventpass.test");
        assertThat(updatedSettings.getCertificateDelayMinutes()).isEqualTo(15);
        assertThat(updatedSettings.getCertificateTemplateName()).isEqualTo("rcf_checkin_certificate_0812");
        assertThat(updatedSettings.isCertificateNotificationEnabled()).isTrue();

        // Explicit selection of a non-IMAGE template in live catalog must be rejected
        updateReq.setCertificateTemplateName("rcf_doc_cert_01");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> settingsService.updateSettings(updateReq, "cert_admin@eventpass.test"))
                .isInstanceOf(com.app.eventmanagmentsystem.exceptions.InvalidRequestException.class)
                .hasMessageContaining("IMAGE");
        updateReq.setCertificateTemplateName("rcf_checkin_certificate_0812");

        authenticateAs(gatekeeperDetails);
        CheckInRequest ci15 = new CheckInRequest();
        ci15.setEventId(event.getId());
        ci15.setRawToken(pass15Min.getRawToken());
        ci15.setIdempotencyKey("idem-delay-15");
        checkInService.confirmCheckInWithConcurrencyRetry(ci15);

        UUID att15 = passRepository.findById(pass15Min.getId()).orElseThrow().getAttendee().getId();
        CertificateDeliveryJob job15 = certificateRepository.findByAttendeeIdAndEventId(att15, event.getId()).orElseThrow();
        assertThat(Duration.between(job15.getCheckedInAt(), job15.getScheduledAt()).toMinutes()).isEqualTo(15L);

        // Now test 0-minute (immediate) configuration + restore default 60m afterwards
        authenticateAs(superAdminDetails);
        updateReq.setCertificateDelayMinutes(0);
        assertThat(settingsService.updateSettings(updateReq, "cert_admin@eventpass.test").getCertificateDelayMinutes()).isEqualTo(0);

        PassResponse pass0Min = createAndActivatePass(event, "Immediate Cert", "delay0@rcf.test", "9811100006");
        authenticateAs(gatekeeperDetails);
        CheckInRequest ci0 = new CheckInRequest();
        ci0.setEventId(event.getId());
        ci0.setRawToken(pass0Min.getRawToken());
        ci0.setIdempotencyKey("idem-delay-0");
        checkInService.confirmCheckInWithConcurrencyRetry(ci0);

        UUID att0 = passRepository.findById(pass0Min.getId()).orElseThrow().getAttendee().getId();
        CertificateDeliveryJob job0 = certificateRepository.findByAttendeeIdAndEventId(att0, event.getId()).orElseThrow();
        assertThat(Duration.between(job0.getCheckedInAt(), job0.getScheduledAt()).toMinutes()).isEqualTo(0L);

        // Restore default 60 minutes so shared test DB stays clean
        authenticateAs(superAdminDetails);
        updateReq.setCertificateNotificationEnabled(false);
        updateReq.setCertificateDelayMinutes(60);
        settingsService.updateSettings(updateReq, "cert_admin@eventpass.test");
    }

    @Test
    @DisplayName("6. Non-numeric media ID falls back to public PNG image link, uses live translation language, and enforces check-in")
    void testNonNumericMediaIdFallsBackToPublicImageLink() throws Exception {
        Event event = createEventWithDays(1);
        PassResponse checkedInPass = createAndActivatePass(event, "Fallback Link Attendee", "fallback@rcf.test", "9811100007");
        PassResponse uncheckedPass = createAndActivatePass(event, "Unchecked Attendee", "unchecked@rcf.test", "9811100008");

        authenticateAs(gatekeeperDetails);
        CheckInRequest ciReq = new CheckInRequest();
        ciReq.setEventId(event.getId());
        ciReq.setRawToken(checkedInPass.getRawToken());
        ciReq.setIdempotencyKey("idem-cert-fallback-link");
        checkInService.confirmCheckInWithConcurrencyRetry(ciReq);

        UUID attendeeId = passRepository.findById(checkedInPass.getId()).orElseThrow().getAttendee().getId();
        CertificateDeliveryJob job = certificateRepository.findByAttendeeIdAndEventId(attendeeId, event.getId()).orElseThrow();
        job.setScheduledAt(Instant.now().minusSeconds(10));
        certificateRepository.saveAndFlush(job);

        enableCertificateWhatsApp("rcf_certificate_01");
        when(botsenseApiClient.listTemplates()).thenReturn(List.of(approvedImageTemplate("rcf_certificate_01", "en_US")));
        when(botsenseApiClient.uploadMedia(any(), eq("certificate.png"), eq("image/png")))
                .thenReturn("ls_med_1845624769979307");
        when(botsenseApiClient.sendTemplateMessage(anyString(), eq("rcf_certificate_01"), eq("en_US"), anyList()))
                .thenReturn(successMessage("wamid.cert.link.888"));

        certificateProcessor.processDueCertificates();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<BotsenseMessageRequest.Component>> compCaptor = ArgumentCaptor.forClass(List.class);
        verify(botsenseApiClient, times(1)).sendTemplateMessage(
                eq("+919811100007"), eq("rcf_certificate_01"), eq("en_US"), compCaptor.capture());

        BotsenseMessageRequest.Parameter headerParam = compCaptor.getValue().get(0).getParameters().get(0);
        assertThat(headerParam.getType()).isEqualTo("image");
        assertThat(headerParam.getDocument()).isNull();
        assertThat(headerParam.getImage().getId()).isNull();
        assertThat(headerParam.getImage().getLink())
                .isEqualTo("https://event.areyoureporting.com/api/v1/passes/" + checkedInPass.getId() + "/whatsapp-certificate-image");

        CertificateDeliveryJob completed = certificateRepository.findById(job.getId()).orElseThrow();
        assertThat(completed.getWhatsappStatus()).isEqualTo(ChannelDeliveryStatus.SENT);

        // Public WhatsApp certificate endpoint must serve PNG image without auth for checked-in pass
        SecurityContextHolder.clearContext();
        MvcResult pngResult = mockMvc.perform(get("/api/v1/passes/{passId}/whatsapp-certificate-image", checkedInPass.getId()))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andReturn();
        byte[] pngBytes = pngResult.getResponse().getContentAsByteArray();
        assertThat(pngBytes.length).isGreaterThan(1000);
        assertThat(pngBytes[0]).isEqualTo((byte) 0x89);
        assertThat(pngBytes[1]).isEqualTo((byte) 'P');
        assertThat(pngBytes[2]).isEqualTo((byte) 'N');
        assertThat(pngBytes[3]).isEqualTo((byte) 'G');

        // Unchecked pass must not expose a certificate publicly
        mockMvc.perform(get("/api/v1/passes/{passId}/whatsapp-certificate-image", uncheckedPass.getId()))
                .andExpect(status().isNotFound());

        // Restore toggle state in case tests run out of order
        settingsRepository.findActiveSettings().ifPresent(s -> {
            s.setCertificateNotificationEnabled(false);
            settingsRepository.saveAndFlush(s);
        });
    }
}
