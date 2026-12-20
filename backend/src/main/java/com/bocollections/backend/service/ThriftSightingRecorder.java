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
 * Records thrift sightings (insert-or-merge by session + normalized title), title enrichment and
 * wishlist matching. Deliberately not @Transactional: it joins the caller's transaction, exactly as
 * the former private methods did; tryInsert opens its own REQUIRES_NEW via TransactionTemplate.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ThriftSightingRecorder {

    private final ThriftSightingRepository sightingRepository;
    private final ThriftSightingPhotoRepository photoRepository;
    private final ThriftService thriftService;
    private final PlatformTransactionManager transactionManager;
    private final MetadataLookupService metadataLookupService;
    private final ObjectMapper objectMapper;
    private final StorageService storageService;
    private final WishlistItemRepository wishlistItemRepository;

    /**
     * On a same-session title collision, updates the existing row instead of inserting a
     * duplicate — the newest classification wins (e.g. a later barcode-confirmed OWNED should
     * overwrite an earlier fuzzy-matched NOT_OWNED for the same title this trip, not be silently
     * discarded in favor of just bumping a counter).
     */
    public Long recordSighting(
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
    public List<WishlistItem> loadWishlistItems(List<Long> collectionIds) {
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

    public String storePhoto(String imageBase64, String imageMimeType) {
        try {
            byte[] bytes = Base64.getDecoder().decode(imageBase64);
            return storageService.store(bytes, imageMimeType != null ? imageMimeType : "image/jpeg");
        } catch (Exception e) {
            log.warn("Failed to store thrift photo: {}", e.getMessage());
            return null;
        }
    }
}
