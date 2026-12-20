package com.bocollections.backend.integration;

import com.bocollections.backend.dto.ExtractResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Shared household data (items, item photos, collections, entries, wishlist) is reachable by every
 * authenticated user and by nobody anonymous. Also covers the remaining controllers: scan,
 * settings, auth edge cases, and the local-only APK route.
 */
class SharedResourcesIT extends OwnershipTestSupport {

    /** Every authenticated endpoint outside the user-owned trees. Id 1 is fine: auth fails first. */
    static Stream<Arguments> authenticatedEndpoints() {
        Map<String, Object> item = Map.of("category", "AUDIO", "format", "CD", "title", "x");
        return Stream.of(
                Arguments.of("GET", "/collections", null),
                Arguments.of("GET", "/collections/1", null),
                Arguments.of("POST", "/collections", Map.of("name", "x")),
                Arguments.of("PUT", "/collections/1", Map.of("name", "x")),
                Arguments.of("DELETE", "/collections/1", null),
                Arguments.of("GET", "/collections/1/entries", null),
                Arguments.of("POST", "/collections/1/entries", Map.of("itemId", 1)),
                Arguments.of("PUT", "/collections/1/entries/1", Map.of("itemId", 1)),
                Arguments.of("DELETE", "/collections/1/entries/1", null),
                Arguments.of("GET", "/collections/1/export/excel", null),
                Arguments.of("GET", "/collections/1/export/json", null),
                Arguments.of("POST", "/collections/1/import/json", Map.of()),
                Arguments.of("GET", "/collections/1/wishlist", null),
                Arguments.of("POST", "/collections/1/wishlist", Map.of("type", "TITLE", "value", "x")),
                Arguments.of("DELETE", "/collections/1/wishlist/1", null),
                Arguments.of("GET", "/items", null),
                Arguments.of("GET", "/items/facets", null),
                Arguments.of("GET", "/items/1", null),
                Arguments.of("GET", "/items/barcode/123", null),
                Arguments.of("POST", "/items", item),
                Arguments.of("PUT", "/items/1", item),
                Arguments.of("PATCH", "/items/1", Map.of("title", "x")),
                Arguments.of("DELETE", "/items/1", null),
                Arguments.of("POST", "/items/1/photos", photoBody("FRONT")),
                Arguments.of("DELETE", "/items/1/photos/1", null),
                Arguments.of("PATCH", "/items/1/photos/1", Map.of("angle", "BACK")),
                Arguments.of("PATCH", "/items/1/photos/order", Map.of("photoIds", List.of(1))),
                Arguments.of("POST", "/items/1/reextract", null),
                Arguments.of("GET", "/scan/barcode/9780743273565", null),
                Arguments.of("POST", "/scan/verify", Map.of()),
                Arguments.of("POST", "/scan/extract", Map.of()),
                Arguments.of("DELETE", "/settings/scanner-cache", null),
                Arguments.of("GET", "/settings/logs/tail", null),
                Arguments.of("GET", "/settings/logs/download", null),
                Arguments.of("GET", "/settings/app", null),
                Arguments.of("PATCH", "/settings/app", Map.of("registrationEnabled", true)),
                Arguments.of("GET", "/settings/users", null),
                Arguments.of("PATCH", "/settings/users/1", Map.of("status", "ACTIVE")));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("authenticatedEndpoints")
    void anonymousCallerIsRejected(String method, String path, Object body) {
        assertThat(call(null, method, path, body).getStatusCode().value()).isEqualTo(401);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("authenticatedEndpoints")
    void refreshTokenDoesNotAuthenticate(String method, String path, Object body) {
        AuthTokens u = registerUser();
        assertThat(call(u.refreshToken(), method, path, body).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void collectionsAndEntriesAreSharedBetweenUsers() {
        AuthTokens a = registerUser();
        AuthTokens b = registerUser();
        long collectionId = createCollection(a.accessToken());
        long itemId = createItem(a.accessToken());
        String c = "/collections/" + collectionId;

        assertThat(callOk(b.accessToken(), "GET", "/collections", null).findValuesAsText("id")).contains(String.valueOf(collectionId));
        assertThat(callOk(b.accessToken(), "GET", c, null).get("id").asLong()).isEqualTo(collectionId);

        long entryId = callOk(a.accessToken(), "POST", c + "/entries", Map.of("itemId", itemId, "condition", "GOOD")).get("id").asLong();
        assertThat(callOk(b.accessToken(), "GET", c + "/entries", null).get("content")).hasSize(1);
        assertThat(callOk(b.accessToken(), "PUT", c + "/entries/" + entryId, Map.of("itemId", itemId, "condition", "MINT")).get("condition").asText())
                .isEqualTo("MINT");
        assertThat(call(b.accessToken(), "GET", c + "/export/json", null).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<String> excel = call(b.accessToken(), "GET", c + "/export/excel", null);
        assertThat(excel.getStatusCode().value()).isEqualTo(200);

        assertThat(callOk(b.accessToken(), "PUT", c, Map.of("name", "Renamed by B")).get("name").asText()).isEqualTo("Renamed by B");
        assertThat(call(b.accessToken(), "DELETE", c + "/entries/" + entryId, null).getStatusCode().value()).isEqualTo(204);
        assertThat(call(b.accessToken(), "DELETE", c, null).getStatusCode().value()).isEqualTo(204);
        assertThat(call(a.accessToken(), "GET", c, null).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void wishlistIsSharedBetweenUsers() {
        AuthTokens a = registerUser();
        AuthTokens b = registerUser();
        long collectionId = createCollection(a.accessToken());
        String w = "/collections/" + collectionId + "/wishlist";

        long id = callOk(a.accessToken(), "POST", w, Map.of("type", "TITLE", "value", "Blade Runner")).get("id").asLong();
        assertThat(callOk(b.accessToken(), "GET", w, null).findValuesAsText("value")).contains("Blade Runner");
        assertThat(call(b.accessToken(), "DELETE", w + "/" + id, null).getStatusCode().value()).isEqualTo(204);
        assertThat(callOk(a.accessToken(), "GET", w, null)).isEmpty();
        // wishlist rows are scoped to their collection, not just their id
        long other = createCollection(a.accessToken());
        long id2 = callOk(a.accessToken(), "POST", w, Map.of("type", "PERSON", "value", "X")).get("id").asLong();
        assertThat(call(b.accessToken(), "DELETE", "/collections/" + other + "/wishlist/" + id2, null).getStatusCode().value()).isEqualTo(404);
        // CollectionService.assertExists reports a missing collection as 403, not 404.
        assertThat(call(b.accessToken(), "GET", "/collections/999999999/wishlist", null).getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void itemsAndItemPhotosAreSharedBetweenUsers() {
        AuthTokens a = registerUser();
        AuthTokens b = registerUser();
        long itemId = createItem(a.accessToken());
        String i = "/items/" + itemId;

        assertThat(callOk(b.accessToken(), "GET", i, null).get("id").asLong()).isEqualTo(itemId);
        assertThat(callOk(b.accessToken(), "PATCH", i, Map.of("title", "Patched by B")).get("title").asText()).isEqualTo("Patched by B");

        JsonNode withPhoto = callOk(b.accessToken(), "POST", i + "/photos", photoBody("FRONT"));
        long photoId = withPhoto.get("photos").get(0).get("id").asLong();
        assertThat(callOk(a.accessToken(), "PATCH", i + "/photos/" + photoId, Map.of("angle", "BACK")).get("photos").get(0).get("angle").asText()).isEqualTo("BACK");
        assertThat(call(a.accessToken(), "POST", i + "/reextract", null).getStatusCode().value()).isEqualTo(200);
        assertThat(callOk(b.accessToken(), "DELETE", i + "/photos/" + photoId, null).get("photos")).isEmpty();

        assertThat(callOk(b.accessToken(), "GET", "/items?q=Patched", null).get("content")).isNotEmpty();
        assertThat(call(b.accessToken(), "GET", "/items/facets", null).getStatusCode().value()).isEqualTo(200);
        assertThat(call(b.accessToken(), "DELETE", i, null).getStatusCode().value()).isEqualTo(204);
        assertThat(call(a.accessToken(), "GET", i, null).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void scanEndpointsWorkForAnyAuthenticatedUser() {
        AuthTokens a = registerUser();
        when(visualScanService.extract(any())).thenReturn(ExtractResponse.builder().title("T").build());
        JsonNode lookup = callOk(a.accessToken(), "GET", "/scan/barcode/9780743273565", null);
        assertThat(lookup.get("source").asText()).isEqualTo("NOT_FOUND");
        assertThat(callOk(a.accessToken(), "POST", "/scan/extract", Map.of("imagesBase64", List.of(IMAGE_B64))).get("title").asText()).isEqualTo("T");
        // validation, not a server error
        assertThat(call(a.accessToken(), "POST", "/scan/extract", Map.of()).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void settingsAreReachableByAnyAuthenticatedUserButNotChangeableOnSelf() {
        AuthTokens a = registerUser();
        assertThat(callOk(a.accessToken(), "GET", "/settings/app", null).has("registrationEnabled")).isTrue();
        assertThat(callOk(a.accessToken(), "GET", "/settings/users", null).findValuesAsText("email")).contains(a.email());
        assertThat(call(a.accessToken(), "PATCH", "/settings/users/" + a.userId(), Map.of("status", "DISABLED")).getStatusCode().value()).isEqualTo(409);
        assertThat(call(a.accessToken(), "PATCH", "/settings/users/" + a.userId(), Map.of("status", "bogus")).getStatusCode().value()).isEqualTo(400);
        assertThat(call(a.accessToken(), "PATCH", "/settings/users/999999999", Map.of("status", "ACTIVE")).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void authEndpointsRejectBadInput() {
        AuthTokens a = registerUser();
        // AuthService reports bad credentials and invalid refresh tokens as ForbiddenException (403).
        assertThat(call(null, "POST", "/auth/login", Map.of("email", a.email(), "password", "wrong-password-xx")).getStatusCode().value()).isEqualTo(403);
        assertThat(call(null, "POST", "/auth/login", Map.of()).getStatusCode().value()).isEqualTo(400);
        assertThat(call(null, "POST", "/auth/register", Map.of("email", a.email(), "password", TEST_PASSWORD, "displayName", "dup")).getStatusCode().value()).isEqualTo(409);
        assertThat(call(null, "POST", "/auth/register", Map.of("email", "not-an-email", "password", TEST_PASSWORD, "displayName", "x")).getStatusCode().value()).isEqualTo(400);
        assertThat(call(null, "POST", "/auth/refresh", Map.of("refreshToken", "garbage")).getStatusCode().value()).isEqualTo(403);
        // an access token is not a refresh token
        assertThat(call(null, "POST", "/auth/refresh", Map.of("refreshToken", a.accessToken())).getStatusCode().value()).isEqualTo(403);
    }

    @Test
    void localApkRouteDoesNotExistOutsideTheLocalProfile() {
        assertThat(call(null, "GET", "/debug/local-apk", null).getStatusCode().value()).isEqualTo(404);
    }
}
