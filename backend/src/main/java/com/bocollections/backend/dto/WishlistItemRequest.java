package com.bocollections.backend.dto;

import com.bocollections.backend.entity.WishlistItemType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class WishlistItemRequest {
    @NotNull
    private WishlistItemType type;

    @NotBlank
    @Size(max = 255)
    private String value;

    @Size(max = 500)
    private String notes;
}
