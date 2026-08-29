package com.bocollections.backend.service;

import com.bocollections.backend.dto.ExtractRequest;
import com.bocollections.backend.dto.ExtractResponse;
import com.bocollections.backend.dto.ScanSessionStatusRequest;
import com.bocollections.backend.dto.TasteProfile;
import com.bocollections.backend.dto.thrift.*;
import com.bocollections.backend.entity.Confidence;
import com.bocollections.backend.entity.MediaCategory;
import com.bocollections.backend.entity.OwnedStatus;
import com.bocollections.backend.entity.ThriftSession;
import com.bocollections.backend.entity.ThriftShelfPhoto;
import com.bocollections.backend.entity.ThriftSighting;
import com.bocollections.backend.entity.ThriftSightingPhoto;
import com.bocollections.backend.entity.ThriftSourceMode;
import com.bocollections.backend.exception.ForbiddenException;
import com.bocollections.backend.exception.NotFoundException;
import com.bocollections.backend.repository.ThriftSessionRepository;
import com.bocollections.backend.repository.ThriftShelfPhotoRepository;
import com.bocollections.backend.repository.ThriftSightingCountProjection;
import com.bocollections.backend.repository.ThriftSightingPhotoRepository;
import com.bocollections.backend.repository.ThriftSightingRepository;
import com.bocollections.backend.repository.WishlistItemRepository;
import com.bocollections.backend.entity.WishlistItem;
import com.bocollections.backend.dto.LookupResult;
import com.bocollections.backend.service.lookup.MetadataLookupService;
import com.bocollections.backend.service.storage.StorageService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Owns thrift-session/sighting persistence — ThriftService stays pure identification/classification
 * (no persistence), same role split as MetadataLookupService/VisualScanService relative to
 * ScanSessionService.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ThriftSessionService {

    private final ThriftSessionRepository sessionRepository;
    private final ThriftSightingRepository sightingRepository;
    private final ThriftSightingPhotoRepository photoRepository;
    private final ThriftShelfPhotoRepository shelfPhotoRepository;
    private final ThriftService thriftService;
    private final VisualScanService visualScanService;
    private final TasteProfileService tasteProfileService;
    private final StorageService storageService;
    private final PlatformTransactionManager transactionManager;
    private final MetadataLookupService metadataLookupService;
    private final ObjectMapper objectMapper;
    private final WishlistItemRepository wishlistItemRepository;

    @Transactional
    public ThriftSessionResponse createSession(ThriftSessionRequest req, Long userId) {
        ThriftSession session = ThriftSession.builder()
                .userId(userId)
                .location(req.getLocation())
                .build();
        session = sessionRepository.save(session);
        return toSessionResponse(session, 0);
    }

    @Transactional(readOnly = true)
    public List<ThriftSessionResponse> listSessions(Long userId) {
        List<ThriftSession> sessions = sessionRepository.findByUserIdOrderByUpdatedAtDesc(userId);
        if (sessions.isEmpty()) return List.of();

        Set<Long> ids = sessions.stream().map(ThriftSession::getId).collect(Collectors.toSet());
        Map<Long, Long> countMap = sightingRepository.countsBySessionIds(ids).stream()
                .collect(Collectors.toMap(ThriftSightingCountProjection::getSessionId, ThriftSightingCountProjection::getCount));

        return sessions.stream().map(s -> toSessionResponse(s, countMap.getOrDefault(s.getId(), 0L))).toList();
    }

    @Transactional(readOnly = true)
    public ThriftSessionResponse getSession(Long sessionId, Long userId) {
        ThriftSession session = findSessionOrThrow(sessionId, userId);
        long count = sightingRepository.countsBySessionIds(Set.of(sessionId)).stream()
                .findFirst().map(ThriftSightingCountProjection::getCount).orElse(0L);
        return toSessionResponse(session, count);
    }

    @Transactional
    public ThriftSessionResponse updateSessionStatus(Long sessionId, ScanSessionStatusRequest req, Long userId) {
        ThriftSession session = findSessionOrThrow(sessionId, userId);
        session.setStatus(req.getStatus());
        sessionRepository.save(session);
        return getSession(sessionId, userId);
    }

    @Transactional
    public void discardSession(Long sessionId, Long userId) {
        ThriftSession session = findSessionOrThrow(sessionId, userId);
        List<Long> sightingIds = sightingRepository.findBySessionIdOrderByCreatedAtDesc(sessionId).stream()
                .map(ThriftSighting::getId).toList();
        photoRepository.findBySightingIdIn(sightingIds).forEach(p -> storageService.delete(p.getStorageKey()));
        shelfPhotoRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).forEach(p -> storageService.delete(p.getStorageKey()));
        sessionRepository.delete(session); // cascades sightings/shelf photos (and sighting photos, via sightings' own FK)
    }

    @Transactional(readOnly = true)
    public List<ThriftSightingResponse> listSightings(Long sessionId, Long userId) {
        findSessionOrThrow(sessionId, userId);
        return toSightingResponses(sightingRepository.findBySessionIdOrderByCreatedAtDesc(sessionId));
    }

    @Transactional(readOnly = true)
    public List<ThriftSightingResponse> searchSightings(Long userId, String q) {
        return toSightingResponses(sightingRepository.search(userId, q));
    }

    /** Batches the photo-gallery lookup across every sighting being rendered — one query instead
     * of one per row, same N+1 avoidance as CollectionService.getEntries. */
    private List<ThriftSightingResponse> toSightingResponses(List<ThriftSighting> sightings) {
        if (sightings.isEmpty()) return List.of();
        Set<Long> ids = sightings.stream().map(ThriftSighting::getId).collect(Collectors.toSet());
        Map<Long, List<ThriftSightingResponse.Photo>> photosBySighting = photoRepository.findBySightingIdIn(ids).stream()
                .collect(Collectors.groupingBy(ThriftSightingPhoto::getSightingId, Collectors.mapping(this::toPhoto, Collectors.toList())));
        return sightings.stream()
                .map(s -> toSightingResponse(s, photosBySighting.getOrDefault(s.getId(), List.of())))
                .toList();
    }

    private ThriftSightingResponse.Photo toPhoto(ThriftSightingPhoto p) {
        return ThriftSightingResponse.Photo.builder()
                .id(p.getId())
                .url(storageService.publicUrl(p.getStorageKey()))
                .bboxX(p.getBboxX()).bboxY(p.getBboxY()).bboxW(p.getBboxW()).bboxH(p.getBboxH())
                .build();
    }

    @Transactional
    public ThriftScanResponse runShelfScan(Long sessionId, ThriftScanRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ThriftScanResponse response = thriftService.scan(req, userId);

        // Only store the shelf photo if something was actually identified — otherwise a
        // blurry/empty-shelf scan uploads a photo that no sighting ever references, and it's
        // never reachable by discardSession()'s cleanup (which only walks photos via sightings).
        if (!response.getItems().isEmpty()) {
            String photoKey = storePhoto(req.getImageBase64(), req.getImageMimeType());
            List<WishlistItem> wishlistItems = loadWishlistItems(req.getCollectionIds());
            for (ThriftItem item : response.getItems()) {
                recordSighting(sessionId, userId, item.getTitle(), item.getCategory(), item.getFormat(),
                        item.getArtistOrAuthor(), null, null, item.getOwnedStatus(), item.getItemId(),
                        item.getConfidence(), photoKey, ThriftSourceMode.SHELF, item.getBbox(), wishlistItems);
            }
        }
        return response;
    }

    /**
     * Shelf mode's shoot-then-analyze flow: one or more shots taken this pass, each run through
     * the same per-photo scan/cross-reference/record path runShelfScan uses for a single photo,
     * looped here. The existing same-session-title merge in recordSighting/updateExistingSighting
     * already does the heavy lifting for "the same item spotted in two overlapping shots" — it
     * just gets called once per (photo, detected item) pair instead of once, so a title seen in
     * photo 1 and photo 2 naturally ends up as one ThriftSighting with two ThriftSightingPhoto
     * rows (one per photo, each carrying that photo's own bbox) rather than needing a separate
     * join entity. Returns sightings touched by this analyze pass, ranked by matchScore desc.
     */
    @Transactional
    public List<ThriftSightingResponse> analyzeShelf(Long sessionId, ThriftShelfAnalyzeRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);

        Set<Long> touchedIds = new LinkedHashSet<>();
        for (ThriftShelfAnalyzeRequest.PhotoInput photo : req.getPhotos()) {
            ThriftScanRequest scanReq = new ThriftScanRequest();
            scanReq.setImageBase64(photo.getImageBase64());
            scanReq.setImageMimeType(photo.getImageMimeType());
            scanReq.setCollectionIds(req.getCollectionIds());
            ThriftScanResponse response = thriftService.scan(scanReq, userId);

            // Marked regardless of whether anything was found — "analyzed, 0 items" is a real,
            // meaningful outcome distinct from "not yet analyzed", and the trip page's progress
            // restore needs to tell the two apart.
            if (photo.getShelfPhotoId() != null) {
                markShelfPhotoAnalyzed(sessionId, photo.getShelfPhotoId(), response.getItems().size());
            }
            if (response.getItems().isEmpty()) continue;

            String photoKey = storePhoto(photo.getImageBase64(), photo.getImageMimeType());
            List<WishlistItem> wishlistItems = loadWishlistItems(req.getCollectionIds());
            for (ThriftItem item : response.getItems()) {
                Long sightingId = recordSighting(sessionId, userId, item.getTitle(), item.getCategory(), item.getFormat(),
                        item.getArtistOrAuthor(), null, null, item.getOwnedStatus(), item.getItemId(),
                        item.getConfidence(), photoKey, ThriftSourceMode.SHELF, item.getBbox(), wishlistItems);
                touchedIds.add(sightingId);
            }
        }
        return scoreAndSortTouched(touchedIds, userId);
    }

    @Transactional
    public ThriftClassifyResponse classifyHeldItem(Long sessionId, ThriftClassifyRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ThriftService.ClassificationResult result = thriftService.classifyItem(
                req.getTitle(), req.getCategory(), req.getFormat(), req.getPublisher(), req.getReleaseYear(),
                req.getExistingItemId(), req.getOwnedInCollections(), req.getCollectionIds(), userId);

        String photoKey = req.getImageBase64() != null ? storePhoto(req.getImageBase64(), req.getImageMimeType()) : null;

        recordSighting(sessionId, userId, req.getTitle(), req.getCategory(), req.getFormat(),
                null, req.getPublisher(), req.getReleaseYear(), result.ownedStatus(), result.itemId(),
                req.getConfidence(), photoKey, ThriftSourceMode.HELD_ITEM, null, loadWishlistItems(req.getCollectionIds()));

        return ThriftClassifyResponse.builder().ownedStatus(result.ownedStatus()).itemId(result.itemId()).build();
    }

    /**
     * On a same-session title collision, updates the existing row instead of inserting a
     * duplicate — the newest classification wins (e.g. a later barcode-confirmed OWNED should
     * overwrite an earlier fuzzy-matched NOT_OWNED for the same title this trip, not be silently
     * discarded in favor of just bumping a counter).
     */
    private Long recordSighting(
            Long sessionId, Long userId, String title, MediaCategory category,
            String format, String artistOrAuthor, String publisher, Integer releaseYear,
            OwnedStatus ownedStatus, Long itemId, Confidence confidence,
            String photoStorageKey, ThriftSourceMode sourceMode, ThriftItem.BoundingBox bbox,
            List<WishlistItem> wishlistItems) {

        String normalized = thriftService.normalizeTitle(title);
        Optional<ThriftSighting> existing = sightingRepository.findBySessionIdAndNormalizedTitle(sessionId, normalized);

        if (existing.isPresent()) {
            return updateExistingSighting(existing.get(), category, format, artistOrAuthor, publisher,
                    releaseYear, ownedStatus, itemId, confidence, photoStorageKey, bbox);
        }

        // Vision item extraction never supplies a separate release year (it's baked into the
        // title string, e.g. "THE OMEN (2006)") or a genre at all — backfilled from the same
        // title-lookup already needed for cover art, best-effort.
        TitleEnrichment enrichment = fetchTitleEnrichment(title, category);
        ThriftSighting sighting = ThriftSighting.builder()
                .sessionId(sessionId)
                .userId(userId)
                .title(title)
                .normalizedTitle(normalized)
                .category(category)
                .format(format)
                .artistOrAuthor(artistOrAuthor)
                .publisher(publisher)
                .releaseYear(releaseYear != null ? releaseYear : enrichment.releaseYear())
                .genre(enrichment.genre())
                .ownedStatus(ownedStatus)
                .itemId(itemId)
                .confidence(confidence)
                .sourceMode(sourceMode)
                // Only for a sighting with no catalogue link — an OWNED/DIFFERENT_VERSION item's
                // cover comes from the catalogue item itself (fetched client-side by itemId).
                .coverUrl(itemId == null ? enrichment.coverUrl() : null)
                .wishlistMatch(matchWishlist(title, artistOrAuthor, wishlistItems))
                .build();
        if (tryInsert(sighting)) {
            if (photoStorageKey != null) {
                photoRepository.save(toPhotoEntity(sighting.getId(), photoStorageKey, bbox));
            }
            return sighting.getId();
        } else {
            // Lost a race against another request inserting the same (session, normalized title)
            // between our existence check and this insert — fall back to the update path so we
            // bump times_seen on the winner's row instead of leaving this scan's result stranded.
            ThriftSighting winner = sightingRepository.findBySessionIdAndNormalizedTitle(sessionId, normalized)
                    .orElseThrow(() -> new IllegalStateException(
                            "Sighting insert conflicted but no row found for session " + sessionId + ", title " + normalized));
            return updateExistingSighting(winner, category, format, artistOrAuthor, publisher,
                    releaseYear, ownedStatus, itemId, confidence, photoStorageKey, bbox);
        }
    }

    private ThriftSightingPhoto toPhotoEntity(Long sightingId, String storageKey, ThriftItem.BoundingBox bbox) {
        ThriftSightingPhoto.ThriftSightingPhotoBuilder builder = ThriftSightingPhoto.builder()
                .sightingId(sightingId).storageKey(storageKey);
        if (bbox != null) {
            builder.bboxX(bbox.getX()).bboxY(bbox.getY()).bboxW(bbox.getW()).bboxH(bbox.getH());
        }
        return builder.build();
    }

    /**
     * Attempts the insert in its own fully independent transaction (PROPAGATION_REQUIRES_NEW)
     * rather than directly in the ambient one. Postgres aborts an entire transaction after any
     * single statement fails, so without isolating this attempt, a lost unique-constraint race
     * here would also break every other sighting this same request is trying to record (e.g. the
     * rest of a multi-item shelf scan).
     * <p>
     * REQUIRES_NEW rather than NESTED (a savepoint within the same transaction) deliberately —
     * confirmed live against the real Hibernate/Postgres stack that Spring's JpaTransactionManager
     * doesn't support savepoint-based nested transactions at all (neither the default nor the
     * Hibernate-specific JpaDialect implements supportsSavepoints()), so NESTED throws
     * unconditionally regardless of configuration. A separate transaction (its own connection,
     * suspending the ambient one for its duration) achieves the same isolation goal without
     * needing savepoint support, at the cost of one extra pooled connection borrow per insert
     * attempt — acceptable given this only runs on the (rare) unique-constraint-race path, not
     * every insert.
     */
    private boolean tryInsert(ThriftSighting sighting) {
        TransactionTemplate independent = new TransactionTemplate(transactionManager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            independent.executeWithoutResult(status -> sightingRepository.saveAndFlush(sighting));
            return true;
        } catch (DataIntegrityViolationException e) {
            return false;
        }
    }

    /**
     * OWNED &gt; DIFFERENT_VERSION &gt; INTERESTING &gt; NOT_OWNED. A later, weaker re-scan of the
     * same title this trip (e.g. a vague shelf glance after an earlier barcode-confirmed match)
     * must not silently erase the stronger earlier result.
     */
    private int tierRank(OwnedStatus status) {
        return switch (status) {
            case OWNED -> 3;
            case DIFFERENT_VERSION -> 2;
            case INTERESTING -> 1;
            case NOT_OWNED -> 0;
        };
    }

    private Long updateExistingSighting(
            ThriftSighting sighting, MediaCategory category, String format, String artistOrAuthor,
            String publisher, Integer releaseYear, OwnedStatus ownedStatus, Long itemId,
            Confidence confidence, String photoStorageKey, ThriftItem.BoundingBox bbox) {
        sighting.setTimesSeen(sighting.getTimesSeen() + 1);
        sighting.setLastSeenAt(LocalDateTime.now());
        // Only overwrite ownedStatus/itemId when the new result is at least as strong as what's
        // already recorded, or it carries a real catalogue link the existing row doesn't have —
        // an exact item match always beats a fuzzy title guess regardless of tier. Otherwise leave
        // the stronger earlier result alone; timesSeen/lastSeenAt above still update either way.
        boolean strongerOrEqual = tierRank(ownedStatus) >= tierRank(sighting.getOwnedStatus());
        boolean gainsRealLink = itemId != null && sighting.getItemId() == null;
        if (strongerOrEqual || gainsRealLink) {
            sighting.setOwnedStatus(ownedStatus);
            sighting.setItemId(itemId);
        }
        if (category != null) sighting.setCategory(category);
        if (format != null) sighting.setFormat(format);
        if (artistOrAuthor != null) sighting.setArtistOrAuthor(artistOrAuthor);
        if (publisher != null) sighting.setPublisher(publisher);
        if (releaseYear != null) sighting.setReleaseYear(releaseYear);
        if (confidence != null) sighting.setConfidence(confidence);
        sightingRepository.save(sighting);
        if (photoStorageKey != null) {
            photoRepository.save(toPhotoEntity(sighting.getId(), photoStorageKey, bbox));
        }
        return sighting.getId();
    }

    private record TitleEnrichment(String coverUrl, Integer releaseYear, String genre) {
        static final TitleEnrichment EMPTY = new TitleEnrichment(null, null, null);
    }

    /** Best-effort — degrades to TitleEnrichment.EMPTY (never throws) when TMDB/etc isn't
     * configured or the lookup simply finds nothing; callers already treat every field as
     * optional. Runs synchronously inline with recordSighting — adds real latency (one external
     * HTTP call) but only on a brand-new sighting, not on every re-sighting of the same title this
     * trip. */
    /** Case-insensitive substring match, checked both directions — "Harry Potter" (a wishlist
     * FRANCHISE/TITLE entry) matches a sighting titled "Harry Potter and the Deathly Hallows Part
     * 2" (value found inside the longer title), and an exact PERSON entry like "Tom Hanks" matches
     * a sighting's artistOrAuthor the same way. This is a simple heuristic, not real franchise
     * knowledge — a wishlist entry has to actually share text with the title/credit to match; it
     * won't infer that "Fast X" belongs to a "Fast and Furious" franchise entry. Returns the first
     * matching entry's own value (shown to the user as why it matched), or null. */
    /** Fetched once per photo/scan (never per detected item — a shelf photo can have dozens) and
     * threaded through recordSighting's per-item calls as an already-loaded list, so a densely
     * packed shelf photo doesn't turn into one wishlist query per item. */
    private List<WishlistItem> loadWishlistItems(List<Long> collectionIds) {
        return wishlistItemRepository.findMatchable(collectionIds != null ? collectionIds : List.of());
    }

    private String matchWishlist(String title, String artistOrAuthor, List<WishlistItem> items) {
        if (items.isEmpty()) return null;
        String lowerTitle = title != null ? title.toLowerCase() : "";
        String lowerArtist = artistOrAuthor != null ? artistOrAuthor.toLowerCase() : "";
        for (WishlistItem item : items) {
            String value = item.getValue();
            if (value == null || value.isBlank()) continue;
            String lowerValue = value.toLowerCase();
            boolean matches = switch (item.getType()) {
                case TITLE, FRANCHISE -> !lowerTitle.isBlank() && (lowerTitle.contains(lowerValue) || lowerValue.contains(lowerTitle));
                case PERSON -> !lowerArtist.isBlank() && (lowerArtist.contains(lowerValue) || lowerValue.contains(lowerArtist));
            };
            if (matches) return value;
        }
        return null;
    }

    private TitleEnrichment fetchTitleEnrichment(String title, MediaCategory category) {
        if (title == null || title.isBlank() || category == null) return TitleEnrichment.EMPTY;
        try {
            return metadataLookupService.lookupByTitle(title, category)
                    .map(r -> new TitleEnrichment(r.getCoverUrl(), r.getReleaseYear(), firstGenre(r.getMetadata())))
                    .orElse(TitleEnrichment.EMPTY);
        } catch (Exception e) {
            log.warn("Title lookup failed for '{}': {}", title, e.getMessage());
            return TitleEnrichment.EMPTY;
        }
    }

    /** LookupResult.metadata is an opaque JSON string (this app's established catch-all shape —
     * same convention as Item.metadata) with a "genres" array key when TmdbService's
     * fetchExtraMetadata found any. Just the first one — this app has nowhere to show a genre
     * list, only a single subtitle field. */
    private String firstGenre(String metadataJson) {
        if (metadataJson == null || metadataJson.isBlank()) return null;
        try {
            JsonNode genres = objectMapper.readTree(metadataJson).path("genres");
            return genres.isArray() && !genres.isEmpty() ? genres.get(0).asText(null) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String storePhoto(String imageBase64, String imageMimeType) {
        try {
            byte[] bytes = Base64.getDecoder().decode(imageBase64);
            return storageService.store(bytes, imageMimeType != null ? imageMimeType : "image/jpeg");
        } catch (Exception e) {
            log.warn("Failed to store thrift photo: {}", e.getMessage());
            return null;
        }
    }

    // Kept modest even after the resolution work that raised the STORED photo up to full
    // resolution — a shelf photo covers a lot of ground and back-cover text can be small, so this
    // is deliberately higher than a plain "just make out shapes" cap, but still bounded: sending
    // the vision model a multi-thousand-pixel original would only add latency/cost for detail it
    // doesn't need beyond this. Matches the frontend's own former VISION_ANALYZE_MAX_DIMENSION,
    // now enforced here instead since analysis is entirely server-driven.
    private static final int VISION_ANALYZE_MAX_DIMENSION = 1600;

    /** Best-effort: falls back to the original bytes unchanged if decoding/re-encoding fails for
     * any reason (corrupt/unsupported format) — analysis should still be attempted on whatever we
     * have rather than failing the whole photo outright over a thumbnail step. */
    private String downscaleForVision(String imageBase64) {
        try {
            byte[] original = Base64.getDecoder().decode(imageBase64);
            java.awt.image.BufferedImage src = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(original));
            if (src == null) return imageBase64;
            int w = src.getWidth(), h = src.getHeight();
            double scale = Math.min(1.0, (double) VISION_ANALYZE_MAX_DIMENSION / Math.max(w, h));
            if (scale >= 1.0) return imageBase64; // already small enough — skip the re-encode

            int targetW = Math.max(1, (int) Math.round(w * scale));
            int targetH = Math.max(1, (int) Math.round(h * scale));
            java.awt.image.BufferedImage scaled = new java.awt.image.BufferedImage(targetW, targetH, java.awt.image.BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = scaled.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(src.getScaledInstance(targetW, targetH, java.awt.Image.SCALE_SMOOTH), 0, 0, null);
            g.dispose();

            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(scaled, "jpg", out);
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (Exception e) {
            log.warn("Downscale-for-vision failed, using original bytes: {}", e.getMessage());
            return imageBase64;
        }
    }

    private ThriftSession findSessionOrThrow(Long sessionId, Long userId) {
        return sessionRepository.findByIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new NotFoundException("Thrift session not found: " + sessionId));
    }

    private ThriftSessionResponse toSessionResponse(ThriftSession s, long sightingCount) {
        return ThriftSessionResponse.builder()
                .id(s.getId())
                .location(s.getLocation())
                .status(s.getStatus())
                .sightingCount(sightingCount)
                .createdAt(s.getCreatedAt())
                .updatedAt(s.getUpdatedAt())
                .build();
    }

    private ThriftSightingResponse toSightingResponse(ThriftSighting s) {
        List<ThriftSightingResponse.Photo> photos = photoRepository.findBySightingId(s.getId()).stream()
                .map(this::toPhoto).toList();
        return toSightingResponse(s, photos);
    }

    private ThriftSightingResponse toSightingResponse(ThriftSighting s, List<ThriftSightingResponse.Photo> photos) {
        return ThriftSightingResponse.builder()
                .id(s.getId())
                .sessionId(s.getSessionId())
                .title(s.getTitle())
                .category(s.getCategory())
                .format(s.getFormat())
                .artistOrAuthor(s.getArtistOrAuthor())
                .publisher(s.getPublisher())
                .releaseYear(s.getReleaseYear())
                .genre(s.getGenre())
                .wishlistMatch(s.getWishlistMatch())
                .ownedStatus(s.getOwnedStatus())
                .itemId(s.getItemId())
                .coverUrl(s.getCoverUrl())
                .confidence(s.getConfidence())
                .photos(photos)
                .sourceMode(s.getSourceMode())
                .timesSeen(s.getTimesSeen())
                .matchScore(s.getMatchScore())
                .lastSeenAt(s.getLastSeenAt())
                .createdAt(s.getCreatedAt())
                .build();
    }

    // --- Raw shelf photos (persisted unconditionally, independent of any AI-vision match) ---

    /** Persists a shelf photo the instant it's taken/uploaded — deliberately separate from
     * analyzeShelf's own storePhoto() call, which only fires when at least one item is matched.
     * This is what lets the trip page's "N photos this trip" carousel survive leaving/re-entering
     * the trip, even for a shot that turned out to match nothing. */
    @Transactional
    public ThriftShelfPhotoResponse saveShelfPhoto(Long sessionId, ThriftShelfPhotoRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);
        String key = storePhoto(req.getImageBase64(), req.getImageMimeType());
        if (key == null) {
            throw new IllegalArgumentException("Could not store photo — check imageBase64/imageMimeType");
        }
        ThriftShelfPhoto photo = shelfPhotoRepository.save(
                ThriftShelfPhoto.builder().sessionId(sessionId).storageKey(key).build());
        return toShelfPhotoResponse(photo);
    }

    @Transactional(readOnly = true)
    public List<ThriftShelfPhotoResponse> listShelfPhotos(Long sessionId, Long userId) {
        findSessionOrThrow(sessionId, userId);
        return shelfPhotoRepository.findBySessionIdOrderByCreatedAtAsc(sessionId).stream()
                .map(this::toShelfPhotoResponse).toList();
    }

    private void markShelfPhotoAnalyzed(Long sessionId, Long shelfPhotoId, int foundCount) {
        shelfPhotoRepository.findByIdAndSessionId(shelfPhotoId, sessionId).ifPresent(p -> {
            p.setAnalyzed(true);
            p.setFoundCount(foundCount);
            shelfPhotoRepository.save(p);
        });
    }

    /**
     * "Analyze remaining photos" — re-runs analysis for one already-persisted, not-yet-analyzed
     * shelf photo, sourcing image bytes from storage instead of a fresh upload (the frontend has
     * no local pixel data for a shot restored after a reload — see LOAD_SHOTS/ThriftCapturePage).
     * Shares scoring/sorting with analyzeShelf via scoreAndSortTouched.
     */
    @Transactional
    public List<ThriftSightingResponse> analyzeStoredShelfPhoto(Long sessionId, Long shelfPhotoId, List<Long> collectionIds, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ThriftShelfPhoto shelfPhoto = shelfPhotoRepository.findByIdAndSessionId(shelfPhotoId, sessionId)
                .orElseThrow(() -> new NotFoundException("Shelf photo not found: " + shelfPhotoId));

        String imageBase64;
        try {
            imageBase64 = Base64.getEncoder().encodeToString(storageService.load(shelfPhoto.getStorageKey()).getInputStream().readAllBytes());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }

        ThriftScanRequest scanReq = new ThriftScanRequest();
        // The STORED photo (imageBase64, used below for photoKey/the sighting's evidence gallery)
        // stays full resolution — only the copy actually sent to the vision model is downscaled.
        // Analysis is now entirely server-driven (see ShelfPhotoProcessingTask), so this is the
        // one place that split has to happen; it used to be done client-side before every shot
        // was persisted server-side unconditionally.
        scanReq.setImageBase64(downscaleForVision(imageBase64));
        scanReq.setImageMimeType("image/jpeg");
        scanReq.setCollectionIds(collectionIds != null ? collectionIds : List.of());
        ThriftScanResponse response = thriftService.scan(scanReq, userId);
        markShelfPhotoAnalyzed(sessionId, shelfPhotoId, response.getItems().size());

        Set<Long> touchedIds = new LinkedHashSet<>();
        if (!response.getItems().isEmpty()) {
            String photoKey = storePhoto(imageBase64, "image/jpeg");
            List<WishlistItem> wishlistItems = loadWishlistItems(collectionIds);
            for (ThriftItem item : response.getItems()) {
                Long sightingId = recordSighting(sessionId, userId, item.getTitle(), item.getCategory(), item.getFormat(),
                        item.getArtistOrAuthor(), null, null, item.getOwnedStatus(), item.getItemId(),
                        item.getConfidence(), photoKey, ThriftSourceMode.SHELF, item.getBbox(), wishlistItems);
                touchedIds.add(sightingId);
            }
        }
        return scoreAndSortTouched(touchedIds, userId);
    }

    /** Shared by analyzeShelf and analyzeStoredShelfPhoto — ranks freshly-touched sightings by
     * collection-relevance (or a flat 1.0 for a confirmed catalogue match) and returns them sorted
     * by matchScore desc. */
    private List<ThriftSightingResponse> scoreAndSortTouched(Set<Long> touchedIds, Long userId) {
        if (touchedIds.isEmpty()) return List.of();
        TasteProfile profile = tasteProfileService.getOrCompute(userId);
        List<ThriftSighting> touched = sightingRepository.findAllById(touchedIds);
        for (ThriftSighting sighting : touched) {
            double score = switch (sighting.getOwnedStatus()) {
                case OWNED, DIFFERENT_VERSION -> 1.0;
                case NOT_OWNED, INTERESTING -> tasteProfileService.score(
                        profile, sighting.getCategory(), sighting.getFormat(), sighting.getPublisher(), sighting.getReleaseYear());
            };
            sighting.setMatchScore(score);
        }
        sightingRepository.saveAll(touched);
        return toSightingResponses(touched).stream()
                .sorted(Comparator.comparing(ThriftSightingResponse::getMatchScore, Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
    }

    @Transactional
    public void deleteShelfPhoto(Long sessionId, Long photoId, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ThriftShelfPhoto photo = shelfPhotoRepository.findByIdAndSessionId(photoId, sessionId)
                .orElseThrow(() -> new NotFoundException("Photo not found: " + photoId));
        storageService.delete(photo.getStorageKey());
        shelfPhotoRepository.delete(photo);
    }

    /** Ownership check for GET /media/{key} on a raw shelf photo — mirrors
     * assertSightingPhotoAccessible below. Unlike ThriftSightingPhoto's storageKey (legitimately
     * shared across several rows when a shelf photo matches multiple items), a ThriftShelfPhoto's
     * storageKey is one row per uploaded file, so a unique lookup is safe here. */
    @Transactional(readOnly = true)
    public void assertShelfPhotoAccessible(String storageKey, Long userId) {
        ThriftShelfPhoto photo = shelfPhotoRepository.findByStorageKey(storageKey)
                .orElseThrow(() -> new NotFoundException("Photo not found"));
        ThriftSession session = sessionRepository.findById(photo.getSessionId())
                .orElseThrow(() -> new NotFoundException("Photo not found"));
        if (!session.getUserId().equals(userId)) {
            throw new ForbiddenException("Photo not found");
        }
    }

    private ThriftShelfPhotoResponse toShelfPhotoResponse(ThriftShelfPhoto p) {
        return ThriftShelfPhotoResponse.builder()
                .id(p.getId())
                .url(storageService.publicUrl(p.getStorageKey()))
                .analyzed(p.getAnalyzed())
                .foundCount(p.getFoundCount())
                .failed(!p.getAnalyzed() && p.getAnalyzeAttempts() >= ThriftShelfPhoto.MAX_ANALYZE_ATTEMPTS)
                .createdAt(p.getCreatedAt())
                .build();
    }

    /** Records a failed background-analyze attempt — separate, small transaction from
     * analyzeStoredShelfPhoto itself, called from ShelfPhotoProcessingTask's catch block: if the
     * scan failed, that method's own @Transactional already rolled back, so this increment has to
     * happen as its own independent write to actually stick. */
    @Transactional
    public void incrementShelfPhotoAttempts(Long shelfPhotoId) {
        shelfPhotoRepository.findById(shelfPhotoId).ifPresent(p -> {
            p.setAnalyzeAttempts(p.getAnalyzeAttempts() + 1);
            shelfPhotoRepository.save(p);
        });
    }

    /** Resets a shelf photo back to unanalyzed so ShelfPhotoProcessingTask picks it back up on its
     * next tick — used both for the frontend's "failed" badge retry affordance and for a plain
     * reprocess of an already-successful photo (e.g. a detection made under an older, buggier
     * build). Re-analysis records fresh sighting/detection evidence via recordSighting's existing
     * merge-by-title logic rather than replacing anything in place — see analyzeStoredShelfPhoto. */
    @Transactional
    public void retryShelfPhoto(Long sessionId, Long shelfPhotoId, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ThriftShelfPhoto photo = shelfPhotoRepository.findByIdAndSessionId(shelfPhotoId, sessionId)
                .orElseThrow(() -> new NotFoundException("Photo not found: " + shelfPhotoId));
        photo.setAnalyzed(false);
        photo.setAnalyzeAttempts(0);
        shelfPhotoRepository.save(photo);
    }

    /** Bulk version of retryShelfPhoto — reprocesses every shelf photo in a session, e.g. after a
     * detection-quality fix ships and existing bounding boxes from an older run look wrong. Unlike
     * a single-photo retry (which merges back into whatever's already there via recordSighting's
     * normal by-title dedup), this drops every shelf-mode sighting first and starts clean — a
     * single dense photo can plausibly detect 100+ items, and a vision model's per-call output
     * isn't perfectly stable across repeated calls, so leaving old results in place while merging
     * in new ones let the same shelf's sightings grow essentially without bound across repeated
     * reprocesses (confirmed live: one 2-photo session reached 672 distinct titles after a handful
     * of reprocess passes). Held-item-mode sightings are untouched — this button only concerns the
     * shelf photos it sits next to. */
    @Transactional
    public void reprocessAllShelfPhotos(Long sessionId, Long userId) {
        findSessionOrThrow(sessionId, userId);
        List<ThriftSighting> staleSightings = sightingRepository.findBySessionIdAndSourceMode(sessionId, ThriftSourceMode.SHELF);
        List<Long> staleSightingIds = staleSightings.stream().map(ThriftSighting::getId).toList();
        photoRepository.findBySightingIdIn(staleSightingIds).forEach(p -> storageService.delete(p.getStorageKey()));
        sightingRepository.deleteAll(staleSightings); // cascades ThriftSightingPhoto rows via their own FK

        List<ThriftShelfPhoto> photos = shelfPhotoRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
        for (ThriftShelfPhoto photo : photos) {
            photo.setAnalyzed(false);
            photo.setAnalyzeAttempts(0);
        }
        shelfPhotoRepository.saveAll(photos);
    }

    /** A shelf photo whose owning session no longer exists (see ShelfPhotoProcessingTask) —
     * marked done with nothing found so background processing stops picking it up forever. */
    @Transactional
    public void markShelfPhotoOrphaned(Long shelfPhotoId) {
        shelfPhotoRepository.findById(shelfPhotoId).ifPresent(p -> {
            p.setAnalyzed(true);
            p.setFoundCount(0);
            shelfPhotoRepository.save(p);
        });
    }

    // --- Sighting photo gallery + re-extraction ---

    /** Appends photos to an existing sighting's gallery — for filling in more evidence during
     * at-home trip review, never part of the in-store capture loop itself. */
    @Transactional
    public ThriftSightingResponse addSightingPhotos(Long sessionId, Long sightingId, List<ThriftSightingPhotoInput> photos, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ThriftSighting sighting = findSightingOrThrow(sessionId, sightingId);
        photos.forEach(p -> {
            byte[] bytes = Base64.getDecoder().decode(p.getImageBase64());
            String key = storageService.store(bytes, visualScanService.parseMime(p.getImageMimeType()).toString());
            photoRepository.save(ThriftSightingPhoto.builder().sightingId(sighting.getId()).storageKey(key).build());
        });
        return toSightingResponse(sighting);
    }

    @Transactional
    public ThriftSightingResponse deleteSightingPhoto(Long sessionId, Long sightingId, Long photoId, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ThriftSighting sighting = findSightingOrThrow(sessionId, sightingId);
        ThriftSightingPhoto photo = photoRepository.findById(photoId)
                .filter(p -> p.getSightingId().equals(sightingId))
                .orElseThrow(() -> new NotFoundException("Photo not found: " + photoId));
        storageService.delete(photo.getStorageKey());
        photoRepository.delete(photo);
        return toSightingResponse(sighting);
    }

    /** Re-runs AI vision against everything currently in the sighting's gallery — read-only,
     * returns a suggestion the caller applies via updateSighting, same pattern as
     * ItemService.reextract/ScanSessionService.reextractDraft. Meant for at-home review with more
     * time to look things over, not the fast in-store capture loop. */
    @Transactional(readOnly = true)
    public ExtractResponse reextractSighting(Long sessionId, Long sightingId, String hint, Long userId) {
        findSessionOrThrow(sessionId, userId);
        List<ThriftSightingPhoto> photos = photoRepository.findBySightingId(sightingId);
        if (photos.isEmpty()) {
            return ExtractResponse.builder().visionAvailable(false).notes("No photos to analyse yet — add some first.").build();
        }
        ExtractRequest req = new ExtractRequest();
        req.setImagesBase64(photos.stream().map(this::loadPhotoAsBase64).toList());
        req.setHint(hint);
        return visualScanService.extract(req);
    }

    /** Applies a manual correction or an accepted reextract() suggestion — only non-null fields
     * are written, never overwrites ownedStatus/itemId (that's cross-reference logic's job, not
     * something a human/vision-suggestion edit should override directly). */
    @Transactional
    public ThriftSightingResponse updateSighting(Long sessionId, Long sightingId, ThriftSightingUpdateRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ThriftSighting sighting = findSightingOrThrow(sessionId, sightingId);
        if (req.getTitle() != null) {
            sighting.setTitle(req.getTitle());
            sighting.setNormalizedTitle(thriftService.normalizeTitle(req.getTitle()));
        }
        if (req.getCategory() != null) sighting.setCategory(req.getCategory());
        if (req.getFormat() != null) sighting.setFormat(req.getFormat());
        if (req.getArtistOrAuthor() != null) sighting.setArtistOrAuthor(req.getArtistOrAuthor());
        if (req.getPublisher() != null) sighting.setPublisher(req.getPublisher());
        if (req.getReleaseYear() != null) sighting.setReleaseYear(req.getReleaseYear());
        sightingRepository.save(sighting);
        return toSightingResponse(sighting);
    }

    /** Ownership check for GET /media/{key} on a thrift sighting photo — mirrors
     * ScanSessionService.assertPhotoAccessible. Sighting photos are user-owned (unlike item
     * photos, which are shared catalogue data), so they stay behind this check rather than the
     * shared-access path MediaController gives item photos. */
    @Transactional(readOnly = true)
    public void assertSightingPhotoAccessible(String storageKey, Long userId) {
        ThriftSightingPhoto photo = photoRepository.findFirstByStorageKey(storageKey)
                .orElseThrow(() -> new NotFoundException("Photo not found"));
        ThriftSighting sighting = sightingRepository.findById(photo.getSightingId())
                .orElseThrow(() -> new NotFoundException("Photo not found"));
        if (!sighting.getUserId().equals(userId)) {
            throw new ForbiddenException("Photo not found");
        }
    }

    private String loadPhotoAsBase64(ThriftSightingPhoto photo) {
        try {
            org.springframework.core.io.Resource resource = storageService.load(photo.getStorageKey());
            return Base64.getEncoder().encodeToString(resource.getInputStream().readAllBytes());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private ThriftSighting findSightingOrThrow(Long sessionId, Long sightingId) {
        return sightingRepository.findById(sightingId)
                .filter(s -> s.getSessionId().equals(sessionId))
                .orElseThrow(() -> new NotFoundException("Sighting not found: " + sightingId));
    }
}
