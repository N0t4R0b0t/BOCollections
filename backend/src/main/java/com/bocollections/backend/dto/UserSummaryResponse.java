package com.bocollections.backend.dto;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class UserSummaryResponse {
    private Long id;
    private String email;
    private String displayName;
    private String status;
    private LocalDateTime createdAt;
}
