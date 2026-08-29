package com.bocollections.backend.dto;

import jakarta.validation.constraints.Pattern;
import lombok.Data;

@Data
public class UserStatusUpdateRequest {
    /** Only two values used today (see User.status / AuthService's login gate) — kept a plain
     * validated string rather than an enum since this app has no other status values in play and
     * the User entity itself already stores it as a bare String. */
    @Pattern(regexp = "ACTIVE|DISABLED")
    private String status;
}
