# Task board

Status values: `ready` · `blocked` (dependencies not done) · `in-progress` · `review` · `done`.
Lanes and process are described in [WORKFLOW.md](WORKFLOW.md). Two tasks in the same wave never
own the same file. The only exception is `package.json`/`package-lock.json`, which follows
WORKFLOW.md's lockfile rule.

## Status (2026-12-20)

Waves 1-3 are merged to `main`. M1 and F5 passed the real-device test and are merged too,
together with the move to Node 24 that Capacitor 9 needs.

| Status | Tasks |
|---|---|
| Merged | DEP-1, P1, P2, P3, P4, Q1, Q2, Q3, Q4, Q5, B1, B4, B5, B6, B7, B8, B9, F1, F2, F4, F5, F6, M1 |
| Done, report only | F3 (TypeScript 7: wait for typescript-eslint support) |
| Blocked | M2 (needs a release keystore and repository secrets) |

## Wave 0: already done (branch `chore/dependency-upgrades`)

| ID | Lane | Status | Summary |
|---|---|---|---|
| DEP-1 | platform | review | Dependency upgrade, described below |

**DEP-1. Dependency upgrade.**
- **Backend:** Spring Boot 4.0.2 → 4.2.1, Spring AI 2.0.0-M4 → 2.1.1 (GA), Gradle 9.3 → 9.9.4,
  jjwt 0.13, commons-lang3 3.22, commons-io 2.22, POI 5.5.1, AWS SDK 2.61, springdoc 2.2 → 3.3
  (2.x did not support Boot 4), Testcontainers 1.19 → 2.x artifacts. Flyway, the Postgres driver,
  HikariCP and Lombok now come from the Boot BOM instead of stale pins: Flyway was 11.1 and the
  driver was 42.7.2.
- **Frontend:** in-range updates plus Vite 8, plugin-react 6, ESLint 10, date-fns 4,
  lucide-react 1, @zxing/library 0.23 and globals 17. terser was dropped in favour of Vite 8's
  default minifier, which gives a smaller output and builds about 5× faster. `npm audit` went
  from 18 vulnerabilities to 0.
- **Verified:** 103/103 backend tests pass. The jar boots on a fresh DB, all 18 migrations
  apply, health is UP and `/v3/api-docs` returns 200. Frontend lint and build are clean.
- **Deferred on purpose:** Capacitor 9 (M1), TypeScript 7 (F3).

---

## Wave 1: no dependencies, run in parallel

### P1 · platform · ready: CI on every push and PR
Owns: `.github/workflows/ci.yml` (new), `.github/workflows/release.yml`
- Add `ci.yml` on `push` and `pull_request`, with jobs for backend `./gradlew test`
  (Temurin 21, Gradle cache) and frontend `npm ci && npm run lint && npm run build`, plus
  `npm test` once Q4 lands.
- Upload backend test reports as an artifact when the run fails.
- `release.yml` currently builds with `-x test`. Make the release run the same test jobs first,
  either through `workflow_call` reuse of ci.yml or a `needs:` dependency, so a tag can never
  publish untested artifacts.
- Bump the GitHub Actions to their current major versions.
- **Accept:** the workflow passes `actionlint`, and the release job graph shows tests before
  publish.

### Q1 · qa · ready: Testcontainers integration-test base
Owns: `backend/src/test/**` (new `integration/` package, `TestcontainersConfiguration`)
- Add a shared `@TestConfiguration` with `@ServiceConnection` containers for Postgres (match the
  major version in docker-compose), Redis and RabbitMQ. Vision endpoints and external lookup
  services get stub beans, so there is no network access and no API cost.
- Add `MigrationIT`: all Flyway migrations apply to an empty database, and Hibernate
  `ddl-auto: validate` passes.
- Add `AuthFlowIT`: register → login → refresh → a protected endpoint returns 200, while a
  missing or invalid token returns 401.
- Tag the integration tests (`@Tag("integration")`) and add an `integrationTest` Gradle task
  if the suite is slow. Coordinate with platform if `build.gradle` must change.
- **Accept:** `./gradlew test` (or `integrationTest`) passes with Docker available, and a
  deliberately broken migration makes `MigrationIT` fail.

### Q4 · qa · ready: Frontend unit-test harness
Owns: `frontend/vitest.config.ts` (new), `frontend/src/test/setup.ts` (new), `*.test.ts(x)`,
test devDependencies and a `test` script in `frontend/package.json`
- Set up Vitest with jsdom and @testing-library/react.
- Write the first tests for pure logic: `utils/confirmedDetection`, `utils/extraMetadata`,
  `utils/serverUrl`, `utils/apiError` and `utils/downscaleImage` (canvas mocked). Also cover
  the `authStore` token refresh/logout transitions.
- **Accept:** `npm test` runs headless in under 30s, and each test has been seen failing once.

### B1 · backend · ready: Harden unauthenticated surfaces and secrets
Owns: `config/SecurityConfiguration.java`, `config/JwtProperties.java`,
`controller/DebugController.java`, `application.yml`, `application-local.yml`
- **JWT secret:** at startup, fail fast when `app.jwt.secret` is the built-in
  `change-me-in-production…` default or shorter than 32 bytes, unless the `local` profile is
  active. Today any deployment that forgets `JWT_SECRET` signs tokens with a key published in
  the repo, so anyone can forge a login. (The LXC installer does generate one.)
- **`/debug/log`:** this is `permitAll` in every profile and logs an arbitrary JSON body.
  Keep it pre-auth, as boot diagnostics need, but cap the body size (for example 8 KB), strip
  CR/LF characters, and add a simple per-IP rate limit.
- **`/debug/local-apk`:** register it only under the `local` profile.
- **Swagger UI and `/v3/api-docs`:** disable both by default in `application.yml` and enable
  them in `application-local.yml`.
- **Open-in-view:** set `spring.jpa.open-in-view` explicitly. Use `true` for now, which keeps
  current behaviour and silences the boot warning. B4 switches it off.
- **Accept:** unit tests cover the secret check. A boot with no `JWT_SECRET` and no profile
  fails with a clear message, and a boot with the `local` profile succeeds.
- *qa follow-up:* Q2 adds HTTP-level tests for these rules.

### F1 · frontend · ready: Route-level code splitting
Owns: `frontend/src/App.tsx`, `frontend/vite.config.ts`
- The main chunk is 1,019 kB (287 kB gzipped) because all 16 pages are imported eagerly.
  Convert pages to `React.lazy` + `Suspense`, reusing the existing `Spinner`. The
  camera-heavy pages (scan capture, thrift capture, add photos and photo crop, which pull in
  zxing, jscanify and OpenCV) are the big wins.
- **Accept:** the main chunk is under 500 kB with no Vite chunk-size warning. Every route still
  loads in the dev server. Report before and after sizes.

### M1 · mobile · ready (spike): Capacitor 8 → 9
Owns: `@capacitor*` entries in `frontend/package.json`, `frontend/android/**`,
`frontend/capacitor.config.ts`
- Upgrade core, cli, android, app, camera and `@capacitor-mlkit/barcode-scanning` to 9.x using
  `npx cap migrate`, then bump the Android Gradle plugin, compileSdk and targetSdk as the
  migration requires.
- **Accept:** `assembleDebug` succeeds, and the report ends with the device checklist from the
  mobile agent. **Human gate:** nothing merges until the checklist passes on a real phone.

---

## Wave 2: after wave 1

### B7 · backend · blocked (Q1) · HIGH PRIORITY: Enforce the JWT token type
Owns: `config/JwtAuthenticationFilter.java`, `service/AuthService.java`, `util/JwtProvider.java`,
and the two `@Disabled` tests in `integration/AuthFlowIT.java`
- Found by Q1. Both bugs were confirmed with failing integration tests:
  - `JwtAuthenticationFilter` never checks the `type` claim, so a 7-day refresh token works as
    a bearer access token. That gets around the 1-hour access-token lifetime.
  - `AuthService.refresh` never checks `type` either, so a leaked 1-hour access token can be
    exchanged for a fresh refresh token and renewed indefinitely.
- Accept only `type=access` in the filter, including the `?token=` route on `/media/**`, and
  only `type=refresh` in refresh.
- **Accept:** remove both `@Disabled` annotations in `AuthFlowIT` and see those tests pass.
  `./gradlew test integrationTest` passes.

### Q2 · qa · blocked (Q1): Authorization regression suite
Owns: `backend/src/test/**/integration/**`
- For every user-owned resource (scan sessions and drafts, draft photos, thrift sessions,
  sightings, sighting photos, shelf photos) test that user B gets 403/404 on user A's data for
  read, update, delete and media download. Shared resources (items, item photos, collections,
  wishlist) are reachable by any authenticated user and by no anonymous one.
- Add HTTP tests for B1's rules: the debug body cap, and swagger disabled without the local
  profile.
- This guards the bug class behind commit `048f493` (ownership checks left scoped to one user).
- **Accept:** every controller has at least one integration test.

### Q3 · qa · blocked (Q1): Unit tests for untested services
Owns: `backend/src/test/**` (unit packages)
- Cover `AuthService`, `ItemService`, `CollectionService`, `CollectionExportService` (the
  JSON/XLSX round trip), and the `DiscogsService`, `MusicBrainzService` (throttle) and
  `OpenLibraryService` parsers against recorded fixture responses.
- **Accept:** each service has tests for the happy path and the main failure path.

### B4 · backend · blocked (Q2, B1): Turn off open-in-view
Owns: `application.yml`, services and controllers that turn out to lazy-load outside a
transaction
- Set `spring.jpa.open-in-view=false`, then fix any `LazyInitializationException` the Q2 suite
  surfaces with fetch joins or `@Transactional(readOnly = true)` service methods.
- **Accept:** the full integration suite passes with open-in-view off.

### B9 · backend · HIGH PRIORITY: Thrift reextract leaks another user's photos
Owns: `service/ThriftSessionService.java` (`reextractSighting`), plus the `@Disabled` test in
`integration/ThriftSessionOwnershipIT.java`
- Found by Q2. `reextractSighting` (around line 722) checks that the session belongs to the
  caller but never checks that the sighting belongs to that session.
- Exploit: user B calls
  `POST /thrift-sessions/{B's session}/sightings/{A's sighting}/reextract` and gets the
  vision-extracted contents of A's private photos.
- Call `findSightingOrThrow(sessionId, sightingId)`, as `updateSighting` already does.
- **Accept:** `reextractSightingThroughOwnSessionDoesNotReadForeignSightingPhotos` is enabled
  and passes.

### B6 · backend · blocked (B1): Proper HTTP status for framework errors
Owns: `exception/GlobalExceptionHandler.java`
- The catch-all handler turns Spring MVC client errors into 500s. This covers unsupported
  content type, unreadable body, wrong method, missing parameter and type mismatch. Extend
  `ResponseEntityExceptionHandler`, or handle those exceptions explicitly, so each returns its
  proper 4xx with the existing error body shape. Unexpected exceptions stay 500 and are logged.
  B1 already maps `NoResourceFoundException` to 404. Found during B1.
- Also from the B1 review:
  - Behind the LXC's nginx, `getRemoteAddr()` is 127.0.0.1 for every client, so `/debug/log`'s
    per-IP rate limit is shared by all users. Set `server.forward-headers-strategy: native` in
    `application.yml` and confirm that nginx sends `X-Forwarded-For` and `X-Real-IP`
    (read-only check of `install/`).
  - Update `README.md` and `docs/deployment.md`: startup now fails without a real `JWT_SECRET`
    of at least 32 bytes.
- Owns additionally: `application.yml` (the forward-headers line only), `README.md`,
  `docs/deployment.md`.
- **Accept:** unit or MockMvc tests cover each mapped exception, and every existing test passes.

### F4 · frontend · blocked (Q4): Fix the logout and refresh bugs found by Q4
Owns: `src/store/authStore.ts`, `src/api/apiClient.ts`, their `*.test.ts`, `tsconfig.node.json`
- `authStore.logout()` and both logout paths in the 401 interceptor call
  `localStorage.clear()`. That also wipes `apiServerUrl` and `theme`, so on Android every logout
  or expired refresh sends the user back to `/connect`. Remove only the auth keys:
  `accessToken`, `refreshToken`, `userId`, `email` and `displayName`.
- The 401 interceptor has no `_retry` guard, so a request that still gets 401 after a refresh
  refreshes and retries without limit. Refresh at most once per request.
- Add `vitest.config.ts` to `tsconfig.node.json`'s `include` so `tsc -b` type-checks it.
- **Accept:** both `it.fails` BUG tests become normal passing tests, and `npm test`,
  `npm run lint` and `npm run build` pass.

### Q5 · qa · blocked (P1, Q1): Playwright end-to-end golden paths (web)
Owns: `e2e/**` (new), plus a CI job in coordination with platform
- Run against docker-compose infrastructure, the built backend jar and the Vite preview.
- Cover: register → create collection → add item manually → find it in the catalogue with
  filters → open item detail; settings and wishlist; and the scan-session review/approve flow
  using a seeded draft. No camera is needed.
- Vision and lookup run in stub mode via a test profile.
- **Accept:** the suite passes locally and in CI, and a screenshot or trace is uploaded on
  failure.

### F2 · frontend · blocked (Q4): Split the oversized capture modules
Owns: `pages/ThriftCapturePage.tsx` (1,034 lines), `hooks/useCaptureLoop.ts` (729 lines), and
any new modules extracted from them
- Extract the shelf-mode reducer and the pure state transitions into testable modules, with
  tests. Then split the UI into subcomponents without changing any behaviour.
- Do not touch the camera handoff sequencing (pause → capture → resume) beyond moving it as-is.
- **Accept:** no behaviour change, the reducers have unit tests, and no file exceeds about
  400 lines.

### P2 · platform · removed: Automated dependency updates

> Removed after merging: Dependabot was dropped because this is a one-developer project with no
> pull request flow. Dependency upgrades are done on request instead, like DEP-1.

Owns: `.github/dependabot.yml` (new)
- Cover Gradle, npm (frontend and root) and github-actions, run weekly and grouped.
  Spring Boot/Spring AI, Capacitor (`@capacitor*`) and React each form their own group.
  Exclude `typescript` major versions until F3 decides.
- **Accept:** the config validates, and grouping keeps Capacitor bumps on their own PR so they
  go through the mobile device gate.

---

## Wave 3: improvements, lower priority

### B5 · backend · blocked (Q2, Q3): Break up the session services
Owns: `service/ThriftSessionService.java` (783 lines), `service/ScanSessionService.java`
(774 lines), and any new collaborators extracted from them
- Extract cohesive collaborators: photo-gallery operations (shared shape across the three
  galleries, per CLAUDE.md), sighting matching and scoring, and draft approval.
- Keep the `tryInsert()` `REQUIRES_NEW` pattern intact.
- **Accept:** the Q2 and Q3 suites pass unchanged, and there is no public API change.

### P3 · platform · ready: Build ergonomics and coverage
Owns: `backend/build.gradle`, `backend/gradle.properties` (new)
- Enable the Gradle configuration cache and build cache.
- Add a JaCoCo report and have CI publish it, without a coverage gate for now.
- `build.gradle` excludes `org.webjars:swagger-ui`, so `/swagger-ui/index.html` is broken even
  under the `local` profile and only `/v3/api-docs` works (found during B1). Either restore the
  webjar or drop the swagger-ui starter, and choose deliberately.
- **Accept:** the second `./gradlew test` run is served from cache, and the report shows in CI.

### P4 · platform · ready: Align infrastructure versions
Owns: `docker-compose.yml`, `install/bocollections-install.sh`
- Compose uses Postgres 15, Redis 7 and RabbitMQ 3. Choose versions that match what the LXC
  installer actually gets from apt, use the same Postgres major in Q1's Testcontainers, and
  document the choice.
- **Accept:** dev, tests and the LXC run the same Postgres major, or the doc says why not.

### B8 · backend · ready: Discogs fallback metadata must be valid JSON
Owns: `service/lookup/DiscogsService.java`, plus `DiscogsServiceTest`
- Found by Q3. `escapeJson()` (around line 216) escapes only `\` and `"`. If an artist name
  contains a newline or tab and the release fetch fails, the hand-built fallback string is
  invalid JSON, and it goes into a jsonb column. Build the fallback with Jackson
  (`ObjectMapper.createObjectNode()`) and remove `escapeJson`.
- **Accept:** the `@Disabled` test
  `lookupByBarcode_fallbackMetadataIsAlwaysValidJson` is enabled and passes.

### F5 · mobile · blocked (F2): Split the photo-burst handoff out of `useCaptureLoop`
Owns: `hooks/useCaptureLoop.ts`, plus a new `hooks/usePhotoBurst.ts`
- F2 stopped at 513 lines on purpose. What remains is the camera handoff: burst state,
  `enterPhotoMode`, `capturePhoto` and `resumeScanning` with their 400 and 500 ms delays, the
  `appStateChange` listener, and the mount and unmount effects.
- Extract it into a `usePhotoBurst` hook without changing the order of the
  pause → capture → resume sequence.
- **Human gate:** test on a real device before merging, with the same checklist as M1.

### F6 · frontend · ready: Accessible names for form controls
Owns: `pages/{Login,Register,ItemForm,ConnectServer,Catalogue,Collections,CollectionDetail,CollectionSettings}Page.tsx`,
`components/catalogue/CatalogueFilterPanel.tsx`, and the e2e selectors that can then be
simplified
- Found by Q5. No `<label>` is tied to its input with `htmlFor`/`id`, so `getByLabel` and screen
  readers find nothing. Several `<select>` elements have no accessible name: the catalogue
  category, format, genre and sort filters, collection category, wishlist type, and item
  category, format and barcode type. Icon-only buttons lack `aria-label`: collection delete,
  the clear-filter X, and the import-message dismiss X.
- Make no visual change.
- **Accept:** each listed control has an accessible name. The e2e tests switch to
  `getByLabel`/`getByRole` for them and pass, and `npm test`, `lint` and `build` pass.

### F3 · frontend · ready (spike): TypeScript 7 evaluation
Owns: nothing merged. The output is a short report.
- Try TypeScript 7 (native `tsgo`) on a throwaway branch and check `tsc -b` timing,
  typescript-eslint compatibility and any new errors. Recommend upgrading now or waiting.

### M2 · mobile · blocked (M1): Signed release APK
Owns: `frontend/android/app/build.gradle`, plus `release.yml` in coordination with platform
- Today only the debug APK, signed with the committed debug keystore, is distributed. Add a
  release signing config that reads its keystore and passwords from CI secrets, and keep the
  debug build as it is.
- **Human gate:** someone must create the keystore and repository secrets. The agent writes
  the config and the instructions only.
