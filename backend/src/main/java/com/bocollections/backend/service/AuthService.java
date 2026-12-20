package com.bocollections.backend.service;

import com.bocollections.backend.dto.*;
import com.bocollections.backend.entity.AppSettings;
import com.bocollections.backend.entity.User;
import com.bocollections.backend.exception.ConflictException;
import com.bocollections.backend.exception.ForbiddenException;
import com.bocollections.backend.exception.NotFoundException;
import com.bocollections.backend.repository.AppSettingsRepository;
import com.bocollections.backend.repository.UserRepository;
import com.bocollections.backend.util.JwtProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AuthService {

    private static final Long APP_SETTINGS_ID = 1L;

    private final UserRepository userRepository;
    private final AppSettingsRepository appSettingsRepository;
    private final JwtProvider jwtProvider;
    private final PasswordEncoder passwordEncoder;

    @Transactional
    public AuthResponse register(RegisterRequest req) {
        // Defaults to enabled if the singleton row is somehow missing (e.g. a fresh install
        // whose Flyway migration hasn't landed yet) — fail open rather than accidentally locking
        // out the very first account on a brand-new instance.
        boolean registrationEnabled = appSettingsRepository.findById(APP_SETTINGS_ID)
                .map(AppSettings::getRegistrationEnabled).orElse(true);
        if (!registrationEnabled) {
            throw new ForbiddenException("Registration is currently disabled");
        }
        if (userRepository.existsByEmail(req.getEmail())) {
            throw new ConflictException("Email already in use");
        }
        User user = User.builder()
                .email(req.getEmail())
                .displayName(req.getDisplayName())
                .passwordHash(passwordEncoder.encode(req.getPassword()))
                .build();
        user = userRepository.save(user);
        return buildAuthResponse(user);
    }

    public AuthResponse login(LoginRequest req) {
        User user = userRepository.findByEmail(req.getEmail())
                .orElseThrow(() -> new ForbiddenException("Invalid credentials"));
        if (!passwordEncoder.matches(req.getPassword(), user.getPasswordHash())) {
            throw new ForbiddenException("Invalid credentials");
        }
        requireActive(user);
        return buildAuthResponse(user);
    }

    public AuthResponse refresh(RefreshTokenRequest req) {
        if (!jwtProvider.isValidRefreshToken(req.getRefreshToken())) {
            throw new ForbiddenException("Invalid or expired refresh token");
        }
        Long userId = jwtProvider.getUserId(req.getRefreshToken());
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new NotFoundException("User not found"));
        // Also checked here, not just at login — a disabled user's still-live refresh token would
        // otherwise keep minting fresh access tokens for as long as they keep using the app. The
        // access-token side of an already-issued session still runs out on its own (1hr TTL,
        // app.jwt.access-token-expiry-ms) rather than being revoked mid-flight — no per-request DB
        // hit for every authenticated call just to catch that narrow window.
        requireActive(user);
        return buildAuthResponse(user);
    }

    private void requireActive(User user) {
        if (!"ACTIVE".equals(user.getStatus())) {
            throw new ForbiddenException("This account has been disabled");
        }
    }

    private AuthResponse buildAuthResponse(User user) {
        return AuthResponse.builder()
                .userId(user.getId())
                .email(user.getEmail())
                .displayName(user.getDisplayName())
                .accessToken(jwtProvider.generateAccessToken(user.getId()))
                .refreshToken(jwtProvider.generateRefreshToken(user.getId()))
                .build();
    }
}
