package com.app.eventmanagmentsystem.service.impl;

import com.itextpdf.io.image.ImageData;
import com.itextpdf.io.image.ImageDataFactory;
import com.itextpdf.kernel.geom.PageSize;
import com.itextpdf.kernel.pdf.PdfDocument;
import com.itextpdf.kernel.pdf.PdfWriter;
import com.itextpdf.layout.Document;
import com.itextpdf.layout.element.Image;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Generates personalized RCF 2026 Participation Certificate images and PDFs
 * using the static background artwork (/passes/certificate - rcf.png) untouched,
 * dynamically rendering only the attendee's name centered on the designated horizontal line.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CertificateGenerationService {

    public static final String CERTIFICATE_RESOURCE_PATH = "/passes/certificate - rcf.png";
    public static final String CERTIFICATE_FILENAME = "certificate.pdf";
    public static final String CERTIFICATE_IMAGE_FILENAME = "certificate.png";

    // Measured coordinates on 3508 x 2481 static certificate artwork:
    // Horizontal blank line spans x=[1835..3040], y=[1843..1848].
    // "This Recognition is Presented to" ends above y=1668.
    static final int LINE_MIN_X = 1835;
    static final int LINE_MAX_X = 3040;
    static final double CENTER_X = (LINE_MIN_X + LINE_MAX_X) / 2.0; // 2437.5
    static final int LINE_TOP_Y = 1843;
    static final int MAX_NAME_WIDTH = 1140; // Leave ~32px margin inside both ends of line
    static final int MAX_SINGLE_LINE_FONT_SIZE = 92;
    static final int MIN_SINGLE_LINE_FONT_SIZE = 44;
    static final int MIN_WRAPPED_FONT_SIZE = 32;
    static final int SINGLE_LINE_BASELINE_Y = 1818; // Clean 25px gap above line y=1843

    @Value("${app.upload.dir:uploads}")
    private String baseUploadDir;

    private volatile BufferedImage cachedTemplate;

    @Getter
    public static class CertificateArtifact {
        private final byte[] pdfBytes;
        private final byte[] pngBytes;
        private final String pdfPath;
        private final String pngPath;
        private final int renderedFontSize;
        private final List<String> renderedLines;

        public CertificateArtifact(byte[] pdfBytes, byte[] pngBytes, String pdfPath, String pngPath,
                                   int renderedFontSize, List<String> renderedLines) {
            this.pdfBytes = pdfBytes;
            this.pngBytes = pngBytes;
            this.pdfPath = pdfPath;
            this.pngPath = pngPath;
            this.renderedFontSize = renderedFontSize;
            this.renderedLines = renderedLines;
        }
    }

    public Path getCertificateDir(UUID eventId) {
        Path dir = Paths.get(baseUploadDir, "certificates", eventId.toString());
        try {
            if (!Files.exists(dir)) {
                Files.createDirectories(dir);
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to create certificate directory: " + e.getMessage(), e);
        }
        return dir;
    }

    public Path getCertificatePdfPath(UUID eventId, UUID passId) {
        return getCertificateDir(eventId).resolve(passId.toString() + ".pdf");
    }

    public Path getCertificatePngPath(UUID eventId, UUID passId) {
        return getCertificateDir(eventId).resolve(passId.toString() + ".png");
    }

    public BufferedImage loadTemplateImage() {
        BufferedImage existing = cachedTemplate;
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            if (cachedTemplate != null) {
                return cachedTemplate;
            }
            try (InputStream in = getClass().getResourceAsStream(CERTIFICATE_RESOURCE_PATH)) {
                if (in == null) {
                    throw new IllegalStateException("Static certificate artwork not found on classpath: " + CERTIFICATE_RESOURCE_PATH);
                }
                BufferedImage raw = ImageIO.read(in);
                if (raw == null) {
                    throw new IllegalStateException("Could not decode static certificate artwork: " + CERTIFICATE_RESOURCE_PATH);
                }
                cachedTemplate = raw;
                return raw;
            } catch (IOException e) {
                throw new RuntimeException("Failed to load static certificate artwork: " + e.getMessage(), e);
            }
        }
    }

    /**
     * Retrieves cached certificate PDF/PNG if present, or generates and persists them atomically.
     */
    public CertificateArtifact getOrGenerateCertificate(UUID eventId, UUID passId, String attendeeName) {
        return getOrGenerateCertificate(eventId, passId, attendeeName, false);
    }

    public CertificateArtifact getOrGenerateCertificate(UUID eventId, UUID passId, String attendeeName, boolean forceRegenerate) {
        if (eventId == null || passId == null) {
            throw new IllegalArgumentException("Event ID and Pass ID are required to generate certificate");
        }
        String normalizedName = normalizeDisplayName(attendeeName);
        if (normalizedName.isBlank()) {
            throw new IllegalArgumentException("Attendee name is required to personalize certificate");
        }

        Path pdfPath = getCertificatePdfPath(eventId, passId);
        Path pngPath = getCertificatePngPath(eventId, passId);

        if (!forceRegenerate && Files.exists(pdfPath) && Files.isRegularFile(pdfPath)
                && Files.exists(pngPath) && Files.isRegularFile(pngPath)) {
            try {
                byte[] existingPdf = Files.readAllBytes(pdfPath);
                byte[] existingPng = Files.readAllBytes(pngPath);
                if (existingPdf.length > 0 && existingPng.length > 0) {
                    return new CertificateArtifact(existingPdf, existingPng, pdfPath.toString(), pngPath.toString(),
                            0, List.of(normalizedName));
                }
            } catch (IOException e) {
                log.warn("Could not read cached certificate artifacts at {}; regenerating: {}", pdfPath, e.getMessage());
            }
        }

        BufferedImage template = loadTemplateImage();
        int width = template.getWidth();
        int height = template.getHeight();

        // Scale reference coordinates proportionally if artwork resolution ever changes
        double scaleX = width / 3508.0;
        double scaleY = height / 2481.0;

        BufferedImage composite = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = composite.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);

            // Paint white canvas then draw exact untouched static artwork
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, width, height);
            g.drawImage(template, 0, 0, null);

            LayoutPlan plan = computeNameLayout(g, normalizedName, scaleX, scaleY);
            g.setColor(new Color(0x14, 0x14, 0x16));
            g.setFont(plan.font);
            FontMetrics fm = g.getFontMetrics();

            double targetCenterX = CENTER_X * scaleX;
            if (plan.lines.size() == 1) {
                String line = plan.lines.get(0);
                int textX = (int) Math.round(targetCenterX - (fm.stringWidth(line) / 2.0));
                int baselineY = (int) Math.round(SINGLE_LINE_BASELINE_Y * scaleY);
                g.drawString(line, textX, baselineY);
            } else {
                // Two balanced lines cleanly inside y=[1695..1824] above the horizontal line y=1843
                int lineHeight = (int) Math.round(fm.getHeight() * 0.98);
                int bottomBaselineY = (int) Math.round(1822 * scaleY);
                int topBaselineY = Math.max((int) Math.round(1725 * scaleY), bottomBaselineY - lineHeight);
                for (int i = 0; i < plan.lines.size(); i++) {
                    String line = plan.lines.get(i);
                    int textX = (int) Math.round(targetCenterX - (fm.stringWidth(line) / 2.0));
                    int baselineY = (i == 0) ? topBaselineY : bottomBaselineY;
                    g.drawString(line, textX, baselineY);
                }
            }

            byte[] pngBytes = encodePng(composite);
            byte[] pdfBytes = buildPdfFromCertificatePng(pngBytes, width, height);

            writeAtomically(pngPath, pngBytes);
            writeAtomically(pdfPath, pdfBytes);

            log.info("Generated personalized certificate for pass {} (event={}, sizePdf={} bytes, fontSize={}, lines={})",
                    passId, eventId, pdfBytes.length, plan.font.getSize(), plan.lines.size());

            return new CertificateArtifact(pdfBytes, pngBytes, pdfPath.toString(), pngPath.toString(),
                    plan.font.getSize(), plan.lines);
        } finally {
            g.dispose();
        }
    }

    private LayoutPlan computeNameLayout(Graphics2D g, String name, double scaleX, double scaleY) {
        int maxWidth = (int) Math.round(MAX_NAME_WIDTH * scaleX);
        int maxFont = Math.max(24, (int) Math.round(MAX_SINGLE_LINE_FONT_SIZE * scaleY));
        int minSingleFont = Math.max(18, (int) Math.round(MIN_SINGLE_LINE_FONT_SIZE * scaleY));
        int minWrappedFont = Math.max(14, (int) Math.round(MIN_WRAPPED_FONT_SIZE * scaleY));

        String fontFamily = selectUnicodeCapableFontFamily(name);

        for (int size = maxFont; size >= minSingleFont; size -= 2) {
            Font candidate = new Font(fontFamily, Font.BOLD, size);
            FontMetrics fm = g.getFontMetrics(candidate);
            if (fm.stringWidth(name) <= maxWidth) {
                return new LayoutPlan(candidate, List.of(name));
            }
        }

        // Attempt 2-line word wrap with balanced split before shrinking further
        for (int size = minSingleFont; size >= minWrappedFont; size -= 2) {
            Font candidate = new Font(fontFamily, Font.BOLD, size);
            FontMetrics fm = g.getFontMetrics(candidate);
            List<String> wrapped = wrapIntoTwoLines(name, fm, maxWidth);
            if (wrapped != null) {
                return new LayoutPlan(candidate, wrapped);
            }
        }

        // Last resort for gigantic unbroken strings without spaces
        int fallbackSize = minWrappedFont;
        Font fallbackFont = new Font(fontFamily, Font.BOLD, fallbackSize);
        FontMetrics fm = g.getFontMetrics(fallbackFont);
        while (fallbackSize > 16 && fm.stringWidth(name) > maxWidth) {
            fallbackSize -= 2;
            fallbackFont = new Font(fontFamily, Font.BOLD, fallbackSize);
            fm = g.getFontMetrics(fallbackFont);
        }
        return new LayoutPlan(fallbackFont, List.of(name));
    }

    private List<String> wrapIntoTwoLines(String text, FontMetrics fm, int maxWidth) {
        if (fm.stringWidth(text) <= maxWidth) {
            return List.of(text);
        }
        String[] words = text.split("\\s+");
        if (words.length < 2) {
            return null;
        }
        String bestFirst = null;
        String bestSecond = null;
        int bestDiff = Integer.MAX_VALUE;

        for (int split = 1; split < words.length; split++) {
            String first = String.join(" ", java.util.Arrays.copyOfRange(words, 0, split));
            String second = String.join(" ", java.util.Arrays.copyOfRange(words, split, words.length));
            int w1 = fm.stringWidth(first);
            int w2 = fm.stringWidth(second);
            if (w1 <= maxWidth && w2 <= maxWidth) {
                int diff = Math.abs(w1 - w2);
                if (diff < bestDiff) {
                    bestDiff = diff;
                    bestFirst = first;
                    bestSecond = second;
                }
            }
        }
        if (bestFirst != null && bestSecond != null) {
            return List.of(bestFirst, bestSecond);
        }
        return null;
    }

    private String selectUnicodeCapableFontFamily(String text) {
        String[] preferredFamilies = {
                "Georgia", "Times New Roman", "Liberation Serif", "DejaVu Serif",
                Font.SERIF, "DejaVu Sans", Font.SANS_SERIF, Font.DIALOG
        };
        for (String family : preferredFamilies) {
            Font probe = new Font(family, Font.BOLD, 48);
            if (probe.canDisplayUpTo(text) == -1) {
                return family;
            }
        }
        return Font.SANS_SERIF;
    }

    private String normalizeDisplayName(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\r\\n\\t]+", " ").replaceAll("\\s{2,}", " ").trim();
    }

    private byte[] encodePng(BufferedImage img) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            ImageIO.write(img, "PNG", baos);
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException("Failed to encode certificate PNG: " + e.getMessage(), e);
        }
    }

    private byte[] buildPdfFromCertificatePng(byte[] pngBytes, int pixelWidth, int pixelHeight) {
        // Maintain exact aspect ratio at 300 DPI (3508x2481 px -> 841.92 x 595.44 pt A4 Landscape)
        float pageWidthPt = pixelWidth * 72.0f / 300.0f;
        float pageHeightPt = pixelHeight * 72.0f / 300.0f;
        PageSize pageSize = new PageSize(pageWidthPt, pageHeightPt);

        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             PdfWriter writer = new PdfWriter(baos);
             PdfDocument pdfDoc = new PdfDocument(writer);
             Document document = new Document(pdfDoc, pageSize)) {
            document.setMargins(0, 0, 0, 0);
            ImageData imageData = ImageDataFactory.create(pngBytes);
            Image pdfImage = new Image(imageData);
            pdfImage.setFixedPosition(1, 0, 0);
            pdfImage.setWidth(pageWidthPt);
            pdfImage.setHeight(pageHeightPt);
            document.add(pdfImage);
            document.close();
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("Failed to build certificate PDF: " + e.getMessage(), e);
        }
    }

    private void writeAtomically(Path target, byte[] bytes) {
        try {
            Path temp = target.resolveSibling(target.getFileName().toString() + ".tmp." + UUID.randomUUID());
            Files.write(temp, bytes);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new RuntimeException("Failed writing certificate artifact to " + target + ": " + e.getMessage(), e);
        }
    }

    private static class LayoutPlan {
        final Font font;
        final List<String> lines;

        LayoutPlan(Font font, List<String> lines) {
            this.font = font;
            this.lines = lines;
        }
    }
}
