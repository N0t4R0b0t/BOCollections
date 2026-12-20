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
class OpenLibraryServiceTest {

    @Mock private RestClient restClient;
    @Mock private RestClient.RequestHeadersUriSpec requestHeadersUriSpec;
    @Mock private RestClient.RequestHeadersSpec requestHeadersSpec;
    @Mock private RestClient.ResponseSpec responseSpec;

    private OpenLibraryService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        when(restClient.get()).thenReturn(requestHeadersUriSpec);
        when(requestHeadersUriSpec.uri(anyString(), any(Object[].class))).thenReturn(requestHeadersSpec);
        when(requestHeadersSpec.retrieve()).thenReturn(responseSpec);
        service = new OpenLibraryService(restClient, new ObjectMapper());
    }

    static String fixture(String name) throws IOException {
        try (var in = OpenLibraryServiceTest.class.getResourceAsStream("/fixtures/lookup/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void lookupByIsbn_parsesRecordedResponse() throws Exception {
        when(responseSpec.body(String.class)).thenReturn(fixture("openlibrary-isbn.json"));

        LookupResult r = service.lookupByIsbn("9780140328721").orElseThrow();

        assertThat(r.getSource()).isEqualTo("OPEN_LIBRARY");
        assertThat(r.getCategory()).isEqualTo(MediaCategory.PRINT);
        assertThat(r.getFormat()).isEqualTo("Book");
        assertThat(r.getTitle()).isEqualTo("Fantastic Mr Fox");
        assertThat(r.getSubtitle()).isEqualTo("A tale");
        assertThat(r.getPublisher()).isEqualTo("Puffin");
        assertThat(r.getReleaseYear()).isEqualTo(1988);
        assertThat(r.getCoverUrl()).isEqualTo("https://covers.openlibrary.org/b/id/8739161-L.jpg");
        assertThat(r.getDescription()).isEqualTo("A fox outwits farmers.");
        assertThat(r.getExternalId()).isEqualTo("9780140328721");
        // Both author shapes (object with name / plain string) must be handled.
        assertThat(r.getMetadata())
                .contains("\"authors\":[\"Roald Dahl\",\"Quentin Blake\"]")
                .contains("\"pageCount\":96")
                .contains("\"subjects\":[\"Foxes\",\"Children's stories\"]")
                .contains("\"series\":\"Puffin Modern Classics\"");
    }

    @Test
    void lookupByIsbn_fallsBackToThumbnailAndPlainDescription() {
        when(responseSpec.body(String.class)).thenReturn("""
                {"ISBN:1":{"thumbnail_url":"https://x/1-S.jpg","details":{"title":"T","description":"plain","publish_date":"n.d."}}}
                """);

        LookupResult r = service.lookupByIsbn("1").orElseThrow();

        assertThat(r.getCoverUrl()).isEqualTo("https://x/1-L.jpg");
        assertThat(r.getDescription()).isEqualTo("plain");
        assertThat(r.getReleaseYear()).isNull();
        assertThat(r.getMetadata()).isNull();
    }

    @Test
    void lookupByIsbn_emptyWhenIsbnUnknown() {
        when(responseSpec.body(String.class)).thenReturn("{}");
        assertThat(service.lookupByIsbn("0")).isEmpty();
    }

    @Test
    void lookupByIsbn_emptyWhenNoTitle() {
        when(responseSpec.body(String.class)).thenReturn("{\"ISBN:0\":{\"details\":{\"publishers\":[\"P\"]}}}");
        assertThat(service.lookupByIsbn("0")).isEmpty();
    }

    @Test
    void lookupByIsbn_emptyOnHttpFailureOrMalformedJson() {
        when(responseSpec.body(String.class)).thenThrow(new RuntimeException("503")).thenReturn("not json");
        assertThat(service.lookupByIsbn("1")).isEmpty();
        assertThat(service.lookupByIsbn("1")).isEmpty();
    }

    @Test
    void searchByTitle_parsesRecordedResponse() throws Exception {
        when(responseSpec.body(String.class)).thenReturn(fixture("openlibrary-search.json"));

        LookupResult r = service.searchByTitle("Dune").orElseThrow();

        assertThat(r.getTitle()).isEqualTo("Dune");
        assertThat(r.getPublisher()).isEqualTo("Chilton Books");
        assertThat(r.getReleaseYear()).isEqualTo(1965);
        assertThat(r.getCoverUrl()).isEqualTo("https://covers.openlibrary.org/b/id/123-L.jpg");
        assertThat(r.getMetadata()).isEqualTo("[\"Frank Herbert\"]");
    }

    @Test
    void searchByTitle_emptyOnNoDocsOrFailure() {
        when(responseSpec.body(String.class)).thenReturn("{\"docs\":[]}").thenThrow(new RuntimeException("boom"));
        assertThat(service.searchByTitle("x")).isEmpty();
        assertThat(service.searchByTitle("x")).isEmpty();
    }
}
