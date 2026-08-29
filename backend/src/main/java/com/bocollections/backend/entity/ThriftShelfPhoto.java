package com.bocollections.backend.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** A raw shelf-mode photo, persisted the moment it's taken/uploaded — independent of whether AI
 * vision later matches anything in it. See ThriftSightingPhoto for the (separate) per-detection
 * gallery entries a photo produces once it's actually matched to a sighting. */
@Entity
@Table(name = "thrift_shelf_photos", indexes = {
    @Index(name = "idx_thrift_shelf_photos_session_id", columnList = "session_id")
})
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ThriftShelfPhoto {

    /** Shared by ShelfPhotoProcessingTask (stops retrying past this) and the API response's
     * `failed` flag (attempts reached this with no success) — single source of truth for both. */
    public static final int MAX_ANALYZE_ATTEMPTS = 3;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(name = "storage_key", nullable = false)
    private String storageKey;

    // Set once this specific photo has actually been sent through AI vision — lets the trip page
    // restore accurate progress after a reload and offer an "analyze remaining photos" action,
    // since there's no backend job queue tracking the frontend's own per-photo analyze loop.
    @Column(nullable = false)
    @Builder.Default
    private Boolean analyzed = false;

    // Null until analyzed=true; how many items AI vision found in this specific photo.
    @Column(name = "found_count")
    private Integer foundCount;

    // Incremented on each failed background-analyze attempt (see ShelfPhotoProcessingTask) —
    // bounds automatic retry so a persistently-failing photo doesn't block the queue forever.
    @Column(name = "analyze_attempts", nullable = false)
    @Builder.Default
    private Integer analyzeAttempts = 0;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
