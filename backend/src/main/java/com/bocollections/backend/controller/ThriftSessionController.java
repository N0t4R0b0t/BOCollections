package com.bocollections.backend.controller;

import com.bocollections.backend.dto.ExtractResponse;
import com.bocollections.backend.dto.ReextractRequest;
import com.bocollections.backend.dto.ScanSessionStatusRequest;
import com.bocollections.backend.dto.thrift.*;
import com.bocollections.backend.service.ThriftSessionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/thrift-sessions")
@Tag(name = "Thrift sessions", description = "Persistent thrift-store trips: shelf scanning, held-item identification, and sighting history/search")
@RequiredArgsConstructor
public class ThriftSessionController {

    private final ThriftSessionService thriftSessionService;

    private Long userId(Authentication auth) {
        return Long.parseLong(auth.getPrincipal().toString());
    }

    @PostMapping
    @Operation(summary = "Start a new thrift session")
    public ResponseEntity<ThriftSessionResponse> create(@Valid @RequestBody ThriftSessionRequest req, Authentication auth) {
        return ResponseEntity.status(HttpStatus.CREATED).body(thriftSessionService.createSession(req, userId(auth)));
    }

    @GetMapping
    @Operation(summary = "List the current user's thrift sessions")
    public ResponseEntity<List<ThriftSessionResponse>> list(Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.listSessions(userId(auth)));
    }

    @GetMapping("/search")
    @Operation(summary = "Search past sightings by title across all of the user's thrift sessions")
    public ResponseEntity<List<ThriftSightingResponse>> search(@RequestParam String q, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.searchSightings(userId(auth), q));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get a single thrift session")
    public ResponseEntity<ThriftSessionResponse> get(@PathVariable Long id, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.getSession(id, userId(auth)));
    }

    @PatchMapping("/{id}")
    @Operation(summary = "Close or reopen a session")
    public ResponseEntity<ThriftSessionResponse> updateStatus(
            @PathVariable Long id, @Valid @RequestBody ScanSessionStatusRequest req, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.updateSessionStatus(id, req, userId(auth)));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Discard a session", description = "Deletes the session and all its sightings/photos.")
    public ResponseEntity<Void> discard(@PathVariable Long id, Authentication auth) {
        thriftSessionService.discardSession(id, userId(auth));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/sightings")
    @Operation(summary = "List sightings recorded in a session")
    public ResponseEntity<List<ThriftSightingResponse>> sightings(@PathVariable Long id, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.listSightings(id, userId(auth)));
    }

    @PostMapping("/{id}/scan")
    @Operation(
        summary = "Scan a shelf photo (shelf mode)",
        description = "Sends a photo of a thrift-store shelf to the local Ollama vision model. Returns each " +
                      "identified item with its bounding box and owned status (OWNED / DIFFERENT_VERSION / " +
                      "NOT_OWNED / INTERESTING), and records a sighting per item in this session."
    )
    public ResponseEntity<ThriftScanResponse> scan(
            @PathVariable Long id, @Valid @RequestBody ThriftScanRequest req, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.runShelfScan(id, req, userId(auth)));
    }

    @PostMapping("/{id}/shelf/analyze")
    @Operation(
        summary = "Analyze a batch of shelf photos (shelf mode)",
        description = "Shoot-then-analyze: send every shot taken this pass in one request. Each photo is scanned " +
                      "and cross-referenced the same way /scan does; the same title spotted across multiple shots " +
                      "merges into one sighting with a photo-gallery entry (and bbox) per shot it was found in. " +
                      "Returns touched sightings ranked by matchScore (collection relevance) descending."
    )
    public ResponseEntity<List<ThriftSightingResponse>> analyzeShelf(
            @PathVariable Long id, @Valid @RequestBody ThriftShelfAnalyzeRequest req, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.analyzeShelf(id, req, userId(auth)));
    }

    @PostMapping("/{id}/classify")
    @Operation(
        summary = "Classify an already-identified item (held-item mode)",
        description = "For an item already identified via /scan/barcode + /scan/verify/extract — decides " +
                      "owned/interesting status and records a sighting, without re-running vision identification."
    )
    public ResponseEntity<ThriftClassifyResponse> classify(
            @PathVariable Long id, @Valid @RequestBody ThriftClassifyRequest req, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.classifyHeldItem(id, req, userId(auth)));
    }

    // --- Raw shelf photos (persisted unconditionally, so the trip page's photo carousel survives
    //     leaving/re-entering the trip even for a shot that matched nothing) ---

    @PostMapping("/{id}/shelf/photos")
    @Operation(summary = "Persist a raw shelf photo", description = "Saved the instant it's taken/uploaded, independent of whether analyzeShelf later matches anything in it.")
    public ResponseEntity<ThriftShelfPhotoResponse> saveShelfPhoto(
            @PathVariable Long id, @Valid @RequestBody ThriftShelfPhotoRequest req, Authentication auth) {
        return ResponseEntity.status(HttpStatus.CREATED).body(thriftSessionService.saveShelfPhoto(id, req, userId(auth)));
    }

    @GetMapping("/{id}/shelf/photos")
    @Operation(summary = "List raw shelf photos for a session", description = "Used to restore the trip page's photo carousel after leaving and re-entering a trip.")
    public ResponseEntity<List<ThriftShelfPhotoResponse>> listShelfPhotos(@PathVariable Long id, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.listShelfPhotos(id, userId(auth)));
    }

    @PostMapping("/{id}/shelf/photos/{photoId}/analyze")
    @Operation(
        summary = "Analyze (or re-analyze) one already-persisted shelf photo",
        description = "\"Analyze remaining photos\" — sources image bytes from storage rather than a fresh " +
                      "upload, for a shot the frontend has no local pixel data for after a reload."
    )
    public ResponseEntity<List<ThriftSightingResponse>> analyzeStoredShelfPhoto(
            @PathVariable Long id, @PathVariable Long photoId,
            @RequestBody(required = false) ThriftShelfPhotoAnalyzeRequest req, Authentication auth) {
        List<Long> collectionIds = req != null ? req.getCollectionIds() : List.of();
        return ResponseEntity.ok(thriftSessionService.analyzeStoredShelfPhoto(id, photoId, collectionIds, userId(auth)));
    }

    @PostMapping("/{id}/shelf/photos/{photoId}/retry")
    @Operation(
        summary = "Retry a permanently-failed shelf photo",
        description = "Resets the attempt count so ShelfPhotoProcessingTask picks it back up on its next tick — " +
                      "returns immediately rather than running analysis inline (see /shelf/photos/{photoId}/analyze " +
                      "for the synchronous alternative)."
    )
    public ResponseEntity<Void> retryShelfPhoto(@PathVariable Long id, @PathVariable Long photoId, Authentication auth) {
        thriftSessionService.retryShelfPhoto(id, photoId, userId(auth));
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/{id}/shelf/photos/reprocess-all")
    @Operation(
        summary = "Reprocess every shelf photo in this trip",
        description = "Resets every photo back to unanalyzed so ShelfPhotoProcessingTask re-runs AI Vision on " +
                      "all of them — useful when older detections (e.g. bounding boxes) look wrong and a newer " +
                      "build might do better. Returns immediately; watch the photo carousel for progress."
    )
    public ResponseEntity<Void> reprocessAllShelfPhotos(@PathVariable Long id, Authentication auth) {
        thriftSessionService.reprocessAllShelfPhotos(id, userId(auth));
        return ResponseEntity.accepted().build();
    }

    @DeleteMapping("/{id}/shelf/photos/{photoId}")
    @Operation(summary = "Delete a raw shelf photo")
    public ResponseEntity<Void> deleteShelfPhoto(@PathVariable Long id, @PathVariable Long photoId, Authentication auth) {
        thriftSessionService.deleteShelfPhoto(id, photoId, userId(auth));
        return ResponseEntity.noContent().build();
    }

    // --- Sighting photo gallery + re-extraction (at-home trip review, not the in-store loop) ---

    @PostMapping("/{id}/sightings/{sightingId}/photos")
    @Operation(summary = "Add photos to a sighting's gallery", description = "For at-home trip review — not part of the fast in-store capture loop.")
    public ResponseEntity<ThriftSightingResponse> addSightingPhotos(
            @PathVariable Long id, @PathVariable Long sightingId, @Valid @RequestBody ThriftSightingPhotosRequest req, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.addSightingPhotos(id, sightingId, req.getPhotos(), userId(auth)));
    }

    @DeleteMapping("/{id}/sightings/{sightingId}/photos/{photoId}")
    @Operation(summary = "Remove a single photo from a sighting's gallery")
    public ResponseEntity<ThriftSightingResponse> deleteSightingPhoto(
            @PathVariable Long id, @PathVariable Long sightingId, @PathVariable Long photoId, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.deleteSightingPhoto(id, sightingId, photoId, userId(auth)));
    }

    @PostMapping("/{id}/sightings/{sightingId}/reextract")
    @Operation(summary = "Re-run AI vision against a sighting's photo gallery",
               description = "Read-only — returns suggested fields for the caller to review and apply via PATCH .../sightings/{sightingId}.")
    public ResponseEntity<ExtractResponse> reextractSighting(
            @PathVariable Long id, @PathVariable Long sightingId,
            @RequestBody(required = false) ReextractRequest req, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.reextractSighting(id, sightingId, req != null ? req.getHint() : null, userId(auth)));
    }

    @PatchMapping("/{id}/sightings/{sightingId}")
    @Operation(summary = "Edit a sighting's fields", description = "Applies a manual correction or an accepted reextract() suggestion. Only non-null fields are changed.")
    public ResponseEntity<ThriftSightingResponse> updateSighting(
            @PathVariable Long id, @PathVariable Long sightingId, @Valid @RequestBody ThriftSightingUpdateRequest req, Authentication auth) {
        return ResponseEntity.ok(thriftSessionService.updateSighting(id, sightingId, req, userId(auth)));
    }
}
