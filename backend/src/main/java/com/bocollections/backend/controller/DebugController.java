package com.bocollections.backend.controller;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * Grab-bag of dev-only endpoints that don't fit anywhere else — permitAll (see
 * SecurityConfiguration) since some of these need to work pre-login or from a plain browser tab
 * with no way to attach an auth header.
 */
@RestController
@RequestMapping("/debug")
@Slf4j
public class DebugController {

    // Set by a local `./gradlew assembleDebug` run (see README's local-build instructions) — lets
    // a phone on the same dev server grab a fresh APK without waiting on a GitHub Actions release.
    // Left unset/missing in any real deployment, where this 404s and the frontend never surfaces
    // it anyway (see MobileHeader's import.meta.env.DEV gate).
    @Value("${app.local-apk-path:./data/local-apk/bocollections-debug.apk}")
    private String localApkPath;

    @PostMapping("/log")
    public ResponseEntity<Void> log(@RequestBody Map<String, Object> body) {
        log.info("[client-debug] {}", body);
        return ResponseEntity.ok().build();
    }

    @GetMapping("/local-apk")
    public ResponseEntity<FileSystemResource> downloadLocalApk() {
        Path path = Path.of(localApkPath);
        if (!Files.exists(path)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/vnd.android.package-archive"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("bocollections-debug.apk").build().toString())
                .body(new FileSystemResource(path));
    }
}
