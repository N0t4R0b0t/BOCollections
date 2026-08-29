package com.bocollections.backend.dto;

import com.bocollections.backend.entity.WishlistItemType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
public class WishlistItemRequest {
    @NotNull
    private WishlistItemType type;

    @NotBlank
    private String value;

    private String notes;
}
