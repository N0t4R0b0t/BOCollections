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
    private final StorageService storageService;
    private final ThriftSightingRecorder recorder;
    private final ThriftSightingViews views;
    private final ThriftShelfPhotoService shelfPhotoService;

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
        return views.toSightingResponses(sightingRepository.findBySessionIdOrderByCreatedAtDesc(sessionId));
    }

    @Transactional(readOnly = true)
    public List<ThriftSightingResponse> searchSightings(Long userId, String q) {
        return views.toSightingResponses(sightingRepository.search(userId, q));
    }


    @Transactional
    public ThriftScanResponse runShelfScan(Long sessionId, ThriftScanRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ThriftScanResponse response = thriftService.scan(req, userId);

        // Only store the shelf photo if something was actually identified — otherwise a
        // blurry/empty-shelf scan uploads a photo that no sighting ever references, and it's
        // never reachable by discardSession()'s cleanup (which only walks photos via sightings).
        if (!response.getItems().isEmpty()) {
            String photoKey = recorder.storePhoto(req.getImageBase64(), req.getImageMimeType());
            List<WishlistItem> wishlistItems = recorder.loadWishlistItems(req.getCollectionIds());
            for (ThriftItem item : response.getItems()) {
                recorder.recordSighting(sessionId, userId, item.getTitle(), item.getCategory(), item.getFormat(),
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
                shelfPhotoService.markShelfPhotoAnalyzed(sessionId, photo.getShelfPhotoId(), response.getItems().size());
            }
            if (response.getItems().isEmpty()) continue;

            String photoKey = recorder.storePhoto(photo.getImageBase64(), photo.getImageMimeType());
            List<WishlistItem> wishlistItems = recorder.loadWishlistItems(req.getCollectionIds());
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
    public ThriftClassifyResponse classifyHeldItem(Long sessionId, ThriftClassifyRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ThriftService.ClassificationResult result = thriftService.classifyItem(
                req.getTitle(), req.getCategory(), req.getFormat(), req.getPublisher(), req.getReleaseYear(),
                req.getExistingItemId(), req.getOwnedInCollections(), req.getCollectionIds(), userId);

        String photoKey = req.getImageBase64() != null ? recorder.storePhoto(req.getImageBase64(), req.getImageMimeType()) : null;

        recorder.recordSighting(sessionId, userId, req.getTitle(), req.getCategory(), req.getFormat(),
                null, req.getPublisher(), req.getReleaseYear(), result.ownedStatus(), result.itemId(),
                req.getConfidence(), photoKey, ThriftSourceMode.HELD_ITEM, null, recorder.loadWishlistItems(req.getCollectionIds()));

        return ThriftClassifyResponse.builder().ownedStatus(result.ownedStatus()).itemId(result.itemId()).build();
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

    // --- Raw shelf photos: delegated to ThriftShelfPhotoService (same signatures for callers) ---

    public ThriftShelfPhotoResponse saveShelfPhoto(Long sessionId, ThriftShelfPhotoRequest req, Long userId) {
        return shelfPhotoService.saveShelfPhoto(sessionId, req, userId);
    }

    public List<ThriftShelfPhotoResponse> listShelfPhotos(Long sessionId, Long userId) {
        return shelfPhotoService.listShelfPhotos(sessionId, userId);
    }

    public List<ThriftSightingResponse> analyzeStoredShelfPhoto(Long sessionId, Long shelfPhotoId, List<Long> collectionIds, Long userId) {
        return shelfPhotoService.analyzeStoredShelfPhoto(sessionId, shelfPhotoId, collectionIds, userId);
    }

    public void deleteShelfPhoto(Long sessionId, Long photoId, Long userId) {
        shelfPhotoService.deleteShelfPhoto(sessionId, photoId, userId);
    }

    public void assertShelfPhotoAccessible(String storageKey, Long userId) {
        shelfPhotoService.assertShelfPhotoAccessible(storageKey, userId);
    }

    public void incrementShelfPhotoAttempts(Long shelfPhotoId) {
        shelfPhotoService.incrementShelfPhotoAttempts(shelfPhotoId);
    }

    public void retryShelfPhoto(Long sessionId, Long shelfPhotoId, Long userId) {
        shelfPhotoService.retryShelfPhoto(sessionId, shelfPhotoId, userId);
    }

    public void reprocessAllShelfPhotos(Long sessionId, Long userId) {
        shelfPhotoService.reprocessAllShelfPhotos(sessionId, userId);
    }

    public void markShelfPhotoOrphaned(Long shelfPhotoId) {
        shelfPhotoService.markShelfPhotoOrphaned(shelfPhotoId);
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
        return views.toSightingResponse(sighting);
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
        return views.toSightingResponse(sighting);
    }

    /** Re-runs AI vision against everything currently in the sighting's gallery — read-only,
     * returns a suggestion the caller applies via updateSighting, same pattern as
     * ItemService.reextract/ScanSessionService.reextractDraft. Meant for at-home review with more
     * time to look things over, not the fast in-store capture loop. */
    @Transactional(readOnly = true)
    public ExtractResponse reextractSighting(Long sessionId, Long sightingId, String hint, Long userId) {
        findSessionOrThrow(sessionId, userId);
        findSightingOrThrow(sessionId, sightingId);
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
        return views.toSightingResponse(sighting);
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

