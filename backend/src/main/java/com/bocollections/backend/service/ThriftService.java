package com.bocollections.backend.service;

import com.bocollections.backend.config.VisionTask;
import com.bocollections.backend.dto.TasteProfile;
import com.bocollections.backend.dto.thrift.RawItem;
import com.bocollections.backend.dto.thrift.ThriftItem;
import com.bocollections.backend.dto.thrift.ThriftItem.BoundingBox;
import com.bocollections.backend.dto.thrift.ThriftScanRequest;
import com.bocollections.backend.dto.thrift.ThriftScanResponse;
import com.bocollections.backend.entity.CollectionEntry;
import com.bocollections.backend.entity.Confidence;
import com.bocollections.backend.entity.Item;
import com.bocollections.backend.entity.MediaCategory;
import com.bocollections.backend.entity.OwnedStatus;
import com.bocollections.backend.repository.CollectionEntryRepository;
import com.bocollections.backend.repository.ItemRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class ThriftService {

    private final VisualScanService visualScanService;
    private final ItemRepository itemRepository;
    private final CollectionEntryRepository collectionEntryRepository;
    private final TasteProfileService tasteProfileService;

    public ThriftScanResponse scan(ThriftScanRequest req, Long userId) {
        List<RawItem> rawItems = identifyItems(req.getImageBase64());
        // Fetched once per request rather than once per raw item — the profile can't change
        // mid-request, so a busy shelf with a dozen not-owned items would otherwise trigger a
        // dozen redundant freshness checks (and, on a cold cache, full recomputes) for identical data.
        TasteProfile profile = tasteProfileService.getOrCompute(userId);
        List<ThriftItem> items = rawItems.stream()
                .map(raw -> crossReference(raw, req.getCollectionIds(), userId, profile))
                .toList();
        return ThriftScanResponse.builder().items(items).build();
    }

    /**
     * Single shared classification path for both shelf-mode's per-raw-item loop and held-item
     * mode's classify endpoint. When existingItemId/ownedInCollections are supplied (held-item
     * mode after a confirmed barcode lookup), skips fuzzy title matching entirely and trusts the
     * exact catalogue link — a strictly better signal than re-deriving ownership by title, and
     * avoids a wrong match when two different items happen to share a title. DIFFERENT_VERSION is
     * structurally shelf-mode-only: a barcode identifies an exact edition, so a barcode-confirmed
     * held item is only ever OWNED/NOT_OWNED/INTERESTING.
     */
    public ClassificationResult classifyItem(
            String title, MediaCategory category, String format, String publisher, Integer releaseYear,
            Long existingItemId, List<Long> ownedInCollections,
            List<Long> collectionIds, Long userId) {
        return classifyItem(title, category, format, publisher, releaseYear, existingItemId,
                ownedInCollections, collectionIds, userId, null);
    }

    private ClassificationResult classifyItem(
            String title, MediaCategory category, String format, String publisher, Integer releaseYear,
            Long existingItemId, List<Long> ownedInCollections,
            List<Long> collectionIds, Long userId, TasteProfile cachedProfile) {

        if (existingItemId != null) {
            ClassificationResult trusted = classifyByTrustedItemId(
                    existingItemId, title, category, format, publisher, releaseYear, collectionIds, userId, cachedProfile);
            if (trusted != null) return trusted;
            // The client's existingItemId claim didn't check out (no such item, or its title
            // doesn't correspond to what was actually identified) — fall through to the normal
            // fuzzy title-based path below rather than trusting an unverified assertion.
        }

        String normalized = normalizeTitle(title);
        List<Item> owned = itemRepository.findOwnedByNormalizedTitle(normalized, collectionIds);

        if (owned.isEmpty()) {
            return notOwnedOrInteresting(category, format, publisher, releaseYear, userId, cachedProfile);
        }

        Item exactMatch = owned.stream()
                .filter(i -> format != null && formatsMatch(i.getFormat(), format))
                .findFirst()
                .orElse(null);

        if (exactMatch != null) {
            return new ClassificationResult(OwnedStatus.OWNED, exactMatch.getId());
        }
        return new ClassificationResult(OwnedStatus.DIFFERENT_VERSION, owned.getFirst().getId());
    }

    /**
     * Held-item mode's client claims "this barcode-confirmed item is #N, owned in collections
     * X" — verified here rather than trusted outright, since a buggy or malicious client could
     * otherwise assert an arbitrary itemId as OWNED with no server-side check at all. Returns
     * null (not a ClassificationResult) when the claim itself doesn't hold up, signalling the
     * caller to fall back to the normal fuzzy title lookup instead.
     */
    private ClassificationResult classifyByTrustedItemId(
            Long existingItemId, String title, MediaCategory category, String format, String publisher,
            Integer releaseYear, List<Long> collectionIds, Long userId, TasteProfile cachedProfile) {
        Item item = itemRepository.findById(existingItemId).orElse(null);
        if (item == null || !titlesCorrespond(item.getTitle(), title)) return null;

        List<Long> ownedCollectionIds = collectionEntryRepository.findByItemId(existingItemId)
                .stream().map(CollectionEntry::getCollectionId).toList();
        boolean owned = collectionIds == null || collectionIds.isEmpty()
                ? !ownedCollectionIds.isEmpty()
                : ownedCollectionIds.stream().anyMatch(collectionIds::contains);
        if (owned) {
            return new ClassificationResult(OwnedStatus.OWNED, existingItemId);
        }
        return notOwnedOrInteresting(category, format, publisher, releaseYear, userId, cachedProfile);
    }

    /** Tolerant like formatsMatch, not exact — barcode-sourced and OCR/vision-read titles can
     * differ slightly in punctuation or a subtitle. */
    private boolean titlesCorrespond(String itemTitle, String claimedTitle) {
        String a = normalizeTitle(itemTitle);
        String b = normalizeTitle(claimedTitle);
        if (a.isEmpty() || b.isEmpty()) return false;
        return a.equals(b) || a.contains(b) || b.contains(a);
    }

    private ClassificationResult notOwnedOrInteresting(
            MediaCategory category, String format, String publisher, Integer releaseYear,
            Long userId, TasteProfile cachedProfile) {
        TasteProfile profile = cachedProfile != null ? cachedProfile : tasteProfileService.getOrCompute(userId);
        boolean interesting = tasteProfileService.scoreInteresting(profile, category, format, publisher, releaseYear);
        return new ClassificationResult(interesting ? OwnedStatus.INTERESTING : OwnedStatus.NOT_OWNED, null);
    }

    /** Lowercase, strip non-alphanumeric, collapse whitespace — must match ItemRepository's SQL-side normalization exactly. */
    public String normalizeTitle(String title) {
        if (title == null) return "";
        return title.toLowerCase().replaceAll("[^a-z0-9]+", " ").trim();
    }

    // Uses Claude specifically: confirmed live that Gemini and every Ollama model tried
    // hallucinate items/invent titles on a dense real shelf photo, while Claude correctly declines
    // to guess on a genuinely unreadable spine instead of making something up.
    //
    // Plain TSV lines rather than JSON: Anthropic bills by tokens actually generated regardless of
    // maxTokens, and a 100+ item dense shelf costs real money almost entirely in *output* tokens —
    // JSON's repeated field names/braces per item are pure overhead against that bill.
    //
    // Grid-cell position (cell + within-cell offset) rather than a raw global x/y: a continuous
    // 0-1 global coordinate drifts badly deep into a 100+ item enumeration (confirmed live —
    // items reported a full shelf-row off from their real position, while the *titles* stayed
    // accurate the whole way through — the failure is specifically in computing a global position
    // from scratch after a long list, not in reading the photo). Drawing an actual lettered/
    // numbered grid onto the photo (drawGridOverlay below) turns that into "read the nearest grid
    // label" instead of "compute a percentage" — the same kind of literal-text-reading task Claude
    // is otherwise reliably accurate at.
    private static final int GRID_COLS = 12;
    private static final int GRID_ROWS = 15;

    private static final String THRIFT_PROMPT = ("""
            You are helping a collector at a thrift store, record fair, or flea market.
            Look at this image of a shelf and identify every visible physical media item
            (CDs, vinyl records, books, DVDs, video games, magazines, etc.).

            The photo has a reference grid drawn over it — %d columns (lettered A-%s left to right)
            and %d rows (numbered 1-%d top to bottom), with the letters and numbers printed in the
            margins outside the photo itself. Use this grid to report each item's position.

            Respond with ONE LINE PER ITEM, tab-separated, NOTHING else — no JSON, no headers,
            no commentary, no code fences. Each line has exactly 9 fields in this order:

            title<TAB>artist_or_author<TAB>category<TAB>format<TAB>cell<TAB>fx<TAB>fy<TAB>w<TAB>h<TAB>confidence

            - title: exact title as printed on the item
            - artist_or_author: artist, band, or author name, or empty if none/unknown
            - category: single letter — P=PRINT, A=AUDIO, V=VIDEO, G=GAME, O=OTHER
            - format: short format string, e.g. CD, Vinyl LP, Book, DVD, Blu-ray, Game, Magazine
            - cell: the grid cell (letter+number, e.g. "F9") that contains the item's own center —
              read this directly off the grid lines/labels, don't estimate a global position
            - fx,fy: where within that ONE cell the item's center falls, as a fraction 0.00-1.00 of
              that cell's own width/height (0,0 = top-left corner of the cell, 1,1 = bottom-right)
            - w,h: the item's width and height as a fraction of the WHOLE photo, 0.000-1.000, to 3
              decimal places — measured individually and tightly for that one item, never reused or
              estimated generically for more than one item
            - confidence: single letter — H=HIGH, M=MEDIUM, L=LOW

            Example line (an item centered near the middle of cell F9):
            Abbey Road	The Beatles	A	Vinyl LP	F9	0.50	0.50	0.080	0.900	H

            Only include items you can actually read or clearly identify. If a spine is too blurry
            or small to be sure, leave it out rather than guessing — an incomplete list is far more
            useful than one with invented items on it.
            """).formatted(GRID_COLS, columnLetter(GRID_COLS - 1), GRID_ROWS, GRID_ROWS);

    private static String columnLetter(int index) {
        return String.valueOf((char) ('A' + index));
    }

    private List<RawItem> identifyItems(String imageBase64) {
        try {
            byte[] imageBytes = Base64.getDecoder().decode(imageBase64);
            byte[] gridImageBytes = drawGridOverlay(imageBytes);
            MimeType mime = visualScanService.parseMime("image/jpeg");
            String raw = visualScanService.callVisionModel(
                    THRIFT_PROMPT, List.of(new Media(mime, new ByteArrayResource(gridImageBytes))), VisionTask.SHELF_DETECT);
            log.debug("Shelf detection raw response ({} chars): {}", raw.length(), raw);
            return parseRawItems(raw);
        } catch (Exception e) {
            log.warn("Shelf detection failed: {}", e.getMessage());
            return List.of();
        }
    }

    /** Draws a GRID_COLS x GRID_ROWS reference grid over a copy of the photo — thin lines across
     * the actual photo content (so they don't obscure item text any more than a couple of pixels)
     * plus column-letter/row-number labels in added margin strips outside the photo itself (so
     * labels never sit on top of a spine). Only used for the SHELF_DETECT call; the original,
     * unmodified photo bytes are what's stored and shown to the user. */
    private byte[] drawGridOverlay(byte[] imageBytes) throws java.io.IOException {
        java.awt.image.BufferedImage original = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(imageBytes));
        int w = original.getWidth();
        int h = original.getHeight();
        int marginTop = Math.max(30, h / 40);
        int marginLeft = Math.max(30, w / 30);

        java.awt.image.BufferedImage canvas = new java.awt.image.BufferedImage(
                w + marginLeft, h + marginTop, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = canvas.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, canvas.getWidth(), canvas.getHeight());
        g.drawImage(original, marginLeft, marginTop, null);

        float lineWidth = Math.max(1f, w / 1000f);
        g.setStroke(new java.awt.BasicStroke(lineWidth));
        g.setColor(new java.awt.Color(255, 40, 40, 130));
        for (int col = 1; col < GRID_COLS; col++) {
            int x = marginLeft + Math.round(col * (w / (float) GRID_COLS));
            g.drawLine(x, marginTop, x, marginTop + h);
        }
        for (int row = 1; row < GRID_ROWS; row++) {
            int y = marginTop + Math.round(row * (h / (float) GRID_ROWS));
            g.drawLine(marginLeft, y, marginLeft + w, y);
        }

        int fontSize = Math.max(14, Math.min(marginTop, marginLeft) * 2 / 3);
        g.setFont(new java.awt.Font("SansSerif", java.awt.Font.BOLD, fontSize));
        g.setColor(java.awt.Color.BLACK);
        java.awt.FontMetrics fm = g.getFontMetrics();
        for (int col = 0; col < GRID_COLS; col++) {
            String label = columnLetter(col);
            int cellCenterX = marginLeft + Math.round((col + 0.5f) * (w / (float) GRID_COLS));
            g.drawString(label, cellCenterX - fm.stringWidth(label) / 2, marginTop - 6);
        }
        for (int row = 0; row < GRID_ROWS; row++) {
            String label = String.valueOf(row + 1);
            int cellCenterY = marginTop + Math.round((row + 0.5f) * (h / (float) GRID_ROWS));
            g.drawString(label, Math.max(2, marginLeft - fm.stringWidth(label) - 4), cellCenterY + fm.getAscent() / 2);
        }
        g.dispose();

        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(canvas, "jpg", out);
        return out.toByteArray();
    }

    private double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static final java.util.Map<String, MediaCategory> CATEGORY_CODES = java.util.Map.of(
            "P", MediaCategory.PRINT, "A", MediaCategory.AUDIO, "V", MediaCategory.VIDEO,
            "G", MediaCategory.GAME, "O", MediaCategory.OTHER);

    private static final java.util.Map<String, Confidence> CONFIDENCE_CODES = java.util.Map.of(
            "H", Confidence.HIGH, "M", Confidence.MEDIUM, "L", Confidence.LOW);

    private static final java.util.regex.Pattern CELL_PATTERN = java.util.regex.Pattern.compile("^([A-Za-z]+)(\\d+)$");

    /** Converts a grid cell reference ("F9") plus a within-cell fraction into the item's center
     * point as a fraction of the WHOLE photo. Column letters beyond Z (not reachable at
     * GRID_COLS=12, but defensive if that constant ever grows) are treated as base-26 (AA, AB, …). */
    private double[] cellToGlobalCenter(String cell, double fx, double fy) {
        var matcher = CELL_PATTERN.matcher(cell.trim());
        if (!matcher.matches()) return null;

        String letters = matcher.group(1).toUpperCase();
        int col = 0;
        for (int i = 0; i < letters.length(); i++) {
            col = col * 26 + (letters.charAt(i) - 'A' + 1);
        }
        col -= 1;
        int row = Integer.parseInt(matcher.group(2)) - 1;
        if (col < 0 || col >= GRID_COLS || row < 0 || row >= GRID_ROWS) return null;

        double cellW = 1.0 / GRID_COLS;
        double cellH = 1.0 / GRID_ROWS;
        double cx = clamp01((col + fx) * cellW);
        double cy = clamp01((row + fy) * cellH);
        return new double[] { cx, cy };
    }

    /** Parses the tab-separated "title\tartist\tcategory\tformat\tcell\tfx\tfy\tw\th\tconfidence"
     * lines described in THRIFT_PROMPT (cell+fx/fy locate the item's CENTER via the grid overlay
     * drawn onto the photo before the call, converted back to a whole-photo fraction here). A stray
     * blank line, a truncated final line (e.g. a response cut off mid-item by a token limit), a
     * cell reference outside the drawn grid, or an unparseable number just skips that one line
     * rather than discarding the whole response — a partial real list is far more useful than
     * nothing. */
    private List<RawItem> parseRawItems(String raw) {
        List<RawItem> result = new ArrayList<>();
        int skipped = 0;
        for (String line : raw.split("\\r?\\n")) {
            if (line.isBlank()) continue;
            String[] fields = line.split("\t", -1);
            if (fields.length != 10) { skipped++; continue; }

            String title = fields[0].trim();
            if (title.isEmpty()) { skipped++; continue; }

            try {
                double fx = clamp01(Double.parseDouble(fields[5].trim()));
                double fy = clamp01(Double.parseDouble(fields[6].trim()));
                double[] center = cellToGlobalCenter(fields[4], fx, fy);
                if (center == null) { skipped++; continue; }

                double rawW = clamp01(Double.parseDouble(fields[7].trim()));
                double rawH = clamp01(Double.parseDouble(fields[8].trim()));
                // BoundingBox (and the frontend that renders it) stores top-left + w/h — only the
                // wire format changed to ask the model for a grid cell + offset, so convert here.
                // Clamping doesn't fix a fundamentally wrong guess, but it does stop a corner case
                // (e.g. a center point near an edge with a wide box) from rendering off-canvas.
                double rawX = clamp01(center[0] - rawW / 2);
                double rawY = clamp01(center[1] - rawH / 2);
                BoundingBox bbox = BoundingBox.builder()
                        .x(rawX)
                        .y(rawY)
                        .w(Math.min(rawW, 1.0 - rawX))
                        .h(Math.min(rawH, 1.0 - rawY))
                        .build();

                MediaCategory category = CATEGORY_CODES.get(fields[2].trim().toUpperCase());
                Confidence confidence = CONFIDENCE_CODES.getOrDefault(fields[9].trim().toUpperCase(), Confidence.LOW);

                result.add(new RawItem(
                        title,
                        nullIfBlank(fields[1].trim()),
                        category,
                        nullIfBlank(fields[3].trim()),
                        bbox,
                        confidence));
            } catch (NumberFormatException e) {
                skipped++;
            }
        }
        if (skipped > 0) {
            log.warn("Skipped {} unparseable line(s) in thrift vision response ({} parsed OK)", skipped, result.size());
        }
        return result;
    }

    private String nullIfBlank(String s) {
        return (s == null || s.isBlank() || "null".equalsIgnoreCase(s)) ? null : s;
    }

    private ThriftItem crossReference(RawItem raw, List<Long> collectionIds, Long userId, TasteProfile profile) {
        ClassificationResult result = classifyItem(
                raw.title(), raw.category(), raw.format(), null, null,
                null, null, collectionIds, userId, profile);

        return ThriftItem.builder()
                .title(raw.title())
                .artistOrAuthor(raw.artistOrAuthor())
                .category(raw.category())
                .format(raw.format())
                .bbox(raw.bbox())
                .confidence(raw.confidence())
                .ownedStatus(result.ownedStatus())
                .itemId(result.itemId())
                .build();
    }

    /** Loose format comparison: normalise to lowercase and check shared keywords. */
    private boolean formatsMatch(String ownedFormat, String identifiedFormat) {
        if (ownedFormat == null || identifiedFormat == null) return false;
        String a = ownedFormat.toLowerCase();
        String b = identifiedFormat.toLowerCase();
        if (a.equals(b) || a.contains(b) || b.contains(a)) return true;
        if ((a.contains("vinyl") || a.contains("lp")) && (b.contains("vinyl") || b.contains("lp"))) return true;
        if (a.contains("blu") && b.contains("blu")) return true;
        return false;
    }

    public record ClassificationResult(OwnedStatus ownedStatus, Long itemId) {}
}
