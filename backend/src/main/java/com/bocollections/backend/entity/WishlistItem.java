package com.bocollections.backend.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** A wishlist entry scoped to one collection (managed from that collection's settings page) —
 * matched (case-insensitive substring, see ThriftSessionService's wishlist-matching hook) against
 * a shelf-mode sighting's title and artist/author as it's first recorded, but only when that
 * sighting's scan is cross-referencing this entry's collection. Collections themselves are shared
 * household-wide, so a wishlist entry is effectively shared too; createdByUserId is provenance
 * only, never an access filter (same convention as Collection.userId). */
@Entity
@Table(name = "wishlist_items")
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WishlistItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "collection_id", nullable = false)
    private Long collectionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private WishlistItemType type;

    @Column(nullable = false)
    private String value;

    private String notes;

    @Column(name = "created_by_user_id", nullable = false)
    private Long createdByUserId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
