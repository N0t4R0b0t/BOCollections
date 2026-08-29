package com.bocollections.backend.dto;

import com.bocollections.backend.entity.WishlistItemType;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class WishlistItemResponse {
    private Long id;
    private Long collectionId;
    private WishlistItemType type;
    private String value;
    private String notes;
    private LocalDateTime createdAt;
}
