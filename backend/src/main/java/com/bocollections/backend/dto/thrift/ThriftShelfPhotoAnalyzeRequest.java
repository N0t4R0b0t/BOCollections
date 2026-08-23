package com.bocollections.backend.dto.thrift;

import lombok.Data;

import java.util.List;

/** Body for "analyze remaining photos" — re-running analysis on an already-persisted shelf photo
 * that was never analyzed (or whose analyze attempt never completed) before a reload interrupted
 * the frontend's own per-photo analyze loop. See ThriftSessionService.analyzeStoredShelfPhoto. */
@Data
public class ThriftShelfPhotoAnalyzeRequest {
    private List<Long> collectionIds = List.of();
}
