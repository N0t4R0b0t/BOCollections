package com.bocollections.backend.controller;

import com.bocollections.backend.dto.AppSettingsResponse;
import com.bocollections.backend.dto.AppSettingsUpdateRequest;
import com.bocollections.backend.dto.UserStatusUpdateRequest;
import com.bocollections.backend.dto.UserSummaryResponse;
import com.bocollections.backend.entity.AppSettings;
import com.bocollections.backend.entity.User;
import com.bocollections.backend.exception.ConflictException;
import com.bocollections.backend.exception.NotFoundException;
import com.bocollections.backend.repository.AppSettingsRepository;
import com.bocollections.backend.repository.ResolvedBarcodeRepository;
import com.bocollections.backend.repository.UserRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;

/**
 * Self-hosted operator utilities — no admin/role concept exists in this app (see User entity),
 * so these sit under the same plain "any authenticated user" access as everything else. That
 * includes the registration toggle and user management below: any family member can flip either,
 * same trust model as the rest of this small household install.
 */
@RestController
@RequestMapping("/settings")
@Tag(name = "Settings", description = "Scanner cache clearing, backend log access, registration toggle, and user management")
@RequiredArgsConstructor
@Slf4j
public class SettingsController {

    private static final Long APP_SETTINGS_ID = 1L;

    private final ResolvedBarcodeRepository resolvedBarcodeRepository;
    private final AppSettingsRepository appSettingsRepository;
    private final UserRepository userRepository;

    @Value("${logging.file.name}")
    private String logFilePath;

    @DeleteMapping("/scanner-cache")
    @Operation(summary = "Clear the barcode lookup cache",
               description = "Deletes every cached barcode resolution (both real matches and confirmed misses) " +
                             "so the next scan of any barcode re-hits the external lookup chain from scratch. " +
                             "Doesn't touch catalogue items or collections — only the cache.")
    public ResponseEntity<Map<String, Long>> clearScannerCache() {
        long count = resolvedBarcodeRepository.count();
        resolvedBarcodeRepository.deleteAllInBatch();
        log.info("Scanner cache cleared: {} entries removed", count);
        return ResponseEntity.ok(Map.of("cleared", count));
    }

    @GetMapping("/logs/tail")
    @Operation(summary = "Tail the backend log",
               description = "Returns the last N lines (default 200, max 2000) of the current log file as plain text.")
    public ResponseEntity<String> tailLogs(@RequestParam(defaultValue = "200") int lines) {
        int capped = Math.min(Math.max(lines, 1), 2000);
        Path path = Path.of(logFilePath);
        if (!Files.exists(path)) {
            return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body("(no log file yet)");
        }
        // A bounded deque reads the whole file but never holds more than `capped` lines in memory
        // at once — simple and correct at this app's scale (rolling cap keeps the file <= 200MB).
        Deque<String> tail = new ArrayDeque<>(capped);
        try (var stream = Files.lines(path)) {
            stream.forEach(line -> {
                if (tail.size() == capped) tail.removeFirst();
                tail.addLast(line);
            });
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .contentType(MediaType.TEXT_PLAIN)
                    .body("Failed to read log file: " + e.getMessage());
        }
        return ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(String.join("\n", tail));
    }

    @GetMapping("/logs/download")
    @Operation(summary = "Download the full current backend log file")
    public ResponseEntity<FileSystemResource> downloadLogs() {
        Path path = Path.of(logFilePath);
        if (!Files.exists(path)) {
            return ResponseEntity.notFound().build();
        }
        String filename = "bocollections-backend.log";
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_PLAIN)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString())
                .body(new FileSystemResource(path));
    }

    // --- App settings (registration toggle) ---

    @GetMapping("/app")
    @Operation(summary = "Get app-wide settings", description = "Currently just whether self-service registration is open.")
    public ResponseEntity<AppSettingsResponse> getAppSettings() {
        return ResponseEntity.ok(toAppSettingsResponse(loadOrInitAppSettings()));
    }

    @PatchMapping("/app")
    @Operation(summary = "Update app-wide settings", description = "Toggle self-service registration on/off.")
    public ResponseEntity<AppSettingsResponse> updateAppSettings(@Valid @RequestBody AppSettingsUpdateRequest req) {
        AppSettings settings = loadOrInitAppSettings();
        settings.setRegistrationEnabled(req.getRegistrationEnabled());
        appSettingsRepository.save(settings);
        return ResponseEntity.ok(toAppSettingsResponse(settings));
    }

    private AppSettings loadOrInitAppSettings() {
        return appSettingsRepository.findById(APP_SETTINGS_ID)
                .orElseGet(() -> appSettingsRepository.save(
                        AppSettings.builder().id(APP_SETTINGS_ID).registrationEnabled(true).build()));
    }

    private AppSettingsResponse toAppSettingsResponse(AppSettings s) {
        return AppSettingsResponse.builder().registrationEnabled(s.getRegistrationEnabled()).build();
    }

    // --- User management ---

    @GetMapping("/users")
    @Operation(summary = "List all users")
    public ResponseEntity<List<UserSummaryResponse>> listUsers() {
        return ResponseEntity.ok(userRepository.findAll().stream()
                .sorted(Comparator.comparing(User::getCreatedAt))
                .map(this::toUserSummary)
                .toList());
    }

    @PatchMapping("/users/{id}")
    @Operation(summary = "Enable or disable a user", description = "A disabled user is rejected at login/token-refresh (see AuthService) — can't disable your own account, since there's no separate admin able to undo it.")
    public ResponseEntity<UserSummaryResponse> updateUserStatus(
            @PathVariable Long id, @Valid @RequestBody UserStatusUpdateRequest req, Authentication auth) {
        if (id.equals(Long.parseLong(auth.getPrincipal().toString()))) {
            throw new ConflictException("Can't change your own account's status");
        }
        User user = userRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("User not found: " + id));
        user.setStatus(req.getStatus());
        userRepository.save(user);
        return ResponseEntity.ok(toUserSummary(user));
    }

    private UserSummaryResponse toUserSummary(User u) {
        return UserSummaryResponse.builder()
                .id(u.getId())
                .email(u.getEmail())
                .displayName(u.getDisplayName())
                .status(u.getStatus())
                .createdAt(u.getCreatedAt())
                .build();
    }
}
