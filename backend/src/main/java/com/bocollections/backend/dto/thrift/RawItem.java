package com.bocollections.backend.dto.thrift;

import com.bocollections.backend.entity.Confidence;
import com.bocollections.backend.entity.MediaCategory;

/**
 * One detected item before catalogue cross-referencing (ownership/taste-profile scoring) turns
 * it into a {@link ThriftItem}. Produced by {@code ShelfOcrService} — a shared type since it's
 * now a contract between that class and {@code ThriftService.scan()}, not an internal detail of
 * either one.
 */
public record RawItem(
        String title,
        String artistOrAuthor,
        MediaCategory category,
        String format,
        ThriftItem.BoundingBox bbox,
        Confidence confidence) {
}
