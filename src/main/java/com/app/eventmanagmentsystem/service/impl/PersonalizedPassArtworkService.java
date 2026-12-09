package com.app.eventmanagmentsystem.service.impl;

import com.app.eventmanagmentsystem.model.WhatsAppCampaignDelivery;
import com.app.eventmanagmentsystem.model.enums.WhatsAppCampaignDeliveryStatus;
import com.app.eventmanagmentsystem.payload.pass.PassImageSnapshot;
import com.app.eventmanagmentsystem.repository.WhatsAppCampaignDeliveryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Reusable personalized reminder & itinerary artwork generator.
 * <ul>
 *   <li>Midnight reminder: {@code /passes/RCF 2026 Pass Reminder.png} (exact 1097 x 1434 preserved)</li>
 *   <li>Soft entry reminder (2:30 PM): reuses {@link PassImageService#generateAndSaveWhatsAppPassImage} ({@code /passes/rcf whatsapp1.png})</li>
 *   <li>Itinerary: {@code /passes/Renaissance Coffee Festival Guide.png} (exact 2000 x 1334 preserved untouched)</li>
 * </ul>
 * Artifacts are stored per logical campaign delivery using opaque UUID keys so retries reuse the
 * same image without overwriting other attendees' files or exposing filesystem paths.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PersonalizedPassArtworkService {

    private static final String MIDNIGHT_TEMPLATE_PATH = "/passes/RCF 2026 Pass Reminder.png";
    private static final String ITINERARY_GUIDE_PATH = "/passes/Renaissance Coffee Festival Guide.png";

    private final PassImageService passImageService;
    private final PassImageDataLoader passImageDataLoader;
    private final WhatsAppCampaignDeliveryRepository deliveryRepository;

    @Value("${app.upload.dir:uploads}")
    private String baseUploadDir;

    @Value("${app.whatsapp.campaign.artifact-retention-hours:168}")
    private long artifactRetentionHours;

    private static final long MAX_BOTSENSE_IMAGE_BYTES = 4_800_000L;
    private volatile BufferedImage cachedMidnightTemplate;
    private volatile byte[] cachedItineraryBytes;
    private volatile byte[] cachedNormalizedGateBytes;

    public record GeneratedArtifact(String artifactKey, String artifactPath, byte[] bytes, String filename, String mimeType) {}

    public GeneratedArtifact generatePersonalizedMidnightReminder(UUID passId, UUID deliveryId) {
        return generatePersonalizedMidnightReminder(passImageDataLoader.loadSnapshot(passId), deliveryId);
    }

    public GeneratedArtifact generatePersonalizedMidnightReminder(PassImageSnapshot snapshot, UUID deliveryId) {
        if (snapshot == null) {
            throw new IllegalArgumentException("Pass snapshot is required for midnight reminder artwork");
        }
        try {
            BufferedImage template = getMidnightTemplateImage();
            if (template == null) {
                throw new IllegalStateException("Artwork resource not found: " + MIDNIGHT_TEMPLATE_PATH);
            }

            int width = template.getWidth();   // 1097
            int height = template.getHeight(); // 1434

            BufferedImage composite = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g2d = composite.createGraphics();
            g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2d.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            // 1. Preserve supplied artwork dimensions, colors, logos, and composition untouched
            g2d.drawImage(template, 0, 0, null);

            double sx = width / 1097.0;
            double sy = height / 1434.0;

            // 2. QR Area (measured pixel box x=455..639, y=880..1068)
            int qrBoxX = (int) Math.round(455 * sx);
            int qrBoxY = (int) Math.round(880 * sy);
            int qrBoxW = (int) Math.round(184 * sx);
            int qrBoxH = (int) Math.round(188 * sy);

            g2d.setColor(Color.WHITE);
            g2d.fill(new RoundRectangle2D.Float(qrBoxX, qrBoxY, qrBoxW, qrBoxH, (float) (18 * sx), (float) (18 * sx)));

            if (snapshot.isNoQr()) {
                drawNoQrLabel(g2d, qrBoxX, qrBoxY, qrBoxW, qrBoxH, sx, sy);
            } else {
                String qrPayload = buildCanonicalPassQrPayload(snapshot);
                int qrSize = (int) Math.round(170 * sx);
                BufferedImage qrImg = passImageService.generateQrCodeImage(qrPayload, qrSize, qrSize);
                if (qrImg != null) {
                    int qrX = qrBoxX + (qrBoxW - qrSize) / 2;
                    int qrY = qrBoxY + (qrBoxH - qrSize) / 2;
                    g2d.drawImage(qrImg, qrX, qrY, null);
                }
            }

            // 3. Pass Number Pill (to the right of '#' icon: x=712..924, y=908..960)
            String passNumberText = resolveDisplayPassNumber(snapshot);
            int passAreaX = (int) Math.round(712 * sx);
            int passAreaY = (int) Math.round(908 * sy);
            int passAreaW = (int) Math.round(212 * sx);
            int passAreaH = (int) Math.round(52 * sy);
            drawFittedText(g2d, passNumberText, passAreaX, passAreaY, passAreaW, passAreaH,
                    (int) Math.round(20 * sx), (int) Math.round(12 * sx), new Color(0x2D, 0x16, 0x0B));

            // 4. Attendee Name Pill (to the right of person icon: x=712..924, y=988..1042)
            String attendeeName = snapshot.getAttendeeName() != null && !snapshot.getAttendeeName().isBlank()
                    ? snapshot.getAttendeeName().trim().toUpperCase()
                    : "GUEST";
            int nameAreaX = (int) Math.round(712 * sx);
            int nameAreaY = (int) Math.round(988 * sy);
            int nameAreaW = (int) Math.round(212 * sx);
            int nameAreaH = (int) Math.round(54 * sy);
            drawFittedText(g2d, attendeeName, nameAreaX, nameAreaY, nameAreaW, nameAreaH,
                    (int) Math.round(19 * sx), (int) Math.round(11 * sx), new Color(0x2D, 0x16, 0x0B));

            g2d.dispose();

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(composite, "PNG", baos);
            byte[] bytes = ensureUnderMediaLimit(baos.toByteArray(), composite);

            return persistArtifactIfNeeded("midnight-reminder", snapshot.getPassId(), deliveryId, bytes);
        } catch (Exception e) {
            log.error("Failed generating midnight reminder artwork for pass {}: {}", snapshot.getPassId(), e.getMessage(), e);
            throw new RuntimeException("Could not generate midnight reminder artwork: " + e.getMessage(), e);
        }
    }

    public GeneratedArtifact generatePersonalizedEntryPassReminder(UUID passId, UUID deliveryId) {
        return generatePersonalizedEntryPassReminder(passImageDataLoader.loadSnapshot(passId), deliveryId);
    }

    public GeneratedArtifact generatePersonalizedEntryPassReminder(PassImageSnapshot snapshot, UUID deliveryId) {
        if (snapshot == null) {
            throw new IllegalArgumentException("Pass snapshot is required for entry pass reminder artwork");
        }
        // Reuse existing EventPass WhatsApp image pipeline (rcf whatsapp1.png + canonical QR + seq + attendee name)
        byte[] bytes = passImageService.generateAndSaveWhatsAppPassImage(snapshot);
        return persistArtifactIfNeeded("gate-reminder", snapshot.getPassId(), deliveryId, bytes);
    }

    public GeneratedArtifact loadStaticItineraryArtwork() {
        byte[] bytes = getItineraryArtworkBytes();
        return new GeneratedArtifact("itinerary-guide-static", null, bytes, "rcf-itinerary-guide.png", "image/png");
    }

    /**
     * Reuses existing stored artwork for a retry without regenerating/overwriting other deliveries.
     */
    public byte[] loadOrReadExistingArtifact(String artifactPath) {
        if (artifactPath == null || artifactPath.isBlank()) return null;
        try {
            Path p = Paths.get(artifactPath);
            if (Files.exists(p) && Files.isRegularFile(p)) {
                return Files.readAllBytes(p);
            }
        } catch (Exception e) {
            log.debug("Could not read cached artifact {}: {}", artifactPath, e.getMessage());
        }
        return null;
    }

    public byte[] readStaticPreviewByType(String artworkType) {
        if ("MIDNIGHT_REMINDER".equalsIgnoreCase(artworkType)) {
            return readClasspathBytes(MIDNIGHT_TEMPLATE_PATH);
        }
        if ("GATE_REMINDER".equalsIgnoreCase(artworkType)) {
            return getNormalizedGatePreviewBytes();
        }
        if ("ITINERARY_STATIC".equalsIgnoreCase(artworkType)) {
            return getItineraryArtworkBytes();
        }
        return null;
    }

    private GeneratedArtifact persistArtifactIfNeeded(String folder, UUID passId, UUID deliveryId, byte[] bytes) {
        if (deliveryId == null) {
            String previewKey = UUID.randomUUID().toString();
            return new GeneratedArtifact(previewKey, null, bytes, folder + "-" + previewKey + ".png", "image/png");
        }

        String artifactKey = UUID.randomUUID().toString();
        Path dir = Paths.get(baseUploadDir, "whatsapp-campaigns", folder);
        try {
            if (!Files.exists(dir)) {
                Files.createDirectories(dir);
            }
            String filename = deliveryId + "_" + passId + "_" + artifactKey.substring(0, 8) + ".png";
            Path target = dir.resolve(filename);
            Path tempTarget = dir.resolve(filename + ".tmp." + UUID.randomUUID());
            Files.write(tempTarget, bytes);
            Files.move(tempTarget, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return new GeneratedArtifact(artifactKey, target.toString(), bytes, filename, "image/png");
        } catch (IOException e) {
            throw new RuntimeException("Failed storing personalized artwork: " + e.getMessage(), e);
        }
    }

    private String buildCanonicalPassQrPayload(PassImageSnapshot snapshot) {
        String identifier = snapshot.getPassNumber() != null && !snapshot.getPassNumber().isBlank()
                ? snapshot.getPassNumber()
                : snapshot.getPassId().toString();
        return passImageService.buildActivationUrl(identifier);
    }

    private String resolveDisplayPassNumber(PassImageSnapshot snapshot) {
        if (snapshot.getPassNumber() != null && !snapshot.getPassNumber().isBlank()) {
            return snapshot.getPassNumber().trim();
        }
        if (snapshot.getSequenceNumber() != null) {
            return String.format("#%04d", snapshot.getSequenceNumber());
        }
        return "#0001";
    }

    private void drawFittedText(Graphics2D g2d, String text, int x, int y, int width, int height,
                                int maxFontPx, int minFontPx, Color color) {
        String display = text != null ? text.trim() : "";
        if (display.isEmpty()) return;

        int fontSize = maxFontPx;
        Font font = new Font("SansSerif", Font.BOLD, fontSize);
        FontMetrics fm = g2d.getFontMetrics(font);
        while (fm.stringWidth(display) > width && fontSize > minFontPx) {
            fontSize--;
            font = new Font("SansSerif", Font.BOLD, fontSize);
            fm = g2d.getFontMetrics(font);
        }
        if (fm.stringWidth(display) > width) {
            while (display.length() > 3 && fm.stringWidth(display + "...") > width) {
                display = display.substring(0, display.length() - 1).trim();
            }
            display += "...";
        }
        g2d.setColor(color);
        g2d.setFont(font);
        int textY = y + ((height - fm.getHeight()) / 2) + fm.getAscent();
        g2d.drawString(display, x, textY);
    }

    private void drawNoQrLabel(Graphics2D g2d, int boxX, int boxY, int boxW, int boxH, double sx, double sy) {
        g2d.setColor(new Color(0x92, 0x40, 0x0e));
        g2d.setFont(new Font("SansSerif", Font.BOLD, (int) Math.round(22 * sx)));
        FontMetrics fm = g2d.getFontMetrics();
        String t1 = "WALK-IN";
        g2d.drawString(t1, boxX + (boxW - fm.stringWidth(t1)) / 2, boxY + (boxH / 2) - (int) Math.round(6 * sy));
        g2d.setFont(new Font("SansSerif", Font.BOLD, (int) Math.round(16 * sx)));
        fm = g2d.getFontMetrics();
        String t2 = "NO QR";
        g2d.drawString(t2, boxX + (boxW - fm.stringWidth(t2)) / 2, boxY + (boxH / 2) + (int) Math.round(18 * sy));
    }

    public BufferedImage getMidnightTemplateImage() {
        BufferedImage cached = cachedMidnightTemplate;
        if (cached != null) return cached;
        synchronized (this) {
            if (cachedMidnightTemplate != null) return cachedMidnightTemplate;
            try (InputStream in = getClass().getResourceAsStream(MIDNIGHT_TEMPLATE_PATH)) {
                if (in != null) {
                    cachedMidnightTemplate = ImageIO.read(in);
                }
            } catch (IOException e) {
                log.error("Failed reading {}: {}", MIDNIGHT_TEMPLATE_PATH, e.getMessage());
            }
            return cachedMidnightTemplate;
        }
    }

    public byte[] getItineraryArtworkBytes() {
        byte[] cached = cachedItineraryBytes;
        if (cached != null) return cached;
        synchronized (this) {
            if (cachedItineraryBytes != null) return cachedItineraryBytes;
            cachedItineraryBytes = readClasspathBytes(ITINERARY_GUIDE_PATH);
            return cachedItineraryBytes;
        }
    }

    public byte[] getNormalizedGatePreviewBytes() {
        byte[] cached = cachedNormalizedGateBytes;
        if (cached != null) return cached;
        synchronized (this) {
            if (cachedNormalizedGateBytes != null) return cachedNormalizedGateBytes;
            BufferedImage normalized = passImageService.getNormalizedWhatsAppTemplate();
            if (normalized == null) {
                cachedNormalizedGateBytes = readClasspathBytes("/passes/rcf whatsapp1.png");
                return cachedNormalizedGateBytes;
            }
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                ImageIO.write(normalized, "PNG", baos);
                cachedNormalizedGateBytes = ensureUnderMediaLimit(baos.toByteArray(), normalized);
                return cachedNormalizedGateBytes;
            } catch (IOException e) {
                throw new RuntimeException("Failed encoding normalized gate reminder preview: " + e.getMessage(), e);
            }
        }
    }

    public static boolean isJpegBytes(byte[] bytes) {
        return bytes != null && bytes.length >= 2
                && bytes[0] == (byte) 0xFF
                && bytes[1] == (byte) 0xD8;
    }

    private byte[] ensureUnderMediaLimit(byte[] pngBytes, BufferedImage img) throws IOException {
        if (pngBytes == null || pngBytes.length <= MAX_BOTSENSE_IMAGE_BYTES || img == null) {
            return pngBytes;
        }
        // Re-encode opaque RGB JPEG if PNG exceeds Botsense/Meta 5MB image upload limit
        BufferedImage rgb = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, rgb.getWidth(), rgb.getHeight());
        g.drawImage(img, 0, 0, null);
        g.dispose();

        ByteArrayOutputStream jpegOut = new ByteArrayOutputStream();
        ImageIO.write(rgb, "JPEG", jpegOut);
        return jpegOut.toByteArray();
    }

    private byte[] readClasspathBytes(String resourcePath) {
        try (InputStream in = getClass().getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Artwork resource not found: " + resourcePath);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new RuntimeException("Failed reading artwork " + resourcePath + ": " + e.getMessage(), e);
        }
    }

    /**
     * Periodic retention cleanup for old terminal campaign image files.
     */
    @Scheduled(cron = "${app.whatsapp.campaign.cleanup-cron:0 30 4 * * *}")
    public void cleanupExpiredArtifacts() {
        Instant cutoff = Instant.now().minus(Math.max(24, artifactRetentionHours), ChronoUnit.HOURS);
        List<WhatsAppCampaignDelivery> oldDeliveries = deliveryRepository.findDeliveriesForArtifactCleanup(
                List.of(WhatsAppCampaignDeliveryStatus.SENT, WhatsAppCampaignDeliveryStatus.DELIVERED,
                        WhatsAppCampaignDeliveryStatus.CANCELLED, WhatsAppCampaignDeliveryStatus.FAILED_PERMANENTLY),
                cutoff,
                PageRequest.of(0, 100)
        );
        for (WhatsAppCampaignDelivery d : oldDeliveries) {
            try {
                if (d.getArtifactPath() != null && !d.getArtifactPath().isBlank()) {
                    Files.deleteIfExists(Paths.get(d.getArtifactPath()));
                    d.setArtifactPath(null);
                    deliveryRepository.save(d);
                }
            } catch (Exception e) {
                log.debug("Artifact cleanup skipped for delivery {}: {}", d.getId(), e.getMessage());
            }
        }
    }
}
