package com.bocollections.backend.controller;

import com.bocollections.backend.dto.WishlistItemRequest;
import com.bocollections.backend.dto.WishlistItemResponse;
import com.bocollections.backend.entity.WishlistItem;
import com.bocollections.backend.exception.NotFoundException;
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

/** A shared household wishlist (title/actor/franchise) — cross-referenced during shelf-mode
 * analysis (see ThriftSessionService) so a matching find gets flagged in the results. Shared like
 * collections, not siloed per-user — see WishlistItem's doc comment. */
@RestController
@RequestMapping("/wishlist")
@Tag(name = "Wishlist", description = "Shared household wishlist, matched against thrifting shelf-mode results")
@RequiredArgsConstructor
public class WishlistController {

    private final WishlistItemRepository wishlistItemRepository;

    private Long userId(Authentication auth) {
        return Long.parseLong(auth.getPrincipal().toString());
    }

    @GetMapping
    @Operation(summary = "List all wishlist items")
    public ResponseEntity<List<WishlistItemResponse>> list() {
        return ResponseEntity.ok(wishlistItemRepository.findAllByOrderByCreatedAtDesc().stream()
                .map(this::toResponse).toList());
    }

    @PostMapping
    @Operation(summary = "Add a wishlist item")
    public ResponseEntity<WishlistItemResponse> create(@Valid @RequestBody WishlistItemRequest req, Authentication auth) {
        WishlistItem item = WishlistItem.builder()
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
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        if (!wishlistItemRepository.existsById(id)) {
            throw new NotFoundException("Wishlist item not found: " + id);
        }
        wishlistItemRepository.deleteById(id);
        return ResponseEntity.noContent().build();
    }

    private WishlistItemResponse toResponse(WishlistItem item) {
        return WishlistItemResponse.builder()
                .id(item.getId())
                .type(item.getType())
                .value(item.getValue())
                .notes(item.getNotes())
                .createdAt(item.getCreatedAt())
                .build();
    }
}
