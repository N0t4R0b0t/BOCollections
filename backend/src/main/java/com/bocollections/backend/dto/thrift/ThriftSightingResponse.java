package com.bocollections.backend.dto.thrift;

import com.bocollections.backend.entity.Confidence;
import com.bocollections.backend.entity.MediaCategory;
import com.bocollections.backend.entity.OwnedStatus;
import com.bocollections.backend.entity.ThriftSourceMode;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
public class ThriftSightingResponse {
    private Long id;
    private Long sessionId;
    private String title;
    private MediaCategory category;
    private String format;
    private String artistOrAuthor;
    private String publisher;
    private Integer releaseYear;
    private String genre;
    /** The wishlist entry's own value string this sighting matched at creation time, or null. */
    private String wishlistMatch;
    private OwnedStatus ownedStatus;
    private Long itemId;
    /** Only set for a sighting with no itemId — looked up by title (e.g. TMDB poster art for
     * movies) since there's no catalogue item to pull a cover from. Null when nothing was found or
     * the relevant lookup source isn't configured; the frontend falls back to a cropped shelf
     * photo in that case. */
    private String coverUrl;
    private Confidence confidence;
    private List<Photo> photos;
    private ThriftSourceMode sourceMode;
    private Integer timesSeen;
    private Double matchScore;
    private LocalDateTime lastSeenAt;
    private LocalDateTime createdAt;

    @Data
    @Builder
    public static class Photo {
        private Long id;
        private String url;
        /** Only set for shelf-mode detections — see ThriftSightingPhoto's bbox columns. */
        private Double bboxX;
        private Double bboxY;
        private Double bboxW;
        private Double bboxH;
    }
}
