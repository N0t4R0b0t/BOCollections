package com.bocollections.backend.integration;

import com.bocollections.backend.service.ScheduledCollectionExportTask;
import com.bocollections.backend.service.ShelfPhotoProcessingTask;
import com.bocollections.backend.service.VisualScanService;
import com.bocollections.backend.service.lookup.DiscogsService;
import com.bocollections.backend.service.lookup.EbayService;
import com.bocollections.backend.service.lookup.IgdbService;
import com.bocollections.backend.service.lookup.MusicBrainzService;
import com.bocollections.backend.service.lookup.OpenLibraryService;
import com.bocollections.backend.service.lookup.TheGamesDbService;
import com.bocollections.backend.service.lookup.TmdbService;
import com.bocollections.backend.service.lookup.UpcItemDbService;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Base class for integration tests: the whole application on a random port, backed by real
 * Postgres/Redis/RabbitMQ containers ({@link TestcontainersConfiguration}), exercised over real
 * HTTP so the security filter chain, validation and exception handlers all run.
 *
 * <p>Everything that can reach the network or spend money is replaced by a Mockito mock: the
 * vision service (Ollama/Gemini/Anthropic) and every external metadata lookup service. Mocks return
 * null/empty by default; stub them per test with {@code when(...)}. Spring resets them after each
 * test. The two {@code @Scheduled} tasks are mocked too, so the background shelf-photo poller never
 * picks up rows a test creates.
 *
 * <p>Keep every {@code @MockitoBean}, {@code @MockitoSpyBean}, {@code @TestPropertySource} and
 * {@code @ActiveProfiles} here, not in subclasses. Any difference in a subclass gives it its own
 * Spring context, which means another set of containers and another ~10s boot.
 *
 * <p>The database is shared by all integration tests and is not cleaned between them. Create your
 * own users with {@link #uniqueEmail()} and do not assert on global row counts.
 */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@ActiveProfiles("integration-test")
public abstract class AbstractIntegrationTest {

    public static final String TEST_PASSWORD = "correct-horse-battery";

    @MockitoBean protected VisualScanService visualScanService;

    @MockitoBean protected OpenLibraryService openLibraryService;
    @MockitoBean protected MusicBrainzService musicBrainzService;
    @MockitoBean protected DiscogsService discogsService;
    @MockitoBean protected UpcItemDbService upcItemDbService;
    @MockitoBean protected TmdbService tmdbService;
    @MockitoBean protected IgdbService igdbService;
    @MockitoBean protected TheGamesDbService theGamesDbService;
    @MockitoBean protected EbayService ebayService;

    @MockitoBean protected ShelfPhotoProcessingTask shelfPhotoProcessingTask;
    @MockitoBean protected ScheduledCollectionExportTask scheduledCollectionExportTask;

    @Value("${local.server.port}")
    private int port;

    /** Response body of the /auth endpoints. A test-side record so tests don't depend on the
     * production DTO being deserializable. */
    public record AuthTokens(Long userId, String email, String displayName, String accessToken, String refreshToken) {}

    /** HTTP client rooted at the context path ({@code /api}). Never throws on 4xx/5xx, so tests
     * can assert on any status. */
    protected RestClient http() {
        return RestClient.builder()
                .baseUrl("http://localhost:" + port + "/api")
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .defaultStatusHandler(HttpStatusCode::isError, (request, response) -> { })
                .build();
    }

    protected static String uniqueEmail() {
        return "it-" + UUID.randomUUID() + "@example.test";
    }

    /** Registers a fresh user and returns its tokens; fails the test if registration fails. */
    protected AuthTokens registerUser() {
        return registerUser(uniqueEmail(), "Integration Tester");
    }

    protected AuthTokens registerUser(String email, String displayName) {
        ResponseEntity<AuthTokens> response = http().post().uri("/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("email", email, "password", TEST_PASSWORD, "displayName", displayName))
                .retrieve()
                .toEntity(AuthTokens.class);
        assertThat(response.getStatusCode().value()).as("register %s", email).isEqualTo(201);
        return response.getBody();
    }

    /** GET as the given user (null token = anonymous). */
    protected ResponseEntity<String> getAs(String accessToken, String uri, Object... uriVariables) {
        RestClient.RequestHeadersSpec<?> spec = http().get().uri(uri, uriVariables);
        if (accessToken != null) {
            spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken);
        }
        return spec.retrieve().toEntity(String.class);
    }
}
