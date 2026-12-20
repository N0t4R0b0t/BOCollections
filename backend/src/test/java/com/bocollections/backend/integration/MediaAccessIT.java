package com.bocollections.backend.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * GET /media/{key}: user-owned photos (scan draft, thrift sighting, thrift shelf) are served only
 * to their owner, item photos to any authenticated user. Both credential routes are exercised, the
 * Authorization header and the {@code ?token=} query parameter used by {@code <img>} tags.
 */
class MediaAccessIT extends OwnershipTestSupport {

    @ParameterizedTest
    @ValueSource(strings = {"draft", "sighting", "shelf"})
    void userOwnedPhotosAreServedOnlyToTheirOwner(String kind) {
        AuthTokens a = registerUser();
        AuthTokens b = registerUser();
        String key = switch (kind) {
            case "draft" -> createScanData(a).photoKey();
            case "sighting" -> createThriftData(a).sightingPhotoKey();
            default -> createThriftData(a).shelfPhotoKey();
        };
        String path = "/media/" + key;

        // owner: header and query token
        ResponseEntity<String> byHeader = call(a.accessToken(), "GET", path, null);
        assertThat(byHeader.getStatusCode().value()).isEqualTo(200);
        assertThat(call(null, "GET", path + "?token=" + a.accessToken(), null).getStatusCode().value()).isEqualTo(200);

        // other user: header and query token
        assertThat(call(b.accessToken(), "GET", path, null).getStatusCode().value()).isIn(403, 404);
        assertThat(call(null, "GET", path + "?token=" + b.accessToken(), null).getStatusCode().value()).isIn(403, 404);

        // anonymous, garbage token, and a refresh token (only access tokens authenticate)
        assertThat(call(null, "GET", path, null).getStatusCode().value()).isEqualTo(401);
        assertThat(call(null, "GET", path + "?token=garbage", null).getStatusCode().value()).isEqualTo(401);
        assertThat(call(null, "GET", path + "?token=" + a.refreshToken(), null).getStatusCode().value()).isEqualTo(401);
        assertThat(call(a.refreshToken(), "GET", path, null).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void itemPhotosAreSharedCatalogueDataForAnyAuthenticatedUser() {
        AuthTokens a = registerUser();
        AuthTokens b = registerUser();
        long itemId = createItem(a.accessToken());
        String url = callOk(a.accessToken(), "POST", "/items/" + itemId + "/photos", photoBody("FRONT"))
                .get("photos").get(0).get("url").asText();
        String path = "/media/" + keyOf(url);

        assertThat(call(b.accessToken(), "GET", path, null).getStatusCode().value()).isEqualTo(200);
        assertThat(call(null, "GET", path + "?token=" + b.accessToken(), null).getStatusCode().value()).isEqualTo(200);
        assertThat(call(null, "GET", path, null).getStatusCode().value()).isEqualTo(401);
        assertThat(call(null, "GET", path + "?token=" + b.refreshToken(), null).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void unknownOrMalformedKeysAreNotFoundNeverServerErrors() {
        AuthTokens a = registerUser();
        assertThat(call(a.accessToken(), "GET", "/media/" + UUID.randomUUID() + ".jpg", null).getStatusCode().value()).isEqualTo(404);
        assertThat(call(a.accessToken(), "GET", "/media/not-a-key", null).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void queryTokenIsOnlyHonouredUnderMedia() {
        AuthTokens a = registerUser();
        assertThat(call(null, "GET", "/collections?token=" + a.accessToken(), null).getStatusCode().value()).isEqualTo(401);
        assertThat(call(null, "GET", "/scan-sessions?token=" + a.accessToken(), null).getStatusCode().value()).isEqualTo(401);
    }
}
