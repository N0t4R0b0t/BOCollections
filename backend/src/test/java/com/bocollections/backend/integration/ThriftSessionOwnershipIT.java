package com.bocollections.backend.integration;

import com.bocollections.backend.dto.ExtractResponse;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Disabled;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * User B against user A's thrift sessions, sightings, sighting photos and shelf photos
 * (ThriftSessionController). Same two variants as ScanSessionOwnershipIT: A's session id, and B's
 * own session id combined with A's sighting/photo ids.
 */
class ThriftSessionOwnershipIT extends OwnershipTestSupport {

    /** {s}=session {sg}=sighting {sp}=sighting photo {sh}=shelf photo. */
    static Stream<Arguments> operations() {
        Map<String, Object> img = Map.of("imageBase64", IMAGE_B64, "imageMimeType", "image/jpeg");
        List<Object[]> ops = List.of(
                new Object[] {"get session", "GET", "/thrift-sessions/{s}", null},
                new Object[] {"close session", "PATCH", "/thrift-sessions/{s}", Map.of("status", "CLOSED")},
                new Object[] {"delete session", "DELETE", "/thrift-sessions/{s}", null},
                new Object[] {"list sightings", "GET", "/thrift-sessions/{s}/sightings", null},
                new Object[] {"scan shelf", "POST", "/thrift-sessions/{s}/scan", img},
                new Object[] {"analyze shelf", "POST", "/thrift-sessions/{s}/shelf/analyze", Map.of("photos", List.of(img))},
                new Object[] {"classify", "POST", "/thrift-sessions/{s}/classify", Map.of("title", "Injected sighting")},
                new Object[] {"save shelf photo", "POST", "/thrift-sessions/{s}/shelf/photos", img},
                new Object[] {"list shelf photos", "GET", "/thrift-sessions/{s}/shelf/photos", null},
                new Object[] {"analyze stored shelf photo", "POST", "/thrift-sessions/{s}/shelf/photos/{sh}/analyze", null},
                new Object[] {"retry shelf photo", "POST", "/thrift-sessions/{s}/shelf/photos/{sh}/retry", null},
                new Object[] {"reprocess all shelf photos", "POST", "/thrift-sessions/{s}/shelf/photos/reprocess-all", null},
                new Object[] {"delete shelf photo", "DELETE", "/thrift-sessions/{s}/shelf/photos/{sh}", null},
                new Object[] {"add sighting photos", "POST", "/thrift-sessions/{s}/sightings/{sg}/photos", Map.of("photos", List.of(img))},
                new Object[] {"delete sighting photo", "DELETE", "/thrift-sessions/{s}/sightings/{sg}/photos/{sp}", null},
                new Object[] {"update sighting", "PATCH", "/thrift-sessions/{s}/sightings/{sg}", Map.of("title", "Hacked")});
        // The cross-session variant only makes sense when the path names a child of the session.
        return ops.stream().flatMap(o -> ((String) o[2]).matches(".*\\{(sg|sp|sh)}.*")
                ? Stream.of(Arguments.of(o[0] + " (foreign session)", o[1], o[2], o[3], false),
                            Arguments.of(o[0] + " (cross-session)", o[1], o[2], o[3], true))
                : Stream.of(Arguments.of(o[0], o[1], o[2], o[3], false)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("operations")
    void otherUserCannotTouchAnotherUsersThriftData(String name, String method, String path, Object body, boolean crossSession) {
        ThriftData a = createThriftData(registerUser());
        AuthTokens b = registerUser();
        long bSession = callOk(b.accessToken(), "POST", "/thrift-sessions", Map.of("location", "B's shop")).get("id").asLong();

        ResponseEntity<String> attack = call(b.accessToken(), method, fill(path, crossSession ? bSession : a.sessionId(), a), body);
        assertThat(attack.getStatusCode().value()).as("%s as B -> %s", name, attack.getBody()).isIn(403, 404);

        assertOwnerDataIntact(a);
        // Nothing leaked into or out of B's own session.
        assertThat(callOk(b.accessToken(), "GET", "/thrift-sessions/" + bSession + "/sightings", null)).isEmpty();
        assertThat(callOk(b.accessToken(), "GET", "/thrift-sessions/" + bSession + "/shelf/photos", null)).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("operations")
    void anonymousCallerIsRejected(String name, String method, String path, Object body, boolean crossSession) {
        if (crossSession) {
            return;
        }
        ThriftData fake = new ThriftData(null, 1, 1, 1, "k", 1, "k");
        assertThat(call(null, method, fill(path, 1, fake), body).getStatusCode().value()).as(name).isEqualTo(401);
    }

    /**
     * BUG: reextractSighting only checks that the session belongs to the caller, never that the
     * sighting belongs to that session, so B can pass their own session id with A's sighting id
     * and have A's photos run through the vision model and the result returned. Disabled until
     * fixed in ThriftSessionService.reextractSighting (add findSightingOrThrow(sessionId, sightingId)).
     */

    @Disabled("BUG: ThriftSessionService.reextractSighting does not verify the sighting belongs to the session (IDOR)")
    @Test
    void reextractSightingThroughOwnSessionDoesNotReadForeignSightingPhotos() {
        ThriftData a = createThriftData(registerUser());
        AuthTokens b = registerUser();
        long bSession = callOk(b.accessToken(), "POST", "/thrift-sessions", Map.of("location", "B's shop")).get("id").asLong();
        when(visualScanService.extract(any())).thenReturn(ExtractResponse.builder().title("LEAKED from A's photo").build());

        ResponseEntity<String> attack = call(b.accessToken(), "POST",
                "/thrift-sessions/" + bSession + "/sightings/" + a.sightingId() + "/reextract", null);

        assertThat(attack.getStatusCode().value()).as("body %s", attack.getBody()).isIn(403, 404);
        verify(visualScanService, never()).extract(any());
    }

    @Test
    void reextractSightingForeignSessionIsDenied() {
        ThriftData a = createThriftData(registerUser());
        AuthTokens b = registerUser();
        ResponseEntity<String> attack = call(b.accessToken(), "POST",
                "/thrift-sessions/" + a.sessionId() + "/sightings/" + a.sightingId() + "/reextract", null);
        assertThat(attack.getStatusCode().value()).isIn(403, 404);
        verify(visualScanService, never()).extract(any());
    }

    @Test
    void searchAndListOnlyReturnOwnData() {
        ThriftData a = createThriftData(registerUser());
        AuthTokens b = registerUser();
        // B has the same-looking data, so a missing userId filter would show up here.
        createThriftData(b);

        JsonNode mine = callOk(a.owner().accessToken(), "GET", "/thrift-sessions/search?q=sighting", null);
        assertThat(mine).isNotEmpty();
        mine.forEach(s -> assertThat(s.get("sessionId").asLong()).isEqualTo(a.sessionId()));
        JsonNode theirs = callOk(b.accessToken(), "GET", "/thrift-sessions/search?q=sighting", null);
        assertThat(theirs).isNotEmpty();
        theirs.forEach(s -> assertThat(s.get("sessionId").asLong()).isNotEqualTo(a.sessionId()));
        assertThat(callOk(b.accessToken(), "GET", "/thrift-sessions", null).findValuesAsText("id")).doesNotContain(String.valueOf(a.sessionId()));
        assertThat(call(null, "GET", "/thrift-sessions/search?q=x", null).getStatusCode().value()).isEqualTo(401);
        assertThat(call(null, "GET", "/thrift-sessions", null).getStatusCode().value()).isEqualTo(401);
        assertThat(call(null, "POST", "/thrift-sessions", Map.of("location", "x")).getStatusCode().value()).isEqualTo(401);
    }

    @Test
    void ownerStillHasFullAccess() {
        ThriftData a = createThriftData(registerUser());
        String t = a.owner().accessToken();
        assertThat(callOk(t, "GET", "/thrift-sessions/" + a.sessionId(), null).get("id").asLong()).isEqualTo(a.sessionId());
        assertThat(callOk(t, "PATCH", "/thrift-sessions/" + a.sessionId() + "/sightings/" + a.sightingId(), Map.of("title", "Renamed")).get("title").asText())
                .isEqualTo("Renamed");
        assertThat(callOk(t, "GET", "/thrift-sessions/" + a.sessionId() + "/shelf/photos", null)).hasSize(1);
    }

    private void assertOwnerDataIntact(ThriftData a) {
        String t = a.owner().accessToken();
        assertThat(callOk(t, "GET", "/thrift-sessions/" + a.sessionId(), null).get("status").asText()).isEqualTo("OPEN");
        JsonNode sightings = callOk(t, "GET", "/thrift-sessions/" + a.sessionId() + "/sightings", null);
        assertThat(sightings).hasSize(1);
        assertThat(sightings.get(0).get("title").asText()).startsWith("Q2 sighting");
        assertThat(sightings.get(0).get("photos")).hasSize(1);
        assertThat(callOk(t, "GET", "/thrift-sessions/" + a.sessionId() + "/shelf/photos", null)).hasSize(1);
        // The stored bytes are still served.
        assertThat(call(t, "GET", "/media/" + a.sightingPhotoKey(), null).getStatusCode().value()).isEqualTo(200);
        assertThat(call(t, "GET", "/media/" + a.shelfPhotoKey(), null).getStatusCode().value()).isEqualTo(200);
    }

    private static String fill(String path, long session, ThriftData a) {
        return path.replace("{s}", String.valueOf(session))
                .replace("{sg}", String.valueOf(a.sightingId()))
                .replace("{sp}", String.valueOf(a.sightingPhotoId()))
                .replace("{sh}", String.valueOf(a.shelfPhotoId()));
    }
}
