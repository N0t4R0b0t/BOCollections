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
 * Scan draft photo gallery operations (delete, angle, reorder, add, re-extract, media access
 * check). Split out of ScanSessionService; @Transactional annotations unchanged.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ScanDraftPhotoService {

    private final ScanSessionRepository sessionRepository;
    private final ScanDraftRepository draftRepository;
    private final ScanDraftPhotoRepository photoRepository;
    private final StorageService storageService;
    private final VisualScanService visualScanService;
    private final ScanDraftMapper mapper;
    private final ScanDraftImageFetcher imageFetcher;

    private ScanSession findSessionOrThrow(Long sessionId, Long userId) {
        return sessionRepository.findByIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new NotFoundException("Scan session not found: " + sessionId));
    }

    private ScanDraft findDraftOrThrow(Long sessionId, Long draftId) {
        return draftRepository.findByIdAndSessionId(draftId, sessionId)
                .orElseThrow(() -> new NotFoundException("Draft not found: " + draftId));
    }


    /** Lets a reviewer drop a specific photo (e.g. a blurry shot, or a fetched reference image
     * they don't want) without discarding the whole draft. */
    @Transactional
    public ScanDraftResponse deletePhoto(Long sessionId, Long draftId, Long photoId, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ScanDraft draft = findDraftOrThrow(sessionId, draftId);
        ScanDraftPhoto photo = photoRepository.findById(photoId)
                .filter(p -> p.getDraftId().equals(draftId))
                .orElseThrow(() -> new NotFoundException("Photo not found: " + photoId));

        storageService.delete(photo.getStorageKey());
        photoRepository.delete(photo);

        return mapper.toDraftResponse(draft, photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(draftId), userId);
    }

    @Transactional
    public ScanDraftResponse updatePhotoAngle(Long sessionId, Long draftId, Long photoId, String angle, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ScanDraft draft = findDraftOrThrow(sessionId, draftId);
        ScanDraftPhoto photo = photoRepository.findById(photoId)
                .filter(p -> p.getDraftId().equals(draftId))
                .orElseThrow(() -> new NotFoundException("Photo not found: " + photoId));

        photo.setAngle(angle);
        photoRepository.save(photo);

        return mapper.toDraftResponse(draft, photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(draftId), userId);
    }

    @Transactional
    public ScanDraftResponse reorderPhotos(Long sessionId, Long draftId, List<Long> photoIds, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ScanDraft draft = findDraftOrThrow(sessionId, draftId);
        List<ScanDraftPhoto> photos = photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(draftId);
        Map<Long, ScanDraftPhoto> remaining = photos.stream().collect(java.util.stream.Collectors.toMap(ScanDraftPhoto::getId, java.util.function.Function.identity()));

        int order = 0;
        for (Long id : photoIds) {
            ScanDraftPhoto p = remaining.remove(id);
            if (p != null) {
                p.setSortOrder(order++);
                photoRepository.save(p);
            }
        }
        for (ScanDraftPhoto p : photos) {
            if (remaining.containsKey(p.getId())) {
                p.setSortOrder(order++);
                photoRepository.save(p);
            }
        }
        return mapper.toDraftResponse(draft, photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(draftId), userId);
    }

    /** Appends more photos to a draft still under review — e.g. the barcode/vision match looked
     * confident enough on the first shot, but the reviewer wants a disc/spine close-up before
     * approving. Same storage path createDraft already uses for its own photos. */
    @Transactional
    public ScanDraftResponse addPhotos(Long sessionId, Long draftId, List<ScanDraftPhotoRequest> photos, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ScanDraft draft = findDraftOrThrow(sessionId, draftId);
        int[] nextOrder = { photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(draftId).stream()
                .mapToInt(ScanDraftPhoto::getSortOrder).max().orElse(-1) + 1 };
        photos.forEach(p -> {
            byte[] bytes = Base64.getDecoder().decode(p.getImageBase64());
            String key = storageService.store(bytes, imageFetcher.safeMimeType(p.getImageMimeType()));
            photoRepository.save(ScanDraftPhoto.builder().draftId(draft.getId()).storageKey(key).angle(p.getAngle()).sortOrder(nextOrder[0]++).build());
        });
        return mapper.toDraftResponse(draft, photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(draftId), userId);
    }

    /** Re-runs AI vision against everything currently attached to the draft (excluding REFERENCE
     * angle entries — fetched stock/online images, not the reviewer's own copy, so they'd muddy
     * edition-specific details vision might otherwise pick up). Read-only: returns suggestions for
     * the caller to apply via updateDraft, the same review-before-apply shape the capture flow's
     * own live merge preview already uses. */
    @Transactional(readOnly = true)
    public ExtractResponse reextractDraft(Long sessionId, Long draftId, String hint, Long userId) {
        findSessionOrThrow(sessionId, userId);
        findDraftOrThrow(sessionId, draftId);
        List<ScanDraftPhoto> photos = photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(draftId).stream()
                .filter(p -> !"REFERENCE".equals(p.getAngle()))
                .toList();
        if (photos.isEmpty()) {
            return ExtractResponse.builder().visionAvailable(false).notes("No photos to analyse yet — add some first.").build();
        }
        ExtractRequest req = new ExtractRequest();
        req.setImagesBase64(photos.stream().map(this::loadPhotoAsBase64).toList());
        req.setHint(hint);
        return visualScanService.extract(req);
    }

    private String loadPhotoAsBase64(ScanDraftPhoto photo) {
        try {
            org.springframework.core.io.Resource resource = storageService.load(photo.getStorageKey());
            return Base64.getEncoder().encodeToString(resource.getInputStream().readAllBytes());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * Ownership check for GET /media/{key} — a photo may only be served back to the user who
     * owns the session it was captured in, not any authenticated user who obtains the key.
     */
    @Transactional(readOnly = true)
    public void assertPhotoAccessible(String storageKey, Long userId) {
        ScanDraftPhoto photo = photoRepository.findByStorageKey(storageKey)
                .orElseThrow(() -> new NotFoundException("Photo not found"));
        ScanDraft draft = draftRepository.findById(photo.getDraftId())
                .orElseThrow(() -> new NotFoundException("Photo not found"));
        ScanSession session = sessionRepository.findById(draft.getSessionId())
                .orElseThrow(() -> new NotFoundException("Photo not found"));
        if (!session.getUserId().equals(userId)) {
            throw new ForbiddenException("Photo not found");
        }
    }
}
