package com.bocollections.backend.service;

import com.bocollections.backend.entity.ThriftSession;
import com.bocollections.backend.entity.ThriftShelfPhoto;
import com.bocollections.backend.repository.ThriftSessionRepository;
import com.bocollections.backend.repository.ThriftShelfPhotoRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * Analyzes shelf-mode photos continuously in the background — independent of whether anyone's
 * connected — so the flow this exists for actually works: shoot a batch, lock the phone, walk the
 * store floor for a few minutes, come back to find results already populated and still growing.
 * The frontend only ever persists a photo (POST .../shelf/photos); this task is what actually
 * analyzes it, one at a time, oldest first, across every session/user — a single global queue, not
 * scoped per-trip. Deliberately an in-process @Scheduled poller rather than a message queue (e.g.
 * RabbitMQ, already in this app's stack for other purposes) — at this app's single-instance,
 * household scale, a queue's operational overhead (broker wiring, consumer lifecycle, dead-letter
 * handling) buys nothing a table scan and a boolean flag don't already give it.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ShelfPhotoProcessingTask {

    private final ThriftShelfPhotoRepository shelfPhotoRepository;
    private final ThriftSessionRepository sessionRepository;
    private final ThriftSessionService thriftSessionService;

    @Scheduled(fixedDelayString = "${app.thrift.shelf-analyze-interval-ms:2000}")
    public void processNext() {
        Optional<ThriftShelfPhoto> next = shelfPhotoRepository
                .findFirstByAnalyzedFalseAndAnalyzeAttemptsLessThanOrderByCreatedAtAsc(ThriftShelfPhoto.MAX_ANALYZE_ATTEMPTS);
        if (next.isEmpty()) return;
        ThriftShelfPhoto photo = next.get();

        Optional<ThriftSession> session = sessionRepository.findById(photo.getSessionId());
        if (session.isEmpty()) {
            // Orphaned row (its session was deleted through some path that didn't cascade this
            // photo) — mark it done with nothing found rather than spinning on it forever.
            log.warn("Shelf photo {} references missing session {}; marking analyzed", photo.getId(), photo.getSessionId());
            thriftSessionService.markShelfPhotoOrphaned(photo.getId());
            return;
        }

        try {
            // Empty collectionIds means "check every collection" (see ItemRepository's
            // findOwnedByNormalizedTitle) — collections are shared household-wide now, so there's
            // no "current browsing user's selected subset" to narrow this to.
            thriftSessionService.analyzeStoredShelfPhoto(photo.getSessionId(), photo.getId(), List.of(), session.get().getUserId());
        } catch (Exception e) {
            log.warn("Background analyze failed for shelf photo {} (attempt {}): {}",
                    photo.getId(), photo.getAnalyzeAttempts() + 1, e.getMessage());
            thriftSessionService.incrementShelfPhotoAttempts(photo.getId());
        }
    }
}
