package com.bocollections.backend.controller;

import com.bocollections.backend.dto.WishlistItemRequest;
import com.bocollections.backend.dto.WishlistItemResponse;
import com.bocollections.backend.entity.WishlistItem;
import com.bocollections.backend.exception.NotFoundException;
import com.bocollections.backend.repository.CollectionRepository;
import com.bocollections.backend.repository.WishlistItemRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** A wishlist scoped to one collection (title/actor/franchise), managed from that collection's
 * settings page — cross-referenced during shelf-mode analysis (see ThriftSessionService) whenever
 * a scan is cross-referencing this collection, and a matching find gets flagged in the results.
 * Collections are shared household-wide, so this is too — see WishlistItem's doc comment. */
@RestController
@RequestMapping("/collections/{collectionId}/wishlist")
@Tag(name = "Wishlist", description = "Per-collection wishlist, matched against thrifting shelf-mode results")
@RequiredArgsConstructor
public class WishlistController {

    private final WishlistItemRepository wishlistItemRepository;
    private final CollectionRepository collectionRepository;

    private Long userId(Authentication auth) {
        return Long.parseLong(auth.getPrincipal().toString());
    }

    private void assertCollectionExists(Long collectionId) {
        if (!collectionRepository.existsById(collectionId)) {
            throw new NotFoundException("Collection not found: " + collectionId);
        }
    }

    @GetMapping
    @Operation(summary = "List this collection's wishlist items")
    public ResponseEntity<List<WishlistItemResponse>> list(@PathVariable Long collectionId) {
        assertCollectionExists(collectionId);
        return ResponseEntity.ok(wishlistItemRepository.findByCollectionIdOrderByCreatedAtDesc(collectionId).stream()
                .map(this::toResponse).toList());
    }

    @PostMapping
    @Operation(summary = "Add a wishlist item to this collection")
    public ResponseEntity<WishlistItemResponse> create(
            @PathVariable Long collectionId, @Valid @RequestBody WishlistItemRequest req, Authentication auth) {
        assertCollectionExists(collectionId);
        WishlistItem item = WishlistItem.builder()
                .collectionId(collectionId)
                .type(req.getType())
                .value(req.getValue())
                .notes(req.getNotes())
                .createdByUserId(userId(auth))
                .build();
        item = wishlistItemRepository.save(item);
        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(item));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Remove a wishlist item")
    public ResponseEntity<Void> delete(@PathVariable Long collectionId, @PathVariable Long id) {
        WishlistItem item = wishlistItemRepository.findByIdAndCollectionId(id, collectionId)
                .orElseThrow(() -> new NotFoundException("Wishlist item not found: " + id));
        wishlistItemRepository.delete(item);
        return ResponseEntity.noContent().build();
    }

    private WishlistItemResponse toResponse(WishlistItem item) {
        return WishlistItemResponse.builder()
                .id(item.getId())
                .collectionId(item.getCollectionId())
                .type(item.getType())
                .value(item.getValue())
                .notes(item.getNotes())
                .createdAt(item.getCreatedAt())
                .build();
    }
}
