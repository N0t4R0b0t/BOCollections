package com.bocollections.backend.integration;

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

/**
 * User B against user A's scan sessions, drafts and draft photos (ScanSessionController).
 * Each operation is tried twice: against A's session id, and "cross-session" through B's own
 * session id with A's draft/photo ids (the classic IDOR where only the session is checked).
 */
class ScanSessionOwnershipIT extends OwnershipTestSupport {

    private static final Map<String, Object> PNG = Map.of("imageBase64", IMAGE_B64, "imageMimeType", "image/jpeg", "angle", "BACK");

    /** name, method, path ({s}=session {d}=draft {d2}=second draft {p}=photo), body. */
    static Stream<Arguments> operations() {
        List<Object[]> ops = List.of(
                new Object[] {"get session", "GET", "/scan-sessions/{s}", null},
                new Object[] {"close session", "PATCH", "/scan-sessions/{s}", Map.of("status", "CLOSED")},
                new Object[] {"delete session", "DELETE", "/scan-sessions/{s}", null},
                new Object[] {"list drafts", "GET", "/scan-sessions/{s}/drafts", null},
                new Object[] {"create draft", "POST", "/scan-sessions/{s}/drafts", Map.of("matchKind", "MANUAL", "title", "Injected")},
                new Object[] {"update draft", "PUT", "/scan-sessions/{s}/drafts/{d}", Map.of("title", "Hacked")},
                new Object[] {"approve draft", "POST", "/scan-sessions/{s}/drafts/{d}/approve", null},
                new Object[] {"delete draft", "DELETE", "/scan-sessions/{s}/drafts/{d}", null},
                new Object[] {"delete draft photo", "DELETE", "/scan-sessions/{s}/drafts/{d}/photos/{p}", null},
                new Object[] {"add draft photos", "POST", "/scan-sessions/{s}/drafts/{d}/photos", Map.of("photos", List.of(PNG))},
                new Object[] {"photo angle", "PATCH", "/scan-sessions/{s}/drafts/{d}/photos/{p}", Map.of("angle", "SPINE")},
                new Object[] {"photo order", "PATCH", "/scan-sessions/{s}/drafts/{d}/photos/order", Map.of("photoIds", List.of(1))},
                new Object[] {"reextract draft", "POST", "/scan-sessions/{s}/drafts/{d}/reextract", null},
                new Object[] {"merge drafts", "POST", "/scan-sessions/{s}/drafts/merge", Map.of("primaryDraftId", "{d}", "secondaryDraftId", "{d2}")});
        // The cross-session variant only makes sense when the path names a child of the session.
        return ops.stream().flatMap(o -> ((String) o[2]).contains("{d}")
                ? Stream.of(Arguments.of(o[0] + " (foreign session)", o[1], o[2], o[3], false),
                            Arguments.of(o[0] + " (cross-session)", o[1], o[2], o[3], true))
                : Stream.of(Arguments.of(o[0], o[1], o[2], o[3], false)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("operations")
    void otherUserCannotTouchAnotherUsersScanData(String name, String method, String path, Object body, boolean crossSession) {
        ScanData a = createScanData(registerUser());
        AuthTokens b = registerUser();
        long bSession = callOk(b.accessToken(), "POST", "/scan-sessions", Map.of("collectionId", a.collectionId())).get("id").asLong();

        String uri = fill(path, crossSession ? bSession : a.sessionId(), a);
        Object payload = fillBody(body, a);

        ResponseEntity<String> attack = call(b.accessToken(), method, uri, payload);
        assertThat(attack.getStatusCode().value()).as("%s as B -> %s", name, attack.getBody()).isIn(403, 404);

        // A's data is exactly as it was.
        JsonNode drafts = callOk(a.owner().accessToken(), "GET", "/scan-sessions/" + a.sessionId() + "/drafts", null);
        assertThat(drafts).hasSize(2);
        JsonNode first = null;
        for (JsonNode d : drafts) {
            if (d.get("id").asLong() == a.draftId()) first = d;
        }
        assertThat(first).isNotNull();
        assertThat(first.get("title").asText()).isEqualTo("Original");
        assertThat(first.get("photos")).hasSize(2);
        assertThat(callOk(a.owner().accessToken(), "GET", "/scan-sessions/" + a.sessionId(), null).get("status").asText()).isEqualTo("OPEN");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("operations")
    void anonymousCallerIsRejected(String name, String method, String path, Object body, boolean crossSession) {
        if (crossSession) {
            return; // identical request for an anonymous caller
        }
        assertThat(call(null, method, fill(path, 1, new ScanData(null, 1, 1, 1, 2, 1, "k")), fillBody(body, new ScanData(null, 1, 1, 1, 2, 1, "k"))).getStatusCode().value())
                .as(name).isEqualTo(401);
    }

    @Test
    void ownerStillHasFullAccess() {
        ScanData a = createScanData(registerUser());
        String t = a.owner().accessToken();
        assertThat(callOk(t, "GET", "/scan-sessions/" + a.sessionId(), null).get("id").asLong()).isEqualTo(a.sessionId());
        assertThat(callOk(t, "PUT", "/scan-sessions/" + a.sessionId() + "/drafts/" + a.draftId(), Map.of("title", "Renamed")).get("title").asText()).isEqualTo("Renamed");
        assertThat(callOk(t, "GET", "/scan-sessions", null).findValuesAsText("id")).contains(String.valueOf(a.sessionId()));
    }

    @Test
    void sessionListOnlyContainsOwnSessions() {
        ScanData a = createScanData(registerUser());
        AuthTokens b = registerUser();
        assertThat(callOk(b.accessToken(), "GET", "/scan-sessions", null)).isEmpty();
        assertThat(callOk(a.owner().accessToken(), "GET", "/scan-sessions", null)).isNotEmpty();
    }

    private static String fill(String path, long session, ScanData a) {
        return path.replace("{s}", String.valueOf(session))
                .replace("{d2}", String.valueOf(a.draft2Id()))
                .replace("{d}", String.valueOf(a.draftId()))
                .replace("{p}", String.valueOf(a.photoId()));
    }

    @SuppressWarnings("unchecked")
    private static Object fillBody(Object body, ScanData a) {
        if (body instanceof Map<?, ?> m && m.containsKey("primaryDraftId")) {
            return Map.of("primaryDraftId", a.draftId(), "secondaryDraftId", a.draft2Id());
        }
        if (body instanceof Map<?, ?> m && m.containsKey("photoIds")) {
            return Map.of("photoIds", List.of(a.photoId()));
        }
        return body;
    }
}
