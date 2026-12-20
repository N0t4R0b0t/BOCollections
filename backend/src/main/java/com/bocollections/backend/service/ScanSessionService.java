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
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class ScanSessionService {

    private final ScanSessionRepository sessionRepository;
    private final ScanDraftRepository draftRepository;
    private final ScanDraftPhotoRepository photoRepository;
    private final ItemPhotoRepository itemPhotoRepository;
    private final CollectionRepository collectionRepository;
    private final ItemService itemService;
    private final CollectionService collectionService;
    private final StorageService storageService;
    private final MetadataLookupService metadataLookupService;
    private final PlatformTransactionManager transactionManager;
    private final ScanDraftMapper mapper;
    private final ScanDraftImageFetcher imageFetcher;
    private final ScanDraftPhotoService photoService;

    // --- Sessions ---

    @Transactional
    public ScanSessionResponse createSession(ScanSessionRequest req, Long userId) {
        // Collections are shared household-wide (see CollectionService's class doc) — any
        // authenticated user can start a scan session against any collection.
        Collection collection = collectionRepository.findById(req.getCollectionId())
                .orElseThrow(() -> new ForbiddenException("Collection not found"));

        ScanSession session = ScanSession.builder()
                .userId(userId)
                .collectionId(collection.getId())
                .build();
        session = sessionRepository.save(session);
        return mapper.toSessionResponse(session, collection, 0);
    }

    @Transactional(readOnly = true)
    public List<ScanSessionResponse> listSessions(Long userId) {
        List<ScanSession> sessions = sessionRepository.findByUserIdOrderByUpdatedAtDesc(userId);
        if (sessions.isEmpty()) return List.of();

        Set<Long> sessionIds = sessions.stream().map(ScanSession::getId).collect(Collectors.toSet());
        Map<Long, Long> countMap = draftRepository.countsBySessionIds(sessionIds).stream()
                .collect(Collectors.toMap(ScanDraftCountProjection::getSessionId, ScanDraftCountProjection::getCount));

        Set<Long> collectionIds = sessions.stream().map(ScanSession::getCollectionId).collect(Collectors.toSet());
        Map<Long, Collection> collectionMap = collectionRepository.findAllById(collectionIds).stream()
                .collect(Collectors.toMap(Collection::getId, Function.identity()));

        return sessions.stream()
                .map(s -> mapper.toSessionResponse(s, collectionMap.get(s.getCollectionId()), countMap.getOrDefault(s.getId(), 0L)))
                .toList();
    }

    @Transactional(readOnly = true)
    public ScanSessionResponse getSession(Long sessionId, Long userId) {
        ScanSession session = findSessionOrThrow(sessionId, userId);
        Collection collection = collectionRepository.findById(session.getCollectionId()).orElse(null);
        long count = draftRepository.countsBySessionIds(Set.of(sessionId)).stream()
                .findFirst().map(ScanDraftCountProjection::getCount).orElse(0L);
        return mapper.toSessionResponse(session, collection, count);
    }

    @Transactional
    public ScanSessionResponse updateSessionStatus(Long sessionId, ScanSessionStatusRequest req, Long userId) {
        ScanSession session = findSessionOrThrow(sessionId, userId);
        session.setStatus(req.getStatus());
        sessionRepository.save(session);
        return getSession(sessionId, userId);
    }

    @Transactional
    public void discardSession(Long sessionId, Long userId) {
        ScanSession session = findSessionOrThrow(sessionId, userId);
        List<ScanDraft> drafts = draftRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
        // Approved drafts' photos were copied onto their item's own gallery (see
        // copyDraftPhotosToItem) and their coverUrl may still reference this storage key —
        // deleting them here would silently break already-approved items' images.
        List<Long> unreviewedDraftIds = drafts.stream()
                .filter(d -> d.getStatus() != ScanDraftStatus.APPROVED)
                .map(ScanDraft::getId)
                .toList();
        List<ScanDraftPhoto> photos = photoRepository.findByDraftIdInOrderBySortOrderAscIdAsc(unreviewedDraftIds);
        photos.forEach(p -> storageService.delete(p.getStorageKey()));
        sessionRepository.delete(session); // cascades drafts + photos rows
    }

    // --- Drafts ---

    @Transactional(readOnly = true)
    public List<ScanDraftResponse> listDrafts(Long sessionId, Long userId) {
        findSessionOrThrow(sessionId, userId);
        List<ScanDraft> drafts = draftRepository.findBySessionIdOrderByCreatedAtAsc(sessionId);
        if (drafts.isEmpty()) return List.of();

        Map<Long, List<ScanDraftPhoto>> photosByDraft = photoRepository
                .findByDraftIdInOrderBySortOrderAscIdAsc(drafts.stream().map(ScanDraft::getId).toList()).stream()
                .collect(Collectors.groupingBy(ScanDraftPhoto::getDraftId));

        return drafts.stream().map(d -> mapper.toDraftResponse(d, photosByDraft.getOrDefault(d.getId(), List.of()), userId)).toList();
    }

    /**
     * Not itself @Transactional — the best-effort title-search fallback below is a blocking
     * external HTTP call, and it must complete before any DB transaction opens, not inside one
     * (a slow/unreachable source would otherwise hold a pooled connection for the whole
     * round-trip). Only the actual persistence, in the TransactionTemplate block, is transactional.
     */
    public ScanDraftResponse createDraft(Long sessionId, ScanDraftRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);

        ScanDraft draft = ScanDraft.builder()
                .sessionId(sessionId)
                .matchKind(req.getMatchKind())
                .existingItemId(req.getExistingItemId())
                .barcode(req.getBarcode())
                .category(req.getCategory())
                .format(req.getFormat())
                .title(req.getTitle())
                .subtitle(req.getSubtitle())
                .description(req.getDescription())
                .coverUrl(req.getCoverUrl())
                .releaseYear(req.getReleaseYear())
                .publisher(req.getPublisher())
                .metadata(req.getMetadata())
                .confidence(req.getConfidence())
                .externalSource(req.getExternalSource())
                .build();

        if (req.getMatchKind() == MatchKind.ALREADY_OWNED) {
            draft.setStatus(ScanDraftStatus.SKIPPED);
        }

        // Same-session duplicate flag — never blocks, just surfaces (collector may own two copies).
        if (draft.getBarcode() != null) {
            draftRepository.findFirstBySessionIdAndBarcodeOrderByCreatedAtAsc(sessionId, draft.getBarcode())
                    .ifPresent(existing -> draft.setDuplicateOfDraftId(existing.getId()));
        }

        // No cover recovered — either there was no barcode at all, or there was one but the
        // barcode waterfall (UPCitemdb's free-tier rate limit is the usual culprit for VIDEO)
        // came up empty. Vision's own read of the title is still worth a direct TMDB/OpenLibrary/
        // Discogs title search in either case — previously this only ran when draft.getBarcode()
        // was null, so a scanned-but-unresolved barcode silently gave up on imagery entirely even
        // though the title was sitting right there on the draft.
        if ((draft.getCoverUrl() == null || draft.getCoverUrl().isBlank())
                && draft.getTitle() != null && !draft.getTitle().isBlank()) {
            metadataLookupService.lookupByTitle(draft.getTitle(), draft.getCategory()).ifPresent(found -> {
                draft.setCoverUrl(found.getCoverUrl());
                if (draft.getPublisher() == null) draft.setPublisher(found.getPublisher());
                if (draft.getReleaseYear() == null) draft.setReleaseYear(found.getReleaseYear());
                // Merges in TMDB's posterOptions / UPCitemdb's physicalPhotos so
                // downloadAlternateImages below still has candidates — a plain overwrite would
                // recover a cover but wipe out whatever vision already read off the box (discCount,
                // cast, etc., set on draft.metadata at creation time above).
                draft.setMetadata(imageFetcher.mergeMetadata(draft.getMetadata(), found.getMetadata()));
            });
        }

        // A matched online cover (from the barcode/vision lookup) is worth keeping alongside the
        // user's own shots, not just as the `coverUrl` field — so it shows up in the same photo
        // gallery on review, and survives even if the item is later re-matched to a different
        // cover. Only fetched when the capture flow didn't already supply its own REFERENCE shot
        // (e.g. a merge that already carried one over). Downloaded outside the transaction below,
        // same reasoning as the title-search fallback above: a slow/unreachable CDN shouldn't hold
        // a pooled DB connection hostage.
        boolean hasReferencePhoto = req.getPhotos() != null
                && req.getPhotos().stream().anyMatch(p -> "REFERENCE".equals(p.getAngle()));
        ScanDraftImageFetcher.DownloadedImage referenceImage = (!hasReferencePhoto && draft.getCoverUrl() != null && !draft.getCoverUrl().isBlank())
                ? imageFetcher.downloadImage(draft.getCoverUrl()).orElse(null)
                : null;

        // TMDB (see TmdbService.fetchExtraMetadata) can supply alternate poster options beyond the
        // default one already fetched above, and UPCitemdb (see MetadataLookupService.withPhysicalPhotos)
        // can supply real photos of this specific physical product — front/back/disc, not just
        // promotional art. Pull both in so the review screen has real cover variety instead of
        // whatever TMDB happened to pick as default. Content-hash deduped against the primary
        // reference and each other, since retailer listings frequently repeat the exact same photo.
        // Same "outside the transaction" reasoning as above.
        List<ScanDraftImageFetcher.DownloadedImage> alternateImages = hasReferencePhoto
                ? List.of()
                : imageFetcher.downloadAlternateImages(draft.getMetadata(), draft.getCoverUrl(), referenceImage, 4);

        return new TransactionTemplate(transactionManager).execute(status -> {
            ScanDraft saved = draftRepository.save(draft);

            List<ScanDraftPhoto> photos = new ArrayList<>();
            // A fresh draft, so a plain running counter (not a max-lookup) is enough — captured
            // photos first, then reference/alternate images after, matching creation order.
            int[] order = { 0 };
            if (req.getPhotos() != null && !req.getPhotos().isEmpty()) {
                req.getPhotos().forEach(p -> {
                    byte[] bytes = Base64.getDecoder().decode(p.getImageBase64());
                    String key = storageService.store(bytes, imageFetcher.safeMimeType(p.getImageMimeType()));
                    photos.add(photoRepository.save(ScanDraftPhoto.builder()
                            .draftId(saved.getId())
                            .storageKey(key)
                            .angle(p.getAngle())
                            .sortOrder(order[0]++)
                            .build()));
                });
            }
            if (referenceImage != null) {
                String key = storageService.store(referenceImage.bytes(), referenceImage.contentType());
                photos.add(photoRepository.save(ScanDraftPhoto.builder()
                        .draftId(saved.getId())
                        .storageKey(key)
                        .angle("REFERENCE")
                        .sortOrder(order[0]++)
                        .build()));
            }
            for (ScanDraftImageFetcher.DownloadedImage image : alternateImages) {
                String key = storageService.store(image.bytes(), image.contentType());
                photos.add(photoRepository.save(ScanDraftPhoto.builder()
                        .draftId(saved.getId())
                        .storageKey(key)
                        .angle("REFERENCE")
                        .sortOrder(order[0]++)
                        .build()));
            }

            // A manually-captured FRONT shot is a real photo of the collector's actual copy —
            // prefer it as the default cover over whatever was grabbed online. The online image
            // stays in the gallery above either way, so the user can still pick it as cover manually.
            photos.stream()
                    .filter(p -> "FRONT".equals(p.getAngle()))
                    .findFirst()
                    .ifPresent(front -> saved.setCoverUrl(storageService.publicUrl(front.getStorageKey())));

            return mapper.toDraftResponse(saved, photos, userId);
        });
    }


    @Transactional
    public ScanDraftResponse updateDraft(Long sessionId, Long draftId, ScanDraftUpdateRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ScanDraft draft = findDraftOrThrow(sessionId, draftId);

        // Partial update — the review UI only ever sends the handful of fields it actually lets
        // the user edit; a full overwrite would null out everything else (cover art, barcode, etc.)
        if (req.getBarcode() != null) draft.setBarcode(req.getBarcode());
        if (req.getCategory() != null) draft.setCategory(req.getCategory());
        if (req.getFormat() != null) draft.setFormat(req.getFormat());
        if (req.getTitle() != null) draft.setTitle(req.getTitle());
        if (req.getSubtitle() != null) draft.setSubtitle(req.getSubtitle());
        if (req.getDescription() != null) draft.setDescription(req.getDescription());
        if (req.getCoverUrl() != null) draft.setCoverUrl(req.getCoverUrl());
        if (req.getReleaseYear() != null) draft.setReleaseYear(req.getReleaseYear());
        if (req.getPublisher() != null) draft.setPublisher(req.getPublisher());
        if (req.getMetadata() != null) draft.setMetadata(req.getMetadata());
        if (req.getExternalSource() != null) draft.setExternalSource(req.getExternalSource());
        draft = draftRepository.save(draft);

        return mapper.toDraftResponse(draft, photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(draftId), userId);
    }

    @Transactional
    public CollectionEntryResponse approveDraft(Long sessionId, Long draftId, Long userId) {
        ScanSession session = findSessionOrThrow(sessionId, userId);
        ScanDraft draft = findDraftOrThrow(sessionId, draftId);

        Long itemId = draft.getExistingItemId();
        if (itemId == null) {
            ItemRequest itemReq = new ItemRequest();
            itemReq.setBarcode(draft.getBarcode());
            itemReq.setCategory(draft.getCategory() != null ? draft.getCategory() : MediaCategory.OTHER);
            itemReq.setFormat(draft.getFormat() != null ? draft.getFormat() : "Other");
            itemReq.setTitle(draft.getTitle());
            itemReq.setSubtitle(draft.getSubtitle());
            itemReq.setDescription(draft.getDescription());
            itemReq.setCoverUrl(draft.getCoverUrl());
            itemReq.setReleaseYear(draft.getReleaseYear());
            itemReq.setPublisher(draft.getPublisher());
            itemReq.setExternalSource(draft.getExternalSource() != null ? draft.getExternalSource() : "MANUAL");
            itemReq.setMetadata(draft.getMetadata());
            itemId = itemService.create(itemReq).getId();
        }
        copyDraftPhotosToItem(draftId, itemId);

        // A draft can already be SKIPPED (auto-detected as already-owned) and still get approved
        // via "add anyway" — in that case the entry already exists, so recover it instead of
        // calling addEntry (which would 409 on the very duplicate it's designed to prevent).
        Long finalItemId = itemId;
        CollectionEntryResponse entry = collectionService.findEntryForItem(session.getCollectionId(), itemId)
                .orElseGet(() -> {
                    CollectionEntryRequest entryReq = new CollectionEntryRequest();
                    entryReq.setItemId(finalItemId);
                    return collectionService.addEntry(session.getCollectionId(), entryReq, userId);
                });

        draft.setStatus(ScanDraftStatus.APPROVED);
        draft.setExistingItemId(itemId);
        draftRepository.save(draft);

        return entry;
    }

    /**
     * The draft's own captured photos (front/back/spine, etc. — see ScanDraft's angle taxonomy)
     * otherwise never survive approval; only draft.coverUrl gets copied onto the new item via
     * ItemRequest.coverUrl. Skips storage keys already present on the item so re-approving an
     * already-approved draft (existingItemId branch) doesn't duplicate the gallery.
     */
    private void copyDraftPhotosToItem(Long draftId, Long itemId) {
        List<ScanDraftPhoto> draftPhotos = photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(draftId);
        if (draftPhotos.isEmpty()) {
            return;
        }
        List<ItemPhoto> existingPhotos = itemPhotoRepository.findByItemIdOrderBySortOrderAscIdAsc(itemId);
        Set<String> existingKeys = existingPhotos.stream().map(ItemPhoto::getStorageKey).collect(Collectors.toSet());
        int nextOrder = existingPhotos.stream().mapToInt(ItemPhoto::getSortOrder).max().orElse(-1) + 1;
        for (ScanDraftPhoto draftPhoto : draftPhotos) {
            if (existingKeys.contains(draftPhoto.getStorageKey())) {
                continue;
            }
            itemPhotoRepository.save(ItemPhoto.builder()
                    .itemId(itemId)
                    .storageKey(draftPhoto.getStorageKey())
                    .angle(draftPhoto.getAngle())
                    .sortOrder(nextOrder++)
                    .build());
        }
    }

    @Transactional
    public void discardDraft(Long sessionId, Long draftId, Long userId) {
        findSessionOrThrow(sessionId, userId);
        ScanDraft draft = findDraftOrThrow(sessionId, draftId);
        photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(draftId).forEach(p -> storageService.delete(p.getStorageKey()));
        draftRepository.delete(draft);
    }


    @Transactional
    public ScanDraftResponse mergeDrafts(Long sessionId, ScanDraftMergeRequest req, Long userId) {
        findSessionOrThrow(sessionId, userId);
        if (req.getPrimaryDraftId().equals(req.getSecondaryDraftId())) {
            throw new ConflictException("Cannot merge a draft with itself");
        }
        ScanDraft primary = findDraftOrThrow(sessionId, req.getPrimaryDraftId());
        ScanDraft secondary = findDraftOrThrow(sessionId, req.getSecondaryDraftId());

        // Keep primary's fields; move secondary's photos onto primary; drop secondary. Both photo
        // lists are already fully loaded here, so the final response is assembled in memory rather
        // than re-querying what we just wrote.
        List<ScanDraftPhoto> primaryPhotos = photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(primary.getId());
        List<ScanDraftPhoto> secondaryPhotos = photoRepository.findByDraftIdOrderBySortOrderAscIdAsc(secondary.getId());
        secondaryPhotos.forEach(p -> p.setDraftId(primary.getId()));
        photoRepository.saveAll(secondaryPhotos);
        draftRepository.delete(secondary);

        List<ScanDraftPhoto> allPhotos = new ArrayList<>(primaryPhotos);
        allPhotos.addAll(secondaryPhotos);
        return mapper.toDraftResponse(primary, allPhotos, userId);
    }

    // --- Draft photo gallery: delegated to ScanDraftPhotoService (same signatures for callers) ---

    public ScanDraftResponse deletePhoto(Long sessionId, Long draftId, Long photoId, Long userId) {
        return photoService.deletePhoto(sessionId, draftId, photoId, userId);
    }

    public ScanDraftResponse updatePhotoAngle(Long sessionId, Long draftId, Long photoId, String angle, Long userId) {
        return photoService.updatePhotoAngle(sessionId, draftId, photoId, angle, userId);
    }

    public ScanDraftResponse reorderPhotos(Long sessionId, Long draftId, List<Long> photoIds, Long userId) {
        return photoService.reorderPhotos(sessionId, draftId, photoIds, userId);
    }

    public ScanDraftResponse addPhotos(Long sessionId, Long draftId, List<ScanDraftPhotoRequest> photos, Long userId) {
        return photoService.addPhotos(sessionId, draftId, photos, userId);
    }

    public ExtractResponse reextractDraft(Long sessionId, Long draftId, String hint, Long userId) {
        return photoService.reextractDraft(sessionId, draftId, hint, userId);
    }

    public void assertPhotoAccessible(String storageKey, Long userId) {
        photoService.assertPhotoAccessible(storageKey, userId);
    }


    // --- helpers ---

    private ScanSession findSessionOrThrow(Long sessionId, Long userId) {
        return sessionRepository.findByIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new NotFoundException("Scan session not found: " + sessionId));
    }

    private ScanDraft findDraftOrThrow(Long sessionId, Long draftId) {
        return draftRepository.findByIdAndSessionId(draftId, sessionId)
                .orElseThrow(() -> new NotFoundException("Draft not found: " + draftId));
    }
}
