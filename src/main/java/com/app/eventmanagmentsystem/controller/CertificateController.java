package com.app.eventmanagmentsystem.controller;

import com.app.eventmanagmentsystem.exceptions.ResourceNotFoundException;
import com.app.eventmanagmentsystem.model.Attendee;
import com.app.eventmanagmentsystem.model.EventPass;
import com.app.eventmanagmentsystem.repository.EventPassRepository;
import com.app.eventmanagmentsystem.service.impl.CertificateGenerationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@Tag(name = "Certificates", description = "Authenticated participation certificate download endpoints")
@RestController
@RequestMapping("/api/v1/certificates")
@RequiredArgsConstructor
public class CertificateController {

    private final EventPassRepository eventPassRepository;
    private final CertificateGenerationService certificateGenerationService;

    @Operation(summary = "Download participation certificate PDF for a pass",
               description = "Generates or returns the cached personalized RCF 2026 Participation Certificate PDF. Requires authenticated staff/admin permissions.")
    @GetMapping(value = "/{passId}/download", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("hasAnyAuthority('PASS_VIEW', 'CHECKIN_SCAN', 'CHECKIN_VIEW', 'WHATSAPP_CONFIG_VIEW', 'WHATSAPP_CONFIG_MANAGE')")
    public ResponseEntity<byte[]> downloadCertificate(
            @Parameter(description = "Pass UUID") @PathVariable UUID passId) {
        EventPass pass = eventPassRepository.findByIdWithEventAndDaysAndAttendee(passId)
                .orElseThrow(() -> new ResourceNotFoundException("EventPass", passId.toString()));

        Attendee attendee = pass.getAttendee();
        String attendeeName = (attendee != null && attendee.getFullName() != null && !attendee.getFullName().isBlank())
                ? attendee.getFullName().trim()
                : "Participant";
        UUID eventId = pass.getEvent().getId();

        CertificateGenerationService.CertificateArtifact artifact =
                certificateGenerationService.getOrGenerateCertificate(eventId, passId, attendeeName);

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .contentLength(artifact.getPdfBytes().length)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + CertificateGenerationService.CERTIFICATE_FILENAME + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(artifact.getPdfBytes());
    }
}
