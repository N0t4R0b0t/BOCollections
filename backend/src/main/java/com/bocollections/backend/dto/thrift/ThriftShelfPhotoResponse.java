package com.bocollections.backend.dto.thrift;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class ThriftShelfPhotoResponse {
    private Long id;
    private String url;
    private Boolean analyzed;
    private Integer foundCount;
    /** Reached ShelfPhotoProcessingTask.MAX_ATTEMPTS without succeeding — background processing
     * has given up automatically retrying this one. */
    private Boolean failed;
    private LocalDateTime createdAt;
}
