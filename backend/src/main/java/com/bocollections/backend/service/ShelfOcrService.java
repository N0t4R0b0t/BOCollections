package com.bocollections.backend.service;

import com.bocollections.backend.config.VisionTask;
import com.bocollections.backend.dto.thrift.RawItem;
import com.bocollections.backend.dto.thrift.ThriftItem.BoundingBox;
import com.bocollections.backend.entity.Confidence;
import com.bocollections.backend.entity.MediaCategory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.ITesseract;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.Word;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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
 * doesn't actually land on a real item rarely produces confidently-read OCR text.
 * <p>
 * The title is the OCR text itself (Tesseract's own per-word confidence score gates what counts
 * as "real," not an AI judgment call) — confirmed live that trusting an AI model to "clean up" or
 * validate OCR text was the actual source of bad results: a weak local model would either echo
 * raw garbled text through as if it were cleaned, or invent a plausible-looking title with no
 * real basis. The text-only AI call downstream is now pure best-effort enrichment (category/
 * format/artist), applied on top of an already-final title — if it fails, times out, or a
 * particular entry doesn't come back in its response, the item still exists with its OCR title,
 * just without the extra metadata. AI can no longer make an otherwise-good detection disappear.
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
        try {
            Detection detection = detectItems(imageBytes);
            if (detection.items().isEmpty()) return List.of();
            enrichWithAi(detection.items(), detection.candidates());
            return detection.items();
        } catch (Exception e) {
            log.warn("Shelf OCR pipeline failed: {}", e.getMessage(), e);
            return List.of();
        }
    }

    /** Segmentation + OCR only, no AI call — split out from {@link #identifyItems} so a fast
     * offline harness (see build.gradle's {@code ocrHarness} task) can exercise the real,
     * deterministic detection pipeline against a photo on disk without booting Spring, hitting a
     * database, or making a network call. Titles here are already final (OCR-only, per this
     * class's own design); only category/format/artist enrichment is skipped. */
    Detection detectItems(byte[] imageBytes) throws java.io.IOException {
        ITesseract ocr = tesseract();
        if (ocr == null) return Detection.EMPTY;

        BufferedImage img = javax.imageio.ImageIO.read(new ByteArrayInputStream(imageBytes));
        if (img == null) return Detection.EMPTY;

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
        log.debug("Shelf OCR: {} confidently-read candidates after dedup", candidates.size());
        if (candidates.isEmpty()) return Detection.EMPTY;

        List<RawItem> items = candidates.stream()
                .map(c -> toBaseRawItem(c, img.getWidth(), img.getHeight()))
                .collect(Collectors.toCollection(ArrayList::new));
        return new Detection(items, candidates);
    }

    record Detection(List<RawItem> items, List<Candidate> candidates) {
        static final Detection EMPTY = new Detection(List.of(), List.of());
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
            OcrResult result = ocrCandidate(img, ocr, left, top, right, bottom);
            if (result.text().length() < MIN_OCR_TEXT_LENGTH || !looksLikeRealText(result.text())) continue;
            out.add(new Candidate(left, top, right, bottom, result.text(), result.confidence()));
        }
        return out;
    }

    /** A last, cheap sanity check on top of Tesseract's own per-word confidence gate — real text
     * is dominated by letters in reasonably long unbroken runs; the rare confident-but-nonsense
     * read is usually still symbol-heavy. */
    private boolean looksLikeRealText(String text) {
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

    // Confirmed live, ground-truthed against a real photo's leftmost column (33 real items):
    // 1.5 merged runs of items into oversized candidates; 0.75 was still too conservative in that
    // specific column (only found 6/33 items, none cleanly readable — same photo's other regions
    // did fine at 0.75, so this varies by local contrast, not just resolution). 0.3 found 9/33 in
    // that column, including one genuinely recognizable hit ("Love Actually / Notting Hill") that
    // 0.75 missed entirely. Also tried tightening MIN_CANDIDATE_FRACTION alongside this (0.02 ->
    // 0.01) hoping for more recall, but that started slicing individual words into sub-fragments
    // with no recall gain — reverted, kept at 0.02.
    private static final double COLUMN_GRADIENT_MULTIPLIER = 0.3;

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
     * on the same physical item — keep the one Tesseract was more confident about whenever two
     * candidates' boxes overlap substantially. */
    private List<Candidate> dedupeOverlapping(List<Candidate> candidates) {
        List<Candidate> kept = new ArrayList<>();
        for (Candidate c : candidates) {
            Candidate overlapping = kept.stream().filter(k -> overlapsSignificantly(k, c)).findFirst().orElse(null);
            if (overlapping == null) {
                kept.add(c);
            } else if (c.confidence() > overlapping.confidence()) {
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
    // ~15-20px wide — Tesseract reads nothing at that size. Upscaling a real crop 5x (LANCZOS-ish
    // bilinear) before OCR took it from empty output to correctly reading "FRINGE" off a real spine.
    private static final int OCR_MIN_DIMENSION = 120;
    private static final int OCR_MAX_UPSCALE = 8;

    // Tesseract's own per-word confidence (0-100) — the real fix for trusting OCR output instead
    // of an AI model's unreliable judgment of what's "readable." Confirmed live: an AI asked to
    // recognize and omit garbled text sometimes just doesn't (passes garbage through, or
    // fabricates a plausible-looking title); Tesseract's own score doesn't have that failure mode.
    private static final float MIN_WORD_CONFIDENCE = 60f;

    /** Tries the (upscaled) crop as-is and rotated ±90° (spine text is usually vertical, but not
     * always in the same direction), keeping only individual words at or above
     * MIN_WORD_CONFIDENCE from each attempt, and returns whichever orientation's surviving words
     * average the highest confidence. */
    private OcrResult ocrCandidate(BufferedImage img, ITesseract ocr, int left, int top, int right, int bottom) {
        BufferedImage crop = upscaleForOcr(img.getSubimage(left, top, right - left, bottom - top));
        OcrResult best = OcrResult.EMPTY;
        for (int angle : new int[]{0, 90, -90}) {
            try {
                BufferedImage oriented = angle == 0 ? crop : rotate(crop, angle);
                List<Word> words = ocr.getWords(oriented, ITessAPI.TessPageIteratorLevel.RIL_WORD);
                OcrResult result = confidentText(words);
                if (result.confidence() > best.confidence()) best = result;
            } catch (Exception e) {
                log.debug("OCR failed for [{},{},{},{}] at {}deg: {}", left, top, right, bottom, angle, e.getMessage());
            }
        }
        return best;
    }

    private OcrResult confidentText(List<Word> words) {
        List<Word> confident = words.stream()
                .filter(w -> w.getText() != null && !w.getText().isBlank() && w.getConfidence() >= MIN_WORD_CONFIDENCE)
                .toList();
        if (confident.isEmpty()) return OcrResult.EMPTY;
        String text = confident.stream().map(w -> w.getText().trim()).collect(Collectors.joining(" "));
        double avgConfidence = confident.stream().mapToDouble(Word::getConfidence).average().orElse(0);
        return new OcrResult(text.replaceAll("\\s+", " ").trim(), avgConfidence);
    }

    private record OcrResult(String text, double confidence) {
        static final OcrResult EMPTY = new OcrResult("", 0);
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

    // --- Base item (pure OCR — title and confidence never depend on AI) ---

    private RawItem toBaseRawItem(Candidate c, int imgWidth, int imgHeight) {
        BoundingBox bbox = BoundingBox.builder()
                .x((double) c.left() / imgWidth)
                .y((double) c.top() / imgHeight)
                .w((double) (c.right() - c.left()) / imgWidth)
                .h((double) (c.bottom() - c.top()) / imgHeight)
                .build();
        return new RawItem(c.text(), null, null, null, bbox, confidenceFromScore(c.confidence()));
    }

    private Confidence confidenceFromScore(double score) {
        if (score >= 85) return Confidence.HIGH;
        if (score >= MIN_WORD_CONFIDENCE) return Confidence.MEDIUM;
        return Confidence.LOW;
    }

    // --- AI enrichment (text-only, best-effort, category/format/artist only — never the title) ---

    private static final String INTERPRET_PROMPT_HEADER = """
            You are helping catalogue physical media (DVDs, Blu-rays, CDs, books, games, etc.)
            from a thrift-store shelf. Below is a numbered list of titles already read directly
            off individual item spines via OCR — these are final, real titles; do not rewrite,
            correct, or "clean up" them in any way.

            For each numbered entry, infer ONLY category/format/artist-or-author from the title
            text given. Never invent a detail the text doesn't support — leave a field null
            rather than guess. If you can't confidently infer anything about an entry, omit it
            from your response entirely (it stays in the catalogue with its OCR title regardless
            of whether you respond to it — omitting it only means no extra details get added).

            Respond ONLY with valid JSON, nothing else:
            {
              "items": [
                {
                  "index": 1,
                  "artist_or_author": "artist, band, or author name, or null",
                  "category": "PRINT" or "AUDIO" or "VIDEO" or "GAME" or "OTHER" or null,
                  "format": "CD" or "Vinyl LP" or "Book" or "DVD" or "Blu-ray" or "Game" or other, or null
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

    /** Mutates `items` in place, filling in category/format/artist wherever the AI responds for
     * that index — titles and bounding boxes (already finalized from OCR) are never touched, and
     * a batch that fails outright just leaves its items as plain OCR-only results. */
    private void enrichWithAi(List<RawItem> items, List<Candidate> candidates) {
        for (int start = 0; start < candidates.size(); start += INTERPRET_BATCH_SIZE) {
            int end = Math.min(candidates.size(), start + INTERPRET_BATCH_SIZE);
            Map<Integer, Enrichment> batchResult = enrichBatch(candidates.subList(start, end));
            for (Map.Entry<Integer, Enrichment> e : batchResult.entrySet()) {
                int globalIndex = start + e.getKey() - 1;
                RawItem base = items.get(globalIndex);
                Enrichment enr = e.getValue();
                items.set(globalIndex, new RawItem(
                        base.title(), enr.artistOrAuthor(), enr.category(), enr.format(), base.bbox(), base.confidence()));
            }
        }
    }

    private record Enrichment(String artistOrAuthor, MediaCategory category, String format) {}

    private Map<Integer, Enrichment> enrichBatch(List<Candidate> batch) {
        StringBuilder prompt = new StringBuilder(INTERPRET_PROMPT_HEADER);
        for (int i = 0; i < batch.size(); i++) {
            prompt.append(i + 1).append(". \"").append(batch.get(i).text().replace("\"", "'")).append("\"\n");
        }

        try {
            String raw = visualScanService.callVisionModel(prompt.toString(), List.of(), VisionTask.OCR_INTERPRET);
            log.debug("Shelf OCR: enrichment batch of {} -> response length {}", batch.size(), raw.length());
            String json = visualScanService.extractJson(raw);
            JsonNode root = objectMapper.readTree(json);
            JsonNode itemsNode = root.path("items");
            if (!itemsNode.isArray()) return Map.of();

            Map<Integer, Enrichment> result = new HashMap<>();
            for (JsonNode node : itemsNode) {
                int index = node.path("index").asInt(-1);
                if (index < 1 || index > batch.size()) continue;

                MediaCategory category = null;
                try { category = MediaCategory.valueOf(node.path("category").asText("")); }
                catch (IllegalArgumentException ignored) {}

                result.put(index, new Enrichment(
                        nullIfBlank(node.path("artist_or_author").asText(null)),
                        category,
                        nullIfBlank(node.path("format").asText(null))));
            }
            return result;
        } catch (Exception e) {
            log.warn("OCR-enrichment batch failed (items keep their plain OCR result): {}", e.getMessage());
            return Map.of();
        }
    }

    private String nullIfBlank(String s) {
        return (s == null || s.isBlank() || "null".equalsIgnoreCase(s)) ? null : s;
    }

    private record Candidate(int left, int top, int right, int bottom, String text, double confidence) {
        /** Maps a box found in a transposed image back to the original's coordinate space —
         * (x,y) in the transposed image is (y,x) in the source, so the box's axes swap too. */
        Candidate transposeBack() {
            return new Candidate(top, left, bottom, right, text, confidence);
        }
    }
}
