package com.bocollections.backend.service;

import com.bocollections.backend.dto.*;
import com.bocollections.backend.entity.Collection;
import com.bocollections.backend.entity.Item;
import com.bocollections.backend.entity.MatchKind;
import com.bocollections.backend.entity.MediaCategory;
import com.bocollections.backend.entity.ItemPhoto;
import com.bocollections.backend.entity.ScanDraft;
import com.bocollections.backend.entity.ScanDraftPhoto;
import com.bocollections.backend.entity.ScanDraftStatus;
import com.bocollections.backend.entity.ScanSession;
import com.bocollections.backend.exception.ConflictException;
import com.bocollections.backend.exception.ForbiddenException;
import com.bocollections.backend.exception.NotFoundException;
import com.bocollections.backend.repository.CollectionRepository;
import com.bocollections.backend.repository.ItemPhotoRepository;
import com.bocollections.backend.repository.ItemRepository;
import com.bocollections.backend.repository.ScanDraftCountProjection;
import com.bocollections.backend.repository.ScanDraftPhotoRepository;
import com.bocollections.backend.repository.ScanDraftRepository;
import com.bocollections.backend.repository.ScanSessionRepository;
import com.bocollections.backend.service.lookup.MetadataLookupService;
import com.bocollections.backend.service.storage.StorageService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
/**
 * Reference-image download, perceptual de-duplication and metadata merging used when creating
 * scan drafts. Pure helpers split out of ScanSessionService; no transactions.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ScanDraftImageFetcher {

    private final ObjectMapper objectMapper;
    private final VisualScanService visualScanService;


    private static final HttpClient IMAGE_DOWNLOAD_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public record DownloadedImage(byte[] bytes, String contentType) {}

    /** Combines two metadata JSON blobs, keeping {@code base}'s values on key collision (vision's
     * own read of the box wins over a generic title-search result) while adding whatever keys
     * {@code addition} has that {@code base} doesn't (e.g. posterOptions/physicalPhotos). Either
     * side may be null/blank/malformed — best-effort, never throws. */
    public String mergeMetadata(String base, String addition) {
        if (addition == null || addition.isBlank()) return base;
        if (base == null || base.isBlank()) return addition;
        try {
            ObjectNode merged = ((ObjectNode) objectMapper.readTree(addition)).deepCopy();
            merged.setAll((ObjectNode) objectMapper.readTree(base));
            return objectMapper.writeValueAsString(merged);
        } catch (Exception e) {
            log.debug("Could not merge metadata blobs: {}", e.getMessage());
            return base;
        }
    }

    /** Reads `metadata.posterOptions` (TMDB alternate poster art — see TmdbService) and
     * `metadata.physicalPhotos` (real photos of this specific product — see
     * MetadataLookupService.withPhysicalPhotos) and downloads up to `maxCount` of them combined,
     * skipping the URL already fetched as the primary reference photo. Deduped against the primary
     * reference and each other in two passes: a cheap exact-byte hash first (catches the identical-
     * file case), then a perceptual hash (see {@link #perceptualHash}) that catches the more common
     * case — the *same photo* re-served at a different size/compression/crop by a different
     * retailer listing or CDN, which is byte-different but visually identical. Genuinely different
     * shots (front vs. back vs. disc) score far apart on the perceptual hash and are kept.
     * Best-effort: a missing/malformed metadata blob or a failed download just means fewer
     * alternate photos, never a failed draft. */
    public List<DownloadedImage> downloadAlternateImages(String metadataJson, String primaryCoverUrl,
                                                            DownloadedImage referenceImage, int maxCount) {
        if (metadataJson == null || metadataJson.isBlank()) return List.of();
        try {
            JsonNode metadata = objectMapper.readTree(metadataJson);
            List<String> candidateUrls = new ArrayList<>();
            metadata.path("posterOptions").forEach(n -> candidateUrls.add(n.asText(null)));
            metadata.path("physicalPhotos").forEach(n -> candidateUrls.add(n.asText(null)));
            if (candidateUrls.isEmpty()) return List.of();

            Set<String> seenExactHashes = new HashSet<>();
            List<Long> seenPerceptualHashes = new ArrayList<>();
            if (referenceImage != null) {
                seenExactHashes.add(sha256(referenceImage.bytes()));
                Long refHash = perceptualHash(referenceImage.bytes());
                if (refHash != null) seenPerceptualHashes.add(refHash);
            }

            List<DownloadedImage> downloaded = new ArrayList<>();
            for (String url : candidateUrls) {
                if (downloaded.size() >= maxCount) break;
                if (url == null || url.equals(primaryCoverUrl)) continue;
                Optional<DownloadedImage> image = downloadImage(url);
                if (image.isEmpty()) continue;
                byte[] bytes = image.get().bytes();

                if (!seenExactHashes.add(sha256(bytes))) continue; // byte-identical — already have this

                Long hash = perceptualHash(bytes);
                if (hash != null) {
                    boolean nearDuplicate = seenPerceptualHashes.stream()
                            .anyMatch(seen -> Long.bitCount(seen ^ hash) <= PERCEPTUAL_HASH_THRESHOLD);
                    if (nearDuplicate) continue;
                    seenPerceptualHashes.add(hash);
                }
                downloaded.add(image.get());
            }
            return downloaded;
        } catch (Exception e) {
            log.debug("Could not parse alternate image candidates from draft metadata: {}", e.getMessage());
            return List.of();
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // SHA-256 is always available on the JVM
        }
    }

    /** Out of 64 compared bits — low enough that only near-identical images (the same photo
     * resized/recompressed/lightly cropped by a different retailer or CDN) match, not just
     * "similarly-composed cover art" (two different films' posters can easily share a dark
     * background and centered title text, which would collide at a looser threshold). */
    private static final int PERCEPTUAL_HASH_THRESHOLD = 6;

    /**
     * Difference hash (dHash): shrink to a 9x8 grayscale grid, then for each row set one bit per
     * adjacent-pixel comparison (left brighter than right, or not) — 64 bits total. Two images
     * with a low Hamming distance between their hashes look alike to the human eye, even when
     * their underlying bytes differ completely (different JPEG quality, a resize, a few pixels of
     * crop/watermark). Cheap and license-free, unlike the exact-byte hash above which only catches
     * literally-identical files. Returns null (never a hash of 0, which is itself a valid hash) on
     * anything ImageIO can't decode — callers must treat null as "no perceptual comparison possible",
     * not "duplicate of everything".
     */
    private static Long perceptualHash(byte[] imageBytes) {
        try {
            java.awt.image.BufferedImage original = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(imageBytes));
            if (original == null) return null;

            java.awt.image.BufferedImage resized = new java.awt.image.BufferedImage(9, 8, java.awt.image.BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = resized.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(original, 0, 0, 9, 8, null);
            g.dispose();

            long hash = 0;
            int bit = 0;
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    if (luminance(resized.getRGB(x, y)) < luminance(resized.getRGB(x + 1, y))) {
                        hash |= (1L << bit);
                    }
                    bit++;
                }
            }
            return hash;
        } catch (Exception e) {
            return null;
        }
    }

    private static int luminance(int rgb) {
        int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        return (r * 299 + g * 587 + b * 114) / 1000;
    }

    /** Best-effort: swallows every failure (unreachable host, 404, timeout) — a missing reference
     * photo is a shrug, not a reason to fail draft creation. A real browser User-Agent is required
     * here — several source CDNs (eBay, retailer listing images, etc.) 403 requests that don't look
     * like a browser, which silently produced zero reference photos with no visible error. */
    public Optional<DownloadedImage> downloadImage(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", "Mozilla/5.0 (compatible; BOCollections/1.0)")
                    .GET()
                    .build();
            HttpResponse<byte[]> response = IMAGE_DOWNLOAD_CLIENT.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() / 100 != 2) {
                log.warn("Reference photo download from {} returned HTTP {}", url, response.statusCode());
                return Optional.empty();
            }
            String contentType = response.headers().firstValue("Content-Type").orElse("image/jpeg");
            return Optional.of(new DownloadedImage(response.body(), safeMimeType(contentType)));
        } catch (Exception e) {
            log.warn("Could not download reference photo from {}: {}", url, e.getMessage());
            return Optional.empty();
        }
    }

    /** Falls back to image/jpeg on a missing/malformed MIME type. */
    public String safeMimeType(String mime) {
        return visualScanService.parseMime(mime).toString();
    }
}
