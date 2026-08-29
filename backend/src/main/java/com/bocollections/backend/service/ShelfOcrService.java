package com.bocollections.backend.service;

import com.bocollections.backend.config.VisionTask;
import com.bocollections.backend.dto.thrift.RawItem;
import com.bocollections.backend.dto.thrift.ThriftItem.BoundingBox;
import com.bocollections.backend.entity.Confidence;
import com.bocollections.backend.entity.MediaCategory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import net.sourceforge.tess4j.ITesseract;
import net.sourceforge.tess4j.Tesseract;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Shelf-mode item detection via OCR + CV spine segmentation, replacing a whole-image vision-LLM
 * call. Root cause for the switch (confirmed against real photos, not just reasoning): every
 * vision-capable model tried — Gemini 2.5 Flash and four different Ollama models — either pads
 * invented items into blank shelf space or fabricates entirely unrelated titles once a photo
 * has more than a few dozen items on it. OCR can't hallucinate a title that isn't backed by
 * pixels it actually read, and every bounding box here comes from real segmentation of the
 * source image, never a model's guess — that's what makes the result arrows trustworthy.
 * <p>
 * Runs against the photo's full stored resolution (the caller no longer downscales — see
 * ThriftSessionService), since OCR benefits directly from more pixels of small spine text where
 * the old vision-LLM path didn't need them.
 * <p>
 * Pipeline: find item "bands" — packed rows of spines standing upright, separated from shelf
 * boards/wall by low pixel variance — then within each band, find boundaries between individual
 * items (where the running average brightness changes sharply). Real photos aren't always shot
 * that way, though — confirmed against real sample photos of the same collection stored flat in
 * side-by-side stacks (spine text horizontal, items separated top-to-bottom instead of
 * left-to-right): row-based banding alone finds nothing useful there. Rather than trying to
 * detect which orientation a given photo is (an unreliable classification problem in its own
 * right), this runs the same band→boundary logic a second time on a transposed copy of the image
 * and merges both passes — a mis-oriented pass mostly self-filters anyway, since a crop that
 * doesn't actually land on a real item rarely produces readable OCR text.
 * <p>
 * Each candidate slice is OCR'd at 0°/+90°/-90° (spine text is usually vertical but not always in
 * the same direction), upscaled first if the crop is small (a lower-resolution source photo can
 * produce a spine crop too small for Tesseract to read at all). Candidates with no meaningful text
 * are dropped, and every survivor's raw OCR text (not the image) goes to a single batched,
 * text-only AI call that structures it into title/category/format — confined to interpreting text
 * that's definitely really there, never inventing a new one.
 */
@Service
@Slf4j
public class ShelfOcrService {

    private final VisualScanService visualScanService;
    private final ObjectMapper objectMapper;
    private final String tessdataPath;

    public ShelfOcrService(
            VisualScanService visualScanService,
            ObjectMapper objectMapper,
            @Value("${app.ocr.tessdata-path}") String tessdataPath) {
        this.visualScanService = visualScanService;
        this.objectMapper = objectMapper;
        this.tessdataPath = tessdataPath;
    }

    // Same pixel-variance idea already proven (and shipped) as a post-hoc blank-region filter on
    // AI output — reused here to drive segmentation directly instead: a shelf board or bare wall
    // is a low-variance strip, a row of packed spines (text, art, edges) is high-variance. A fixed
    // absolute stddev threshold (tuned against one low-contrast, low-resolution photo) turned out
    // not to generalize — confirmed live against a real high-res photo where the true gaps between
    // stacks only dipped to ~13-17 against a ~65-70 busy baseline, never below a fixed 12. A
    // threshold relative to each photo's own distribution (a low percentile of its own variance
    // values) tracks real gaps regardless of contrast/resolution.
    private static final double BAND_PERCENTILE = 20.0;
    // Both the minimum size of a real "item band" and the minimum spacing between two detected
    // item boundaries need to scale with the photo's own resolution, not a fixed pixel count — a
    // fixed 20px is comfortably wrong for a 4000px-wide photo (confirmed live: produced dozens of
    // spurious few-pixel "boundaries" from local texture noise instead of real item edges).
    private static final double MIN_BAND_FRACTION = 0.05;
    private static final double MIN_CANDIDATE_FRACTION = 0.02;
    private static final int MIN_BAND_OR_CANDIDATE_PX = 20;
    private static final int MIN_OCR_TEXT_LENGTH = 3;

    private volatile ITesseract tesseract;
    private volatile boolean tesseractUnavailable = false;

    /** Lazy singleton, initialized (and smoke-tested) on first real use rather than at startup —
     * a missing native install shouldn't block the whole app from booting, just this feature.
     * Logs once and degrades to "finds nothing" from then on rather than retrying every photo. */
    private ITesseract tesseract() {
        if (tesseract == null && !tesseractUnavailable) {
            synchronized (this) {
                if (tesseract == null && !tesseractUnavailable) {
                    try {
                        Tesseract t = new Tesseract();
                        t.setDatapath(tessdataPath);
                        t.setLanguage("eng");
                        t.doOCR(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB)); // fail fast
                        tesseract = t;
                    } catch (Throwable e) {
                        log.warn("Tesseract unavailable (tessdata path '{}'): {} — shelf-mode OCR "
                                + "detection will find nothing until this is fixed", tessdataPath, e.getMessage());
                        tesseractUnavailable = true;
                    }
                }
            }
        }
        return tesseract;
    }

    public List<RawItem> identifyItems(byte[] imageBytes) {
        ITesseract ocr = tesseract();
        if (ocr == null) return List.of();
        try {
            BufferedImage img = javax.imageio.ImageIO.read(new ByteArrayInputStream(imageBytes));
            if (img == null) return List.of();

            List<Candidate> candidates = new ArrayList<>(segmentImage(img, ocr));

            // Second pass on a transposed copy — covers items arranged the other way (e.g. media
            // stored flat in side-by-side stacks, spine text horizontal) without needing to first
            // classify which orientation this particular photo is. transposeBack() maps each
            // candidate's box back into the original image's coordinate space.
            BufferedImage transposed = transpose(img);
            for (Candidate c : segmentImage(transposed, ocr)) {
                candidates.add(c.transposeBack());
            }

            candidates = dedupeOverlapping(candidates);
            log.debug("Shelf OCR: {} candidates after dedup", candidates.size());
            if (candidates.isEmpty()) {
                log.debug("Shelf OCR: no candidate items segmented from this photo");
                return List.of();
            }
            log.debug("Shelf OCR: {} candidates with readable text", candidates.size());
            return interpretCandidates(candidates, img.getWidth(), img.getHeight());
        } catch (Exception e) {
            log.warn("Shelf OCR pipeline failed: {}", e.getMessage(), e);
            return List.of();
        }
    }

    // --- Segmentation ---

    private List<Candidate> segmentImage(BufferedImage img, ITesseract ocr) {
        List<Candidate> out = new ArrayList<>();
        for (int[] band : findItemBands(img)) {
            out.addAll(segmentBand(img, ocr, band[0], band[1]));
        }
        return out;
    }

    List<int[]> findItemBands(BufferedImage img) {
        int h = img.getHeight();
        double[] values = new double[h];
        for (int y = 0; y < h; y++) {
            values[y] = rowStdDev(img, y);
        }
        double threshold = percentile(values, BAND_PERCENTILE);
        int minBand = Math.max(MIN_BAND_OR_CANDIDATE_PX, (int) (MIN_BAND_FRACTION * h));

        List<int[]> bands = new ArrayList<>();
        int start = -1;
        for (int y = 0; y <= h; y++) {
            // Strict > rather than >= — a perfectly uniform region (real sensor noise aside) can
            // land exactly on the percentile threshold, and it should read as blank, not busy.
            boolean busy = y < h && values[y] > threshold;
            if (busy && start < 0) {
                start = y;
            } else if (!busy && start >= 0) {
                if (y - start >= minBand) bands.add(new int[]{start, y});
                start = -1;
            }
        }
        return bands;
    }

    private double rowStdDev(BufferedImage img, int y) {
        int w = img.getWidth();
        int step = Math.max(1, w / 200);
        long sum = 0, sumSq = 0;
        int n = 0;
        for (int x = 0; x < w; x += step) {
            int gray = grayAt(img, x, y);
            sum += gray;
            sumSq += (long) gray * gray;
            n++;
        }
        return stdDev(sum, sumSq, n);
    }

    /** Boundaries between individual items within one band: running per-column mean brightness,
     * first derivative, local peaks (relative to this band's own derivative distribution — not a
     * fixed magnitude, since contrast varies a lot photo to photo) mark likely edges between
     * items. */
    private List<Candidate> segmentBand(BufferedImage img, ITesseract ocr, int top, int bottom) {
        List<Integer> boundaries = findColumnBoundaries(img, top, bottom);
        int minCandidate = Math.max(MIN_BAND_OR_CANDIDATE_PX, (int) (MIN_CANDIDATE_FRACTION * img.getWidth()));

        List<Candidate> out = new ArrayList<>();
        for (int i = 0; i < boundaries.size() - 1; i++) {
            int left = boundaries.get(i), right = boundaries.get(i + 1);
            if (right - left < minCandidate) continue;
            String text = ocrCandidate(img, ocr, left, top, right, bottom);
            if (!looksLikeRealText(text)) continue;
            out.add(new Candidate(left, top, right, bottom, text));
        }
        return out;
    }

    /** Confirmed live: Tesseract routinely "reads" DVD-case artwork/textures as short runs of
     * symbol/punctuation noise (e.g. "| / : | / Hl / \] / i") rather than failing outright — a
     * bare length check (the original MIN_OCR_TEXT_LENGTH) let all of that through, and feeding
     * ~180 mostly-garbage entries to the AI interpretation call in one batch made it return next
     * to nothing (a 246-char response for a 14.6k-char prompt). Real OCR text is dominated by
     * letters in reasonably long unbroken runs; garbage is dominated by symbols in short runs. */
    private boolean looksLikeRealText(String text) {
        if (text.length() < MIN_OCR_TEXT_LENGTH) return false;
        int letters = 0, longestRun = 0, currentRun = 0;
        for (char c : text.toCharArray()) {
            if (Character.isLetter(c)) {
                letters++;
                currentRun++;
                longestRun = Math.max(longestRun, currentRun);
            } else {
                currentRun = 0; // any gap (space or symbol) breaks a run — only unbroken letter runs count
            }
        }
        double letterRatio = (double) letters / text.length();
        return longestRun >= 3 && letterRatio >= 0.5;
    }

    /** Pure segmentation math, no OCR — split out so it's unit-testable against a synthetic
     * image without needing a real Tesseract install. */
    List<Integer> findColumnBoundaries(BufferedImage img, int top, int bottom) {
        int w = img.getWidth();
        int minCandidate = Math.max(MIN_BAND_OR_CANDIDATE_PX, (int) (MIN_CANDIDATE_FRACTION * w));
        double[] colMean = new double[w];
        for (int x = 0; x < w; x++) {
            colMean[x] = columnMean(img, x, top, bottom);
        }

        double[] gradient = new double[w];
        for (int x = 1; x < w - 1; x++) {
            gradient[x] = Math.abs(colMean[x + 1] - colMean[x - 1]);
        }
        double threshold = adaptiveThreshold(gradient);

        List<Integer> boundaries = new ArrayList<>();
        boundaries.add(0);
        for (int x = 1; x < w - 1; x++) {
            if (gradient[x] > threshold
                    && x - boundaries.get(boundaries.size() - 1) > minCandidate) {
                boundaries.add(x);
            }
        }
        boundaries.add(w);
        return boundaries;
    }

    // Confirmed live against a real high-res photo: 1.5 was too conservative and merged runs of
    // 3-5 real adjacent items (each ~80-100px) into single ~300-400px candidates, producing
    // garbled multi-item OCR text the AI interpretation step correctly (per its instructions)
    // then discarded — that's the real reason recall was low, not the interpretation step being
    // too strict. 0.75 recovers individual items cleanly on that photo (consistently ~80-100px
    // widths) while still producing sensible, non-noisy widths on a second, very different real
    // photo (a lower-resolution standing shelf).
    private static final double COLUMN_GRADIENT_MULTIPLIER = 0.75;

    private double adaptiveThreshold(double[] gradient) {
        long sum = 0, sumSq = 0;
        for (double g : gradient) {
            sum += g;
            sumSq += (long) (g * g);
        }
        int n = gradient.length;
        double mean = (double) sum / n;
        double sd = stdDev(sum, sumSq, n);
        return mean + COLUMN_GRADIENT_MULTIPLIER * sd;
    }

    private double columnMean(BufferedImage img, int x, int top, int bottom) {
        int step = Math.max(1, (bottom - top) / 100);
        long sum = 0;
        int n = 0;
        for (int y = top; y < bottom; y += step) {
            sum += grayAt(img, x, y);
            n++;
        }
        return n == 0 ? 0 : (double) sum / n;
    }

    private int grayAt(BufferedImage img, int x, int y) {
        int rgb = img.getRGB(x, y);
        return (((rgb >> 16) & 0xFF) + ((rgb >> 8) & 0xFF) + (rgb & 0xFF)) / 3;
    }

    private double stdDev(long sum, long sumSq, int n) {
        if (n < 2) return 0;
        double mean = (double) sum / n;
        double variance = (double) sumSq / n - mean * mean;
        return Math.sqrt(Math.max(0, variance));
    }

    /** Threshold relative to this image's own distribution of values, rather than a fixed
     * magnitude — see BAND_PERCENTILE's doc comment for why a fixed absolute stddev didn't
     * generalize across different photos' contrast/resolution. */
    private double percentile(double[] values, double pct) {
        double[] sorted = values.clone();
        java.util.Arrays.sort(sorted);
        int idx = (int) Math.round(pct / 100.0 * (sorted.length - 1));
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    /** (x,y) in the transposed image corresponds to (y,x) in the source — a cheap way to reuse
     * the exact same row-band/column-boundary logic for the perpendicular orientation instead of
     * writing and maintaining a second copy of it. Full-resolution, so only done once per photo,
     * and only for the second (transposed) pass. */
    private BufferedImage transpose(BufferedImage src) {
        int w = src.getWidth(), h = src.getHeight();
        BufferedImage out = new BufferedImage(h, w, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                out.setRGB(y, x, src.getRGB(x, y));
            }
        }
        return out;
    }

    /** The row-pass and the transposed (column) pass can occasionally both land a real detection
     * on the same physical item — keep the one with more OCR text (a cheap proxy for which read
     * it better) whenever two candidates' boxes overlap substantially. */
    private List<Candidate> dedupeOverlapping(List<Candidate> candidates) {
        List<Candidate> kept = new ArrayList<>();
        for (Candidate c : candidates) {
            Candidate overlapping = kept.stream().filter(k -> overlapsSignificantly(k, c)).findFirst().orElse(null);
            if (overlapping == null) {
                kept.add(c);
            } else if (c.text().length() > overlapping.text().length()) {
                kept.remove(overlapping);
                kept.add(c);
            }
        }
        return kept;
    }

    private boolean overlapsSignificantly(Candidate a, Candidate b) {
        int ix = Math.max(0, Math.min(a.right(), b.right()) - Math.max(a.left(), b.left()));
        int iy = Math.max(0, Math.min(a.bottom(), b.bottom()) - Math.max(a.top(), b.top()));
        long intersection = (long) ix * iy;
        if (intersection == 0) return false;
        long areaA = (long) (a.right() - a.left()) * (a.bottom() - a.top());
        long areaB = (long) (b.right() - b.left()) * (b.bottom() - b.top());
        long union = areaA + areaB - intersection;
        return union > 0 && (double) intersection / union > 0.5;
    }

    // --- OCR ---

    // Confirmed live: this app's shelf photos can be as low as 576x1024 (a browser video-feed
    // capture, not a phone's native camera resolution), which makes an individual spine crop only
    // ~15-20px wide — Tesseract reads nothing at that size. Upscaling a real crop 5x (LANCZOS)
    // before OCR took it from empty output to correctly reading "FRINGE" off a real spine.
    private static final int OCR_MIN_DIMENSION = 120;
    private static final int OCR_MAX_UPSCALE = 8;

    /** Tries the (upscaled) crop as-is and rotated ±90° (spine text is usually vertical, but not
     * always in the same direction) and keeps whichever run reads the most text — a cheap proxy
     * for confidence without needing Tesseract's more involved word-level confidence API. */
    private String ocrCandidate(BufferedImage img, ITesseract ocr, int left, int top, int right, int bottom) {
        BufferedImage crop = upscaleForOcr(img.getSubimage(left, top, right - left, bottom - top));
        String best = "";
        for (int angle : new int[]{0, 90, -90}) {
            try {
                BufferedImage oriented = angle == 0 ? crop : rotate(crop, angle);
                String text = ocr.doOCR(oriented);
                if (text != null) {
                    String stripped = text.strip();
                    if (stripped.length() > best.length()) best = stripped;
                }
            } catch (Exception e) {
                log.debug("OCR failed for [{},{},{},{}] at {}deg: {}", left, top, right, bottom, angle, e.getMessage());
            }
        }
        return best;
    }

    private BufferedImage upscaleForOcr(BufferedImage crop) {
        int w = crop.getWidth(), h = crop.getHeight();
        int shorter = Math.min(w, h);
        if (shorter <= 0 || shorter >= OCR_MIN_DIMENSION) return crop;

        double scale = Math.min(OCR_MAX_UPSCALE, (double) OCR_MIN_DIMENSION / shorter);
        int newW = Math.max(1, (int) Math.round(w * scale));
        int newH = Math.max(1, (int) Math.round(h * scale));

        BufferedImage scaled = new BufferedImage(newW, newH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(crop.getScaledInstance(newW, newH, java.awt.Image.SCALE_SMOOTH), 0, 0, null);
        g.dispose();
        return scaled;
    }

    private BufferedImage rotate(BufferedImage src, int degrees) {
        double rads = Math.toRadians(degrees);
        double sin = Math.abs(Math.sin(rads)), cos = Math.abs(Math.cos(rads));
        int w = src.getWidth(), h = src.getHeight();
        int newW = (int) Math.floor(w * cos + h * sin);
        int newH = (int) Math.floor(h * cos + w * sin);

        BufferedImage rotated = new BufferedImage(newW, newH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2d = rotated.createGraphics();
        g2d.setColor(Color.WHITE);
        g2d.fillRect(0, 0, newW, newH);
        AffineTransform at = new AffineTransform();
        at.translate((newW - w) / 2.0, (newH - h) / 2.0);
        at.rotate(rads, w / 2.0, h / 2.0);
        g2d.setTransform(at);
        g2d.drawImage(src, 0, 0, null);
        g2d.dispose();
        return rotated;
    }

    // --- AI interpretation (text-only, one batched call per photo) ---

    private static final String INTERPRET_PROMPT_HEADER = """
            You are helping catalogue physical media (DVDs, Blu-rays, CDs, books, games, etc.)
            from a thrift-store shelf. Below is a numbered list of raw OCR text extracted from
            individual item spines in a real photo — OCR is often noisy (misread characters,
            stray whitespace, partial words, wrong line order).

            For each numbered entry, interpret it into real item details USING ONLY the text
            given for that entry. Never invent an item for a number that isn't listed below, and
            never invent a detail that text doesn't support — leave a field null rather than guess.
            If an entry's text is too garbled or short to identify anything real, omit it from
            your response entirely rather than guessing.

            Respond ONLY with valid JSON, nothing else:
            {
              "items": [
                {
                  "index": 1,
                  "title": "cleaned-up real title",
                  "artist_or_author": "artist, band, or author name, or null",
                  "category": "PRINT" or "AUDIO" or "VIDEO" or "GAME" or "OTHER" or null,
                  "format": "CD" or "Vinyl LP" or "Book" or "DVD" or "Blu-ray" or "Game" or other, or null,
                  "confidence": "HIGH" or "MEDIUM" or "LOW"
                }
              ]
            }

            Entries:
            """;

    // Confirmed live: a single batch of ~80 candidates overwhelmed a weak local model into
    // returning almost nothing (or, when Gemini's quota was exhausted and the call fell back to
    // a local Ollama model, literally echoing this prompt's own JSON example back verbatim
    // instead of answering) — the same "too much at once" failure mode already seen in whole-
    // image detection, just one step later in the pipeline. Small batches keep each call to a
    // size a weaker model can actually reason over.
    private static final int INTERPRET_BATCH_SIZE = 15;

    private List<RawItem> interpretCandidates(List<Candidate> candidates, int imgWidth, int imgHeight) {
        List<RawItem> result = new ArrayList<>();
        for (int start = 0; start < candidates.size(); start += INTERPRET_BATCH_SIZE) {
            List<Candidate> batch = candidates.subList(start, Math.min(candidates.size(), start + INTERPRET_BATCH_SIZE));
            result.addAll(interpretBatch(batch, imgWidth, imgHeight));
        }
        log.debug("Shelf OCR: interpretation kept {} of {} candidates", result.size(), candidates.size());
        return result;
    }

    private List<RawItem> interpretBatch(List<Candidate> batch, int imgWidth, int imgHeight) {
        StringBuilder prompt = new StringBuilder(INTERPRET_PROMPT_HEADER);
        for (int i = 0; i < batch.size(); i++) {
            prompt.append(i + 1).append(". \"")
                    .append(batch.get(i).text().replace("\"", "'").replace("\n", " / "))
                    .append("\"\n");
        }

        try {
            String raw = visualScanService.callVisionModel(prompt.toString(), List.of(), VisionTask.OCR_INTERPRET);
            log.debug("Shelf OCR: batch of {} -> response length {}", batch.size(), raw.length());
            String json = visualScanService.extractJson(raw);
            JsonNode root = objectMapper.readTree(json);
            JsonNode itemsNode = root.path("items");
            if (!itemsNode.isArray()) return List.of();

            List<RawItem> result = new ArrayList<>();
            for (JsonNode node : itemsNode) {
                int index = node.path("index").asInt(-1);
                if (index < 1 || index > batch.size()) continue;
                String title = nullIfBlank(node.path("title").asText(null));
                // Confirmed live, two distinct failure modes worth guarding against: (1) a model
                // that can't do this task sometimes echoes the prompt's own JSON example back
                // verbatim rather than failing outright, and (2) despite being told to omit
                // unidentifiable entries, it sometimes "cleans up" a title by passing the raw
                // garbled OCR text straight through unchanged — reuse the same real-text check
                // candidates themselves have to pass, so a title has to actually look like words.
                if (title == null || "cleaned-up real title".equalsIgnoreCase(title) || !looksLikeRealText(title)) continue;

                Candidate c = batch.get(index - 1);
                BoundingBox bbox = BoundingBox.builder()
                        .x((double) c.left() / imgWidth)
                        .y((double) c.top() / imgHeight)
                        .w((double) (c.right() - c.left()) / imgWidth)
                        .h((double) (c.bottom() - c.top()) / imgHeight)
                        .build();

                MediaCategory category = null;
                try { category = MediaCategory.valueOf(node.path("category").asText("")); }
                catch (IllegalArgumentException ignored) {}

                Confidence confidence;
                try { confidence = Confidence.valueOf(node.path("confidence").asText("MEDIUM")); }
                catch (IllegalArgumentException e) { confidence = Confidence.MEDIUM; }

                result.add(new RawItem(
                        title.strip(),
                        nullIfBlank(node.path("artist_or_author").asText(null)),
                        category,
                        nullIfBlank(node.path("format").asText(null)),
                        bbox,
                        confidence));
            }
            return result;
        } catch (Exception e) {
            log.warn("OCR-interpretation batch failed: {}", e.getMessage());
            return List.of();
        }
    }

    private String nullIfBlank(String s) {
        return (s == null || s.isBlank() || "null".equalsIgnoreCase(s)) ? null : s;
    }

    private record Candidate(int left, int top, int right, int bottom, String text) {
        /** Maps a box found in a transposed image back to the original's coordinate space —
         * (x,y) in the transposed image is (y,x) in the source, so the box's axes swap too. */
        Candidate transposeBack() {
            return new Candidate(top, left, bottom, right, text);
        }
    }
}
