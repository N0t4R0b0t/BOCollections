package com.bocollections.backend.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Serves an APK from a local `./gradlew assembleDebug` run (see README's local-build
 * instructions), so a phone on the same dev server can grab a fresh build without waiting on a
 * release. Registered only under the `local` profile: in any other deployment the route does not
 * exist. It is unauthenticated (see SecurityConfiguration) because a plain browser tab on the
 * phone cannot attach an auth header. The frontend link is gated on import.meta.env.DEV.
 */
@RestController
@RequestMapping("/debug")
@Profile("local")
public class LocalApkController {

    @Value("${app.local-apk-path:./data/local-apk/bocollections-debug.apk}")
    private String localApkPath;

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
