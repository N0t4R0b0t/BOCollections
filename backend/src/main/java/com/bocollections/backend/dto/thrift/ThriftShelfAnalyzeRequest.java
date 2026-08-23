package com.bocollections.backend.dto.thrift;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import lombok.Data;

import java.util.List;

/** Shelf mode's shoot-then-analyze batch — one or more shots taken this pass, all sent together
 * rather than the old per-photo auto-fire scan. See ThriftSessionService.analyzeShelf. */
@Data
public class ThriftShelfAnalyzeRequest {

    @NotEmpty
    @Valid
    private List<PhotoInput> photos;

    /** Restrict cross-reference to these collections; empty means all user collections. */
    private List<Long> collectionIds = List.of();

    @Data
    public static class PhotoInput {
        private String imageBase64;
        private String imageMimeType = "image/jpeg";
        // Optional — the ThriftShelfPhoto row this image was already persisted as (see
        // POST .../shelf/photos), if the frontend has one. When present, that row gets marked
        // analyzed=true/foundCount once this photo's scan completes, so progress survives a
        // reload. Absent for the "analyze remaining" resume path, which sources bytes from the
        // stored photo itself instead of re-uploading them.
        private Long shelfPhotoId;
    }
}
