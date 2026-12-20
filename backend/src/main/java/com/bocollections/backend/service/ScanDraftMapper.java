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
 * Maps scan sessions and drafts to responses (incl. related-edition lookup). Not
 * transactional: joins the caller's transaction.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ScanDraftMapper {

    private final StorageService storageService;
    private final ItemRepository itemRepository;

    ScanSessionResponse toSessionResponse(ScanSession s, Collection collection, long pendingDraftCount) {
        return ScanSessionResponse.builder()
                .id(s.getId())
                .collectionId(s.getCollectionId())
                .collectionName(collection != null ? collection.getName() : null)
                .status(s.getStatus())
                .pendingDraftCount(pendingDraftCount)
                .createdAt(s.getCreatedAt())
                .updatedAt(s.getUpdatedAt())
                .build();
    }

    ScanDraftResponse toDraftResponse(ScanDraft d, List<ScanDraftPhoto> photos, Long userId) {
        return ScanDraftResponse.builder()
                .id(d.getId())
                .sessionId(d.getSessionId())
                .status(d.getStatus())
                .matchKind(d.getMatchKind())
                .existingItemId(d.getExistingItemId())
                .duplicateOfDraftId(d.getDuplicateOfDraftId())
                .barcode(d.getBarcode())
                .category(d.getCategory())
                .format(d.getFormat())
                .title(d.getTitle())
                .subtitle(d.getSubtitle())
                .description(d.getDescription())
                .coverUrl(d.getCoverUrl())
                .releaseYear(d.getReleaseYear())
                .publisher(d.getPublisher())
                .metadata(d.getMetadata())
                .confidence(d.getConfidence())
                .externalSource(d.getExternalSource())
                .photos(photos.stream().map(p -> ScanDraftResponse.Photo.builder()
                        .id(p.getId())
                        .url(storageService.publicUrl(p.getStorageKey()))
                        .angle(p.getAngle())
                        .build()).toList())
                .relatedEditions(findRelatedEditions(d, userId))
                .createdAt(d.getCreatedAt())
                .updatedAt(d.getUpdatedAt())
                .build();
    }

    /**
     * Other items the user already owns with the same (normalized) title — "you're scanning a
     * Blu-ray of a movie you already have on DVD" is exactly the situation collectors need
     * flagged, and no barcode source can ever tell you that (different edition = different
     * barcode). Purely informational: never blocks anything, just surfaces it on the draft so the
     * decision to buy another edition anyway stays a deliberate one instead of an accident.
     * Excludes the item this exact draft already resolves to (existingItemId) — that's "the same
     * copy", not "another edition", and is already surfaced via matchKind=ALREADY_OWNED.
     */
    private List<ScanDraftResponse.RelatedEdition> findRelatedEditions(ScanDraft d, Long userId) {
        if (d.getTitle() == null || d.getTitle().isBlank()) return List.of();
        String normalized = normalizeTitle(d.getTitle());
        if (normalized.isBlank()) return List.of();

        return itemRepository.findOwnedByNormalizedTitle(normalized, List.of()).stream()
                .filter(i -> !i.getId().equals(d.getExistingItemId()))
                .map(i -> ScanDraftResponse.RelatedEdition.builder()
                        .itemId(i.getId())
                        .title(i.getTitle())
                        .format(i.getFormat())
                        .releaseYear(i.getReleaseYear())
                        .build())
                .toList();
    }

    private static String normalizeTitle(String title) {
        return title.toLowerCase().replaceAll("[^a-z0-9]+", " ").trim();
    }
}
