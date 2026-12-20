package com.bocollections.backend.service.lookup;

import com.bocollections.backend.dto.LookupResult;
import com.bocollections.backend.entity.MediaCategory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MusicBrainzServiceTest {

    @Mock private RestClient restClient;
    @Mock private RestClient.RequestHeadersUriSpec requestHeadersUriSpec;
    @Mock private RestClient.RequestHeadersSpec requestHeadersSpec;
    @Mock private RestClient.ResponseSpec responseSpec;

    private MusicBrainzService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(restClient.get()).thenReturn(requestHeadersUriSpec);
        org.mockito.Mockito.lenient().when(requestHeadersUriSpec.uri(anyString(), any(Object[].class))).thenReturn(requestHeadersSpec);
        org.mockito.Mockito.lenient().when(requestHeadersSpec.retrieve()).thenReturn(responseSpec);
        service = new MusicBrainzService(restClient, new ObjectMapper());
        // Real production interval is 1.1 s; keep the suite fast.
        ReflectionTestUtils.setField(service, "throttle", new Throttle(0));
    }

    @Test
    void lookupByBarcode_parsesSearchAndTracklistFixtures() throws Exception {
        when(responseSpec.body(String.class))
                .thenReturn(OpenLibraryServiceTest.fixture("musicbrainz-search.json"))
                .thenReturn(OpenLibraryServiceTest.fixture("musicbrainz-release.json"));

        LookupResult r = service.lookupByBarcode("602547").orElseThrow();

        assertThat(r.getSource()).isEqualTo("MUSICBRAINZ");
        assertThat(r.getCategory()).isEqualTo(MediaCategory.AUDIO);
        assertThat(r.getTitle()).isEqualTo("Abbey Road");
        assertThat(r.getFormat()).isEqualTo("Vinyl");
        assertThat(r.getPublisher()).isEqualTo("Apple Records");
        assertThat(r.getReleaseYear()).isEqualTo(1969);
        assertThat(r.getExternalId()).isEqualTo("abc-123");
        assertThat(r.getCoverUrl()).isEqualTo("https://coverartarchive.org/release/abc-123/front-250");
        assertThat(r.getMetadata())
                .contains("\"artist\":\"The Beatles\"")
                .contains("\"tracklist\":[\"Come Together\",\"Something\",\"Her Majesty\"]");
    }

    @Test
    void lookupByBarcode_lowScoreIsRejected() {
        when(responseSpec.body(String.class)).thenReturn("{\"releases\":[{\"id\":\"x\",\"score\":69,\"title\":\"Nope\"}]}");
        assertThat(service.lookupByBarcode("1")).isEmpty();
    }

    @Test
    void lookupByBarcode_defaultsToCdAndSurvivesTracklistFailure() {
        when(responseSpec.body(String.class))
                .thenReturn("{\"releases\":[{\"id\":\"x\",\"score\":90,\"title\":\"T\",\"date\":\"2001\",\"artist-credit\":[{\"artist\":{\"name\":\"Nested\"}}]}]}")
                .thenThrow(new RuntimeException("503"));

        LookupResult r = service.lookupByBarcode("1").orElseThrow();

        assertThat(r.getFormat()).isEqualTo("CD");
        assertThat(r.getReleaseYear()).isEqualTo(2001);
        assertThat(r.getPublisher()).isEqualTo("Nested"); // no label -> artist
        assertThat(r.getMetadata()).isEqualTo("{\"artist\":\"Nested\"}");
    }

    @Test
    void lookupByBarcode_emptyOnNoReleasesOrHttpFailure() {
        when(responseSpec.body(String.class)).thenReturn("{\"releases\":[]}").thenThrow(new RuntimeException("500"));
        assertThat(service.lookupByBarcode("1")).isEmpty();
        assertThat(service.lookupByBarcode("1")).isEmpty();
    }

    @Test
    void lookupByBarcode_throttlesBackToBackRequests() throws Exception {
        // A lookup makes two requests (search + tracklist), so with a 200 ms interval the second
        // request must be delayed by roughly that much even though the first is immediate.
        ReflectionTestUtils.setField(service, "throttle", new Throttle(200));
        when(responseSpec.body(String.class))
                .thenReturn(OpenLibraryServiceTest.fixture("musicbrainz-search.json"))
                .thenReturn(OpenLibraryServiceTest.fixture("musicbrainz-release.json"));

        long start = System.nanoTime();
        service.lookupByBarcode("602547").orElseThrow();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(elapsedMs).isGreaterThanOrEqualTo(180);
    }

    @Test
    void productionThrottleIntervalRespectsOnePerSecondLimit() {
        MusicBrainzService fresh = new MusicBrainzService(restClient, new ObjectMapper());
        Object throttle = ReflectionTestUtils.getField(fresh, "throttle");
        assertThat((long) ReflectionTestUtils.getField(throttle, "minIntervalMs")).isGreaterThanOrEqualTo(1000L);
    }

    @Test
    void interruptedWhileThrottledReturnsEmptyAndKeepsInterruptFlag() {
        ReflectionTestUtils.setField(service, "throttle", new Throttle(60_000));
        // Prime the throttle so the next await() has to sleep, then interrupt the thread.
        try { ((Throttle) ReflectionTestUtils.getField(service, "throttle")).await(); } catch (InterruptedException e) { throw new AssertionError(e); }
        Thread.currentThread().interrupt();

        Optional<LookupResult> r = service.lookupByBarcode("1");

        assertThat(r).isEmpty();
        assertThat(Thread.interrupted()).isTrue(); // also clears the flag for later tests
    }
}
