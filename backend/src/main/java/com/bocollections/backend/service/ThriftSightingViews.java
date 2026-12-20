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
 * Sighting response mapping (batched photo lookup) and match scoring/sorting, shared by the thrift
 * session and shelf-photo services. Not @Transactional: joins the caller's transaction.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ThriftSightingViews {

    private final ThriftSightingRepository sightingRepository;
    private final ThriftSightingPhotoRepository photoRepository;
    private final TasteProfileService tasteProfileService;
    private final StorageService storageService;

    /** Batches the photo-gallery lookup across every sighting being rendered — one query instead
     * of one per row, same N+1 avoidance as CollectionService.getEntries. */
    List<ThriftSightingResponse> toSightingResponses(List<ThriftSighting> sightings) {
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

    ThriftSightingResponse toSightingResponse(ThriftSighting s) {
        List<ThriftSightingResponse.Photo> photos = photoRepository.findBySightingId(s.getId()).stream()
                .map(this::toPhoto).toList();
        return toSightingResponse(s, photos);
    }

    ThriftSightingResponse toSightingResponse(ThriftSighting s, List<ThriftSightingResponse.Photo> photos) {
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

    /** Shared by analyzeShelf and analyzeStoredShelfPhoto — ranks freshly-touched sightings by
     * collection-relevance (or a flat 1.0 for a confirmed catalogue match) and returns them sorted
     * by matchScore desc. */
    List<ThriftSightingResponse> scoreAndSortTouched(Set<Long> touchedIds, Long userId) {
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
}
