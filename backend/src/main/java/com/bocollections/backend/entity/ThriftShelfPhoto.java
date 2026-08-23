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

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(name = "storage_key", nullable = false)
    private String storageKey;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
