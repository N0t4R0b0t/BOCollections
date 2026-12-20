# Deployment

How BOCollections gets from a commit to a running instance, and what to configure once it's up.
For the system's internal architecture, see [architecture.md](./architecture.md).

## Two environments

| | Local dev | Production (Proxmox LXC) |
|---|---|---|
| Infra | `docker compose` (Postgres/Redis/RabbitMQ) | Native `apt` install — no Docker in the LXC |
| Backend | `./gradlew bootRun`, hot-reload via IDE | Pre-built jar, `systemd` service |
| Frontend | Vite dev server, proxies `/api` | Static build served by Nginx, `/api` reverse-proxied |
| Vision AI | Whatever's in `application-local.yml` | Disabled by default — see [Configuration](#configuration) |

Local dev exists to iterate fast against real infrastructure (no mocks — see the project's own
"verify against real integration" convention). Production deliberately avoids Docker-in-LXC: a
single unprivileged Debian 13 container with everything installed natively is lighter and simpler
to operate than nesting a container runtime inside a container.

### Service versions

Dev (`docker-compose.yml`), tests (`TestcontainersConfiguration`) and the LXC run the same majors.
The LXC gets its versions as follows:

| Service | LXC (Debian 13) | Dev and tests | Source on the LXC |
|---|---|---|---|
| PostgreSQL | 15.x | `postgres:15-alpine` | `install/bocollections-install.sh` pins `PG_VERSION="15"`; the framework installs it from the PGDG repo |
| Redis | 8.0.x | `redis:8.0-alpine` | Debian `redis-server` package |
| RabbitMQ | 4.0.x | `rabbitmq:4.0-management-alpine` | Debian `rabbitmq-server` package |

Postgres stays on 15 because the installer pins it. Redis and RabbitMQ moved to the LXC majors.

**Existing dev volumes.** Redis 8 reads Redis 7 data files, so `redisdata` needs no action. The
RabbitMQ 4.0 image needs a RabbitMQ 3.13 or newer data directory, so if `rabbitmqdata` was created
by an older 3.x image, recreate it. Recreating drops queued messages and the dev user, and the
image recreates the user from `RABBITMQ_DEFAULT_USER` on first start:

```bash
docker compose stop rabbitmq
docker compose rm -f rabbitmq
docker volume rm "$(basename "$PWD")_rabbitmqdata"   # check the exact name with: docker volume ls
docker compose up -d rabbitmq
```

## Release pipeline

```mermaid
sequenceDiagram
    participant Dev as Developer
    participant GH as GitHub
    participant CI as GitHub Actions
    participant R2 as Cloudflare R2
    participant LXC as Proxmox LXC

    Dev->>GH: git push origin vX.Y.Z (tag)
    GH->>CI: trigger Release workflow
    par backend
        CI->>CI: ./gradlew bootJar -x test
    and frontend
        CI->>CI: npm ci && npm run build
    end
    CI->>R2: upload bocollections-backend.jar
    CI->>R2: upload bocollections-frontend.tar.gz
    CI->>R2: write latest.txt = X.Y.Z

    Note over LXC: later, independently
    LXC->>R2: GET latest.txt
    alt version changed
        LXC->>R2: download jar + frontend tarball
        LXC->>LXC: replace files, restart systemd service
    else already current
        LXC->>LXC: no-op
    end
```

Publishing is **tag-triggered, not push-triggered** — every push to `main` does *not* ship
anything, deliberately, so the LXC update path only ever deploys something explicitly tagged as
shippable:

```bash
git tag v1.2.0 && git push origin v1.2.0
```

Requires three repo secrets (`R2_ACCOUNT_ID`, `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY`) scoped
to an R2 API token for the `bocollections` bucket. R2 speaks the S3 API, so the workflow just uses
the AWS CLI pointed at R2's endpoint — no Cloudflare-specific tooling needed.

## Proxmox VE LXC install

Built on [community-scripts/ProxmoxVED](https://github.com/community-scripts/ProxmoxVED)
conventions (via [this fork](https://github.com/N0t4R0b0t/ProxmoxVED) for the shared framework
functions), run on the Proxmox host itself:

```bash
bash -c "$(curl -fsSL https://raw.githubusercontent.com/N0t4R0b0t/BOCollections/main/ct/bocollections.sh)"
```

The exact same command works for both the first install *and* every later update — it checks R2's
`latest.txt` against what's installed and no-ops if already current.

```mermaid
flowchart TB
    subgraph lxc["Unprivileged Debian 13 LXC"]
        nginx["Nginx :80<br/>serves frontend build,<br/>reverse-proxies /api"]
        backend["bocollections-backend.service<br/>Java 21, :8080"]
        pg[("PostgreSQL 15")]
        redis[("Redis")]
        rabbitmq[("RabbitMQ")]
        env["/etc/bocollections/<br/>bocollections.env"]
        data["/opt/bocollections/data/<br/>scan-photos/ · backups/"]
    end

    user["Browser"] --> nginx
    nginx --> backend
    backend --> pg
    backend --> redis
    backend --> rabbitmq
    backend -.reads.-> env
    backend --> data

    classDef svc fill:#dcfce7,stroke:#16a34a,stroke-width:1.5px,color:#14532d
    classDef store fill:#fef3c7,stroke:#d97706,stroke-width:1.5px,color:#78350f
    classDef cfg fill:#f1f5f9,stroke:#64748b,stroke-width:1.5px,color:#334155
    class nginx,backend svc
    class pg,redis,rabbitmq,data store
    class env cfg
```

`ct/bocollections.sh` pre-seeds a throwaway local checkout so the shared ProxmoxVED framework's
own local-file-preference logic resolves the framework half (`misc/*.func`) from the fork above,
and the app-specific install script (`install/bocollections-install.sh`) from this repo — the two
live in different places on purpose, since the framework code is shared across every
community-scripts app, not just this one.

## Configuration

All config is env-var driven — `EnvironmentFile=/etc/bocollections/bocollections.env` on the LXC,
or `application-local.yml` (git-ignored) in local dev. Everything not set falls back to a sane
default; nothing here is required to get a working install with barcode/manual lookup, only AI
vision needs explicit setup.

| Environment variable | Default | Notes |
|---|---|---|
| `VISION_MODEL` | `llava-phi3` | Any Ollama vision model — used for the single-endpoint fallback below |
| `OLLAMA_BASE_URL` | *(unset — vision disabled)* | Single-endpoint fallback: point at any reachable Ollama server. Only takes effect when `APP_VISION_ENDPOINTS_0_*` (below) isn't set |
| `APP_VISION_ENDPOINTS_0_*` | *(unset — no endpoints)* | Defines `app.vision.endpoints[0]` via Spring's indexed env-var binding — see [Vision endpoints](#vision-endpoints) below. Required to enable Gemini or Anthropic/Claude; `GEMINI_API_KEY`/`ANTHROPIC_API_KEY` alone does nothing on its own |
| `DISCOGS_TOKEN` | *(empty)* | Improves audio barcode lookup |
| `TMDB_API_KEY` | *(empty)* | Enables video metadata |
| `EBAY_CLIENT_ID` / `EBAY_CLIENT_SECRET` | *(empty)* | Real listing photos for VIDEO/GAME — requires a *production* keyset |
| `IGDB_CLIENT_ID` / `IGDB_CLIENT_SECRET` | *(empty)* | GAME title lookup + cover art |
| `THEGAMESDB_API_KEY` | *(empty)* | GAME box art — manual approval required, not instant |
| `EXPORT_SCHEDULE_ENABLED` | `false` (`true` on the LXC install) | Daily backup job — see [below](#backups) |
| `EXPORT_SCHEDULE_INTERVAL_MS` | `86400000` (24h) | Backup interval |
| `EXPORT_SCHEDULE_DIRECTORY` | `./exports` (`/opt/bocollections/data/backups` on the LXC) | Where backup files land |
| `JWT_SECRET` | *(none)* | **Required**, at least 32 bytes: startup fails without it unless the `local` profile is active. The LXC installer generates a random one automatically. Swagger and `/v3/api-docs` are only available in the `local` profile |
| `DB_PASSWORD` | `collections` | Postgres password — also auto-generated on the LXC install |
| `CORS_ALLOWED_ORIGINS` | `http://localhost` on the LXC install | **Almost always needs changing.** Must exactly match the origin(s) — protocol + host + port — your browser actually loads the app from (e.g. `http://<lxc-ip>` or a reverse-proxied `https://your-domain`). Comma-separated, no spaces, no trailing slash. A mismatch fails *silently* as a 403 on every POST/PUT/PATCH/DELETE (register, login, everything) with nothing in the backend's own logs pointing at CORS — see the `SecurityConfiguration.allowedOrigins` quirk in `CLAUDE.md` (it's bound with `@Value` on a single string, not a YAML list). **If you use the native Android app, also add `https://localhost`** — Capacitor's WebView always loads from that fixed origin regardless of which server URL the user enters on the Connect screen, so it needs to be allowed independently of your actual domain/IP |
| `LOG_FILE` | `./data/logs/backend.log` (`/opt/bocollections/data/logs/backend.log` on the LXC) | Where the backend writes its log file, on top of the console/journald output `journalctl -u bocollections-backend` already captures. Backs the in-app **Settings** page's log tail/download — see [below](#settings-page) |

**Vision AI is disabled by default** on a fresh LXC install — installing a real GPU-backed model
inside the container is its own project. Point `OLLAMA_BASE_URL` at an existing Ollama server on
your network, or set up a Gemini or Anthropic endpoint (below), then
`systemctl restart bocollections-backend`.

### Vision endpoints

`app.vision.endpoints` (see [architecture.md](./architecture.md#vision-provider-abstraction-with-failover))
is a real YAML list bound via `@ConfigurationProperties`, not a single flat variable — the base
`application.yml` defines no endpoints at all by default (that's why `OLLAMA_BASE_URL` alone still
works: with an empty list, `VisualScanService` falls back to one legacy Ollama endpoint built from
it). Enabling **Gemini**, **Anthropic/Claude**, or any second/failover endpoint, means defining a
full endpoint entry via Spring Boot's indexed environment-variable binding —
`APP_VISION_ENDPOINTS_<index>_<FIELD>` maps to `app.vision.endpoints[<index>].<field>`. In
`/etc/bocollections/bocollections.env`:

```bash
APP_VISION_ENDPOINTS_0_NAME=claude
APP_VISION_ENDPOINTS_0_PROVIDER=anthropic
APP_VISION_ENDPOINTS_0_API_KEY=your-anthropic-api-key
APP_VISION_ENDPOINTS_0_MODEL=claude-sonnet-5
APP_VISION_ENDPOINTS_0_PRIMARY=true

# Optional second endpoint — Gemini as fallback if Claude's endpoint fails:
APP_VISION_ENDPOINTS_1_NAME=gemini
APP_VISION_ENDPOINTS_1_PROVIDER=gemini
APP_VISION_ENDPOINTS_1_API_KEY=your-gemini-api-key
APP_VISION_ENDPOINTS_1_MODEL=gemini-2.5-flash

# Optional third endpoint — an Ollama box as a further fallback:
APP_VISION_ENDPOINTS_2_NAME=ollama-backup
APP_VISION_ENDPOINTS_2_BASE_URL=http://10.0.0.x:11434
APP_VISION_ENDPOINTS_2_MODEL=llava-phi3
```

`provider` defaults to `ollama` when omitted, so Ollama-only entries don't need it. Add
`_PRIMARY=true` to force one entry to the front of the failover order regardless of index —
shelf-mode item detection specifically needs Claude (see
[CLAUDE.md](../CLAUDE.md#shelf-mode-item-detection-claude-with-a-drawn-reference-grid-for-position)
for why), so a Claude endpoint should normally be primary if one is configured at all. If Claude
is a paid endpoint you'd rather not spend on for single-item scanning, add
`APP_VISION_ENDPOINTS_0_ONLY_FOR_TASKS_0=SHELF_DETECT` to scope it to shelf mode only — the free
Gemini/Ollama endpoints stay eligible for everything (VERIFY/EXTRACT scan-mode calls) by default.
`systemctl restart bocollections-backend` after editing.

## Backups

```mermaid
flowchart LR
    timer["Scheduled task<br/>(fixedRate, every EXPORT_SCHEDULE_INTERVAL_MS)"] --> loop["For every collection,<br/>every user"]
    loop --> gen["Build the export<br/>(same shape as the on-demand<br/>JSON export endpoint)"]
    gen --> cmp{"Differs from the file<br/>already on disk?<br/>(ignoring timestamp + entry order)"}
    cmp -->|no| skip["Skip — file's mtime<br/>stays meaningful"]
    cmp -->|yes| write["Overwrite<br/>{userId}-{collectionId}-{slug}.json"]

    classDef step fill:#eef2ff,stroke:#6366f1,stroke-width:1.5px,color:#312e81
    classDef decision fill:#fef9c3,stroke:#ca8a04,stroke-width:1.5px,color:#713f12
    class timer,loop,gen,write step
    class cmp decision
```

Photos are embedded as base64 inside each collection's JSON file, so a backup is fully
self-contained — it can be re-imported into a completely different BOCollections instance and
every photo comes back with it, not just a broken link to a storage key that no longer exists
anywhere. See [product-overview.md](./product-overview.md#export--import--backups) for the
product-level reasoning (why JSON *and* Excel, why the change-detection, why it always creates new
items on import rather than trying to merge).

This covers **application data** — items, collections, photos. It does not cover the database
engine itself (users, sessions, thrift sightings, everything the app-level export doesn't touch).
A `pg_dump`-based database backup is a natural complement, not yet implemented.

## Settings page

A small in-app **Settings** page (any authenticated user — there's no admin/role concept in this
app) exposes two operator utilities without needing shell access to the LXC:

- **Clear scanner cache** — deletes every row in `resolved_barcodes` (both real matches and
  confirmed misses), forcing the next scan of any barcode to re-run the full external lookup
  chain. Doesn't touch catalogue items or collections, only the cache.
- **Backend logs** — tails the last 200 lines, or downloads the full current log file, backed by
  the `LOG_FILE` env var (see [Configuration](#configuration)). This is in addition to, not a
  replacement for, `journalctl -u bocollections-backend` — both read from the same log content
  Spring Boot writes to both console and file simultaneously once `LOG_FILE` is set.
