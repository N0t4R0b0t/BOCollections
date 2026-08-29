package com.bocollections.backend.dto;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class AppSettingsResponse {
    private Boolean registrationEnabled;
}
