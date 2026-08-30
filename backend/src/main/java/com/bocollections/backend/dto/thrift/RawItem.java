package com.bocollections.backend.dto.thrift;

import com.bocollections.backend.entity.Confidence;
import com.bocollections.backend.entity.MediaCategory;

/**
 * One detected item before catalogue cross-referencing (ownership/taste-profile scoring) turns
 * it into a {@link ThriftItem}. Produced by {@code ThriftService.identifyItems()}.
 */
public record RawItem(
        String title,
        String artistOrAuthor,
        MediaCategory category,
        String format,
        ThriftItem.BoundingBox bbox,
        Confidence confidence) {
}
