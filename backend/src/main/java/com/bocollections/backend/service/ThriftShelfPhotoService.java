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
 * Raw shelf photos: persistence, stored-photo analysis, retry/reprocess and media access checks.
 * Split out of ThriftSessionService; @Transactional annotations are unchanged and now apply via
 * this bean's own proxy.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ThriftShelfPhotoService {

    private final ThriftSessionRepository sessionRepository;
    private final ThriftSightingRepository sightingRepository;
    private final ThriftSightingPhotoRepository photoRepository;
    private final ThriftShelfPhotoRepository shelfPhotoRepository;
    private final ThriftService thriftService;
    private final StorageService storageService;
    private final ThriftSightingRecorder recorder;
    private final ThriftSightingViews views;

    private ThriftSession findSessionOrThrow(Long sessionId, Long userId) {
        return sessionRepository.findByIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new NotFoundException("Thrift session not found: " + sessionId));
    }

    // --- Raw shelf photos (persisted unconditionally, independent of any AI-vision match) ---

    /** Persists a shelf photo the instant it's taken/uploaded — deliberately separate from
     * analyzeShelf's own recorder.storePhoto() call, which only fires when at least one item is matched.
     * This is what lets the trip page's "N photos this trip" carousel survive leaving/re-entering
     * the trip, even for a shot that turned out to match nothing. */
    @Transactional
    public ThriftShelfPhotoResponse saveShelfPhoto(Long sessionId, ThriftShelfPhotoRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);
        String key = recorder.storePhoto(req.getImageBase64(), req.getImageMimeType());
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

    public void markShelfPhotoAnalyzed(Long sessionId, Long shelfPhotoId, int foundCount) {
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
        // Full resolution, unmodified — Claude reads small spine text far more reliably at full
        // detail than a downscaled copy.
        scanReq.setImageBase64(imageBase64);
        scanReq.setImageMimeType("image/jpeg");
        scanReq.setCollectionIds(collectionIds != null ? collectionIds : List.of());
        ThriftScanResponse response = thriftService.scan(scanReq, userId);
        markShelfPhotoAnalyzed(sessionId, shelfPhotoId, response.getItems().size());

        Set<Long> touchedIds = new LinkedHashSet<>();
        if (!response.getItems().isEmpty()) {
            String photoKey = recorder.storePhoto(imageBase64, "image/jpeg");
            List<WishlistItem> wishlistItems = recorder.loadWishlistItems(collectionIds);
            for (ThriftItem item : response.getItems()) {
                Long sightingId = recorder.recordSighting(sessionId, userId, item.getTitle(), item.getCategory(), item.getFormat(),
                        item.getArtistOrAuthor(), null, null, item.getOwnedStatus(), item.getItemId(),
                        item.getConfidence(), photoKey, ThriftSourceMode.SHELF, item.getBbox(), wishlistItems);
                touchedIds.add(sightingId);
            }
        }
        return views.scoreAndSortTouched(touchedIds, userId);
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
}
