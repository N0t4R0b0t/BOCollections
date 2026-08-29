package com.bocollections.backend.repository;

import com.bocollections.backend.entity.ThriftShelfPhoto;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ThriftShelfPhotoRepository extends JpaRepository<ThriftShelfPhoto, Long> {
    List<ThriftShelfPhoto> findBySessionIdOrderByCreatedAtAsc(Long sessionId);
    Optional<ThriftShelfPhoto> findByIdAndSessionId(Long id, Long sessionId);
    Optional<ThriftShelfPhoto> findByStorageKey(String storageKey);
    boolean existsByStorageKey(String storageKey);

    // Oldest-first, across every session — the backend processes shelf photos as a single global
    // queue regardless of who's connected or which trip they belong to (see
    // ShelfPhotoProcessingTask). analyzeAttempts bound keeps a persistently-failing photo from
    // blocking everything behind it.
    Optional<ThriftShelfPhoto> findFirstByAnalyzedFalseAndAnalyzeAttemptsLessThanOrderByCreatedAtAsc(int maxAttempts);
}
