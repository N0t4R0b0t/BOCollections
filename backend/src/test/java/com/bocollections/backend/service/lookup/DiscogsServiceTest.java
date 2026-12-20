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
class DiscogsServiceTest {

    @Mock private RestClient restClient;
    @Mock private RestClient.RequestHeadersUriSpec requestHeadersUriSpec;
    @Mock private RestClient.RequestHeadersSpec requestHeadersSpec;
    @Mock private RestClient.ResponseSpec responseSpec;

    private DiscogsService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(restClient.get()).thenReturn(requestHeadersUriSpec);
        org.mockito.Mockito.lenient().when(requestHeadersUriSpec.uri(anyString(), any(Object[].class))).thenReturn(requestHeadersSpec);
        org.mockito.Mockito.lenient().when(requestHeadersSpec.retrieve()).thenReturn(responseSpec);
        service = new DiscogsService(restClient, new ObjectMapper());
        ReflectionTestUtils.setField(service, "token", "tok");
    }

    @Test
    void lookupByBarcode_parsesSearchAndReleaseFixtures() throws Exception {
        when(responseSpec.body(String.class))
                .thenReturn(OpenLibraryServiceTest.fixture("discogs-search.json"))
                .thenReturn(OpenLibraryServiceTest.fixture("discogs-release.json"));

        LookupResult r = service.lookupByBarcode("123").orElseThrow();

        assertThat(r.getSource()).isEqualTo("DISCOGS");
        assertThat(r.getCategory()).isEqualTo(MediaCategory.AUDIO);
        assertThat(r.getTitle()).isEqualTo("Never Gonna Give You Up");
        assertThat(r.getFormat()).isEqualTo("Vinyl");
        assertThat(r.getPublisher()).isEqualTo("RCA");
        assertThat(r.getReleaseYear()).isEqualTo(1987);
        assertThat(r.getCoverUrl()).isEqualTo("https://img.discogs.com/abc.jpg");
        assertThat(r.getExternalId()).isEqualTo("249504");
        assertThat(r.getMetadata())
                .contains("\"artist\":\"Rick Astley\"")
                .contains("\"genres\":[\"Electronic\",\"Pop\",\"Synth-pop\"]")
                .contains("\"country\":\"UK\"")
                .contains("\"catalogNumber\":\"PB 41447\"")
                // blank track titles are dropped
                .contains("\"tracklist\":[\"Never Gonna Give You Up\",\"Quando Quando\"]");
    }

    @Test
    void lookupByBarcode_releaseFetchFailureStillMatchesWithArtistOnlyMetadata() {
        when(responseSpec.body(String.class))
                .thenReturn("{\"results\":[{\"id\":7,\"title\":\"Artist - Album\",\"cover_image\":\"https://x/spacer.gif\"}]}")
                .thenThrow(new RuntimeException("rate limited"));

        LookupResult r = service.lookupByBarcode("123").orElseThrow();

        assertThat(r.getTitle()).isEqualTo("Album");
        assertThat(r.getFormat()).isEqualTo("Vinyl LP"); // default
        assertThat(r.getCoverUrl()).isNull();            // spacer placeholder is dropped
        assertThat(r.getPublisher()).isEqualTo("Artist"); // no label -> artist
        assertThat(r.getMetadata()).isEqualTo("{\"artist\":\"Artist\"}");
    }

    @Test
    void lookupByBarcode_emptyWhenNotConfiguredWithoutCallingApi() {
        ReflectionTestUtils.setField(service, "token", "");
        assertThat(service.isConfigured()).isFalse();
        assertThat(service.lookupByBarcode("123")).isEmpty();
        assertThat(service.searchByTitle("x")).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(restClient);
    }

    @Test
    void lookupByBarcode_emptyOnNoResultsOrHttpFailure() {
        when(responseSpec.body(String.class)).thenReturn("{\"results\":[]}").thenThrow(new RuntimeException("500"));
        assertThat(service.lookupByBarcode("1")).isEmpty();
        assertThat(service.lookupByBarcode("1")).isEmpty();
    }

    @Test
    void searchByTitle_parsesAndHasNoExternalId() throws Exception {
        when(responseSpec.body(String.class)).thenReturn(OpenLibraryServiceTest.fixture("discogs-search.json"));

        LookupResult r = service.searchByTitle("Never Gonna").orElseThrow();

        assertThat(r.getTitle()).isEqualTo("Never Gonna Give You Up");
        assertThat(r.getReleaseYear()).isEqualTo(1987);
        assertThat(r.getExternalId()).isNull();
    }

    // BUG candidate: the artist-only fallback hand-rolls JSON and only escapes backslash and quote,
    // so an artist name containing a control character produces invalid JSON for the jsonb column.
    @org.junit.jupiter.api.Disabled("BUG: DiscogsService.escapeJson (DiscogsService.java:~215) does not escape control characters; artist with newline yields invalid JSON metadata")
    @Test
    void lookupByBarcode_fallbackMetadataIsAlwaysValidJson() throws Exception {
        when(responseSpec.body(String.class))
                .thenReturn("{\"results\":[{\"id\":7,\"title\":\"Odd\\nArtist - Album\"}]}")
                .thenThrow(new RuntimeException("x"));

        String metadata = service.lookupByBarcode("1").orElseThrow().getMetadata();

        new ObjectMapper().readTree(metadata); // throws if invalid
    }
}
