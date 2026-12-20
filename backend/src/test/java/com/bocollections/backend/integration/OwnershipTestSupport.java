package com.bocollections.backend.integration;

import com.bocollections.backend.service.VisualScanServiceTestStubs;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Shared fixtures for the authorization regression tests (Q2): generic HTTP calls with any
 * method/token and builders that create user-owned data for a freshly registered user.
 */
abstract class OwnershipTestSupport extends AbstractIntegrationTest {

    static final ObjectMapper JSON = new ObjectMapper();
    /** 1x1 PNG. The storage layer does not inspect the bytes. */
    static final String IMAGE_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

    @BeforeEach
    void stubMimeParsing() {
        // Mocks are reset after each test, so this must run before each one.
        VisualScanServiceTestStubs.stubParseMime(visualScanService);
    }

    /** Any method, any user (null token = anonymous). Never throws on 4xx/5xx. */
    protected ResponseEntity<String> call(String token, String method, String uri, Object body) {
        RestClient.RequestBodySpec spec = http().method(HttpMethod.valueOf(method)).uri(uri);
        if (token != null) {
            spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        if (body != null) {
            spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.retrieve().toEntity(String.class);
    }

    protected JsonNode json(ResponseEntity<String> response) {
        try {
            return JSON.readTree(response.getBody());
        } catch (Exception e) {
            throw new AssertionError("Not JSON (status " + response.getStatusCode() + "): " + response.getBody(), e);
        }
    }

    protected JsonNode callOk(String token, String method, String uri, Object body) {
        ResponseEntity<String> r = call(token, method, uri, body);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("%s %s -> %s %s", method, uri, r.getStatusCode(), r.getBody()).isTrue();
        return r.getBody() == null || r.getBody().isBlank() ? null : json(r);
    }

    static String keyOf(String mediaUrl) {
        assertThat(mediaUrl).startsWith("/media/");
        return mediaUrl.substring("/media/".length());
    }

    static Map<String, Object> photoBody(String angle) {
        return Map.of("photos", List.of(Map.of("imageBase64", IMAGE_B64, "imageMimeType", "image/jpeg", "angle", angle)));
    }

    // --- shared resources ---

    protected long createCollection(String token) {
        return callOk(token, "POST", "/collections", Map.of("name", "Q2 " + UUID.randomUUID())).get("id").asLong();
    }

    protected long createItem(String token) {
        return callOk(token, "POST", "/items",
                Map.of("category", "AUDIO", "format", "VINYL", "title", "Q2 item " + UUID.randomUUID())).get("id").asLong();
    }

    // --- scan sessions ---

    /** Everything user A owns in the scan-session tree. */
    record ScanData(AuthTokens owner, long collectionId, long sessionId, long draftId, long draft2Id,
                    long photoId, String photoKey) {}

    protected ScanData createScanData(AuthTokens owner) {
        long collectionId = createCollection(owner.accessToken());
        long sessionId = callOk(owner.accessToken(), "POST", "/scan-sessions", Map.of("collectionId", collectionId)).get("id").asLong();
        JsonNode draft = callOk(owner.accessToken(), "POST", "/scan-sessions/" + sessionId + "/drafts", Map.of(
                "matchKind", "MANUAL", "title", "Original", "category", "AUDIO", "format", "CD",
                "photos", List.of(
                        Map.of("imageBase64", IMAGE_B64, "imageMimeType", "image/jpeg", "angle", "FRONT"),
                        Map.of("imageBase64", IMAGE_B64, "imageMimeType", "image/jpeg", "angle", "BACK"))));
        JsonNode draft2 = callOk(owner.accessToken(), "POST", "/scan-sessions/" + sessionId + "/drafts", Map.of(
                "matchKind", "MANUAL", "title", "Original two", "category", "AUDIO", "format", "CD"));
        JsonNode photo = draft.get("photos").get(0);
        return new ScanData(owner, collectionId, sessionId, draft.get("id").asLong(), draft2.get("id").asLong(),
                photo.get("id").asLong(), keyOf(photo.get("url").asText()));
    }

    // --- thrift sessions ---

    record ThriftData(AuthTokens owner, long sessionId, long sightingId, long sightingPhotoId,
                      String sightingPhotoKey, long shelfPhotoId, String shelfPhotoKey) {}

    protected ThriftData createThriftData(AuthTokens owner) {
        String t = owner.accessToken();
        long sessionId = callOk(t, "POST", "/thrift-sessions", Map.of("location", "Q2 shop")).get("id").asLong();
        callOk(t, "POST", "/thrift-sessions/" + sessionId + "/classify", Map.of(
                "title", "Q2 sighting " + UUID.randomUUID(), "category", "AUDIO", "format", "CD",
                "imageBase64", IMAGE_B64, "imageMimeType", "image/jpeg"));
        JsonNode sighting = callOk(t, "GET", "/thrift-sessions/" + sessionId + "/sightings", null).get(0);
        JsonNode sPhoto = sighting.get("photos").get(0);
        JsonNode shelf = callOk(t, "POST", "/thrift-sessions/" + sessionId + "/shelf/photos",
                Map.of("imageBase64", IMAGE_B64, "imageMimeType", "image/jpeg"));
        return new ThriftData(owner, sessionId, sighting.get("id").asLong(), sPhoto.get("id").asLong(),
                keyOf(sPhoto.get("url").asText()), shelf.get("id").asLong(), keyOf(shelf.get("url").asText()));
    }

    static boolean isDeniedOrHidden(int status) {
        return status == 403 || status == 404;
    }
}
