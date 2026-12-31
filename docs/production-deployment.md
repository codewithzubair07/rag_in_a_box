---
layout: page
title: Production Deployment
parent: Operations
nav_order: 1
---

# Production Deployment Guide

This guide covers deploying RAG in a Box to production environments using Docker Compose or Kubernetes.

## Prerequisites

- Docker 20.10+ and Docker Compose 2.0+
- PostgreSQL 15 or later with the pgvector extension (tested with 15 and 18; Compose and Helm include 18)
- API keys for your chosen embedding/LLM providers
- At least 2GB RAM, 2 CPU cores recommended

## Quick Start (Docker Compose)

```bash
# Clone the repository
git clone https://github.com/llm4s/rag_in_a_box.git
cd rag_in_a_box

# Create environment file
cp .env.example .env

# Edit .env with your API keys and settings
# At minimum, set OPENAI_API_KEY or your preferred provider

# Start services (the image build also builds the admin UI)
docker compose up -d

# Check health
curl http://localhost:8080/health
```

## Environment Variables Reference

The authoritative list, with defaults, is `ragbox-server/src/main/resources/application.conf`.

### Provider API keys

At least the keys for the configured LLM and embedding providers are needed.

| Variable | Description | Example |
|----------|-------------|---------|
| `OPENAI_API_KEY` | OpenAI API key (`OPEN_AI_KEY` is also accepted) | `sk-...` |
| `ANTHROPIC_API_KEY` | Anthropic API key (for `anthropic/...` LLM models) | `sk-ant-...` |
| `VOYAGE_API_KEY` | Voyage AI key (for `EMBEDDING_PROVIDER=voyage`) | |
| `COHERE_API_KEY` | Cohere key (for `RAG_RERANKING_STRATEGY=cohere`) | |
| `<PROVIDER>_API_KEY` | Key of any other llm4s provider (e.g. `MISTRAL_API_KEY`) | |

### Database

| Variable | Default | Description |
|----------|---------|-------------|
| `DATABASE_URL` | - | `postgresql://user:pass@host:port/db` (also `postgres://` or `jdbc:postgresql://`); overrides the settings below. Percent-encode special characters in the user or password (`?` as `%3F`); a missing port means 5432 |
| `PG_HOST` | `localhost` | PostgreSQL hostname |
| `PG_PORT` | `15432` | PostgreSQL port (the docker-compose host port; use `5432` inside a compose network) |
| `PG_DATABASE` | `ragdb` | Database name |
| `PG_USER` | `rag` | Database username |
| `PG_PASSWORD` | `rag` | Database password |
| `PG_TABLE_NAME` | `rag_embeddings` | Vector table name; read at the first start only |
| `DB_POOL_SIZE` | `10` | Connection pool size (per instance) |
| `DB_MIGRATE_ON_START` | `true` | Apply pending schema migrations at startup |

### Schema migrations

ragbox's tables are created and upgraded by [Flyway](https://documentation.red-gate.com/flyway)
migrations shipped in the jar; applied migrations are recorded in `flyway_schema_history`. The
server applies pending migrations at startup, before it serves anything. With several replicas
this is safe: ragbox holds a PostgreSQL advisory lock for the whole migration run (including
Flyway's first-run "create or baseline the history table" step, which Flyway's own lock does not
cover), so replicas starting together wait for each other and each migration runs exactly once.

If you prefer to migrate as a separate step (for example a Kubernetes `Job` or Helm hook that
runs before the rollout), run the image with `--migrate-only`, which migrates and exits, and
start the servers with `DB_MIGRATE_ON_START=false`:

```bash
docker run --rm --env-file .env ragbox:latest --migrate-only
```

Migrations at startup need `DB_POOL_SIZE` of at least 2. To run with `DB_POOL_SIZE=1`, migrate
with `--migrate-only` first (it uses a pool of its own with two connections) and start the servers
with `DB_MIGRATE_ON_START=false`.

The database user needs permission to create tables and indexes in its schema.
`scripts/init-db.sql` only creates the `vector` extension (which needs a superuser); everything
else is created by the migrations and by llm4s.

### Upgrading an existing database

Releases before Flyway created their tables from code at every startup, so an existing database
has ragbox's tables but no `flyway_schema_history`. Nothing needs to be done by hand: on the
first start of a Flyway release (or `--migrate-only`), Flyway

1. records a baseline at version 0 (`baselineOnMigrate`), then
2. runs `V1__baseline`, which is written to be idempotent: it creates any table that is missing,
   adds any column that older releases did not have (`ADD COLUMN IF NOT EXISTS`) and applies the
   one-off data fixes the old startup code used to make (empty collection names to NULL,
   `experiment:variant` ids split, duplicate chat message indexes renumbered, at most one running
   experiment, comma-joined OAuth groups converted to arrays), and then
3. runs the later migrations (`V2__index_tuning`, ...).

The result is exactly the schema a fresh installation gets, with your data kept. This works
from any earlier release, however old. Take a backup first as for any upgrade; if a migration
fails, its transaction is rolled back and the server does not start, so you can restore or fix
the cause and start again.

Do not set `DB_MIGRATE_ON_START=false` for the first start of a Flyway release unless you run
`--migrate-only` first: the new code no longer creates tables itself.

### Server

| Variable | Default | Description |
|----------|---------|-------------|
| `SERVER_HOST` | `0.0.0.0` | Bind address |
| `SERVER_PORT` | `8080` | HTTP port |
| `SERVER_ROLE` | `all` | What this server does: `api`, `worker`, or `all` for both. See [Separate workers](#server-roles). Any other value fails startup |

### LLM & Embedding

| Variable | Default | Description |
|----------|---------|-------------|
| `LLM_MODEL` | `openai/gpt-4o` | LLM model (format: provider/model, any llm4s provider) |
| `LLM_BASE_URL` | - | Provider endpoint when not the default (e.g. a remote Ollama) |
| `LLM_AUTH_*` | - | [Workload identity](/guide/configuration#llm-workload-identity) for the LLM instead of an API key |
| `LLM_TEMPERATURE` | `0.1` | Temperature answers are generated at (`/query` and chat) |
| `EMBEDDING_PROVIDER` | `openai` | Embedding provider (openai, voyage, ollama) |
| `EMBEDDING_MODEL` | `text-embedding-3-small` | Embedding model name. Another one is not used until you rebuild the index: see [Changing the embedding model](guide/configuration.md#changing-embedding-model) |
| `EMBEDDING_DIMENSIONS` | from llm4s's model table | Embedding dimensions; needed for the [vector index](#vector-index) with a model that is not in the table |
| `EMBEDDING_BASE_URL` | - | Embedding provider endpoint when not the default. Recorded with the index, unless it has a login, a query or a fragment |

### RAG Settings

| Variable | Default | Description |
|----------|---------|-------------|
| `RAG_CHUNKING_STRATEGY` | `sentence` | Chunking strategy (simple, sentence, markdown, semantic) |
| `RAG_CHUNK_SIZE` | `800` | Target chunk size in characters |
| `RAG_CHUNK_OVERLAP` | `150` | Overlap between chunks |
| `RAG_TOP_K` | `5` | Number of context chunks to retrieve, 1 to 100 |
| `RAG_FUSION_STRATEGY` | `rrf` | Search fusion (rrf, weighted, vector_only, keyword_only) |
| `RAG_RRF_K` | `60` | RRF k parameter |
| `RAG_RERANKING_STRATEGY` | `none` | `none`, `cohere` (needs `COHERE_API_KEY`) or `llm` |
| `RAG_RERANKING_MODEL` | `rerank-english-v3.0` | Cohere rerank model |
| `RAG_RERANKING_CANDIDATES` | `30` | Candidates reranked down to top-k |
| `RAG_QUERY_TRANSFORM` | `none` | `none` or `llm-rewrite` |
| `RAG_CHAT_HISTORY_MESSAGES` | `10` | Earlier chat messages sent with each question |
| `RAG_SYSTEM_PROMPT` | (built-in) | System prompt for answer generation |

### Ingestion

| Variable | Default | Description |
|----------|---------|-------------|
| `INGEST_DIR` | - | Directory to ingest (creates the `env-directory` source) |
| `INGEST_PATTERNS` | `*.md,*.txt,*.pdf` | File patterns for `INGEST_DIR` |
| `INGEST_RECURSIVE` | `true` | Recurse into subdirectories |
| `INGEST_ON_STARTUP` | `false` | Ingest when the server starts |
| `INGEST_SCHEDULE` | - | Schedule for the ingestion sources without [their own](guide/configuration.md#schedules): five-field cron (`0 2 * * *`), `daily`, or an interval (`6h`); invalid values fail startup |
| `INGEST_SCHEDULE_TZ` | server time zone | Time zone of a cron `INGEST_SCHEDULE` (`Europe/London`, `UTC`, `+02:00`); invalid values fail startup |
| `INGEST_RUN_MISSED` | `false` | Whether a source that came due while no server was running runs once when one is again |
| `INGEST_MAX_CONCURRENT_RUNS` | `2` | How many configured sources one server may ingest at once |
| `INGEST_ALLOWED_ROOTS` | the configured directory sources | Directories `POST /api/v1/ingest/directory` may read under; with none, that endpoint is disabled |
| `INGEST_URL_ALLOWED_HOSTS` | - (any public host) | Only hosts URL/web ingestion may fetch (`*.example.com` allowed) |
| `INGEST_URL_ALLOW_PRIVATE_NETWORKS` | `false` | Allow URLs resolving to loopback/private/link-local addresses |

### Security

| Variable | Default | Description |
|----------|---------|-------------|
| `AUTH_MODE` | `open` | Authentication mode (open, basic, oauth); see [Authentication](guide/authentication.md) |
| `ADMIN_USERNAME` | `admin` | Admin username (when AUTH_MODE=basic) |
| `ADMIN_PASSWORD` | - | Admin password (required when AUTH_MODE=basic; 12+ characters, not `admin` or a placeholder) |
| `JWT_SECRET` | - | JWT signing secret (required when AUTH_MODE=basic; 32+ characters, not a placeholder). Identical on every replica |
| `JWT_EXPIRATION` | `86400` | JWT expiration in seconds |
| `JWT_ISSUER` / `JWT_AUDIENCE` | `rag-in-a-box` | `iss` / `aud` claims of JWTs |
| `PASSWORD_MIN_LENGTH` | `12` | Minimum password length |
| `PASSWORD_HASH_ITERATIONS` | `600000` | PBKDF2-HMAC-SHA256 iterations for new password hashes (older hashes are upgraded at next login) |
| `API_KEY` | - | Static administrator key (`X-API-Key` or `Authorization: Bearer`); in open mode, setting it makes every API request require authentication |
| `AUTH_TRUSTED_PROXY_HEADERS` | `false` | Let an administrator credential (e.g. a gateway holding `API_KEY`) act for an end user via `X-User-Id` / `X-Group-Ids`. Otherwise these headers are stripped |
| `ALLOW_ADMIN_HEADER` | `false` | With trusted proxy headers, let `X-Admin: true` keep administrator rights |
| `ALLOWED_ORIGINS` | - (same-origin only) | CORS allowed origins (comma-separated), or `*`; also the origins allowed to open `/ws` |
| `CORS_ALLOW_ALL_ORIGINS` | `false` | Allow every origin when `ALLOWED_ORIGINS` is unset |

### Production Hardening

| Variable | Default | Description |
|----------|---------|-------------|
| `RATE_LIMIT_ENABLED` | `false` | Enable the per-client rate limit |
| `RATE_LIMIT_MAX_REQUESTS` | `100` | Max requests per window, on each server |
| `RATE_LIMIT_WINDOW_SECONDS` | `60` | Rate limit window duration |
| `RATE_LIMIT_TRUSTED_PROXIES` | - | IPs / CIDRs of reverse proxies whose `X-Forwarded-For` is believed |
| `RATE_LIMIT_MAX_CLIENTS` | `10000` | Most clients tracked at once |
| `RATE_LIMIT_LOGIN_MAX_ATTEMPTS` | `10` | Failed logins per IP and per username per window, on each server (`0` disables); see [Several servers](guide/configuration.md#rate-limits-several-servers) |
| `RATE_LIMIT_LOGIN_WINDOW_SECONDS` | `300` | Login throttling window |
| `REQUEST_SIZE_ENABLED` | `true` | Enable request size limits |
| `MAX_BODY_SIZE_MB` | `10` | Maximum request body size |
| `MAX_DOCUMENT_TEXT_MB` | `50` | Longest text of one document, from any source (see [Document Text Size](guide/configuration.md#document-text-size)) |
| `INDEX_MAX_CONCURRENT_DOCUMENTS` | `4` | How many waiting documents a server indexes at once in the background (see [Background Indexing](guide/configuration.md#background-indexing)) |
| `SHUTDOWN_TIMEOUT_SECONDS` | `30` | Longest wait for open connections on shutdown (see [Graceful Shutdown](guide/configuration.md#graceful-shutdown)) |

### Observability

| Variable | Default | Description |
|----------|---------|-------------|
| `METRICS_ENABLED` | `false` | Enable Prometheus metrics at /metrics |
| `METRICS_REQUIRE_AUTH` | `true` | `/metrics` for administrators only; `false` makes it public |
| `METRICS_PORT` | unset | Also serve `/metrics`, without sign-in, on this port; keep it internal |
| `LOG_LEVEL` | `INFO` | Level for the `org.llm4s` loggers and the root logger (DEBUG, INFO, WARN, ERROR) |
| `LOG_FORMAT` | `console` | Log format (console, json) |

## Production Configuration

### Security Checklist

- [ ] Use `AUTH_MODE=basic` with a strong `ADMIN_PASSWORD` and `JWT_SECRET` (32+ random characters; template placeholders are rejected), or `AUTH_MODE=oauth`. Never expose `AUTH_MODE=open` without `API_KEY`: every request is then an anonymous administrator
- [ ] Leave `AUTH_TRUSTED_PROXY_HEADERS=false` unless a gateway you control authenticates users and holds the `API_KEY`
- [ ] Leave `ALLOWED_ORIGINS` unset (same-origin only) unless a browser app on another origin needs the API
- [ ] Enable `RATE_LIMIT_ENABLED=true` and set `RATE_LIMIT_TRUSTED_PROXIES` to your proxies' addresses
- [ ] Keep `METRICS_REQUIRE_AUTH=true` (scrape with a bearer credential), or keep `/metrics` off untrusted networks
- [ ] Decide how long to keep users' questions: the query log keeps them, with user ids, forever unless `QUERY_LOG_RETENTION_DAYS` is set
- [ ] Encrypt the database's disk and its backups: the database holds the [full text of every document](#stored-texts)
- [ ] Use TLS termination (nginx, traefik, or cloud load balancer)
- [ ] Restrict database access to application only
- [ ] Use secrets management (Vault, AWS Secrets Manager, etc.)

### Resource Requirements

| Component | CPU | Memory | Storage |
|-----------|-----|--------|---------|
| API Service | 1-2 cores | 1-2 GB | 100 MB |
| PostgreSQL | 1-2 cores | 2-4 GB | 10+ GB |

Scale based on:
- Document count and chunk size
- Query throughput requirements
- Embedding dimensions (1536 for OpenAI, 1024 for Voyage)

### Stored Texts

The server stores the **full text of every document** in the database, in `document_registry.full_text`:
exactly what was sent, or what was extracted from the file, without the character U+0000. The original
files are not stored. This is a complete copy of texts that may be sensitive, in addition to the chunks:

- **Encryption** is up to you. The server does not encrypt the texts. Encrypt the database's disk (or use
  a managed database that does) and the backups.
- **Deleting** a document, or all, removes the text at once, also when a source no longer lists the document.
  As with any deleted row, the bytes stay in PostgreSQL's files until `VACUUM` has run and the space is
  used again, and in backups until those are deleted.
- **PostgreSQL's own log** has the texts if you make it log statements with their parameters (`log_statement`,
  `log_min_duration_statement`). Set `log_parameter_max_length` to limit that.
- **Access**: no endpoint returns the stored text. Whoever can read the database can read it.
- **Disk use**: PostgreSQL compresses texts from about 2 KB on, to roughly half their size. In a test with English
  documentation, a text of 5 KB took about 3 KB and one of 100 KB about 50 KB. That is little next to the vectors. One
  document's text can have `MAX_DOCUMENT_TEXT_MB` at most.

### Database Tuning

For production PostgreSQL with pgvector:

```sql
-- Recommended settings for vector search
ALTER SYSTEM SET shared_buffers = '2GB';
ALTER SYSTEM SET effective_cache_size = '6GB';
ALTER SYSTEM SET maintenance_work_mem = '512MB';
ALTER SYSTEM SET work_mem = '256MB';

-- More workers for large scans
ALTER SYSTEM SET max_parallel_workers_per_gather = 4;
```

The vector table (`PG_TABLE_NAME`, default `rag_embeddings`) and the
`llm4s_collections` / `llm4s_principals` tables are created by llm4s with their own indexes;
ragbox's Flyway migrations manage only ragbox's tables. The one index you may have to add by hand
is the vector index.

### Vector Index

Without an index, a vector search compares the query with every vector it may see, so it gets slower
as documents are added. At startup, the server creates a pgvector HNSW index when the vector table is
empty, and PostgreSQL keeps it up to date from then on. The index needs disk space: 156 MB for 20,000
vectors of 1,536 dimensions in one test.

**Results are approximate with the index.** A search can miss some of the closest chunks: in the
same test, searches found 94% of the true top 10. When a search with the index finds fewer chunks
than it asked for, the server repeats it without the index, so users who may read few documents
still get all the results there are. Such a search takes longer.

**Existing installations.** The server does not build the index on a table that already holds vectors,
because that blocks writes. It logs a hint at each start instead. To build the index while the server
runs (here for 1,536 dimensions; replace both the table name and every `1536` with yours):

```sql
CREATE INDEX CONCURRENTLY idx_rag_embeddings_hnsw_1536 ON rag_embeddings
  USING hnsw ((embedding::vector(1536)) vector_cosine_ops)
  WITH (m = 16, ef_construction = 64)
  WHERE embedding_dim = 1536;
```

A [rebuild](guide/configuration.md#changing-embedding-model) also gives you an index with it, but embeds every document again.

The expression and the `WHERE` clause must be exactly these, or searches do not use the index. To see
which dimensions the table holds: `SELECT embedding_dim, count(*) FROM rag_embeddings GROUP BY 1;`

If the command fails or is cancelled, it leaves an invalid index that slows down writes and is never
searched. Check for one, drop it, and run the command again:

```sql
SELECT indexrelid::regclass FROM pg_index
WHERE indrelid = 'rag_embeddings'::regclass AND NOT indisvalid;

DROP INDEX CONCURRENTLY idx_rag_embeddings_hnsw_1536;
```

An index that is still being built is also listed as invalid.

**Dimensions.** The index is for one vector length: the one llm4s's model table has for
`EMBEDDING_MODEL`, or `EMBEDDING_DIMENSIONS` for a model that is not in the table. If neither is known,
the server creates no index and logs a warning.

- **More than 2,000 dimensions** (for example `text-embedding-3-large`, with 3,072): pgvector cannot
  build this index, so the server logs a warning and searches compare every vector.
- **After a [change of embedding model](guide/configuration.md#changing-embedding-model)**, the server creates the index for
  the new length when it starts with the empty table. The old index stays, without content; you can drop it.

## Docker Compose Production Setup

Create `docker-compose.prod.yml`:

```yaml
version: '3.8'

services:
  postgres:
    image: pgvector/pgvector:pg18
    environment:
      POSTGRES_USER: ${PG_USER}
      POSTGRES_PASSWORD: ${PG_PASSWORD}
      POSTGRES_DB: ${PG_DATABASE}
      # The volume itself is the data directory: see "Bundled database: PostgreSQL 15 to 18"
      PGDATA: /var/lib/postgresql
    volumes:
      - postgres_data:/var/lib/postgresql
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U ${PG_USER} -d ${PG_DATABASE}"]
      interval: 5s
      timeout: 5s
      retries: 5
    deploy:
      resources:
        limits:
          memory: 4G
        reservations:
          memory: 2G
    restart: always

  api:
    image: ghcr.io/llm4s/rag_in_a_box:latest   # or a release version, e.g. 1.2.3
    environment:
      # Database
      PG_HOST: postgres
      PG_PORT: 5432
      PG_DATABASE: ${PG_DATABASE}
      PG_USER: ${PG_USER}
      PG_PASSWORD: ${PG_PASSWORD}

      # Security (required)
      JWT_SECRET: ${JWT_SECRET}
      AUTH_MODE: basic
      ADMIN_PASSWORD: ${ADMIN_PASSWORD}
      # ALLOWED_ORIGINS: https://app.example.com   # only for browser apps on another origin

      # API Keys
      OPENAI_API_KEY: ${OPENAI_API_KEY}

      # Production settings
      RATE_LIMIT_ENABLED: "true"
      RATE_LIMIT_TRUSTED_PROXIES: ${RATE_LIMIT_TRUSTED_PROXIES:-}   # your reverse proxy
      METRICS_ENABLED: "true"
      LOG_FORMAT: json
    ports:
      - "8080:8080"
    healthcheck:
      test: ["CMD", "curl", "-fsS", "http://localhost:8080/health/ready"]
      interval: 30s
      timeout: 10s
      retries: 3
      start_period: 60s
    depends_on:
      postgres:
        condition: service_healthy
    deploy:
      resources:
        limits:
          memory: 2G
        reservations:
          memory: 1G
    stop_grace_period: 45s   # longer than SHUTDOWN_TIMEOUT_SECONDS; Docker's default is 10s
    restart: always

volumes:
  postgres_data:
```

## Kubernetes Deployment

Two options are in the repository:

- **Helm** (recommended): `deploy/helm/ragbox`, see the [Helm deployment guide](guide/helm-deployment.md)
- **Plain manifests**: [`deploy/kubernetes/`](https://github.com/llm4s/rag_in_a_box/tree/main/deploy/kubernetes)

Quick start with the plain manifests:

```bash
# Create namespace
kubectl create namespace ragbox

# Create secrets
kubectl create secret generic ragbox-secrets \
  --namespace ragbox \
  --from-literal=pg-user="rag" \
  --from-literal=jwt-secret="$(openssl rand -base64 32)" \
  --from-literal=admin-password="$(openssl rand -base64 16)" \
  --from-literal=pg-password="$(openssl rand -base64 24)" \
  --from-literal=openai-api-key="sk-..."

# Apply manifests (not the whole directory: secret.yaml would overwrite the secrets with placeholders)
kubectl apply -f deploy/kubernetes/configmap.yaml -f deploy/kubernetes/postgres.yaml -f deploy/kubernetes/api.yaml

# Check status
kubectl get pods -n ragbox
```

## Health Checks

### Endpoints

| Endpoint | Purpose | Response |
|----------|---------|----------|
| `GET /health` | Basic health | `{"status": "healthy", "version": "...", "uptime": <ms>, "system": {...}}` |
| `GET /health/ready` | Readiness: `database`, `rag_instance` and `api_keys` checks; `503` unless database and RAG instance are `ok` | `{"ready": true, "checks": {"database": {"status": "ok"}, ...}}` |
| `GET /health/live` | Liveness | `{"status": "ok"}` |

The health endpoints are public (no authentication).

### Kubernetes Probes

```yaml
livenessProbe:
  httpGet:
    path: /health/live
    port: 8080
  initialDelaySeconds: 30
  periodSeconds: 10

readinessProbe:
  httpGet:
    path: /health/ready
    port: 8080
  initialDelaySeconds: 10
  periodSeconds: 5
```

## Monitoring

### Prometheus Metrics

Enable with `METRICS_ENABLED=true`. Metrics are available at `/metrics`, by default to
administrators only (`METRICS_REQUIRE_AUTH=true`). Give Prometheus a credential:

```yaml
scrape_configs:
  - job_name: ragbox
    authorization:
      credentials_file: /etc/prometheus/ragbox-api-key   # API_KEY or an admin-scoped rat_ token
    static_configs:
      - targets: ["ragbox:8080"]
```

Set `METRICS_REQUIRE_AUTH=false` only if `/metrics` cannot be reached from untrusted networks
(the names of collections and ingestion sources appear in its labels).

Or set `METRICS_PORT` (for example `9090`): the same metrics on a port of their own, without sign-in
and with nothing else on it. Keep that port inside your network or cluster: do not publish it, and
do not route an ingress or load balancer to it.

All metrics are listed in the [API reference](api/health.md#metrics).

### Alerting

There is no bundled Grafana dashboard; useful alerts are:

- `ragbox_ready == 0` - Service not ready
- `ragbox_component_status{component="database"} == 0` - Database unreachable
- `time() - ragbox_stats_last_refresh_timestamp_seconds > 300` - The counts and the readiness are out of date
- `time() - max by (source) (ragbox_ingestion_last_success_timestamp_seconds) > 86400` - A source without a recent success; set the time to more than its schedule's interval. Add `unless on (source) max by (source) (ragbox_ingestion_paused) == 1` to leave out paused sources
- `sum by (source) (increase(ragbox_ingestion_runs_total{outcome="error"}[1h])) > 0` - A failed run, also of a source that has never succeeded, which the alert above cannot see
- `max by (source) (ragbox_ingestion_removals_held_back) > 0` - Removals wait for [an approval](guide/configuration.md#removal-limit)
- `sum by (source) (increase(ragbox_ingestion_documents_total{result="failed"}[1h])) > 0` - Documents that could not be ingested
- `max(ragbox_documents_oldest_waiting_seconds) > 900` - A document is stored but could not be indexed for 15 minutes, for example because the embedding provider is down, or because there are only [`api` servers](#server-roles)
- `min(ragbox_index_matches_configuration{setting="embedding"}) == 0` for a day - The index was built with another embedding model than the configured one, and is [not rebuilt yet](guide/configuration.md#old-model). If the server cannot call the index's model, for example because its key was removed, **searches use keywords only and new documents wait, although the server reports that it is ready**
- `increase(ragbox_queries_keyword_only_total[15m]) > 0` - Questions answered from keywords only, for this or another reason, such as an embedding provider that is down
- `sum(rate(ragbox_queries_total{outcome="no_results"}[1h])) / sum(rate(ragbox_queries_total[1h])) > 0.2` - More queries without results; compare with your usual share
- `sum(rate(ragbox_queries_total{outcome="error"}[5m])) / sum(rate(ragbox_queries_total[5m])) > 0.05` - Failing queries
- `histogram_quantile(0.95, sum by (le) (rate(ragbox_query_stage_duration_seconds_bucket{stage="search"}[5m]))) > 1` - Slow search
- `ragbox_db_pool_waiting_requests{pool="ragbox-pool"} > 0` for 5 minutes, or `increase(ragbox_db_pool_timeouts_total[5m]) > 0` - The database pool is too small or its queries too slow
- `rate(ragbox_jvm_gc_collection_seconds_total[5m]) > 0.1` - High GC pressure

## Scaling

### Horizontal Scaling

RAG in a Box supports horizontal scaling with shared PostgreSQL:

1. Ensure `JWT_SECRET` is identical across all instances
2. Sign-in sessions are in the database, so every replica knows them, and no session affinity is needed
3. Rate limits and login throttling are counted by each instance for itself, so the effective limit is multiplied by the
   replica count, also for guessing passwords: see [Several servers](guide/configuration.md#rate-limits-several-servers)
4. Schema migrations at startup are safe with several replicas (Flyway serialises them with
   a database lock); or run them once with `--migrate-only` and set `DB_MIGRATE_ON_START=false`
5. Schedules and `INGEST_ON_STARTUP` are safe on every replica: each due time is run once, by one
   of them, and a source never runs twice at the same time (see [Several replicas](guide/configuration.md#several-replicas))
6. [Runtime settings](guide/configuration.md#runtime-settings) changed on one replica reach the
   others within about 5 seconds
7. [Live events](api/websocket.md) reach the browsers connected to any replica. They need a direct or session-mode connection to PostgreSQL
8. Scale API replicas:

```yaml
# Kubernetes
apiVersion: apps/v1
kind: Deployment
spec:
  replicas: 3
```

### Separate workers {#server-roles}

One container does everything, and so does each of several replicas. Leave it like that until one of these is true:

- Indexing a lot of documents slows down searches and answers.
- You want to scale the two apart, for example two servers for users and four that index over the weekend.
- The servers that users reach should not run ingestion.

Then run the same image as two deployments on the same database, and set `SERVER_ROLE`:

| What runs | `api` | `worker` | `all` (default) |
|---|---|---|---|
| API, admin UI, `/ws`, sign-in | yes | no | yes |
| `/health`, `/health/ready`, `/health/live`, `/metrics` | yes | yes | yes |
| Indexing waiting documents, filling and switching a rebuilt index | no | yes | yes |
| Ingestion schedules, runs that wait to begin, `INGEST_ON_STARTUP` | no | yes | yes |
| Runs that somebody starts with the admin UI or the API | yes | no | yes |
| Documents sent through the API, without `indexLater` | yes | no | yes |
| Receiving the live events of other servers, for the browsers connected to this one | yes | no | yes |
| Noticing within seconds that another index became active | yes | yes | yes |
| Migrations at startup, following changed runtime settings, reading what the metrics show | yes | yes | yes |
| Deleting old query log entries, ingestion history and expired sessions | yes | yes | yes |

Every server deletes old data, so that a retention time you set never depends on a worker.

- **Give all servers the same settings**: database, provider keys, sources, sign-in. The startup checks are the same for every role.
- **Always run at least one `worker` or `all`.** With only `api` servers, documents of ingestion runs and of uploads with `indexLater` wait forever, schedules never run, and a
  rebuild does not finish. Nothing is lost: it all goes on when a worker starts. An `api` server says in its log at startup that it needs one.
- **Do not send users to a worker.** It answers only the health endpoints and `/metrics`; anything else gets `401` or `404`.
- **A source that reads a local directory** needs that directory on the workers. The `api` servers need it too if somebody starts its runs in the admin UI or with the API, as such a run is done
  by the server that gets the request. If it is missing there, the run fails and removes nothing. If it is empty or has other files, the run removes the documents that it does not find, up to the
  [removal limit](guide/configuration.md#removal-limit).
- **Cancelling, pausing and resuming** work from any `api` server for runs on any other.

**What to watch:** `ragbox_documents_waiting` and `ragbox_documents_oldest_waiting_seconds`, on any server. If they keep growing, there is no worker, or too few, or the embedding provider is
failing: see [Alerting](#alerting). For more speed add workers, or raise [`INDEX_MAX_CONCURRENT_DOCUMENTS`](guide/configuration.md#background-indexing). A worker is ready when it reaches
the database and can build its embedding pipeline.

**Upgrade order:** first update all servers to a version with `SERVER_ROLE`, and only then split them. An older version ignores the setting: its "worker" is a full server with the API and the admin UI. To go
back to such a version, first set all servers to `all` and remove the workers.

With Helm, set [`worker.enabled`](guide/helm-deployment.md#workers). With the Kubernetes manifests, see
[their README](https://github.com/llm4s/rag_in_a_box/blob/main/deploy/kubernetes/README.md#separate-workers). With Docker Compose, add a `docker-compose.override.yml`:

```yaml
services:
  api:
    environment:
      SERVER_ROLE: api
  worker:
    extends:
      file: docker-compose.yml
      service: api
    container_name: ragbox-worker
    environment:
      SERVER_ROLE: worker
    ports: !reset []
```

### Connection Pooling

The main HikariCP pool of each instance has these defaults:
- Maximum pool size: 10 connections (`DB_POOL_SIZE`)
- Minimum idle: 2 connections
- Connection timeout: 30 seconds
- Idle timeout: 10 minutes

The pool is shared by every component (registries, chunk store, permission search index, search pipelines).
Blocking JDBC calls run on the blocking thread pool, so `DB_POOL_SIZE` bounds concurrent
database work rather than request concurrency.

Each server opens more connections beside that pool:

- **Document locks:** a second pool of up to `DB_POOL_SIZE`, used while documents are written.
- **Events:** one that listens for the events of other servers (`ragbox-events` in `pg_stat_activity`), except on a [worker](#server-roles).
- **Ingestion runs:** one for each run, up to `INGEST_MAX_CONCURRENT_RUNS` (default `2`), one for a request that is refused, and one for each
  `POST /api/v1/ingest/directory` at the same time.

So set PostgreSQL's `max_connections` to at least **`servers x (2 x DB_POOL_SIZE + INGEST_MAX_CONCURRENT_RUNS + 4)`**, plus what other programs
need. With the defaults that is 26 for each server. Count workers too, and the additional servers that run during a rolling update. PostgreSQL's own default is 100.

This is the most a server can open, with two directory requests at the same time. Most of the time it has far fewer: 5 after the start. While it wrote, searched and ran two directory requests at once, it had 23. A rebuild of the index needs no more.

## Backup and Recovery

### Database Backup

Both kinds have everything, also the vectors. `pg_dump` must not be older than the server, which is version 18 if you use the bundled one.

```bash
# As plain SQL (large file)
pg_dump -U rag -h localhost -d ragdb > ragbox_backup.sql

# Compressed
pg_dump -U rag -h localhost -d ragdb -Fc > ragbox_backup.dump
```

To restore, first stop every ragbox server: one that starts creates its tables. Then restore one of them into an empty database:

```bash
dropdb -U rag -h localhost --if-exists ragdb   # deletes what is there
createdb -U rag -h localhost ragdb

psql -U rag -h localhost -d ragdb -v ON_ERROR_STOP=1 --single-transaction -f ragbox_backup.sql
# or
pg_restore -U rag -h localhost -d ragdb --single-transaction ragbox_backup.dump
```

If a command fails, nothing of the backup is restored. The user needs the right to create databases and the `vector` extension.

With Docker Compose, use the tools of the database container, and give the files through the shell:

```bash
docker compose exec -T postgres pg_dump -U rag -d ragdb -Fc > ragbox_backup.dump

docker compose stop api
docker compose exec -T postgres dropdb -U rag ragdb
docker compose exec -T postgres createdb -U rag ragdb
docker compose exec -T postgres pg_restore -U rag -d ragdb --single-transaction < ragbox_backup.dump
docker compose up -d
```

### Disaster Recovery

1. Regular automated backups (daily recommended)
2. Test restore procedure quarterly
3. Keep backups in separate region/availability zone
4. Document recovery time objective (RTO) and recovery point objective (RPO)

## Troubleshooting

See [troubleshooting.md](troubleshooting.md) for common issues and solutions.

## Upgrading

### From the image `0c8cfdb` {#from-0c8cfdb}

The Helm chart 0.5.0 and the Kubernetes manifests used this image by default. Users, documents, collections and permissions stay, and search
works during and after the upgrade. Back up the database first. The first new server migrates it. What to know:

- **Leave the embedding model and its dimensions as they are** in this step: [the server now remembers them](#index-record).
- **The database now stores the text of every document**: see [what that means](#document-text). Documents from before the upgrade have no text until they are
  written again. They are found as before, but [a rebuild of the index](#index-rebuild) needs their texts.
- **A client can get `202`** for a document that is [stored but not indexed yet](#stored-first).
- **A finished ingestion run no longer means that its documents are found**: they are [indexed in the background](#background-indexing).
- **Schedules** [belong to each source](#source-schedules), and the [run history](#run-history) starts empty.
- **Sign-in with OAuth**: the Helm chart and the manifests [no longer set `OAUTH_SESSION_STORAGE`](#shared-state). Do you use the new ones with an older image
  of your own? Then set it yourself, as said there.
- **To go back**, first wait until [no document waits](#stored-first). Then `helm rollback` works, also on the migrated database, unless you have rebuilt the
  index and [removed the first one](#index-rebuild). With OAuth, everyone signs in again.
- **Separate workers**: first upgrade, then [turn them on](#server-roles).
- **Kubernetes manifests**: [delete the Deployment of PostgreSQL](#postgres-statefulset) before you apply the new `postgres.yaml`.

### From the image `9e5427d` {#from-9e5427d}

The Helm chart and the Kubernetes manifests used this image by default until December 2026. Before you
upgrade from it, also read the notes [for `0c8cfdb`](#from-0c8cfdb), and check these settings:

- **`ADMIN_PASSWORD`** (Helm: `secrets.security.adminPassword`) must have 12 characters or more, and must not
  be a placeholder from the examples; the same goes for `JWT_SECRET`, with 32 characters. Otherwise the server
  does not start. Changing `ADMIN_PASSWORD` does not change the password of an admin user who already
  exists: sign in with the old one, and then change it.
- **`ALLOWED_ORIGINS`** (Helm: `config.cors.allowedOrigins`): if it was not set, browser apps on any origin
  could call the API. Now they cannot, unless you list their origins.

### Bundled database: PostgreSQL 15 to 18 {#postgres-18}

The database in the Compose files, the Helm chart and the Kubernetes manifests is now PostgreSQL 18; it
was 15. PostgreSQL 18 cannot read the files of version 15. On an old volume it stops with `database files
are incompatible with server`, the server does not start, and the data is not changed. Either move
the data as below, or stay on 15 for now. An external database is not affected.

**Stay on 15.** Compose: set the image to `pgvector/pgvector:pg15`. Helm: set `postgresql.image.tag: pg15`.
Kubernetes manifests: set the image in `postgres.yaml`, and [delete the old Deployment](#postgres-statefulset).

In the steps below, stop if a command fails. The commands use the default user `rag` and database `ragdb`.
Rebuilding the vector index makes the restore of a large database slow.

#### Compose

Works before or after you update `docker-compose.yml`. Find the volume with `docker volume ls`: its name
is the project (by default the directory) followed by `_postgres_data`.

```bash
VOLUME=rag_in_a_box_postgres_data
docker compose down   # without -v, which would delete the data

# 1. Dump the database with PostgreSQL 15
docker run -d --name ragbox-pg15 -v $VOLUME:/var/lib/postgresql/data pgvector/pgvector:pg15
until docker exec ragbox-pg15 pg_isready -U rag -d ragdb; do sleep 1; done
docker exec ragbox-pg15 pg_dump -U rag -d ragdb -Fc > ragbox-pg15.dump
docker stop ragbox-pg15
docker rm ragbox-pg15

# 2. Copy the old volume, then remove it
docker volume create ragbox-pg15-backup
docker run --rm -v $VOLUME:/from:ro -v ragbox-pg15-backup:/to pgvector/pgvector:pg15 cp -a /from/. /to/
docker volume rm $VOLUME

# 3. With the new docker-compose.yml: start only the database, and restore
docker compose up -d --wait postgres
docker compose exec -T postgres pg_restore -h localhost -U rag -d ragdb --single-transaction < ragbox-pg15.dump

# 4. Start the server
docker compose up -d
```

When you have checked the result, delete the copy: `docker volume rm ragbox-pg15-backup`.

#### Helm

The names below are for a release called `ragbox`. If you have already upgraded the chart, first go back to
15: `helm upgrade` with `--set postgresql.image.tag=pg15`, then `kubectl delete pod ragbox-postgresql-0`,
as Kubernetes does not replace the failing pod by itself.

```bash
# 1. Stop the server and dump the database with PostgreSQL 15
kubectl delete deployment ragbox
kubectl exec ragbox-postgresql-0 -- pg_dump -U rag -d ragdb -Fc > ragbox-pg15.dump

# 2. Keep the old disk, and remove the old database and its claim
PV=$(kubectl get pvc data-ragbox-postgresql-0 -o jsonpath='{.spec.volumeName}')
kubectl patch pv $PV -p '{"spec":{"persistentVolumeReclaimPolicy":"Retain"}}'
kubectl delete statefulset ragbox-postgresql
kubectl delete pvc data-ragbox-postgresql-0

# 3. With the new chart: start only the database, and restore
helm upgrade ragbox ./deploy/helm/ragbox -f my-values.yaml \
  --set replicaCount=0 --set autoscaling.enabled=false --set migrations.job.enabled=false
kubectl rollout status statefulset/ragbox-postgresql
kubectl exec -i ragbox-postgresql-0 -- pg_restore -h localhost -U rag -d ragdb --single-transaction < ragbox-pg15.dump

# 4. Start the server
helm upgrade ragbox ./deploy/helm/ragbox -f my-values.yaml
```

When you have checked the result, delete the old volume (`$PV`).

**Kubernetes manifests**: the same steps with `-n ragbox`, the deployments `ragbox-api` and `ragbox-postgres`,
and the claim `ragbox-postgres-pvc`. In step 3 apply `postgres.yaml`, in step 4 `api.yaml`. The new PostgreSQL is a StatefulSet, with the pod `ragbox-postgres-0`.

### Kubernetes manifests: PostgreSQL is a StatefulSet {#postgres-statefulset}

It was a Deployment. If its pod was deleted, Kubernetes could start a new one while the old one still used the same volume, which can damage
the data. The Helm chart always had a StatefulSet and is not affected. If you use the manifests, delete the Deployment, and then apply the new file:

```bash
kubectl delete deployment ragbox-postgres -n ragbox
kubectl apply -f deploy/kubernetes/postgres.yaml
kubectl rollout status statefulset/ragbox-postgres -n ragbox
```

The data stays, as it is in the claim `ragbox-postgres-pvc`: do not delete that. The server cannot answer until the new pod is ready.
If you forget to delete the Deployment, the new pod does not start and the old PostgreSQL goes on, except on storage that several nodes can use at once, such as NFS. Your volume must still have the data of
the same PostgreSQL version: [15 to 18](#postgres-18) needs its own steps.

### A rebuild checks the whole address of the embedding provider {#rebuild-destination}

The [estimate](api/rebuild.md#estimate) of a rebuild now has a `destination`, an opaque name of the whole URL that the documents would be sent to. Send it back
[to start the rebuild](api/rebuild.md#start), and the server refuses (`409`) if it would use another URL, also if both look the same because the difference is hidden. The admin UI does this.

- **Scripts go on working.** Without `destination`, the server checks only what it did before.
- **Rolling updates work**, and you can go back to the previous version. Older servers ignore `destination`, so the whole URL is checked only once all servers are updated.
- **The migration** creates one small table, `destination_key`, with a random key that all servers share, and touches no other.

### Ingestion runs say why documents failed {#run-failures}

The result of an ingestion run and the [history](api/ingestion.md#runs) name [the first 10 documents that failed, and why](api/ingestion.md#failures). Before,
only the server log had the reasons. The admin UI shows them on the *Ingestion* page.

- **Only administrators can see them**, as all of the ingestion API. Secrets in URLs are masked before they are stored.
- **Rolling updates work**, and you can go back to the previous version. Runs of older servers have no reasons, only the number.
- **The migration** adds a column to `ingestion_runs`, and changes no rows.

### Ingestion runs store, and the servers index in the background {#background-indexing}

A run of an ingestion source now ends once everything is stored. The servers then index the documents, each server several at once.

**What you will notice**

- **A finished run no longer means that its documents are found.** `documentsAdded` and `documentsUpdated` count what is stored. How many documents still wait is
  on the *Ingestion* page and in [the API](api/ingestion.md#waiting), for each source. This also holds for `POST /api/v1/ingest/directory` and `/url`. A script that
  searches right after a run has to wait until `documentsWaiting` is 0.
- **A document that cannot be embedded is no failure of the run any more.** `documentsFailed` and `succeeded_with_failures` are only for documents that could not be read or
  stored. If you have an alert on them, add one on `ragbox_index_documents{state="active",status="failed"}`.
- **Deletes and moves to another collection take effect at once**, also while thousands of documents wait. Until a changed document is indexed, its
  previous version is found. A file that was renamed is not found until it is indexed under its new name.
- **The oldest waiting document can be older than before** after a large run. If you have an alert on `ragbox_documents_oldest_waiting_seconds`, see
  [the new advice](api/health.md#metrics).
- **More requests to the embedding provider at once**: up to 4 for each server. Set [`INDEX_MAX_CONCURRENT_DOCUMENTS`](guide/configuration.md#background-indexing) to `1` for one at a time.
- **A rate limit (429) is no failure of a document.** The server pauses and goes on. The document waits without an error.
- **Administrators can try failed documents again at once**, on the *Search Index* page or [through the API](api/rebuild.md#retry).

Documents sent through the API are indexed with their request, as before. A client can ask not to wait for that, with
[`indexLater=true`](api/documents.md#index-later). Update all servers first: one of an earlier version ignores it, and answers after indexing.

**Rolling updates work**, and you can go back to the previous version, which then indexes what waits, one document at a time. While both versions run, a run on an old
server still indexes its documents itself, and old servers still count a rate limit as a failure.

**The migration** adds two columns and an index to `index_documents`, which has no texts. Writes wait for that moment.

### Sign-ins and live events are shared by all servers {#shared-state}

**Sign-in sessions (`AUTH_MODE=oauth`) are always in the database.** Before, they were in each server's memory unless `OAUTH_SESSION_STORAGE=postgres` was set.

- **With `OAUTH_SESSION_STORAGE=postgres`**, which the Helm chart set by default, everyone stays signed in, apart from the time when both versions run (see below).
- **Otherwise everyone signs in once more** after the upgrade, as after every restart before. From then on, sessions survive restarts.
- **`OAUTH_SESSION_STORAGE` has no effect on the new version.** Remove it only once all servers run the new version, as older ones need it. The server still starts
  with any value, and says so in the log unless it is `postgres`.
- **The Helm chart (from 0.6.0) and the manifests no longer set it**, and `config.auth.oauth.sessionStorage` has no effect. If you use them with an older image
  of your own and several replicas, set `OAUTH_SESSION_STORAGE: postgres` yourself, with `extraEnv` or in `configmap.yaml`. Without it, sign-in fails now and then.
- **Session ids are stored as hashes.** The migration replaces those of existing sessions; the browsers keep theirs.
- **The database now has these sessions:** user id, e-mail address, name and groups of everyone who is signed in. Protect it and its backups accordingly.
- **To end all sessions**, run `DELETE FROM oauth_sessions;`. A restart no longer does it.
- **While servers of both versions run, people may have to sign in again**, even more than once: old and new servers do not know each other's sessions. This ends when
  the last old server is gone. To avoid it, stop the old servers before you start the new ones. After going back to the old version, everyone signs in again.

**Live events reach the browsers on every server.** An administrator's [WebSocket](api/websocket.md) used to get only the events of the server it was connected to.

- Each server needs **one more database connection**: see [Connection Pooling](#connection-pooling).
- Servers of the previous version neither send nor receive the events of others.
- Every database role that may connect to ragbox's database can listen to these events (source names and masked error messages). If others share
  the PostgreSQL server, `REVOKE CONNECT ON DATABASE ragdb FROM PUBLIC` and grant it to ragbox's own user.

**Rate limits have not changed:** each server counts for itself. The documentation now says [what that means](guide/configuration.md#rate-limits-several-servers).

**The migration** only changes the ids in `oauth_sessions`.

### Each ingestion source has its own schedule {#source-schedules}

A source can now have its [own schedule](guide/configuration.md#schedules). The schedules are kept in the database, so each due time
is run once, by one of the servers, and administrators can [change and pause them](api/ingestion.md#schedule). Existing configurations work as they are:
`INGEST_SCHEDULE` applies to every source without its own.

**What you will notice**

- **Intervals (`6h`) count from the last due time**, on all servers together, and no longer from the start of each server. The first run is one
  interval after the upgrade. A restart no longer begins the interval anew, and a long run no longer delays the next one.
- **A run that comes due while its source is being run is no longer skipped:** the source runs once more afterwards. So a source that takes longer than its
  interval runs all the time. Give it a longer interval.
- **Sources no longer wait for each other.** A server runs up to two at once (`INGEST_MAX_CONCURRENT_RUNS`), which takes more memory, one more database
  connection, and more requests to the embedding provider. Set it to `1` for one at a time, as before.
- **`POST /api/v1/ingest/run` answers `409` only if every source is being run.** Otherwise it runs the others, and the result of each source that it could not start
  has `notStarted: true` and an `error`.
- **`nextScheduledRun`** is the same on every server.
- **The log** has one line for each source that ran on schedule, on the server that ran it, and no longer "Skipping scheduled ingestion".

**Rolling updates work**, and you can go back to the previous version. While both versions run, those of the previous version go on with their own
schedule. So a source can run twice for a due time, but never at the same time. The old servers ignore pausing, changed schedules, sources' own schedules and
cancelling, and skip a run of all sources while a new one runs any of them. After going back, only the configuration counts.

The migration creates a small table, `ingestion_schedules`, and adds a column to `ingestion_runs`.

### Ingestion runs have a history {#run-history}

The server now records each run of an ingestion source, and [shows them](api/ingestion.md#runs). The ingestion status and the last-success metric come
from there, so they are the same on every server and survive a restart.

- **The history starts empty.** Until a source's next run, the status has no result for it, and there is no last success.
- **The migration** creates one small table, `ingestion_runs`, and touches no other.
- **Rolling updates work**, and you can go back to the previous version. Older servers write no history, so their runs are missing. The status of
  the new servers still says `running` during them.
- **Runs are kept for 90 days.** See [`INGEST_HISTORY_RETENTION_DAYS`](guide/configuration.md#ingestion-history).

### The index can be rebuilt without downtime {#index-rebuild}

You can now change the embedding model or the default chunking while the server is in use: see
[Changing the embedding model](guide/configuration.md#changing-embedding-model). Nothing is rebuilt until you say so.

- **The migration** adds a column to `chunk_registry` and `search_indexes`, two tables and a trigger. It copies no rows, but it reads `chunk_registry` once (about 3
  seconds for a million chunks) and blocks writes meanwhile.
- **Rolling updates work.** Older servers go on with the first index, and the new ones notice what they write. Please update every server before you start a rebuild: an older
  server does not switch. It goes on searching the first index, which stays up to date until you remove it.
- **Do not remove the first index (`id` 1) while an older server runs**, or if you may go back to the previous version.
- **Going back to the previous version** works until the first index is removed. That version only knows the first index: it searches and updates that one, with the model it was built with. A later
  update to this version goes on where it was, and brings the other index up to date. Once the first index is removed, older versions do not
  work any more: they cannot store a document, and find nothing.
- **The database user needs to create and drop tables** for a rebuild, as at the first start.

### The index keeps its embedding model {#index-record}

The server now remembers which embedding model the index was built with, and uses that one until you rebuild the index, whatever is
configured. See [Changing the embedding model](guide/configuration.md#changing-embedding-model).

- **Do not change the embedding model or its dimensions in the same step as this upgrade.** Your database does not say yet which
  model its vectors are from, so the first start takes the configured one. With another model of the same length,
  that would be wrong, and nothing can notice it.
- **If no vector is as long as the configured model's**, the server cannot know the model. It starts, but searches use keywords
  only and new documents wait. Set the model the index was built with (or correct `EMBEDDING_DIMENSIONS`), and restart.
- **If only some vectors have that length**, the model was changed earlier. Searches by meaning find only those, as before.
  A warning says how many others there are. If the earlier
  change was to a model of the same length, the server cannot tell. In both cases a [rebuild](guide/configuration.md#changing-embedding-model) puts it right.
- **If you configure another embedding provider later, the old one still gets every question and new document**, at the address recorded
  with the index (`EMBEDDING_BASE_URL` at the first start). See
  [how to stop that](guide/configuration.md#stop-old-provider).
- **`PG_TABLE_NAME` no longer switches to another vector table.** The first start records it.
- **The migration** adds a small table and a column. It copies and changes no vectors. It needs a short exclusive lock on `document_index`.
- **Rolling updates work**, and you can go back to the previous version. Older servers do not know the record and use the model they are
  configured with, so leave it as it is until every server is updated. After going back, do not change it either.

### Permissions always apply {#always-permissions}

The server used to start without permissions when it could not create its permission tables, unless
`PERMISSIONS_REQUIRED=true` was set. It logged `Permission-based RAG: DISABLED` at each start, and then
every user could find every document. If your log says `Permission-based RAG: enabled`, only the setting
changes for you.

- **`PERMISSIONS_REQUIRED` is gone.** Remove it. A server that still has it starts as usual, and logs a
  warning if it is `false`.
- **The server does not start without the permission tables.** The error says why. The database needs the
  `vector` extension, and the database user must be allowed to create tables.
- **Documents indexed without permissions are kept**, and move to a collection at the first start: the
  one they were sent with (`collection`), or else `default`, which everybody may query. A named
  collection that does not exist is created for administrators only, and a warning names it: set
  [who may query it](/api/permissions#collections).
- **Some users can stop finding documents.** If you ran without permissions and then with them on an earlier
  version, that version moved these documents to `default`, whatever collection they named, so everybody
  could find them. They now go to their collection at the first start, by the same rules.
- **The server does not start if such a document names an impossible collection**, such as `HR files` or
  one that has sub-collections. Nothing is changed. The error names the collections and has the SQL to
  move their documents to `default`.
- **Send documents with `readableBy` again** if you sent them while the server ran without permissions.
  It did not store who may read them, so everybody who may query their collection can.
- **Delete the chats of access tokens with a collection list.** Until December 2026, a server without permissions let such a
  token chat about the documents of every collection, and the token can read those chats again now. Run this in the database once the last
  old server is gone. It deletes all chats of such tokens, with their messages:

  ```sql
  DELETE FROM chat_sessions s USING access_tokens t
  WHERE s.owner_id = 'token:' || t.id AND t.collections IS NOT NULL;
  ```
- **Delete by id what you deleted or replaced in that time**, if it was indexed with permissions before:
  the old version can still be in the index. [Searches no longer find it](#checked-results). Sending the document
  again works too.

### Search results are checked against the documents {#checked-results}

What a search finds is returned, or given to the model, only if the document is registered, in that
collection, and open to the caller. There is nothing to set. At each start the server looks for documents whose
vectors and registration disagree, which only old versions left behind, and logs a warning with their number
and up to ten ids:

- **Not registered, from a configured source of an early version:** it is registered now, so it is still found, and also
  listed. A sync that deletes what it does not list can now delete it.
- **Registered in another collection than its vectors are in**, and not one of the [documents that move to their
  collection](#always-permissions): nothing says which is right, so neither is changed, and searches no longer find
  it. Delete it by id, and send it again if you still want it. Only sending it again is not enough: it can count as
  unchanged.
- **Deleted by an old version that left its vectors, or never completely indexed:** searches no longer find it. Delete it
  by id to remove the vectors, or send it again.

### A document that cannot be indexed now is accepted {#stored-first}

A document is now stored first, and then indexed from the stored text. If indexing fails, for example because the
embedding provider is down, the server keeps the document and goes on trying. Your client does not have to send it again.

- **`202 Accepted` is new**, for `POST /api/v1/documents`, `POST /api/v1/documents/upload` and `PUT /api/v1/documents/{id}`.
  It means: stored, not searchable yet. These requests used to fail with `500`. The body is the usual one, with `"indexed": false`.
- **Check your clients.** One that takes only `200` and `201` for success reports a failure that is none. One that
  repeats a `POST` until it gets `201` creates the document again each time; use `PUT` with your own id. Repeating a `PUT` is harmless.
- **A change of `readableBy` or `collection`, and a delete, take effect at once**, also if indexing fails. Before, a
  failed update left the document as it was. A document that moved, or that lost readers, is not found until it is indexed.
- **A run of a source** still counts a document that is only stored as failed.
- **A collection that documents wait in** cannot be deleted or get sub-collections.
- **New metrics and an alert:** see [Alerting](#alerting).
- **The migration** only adds an empty table.
- **Documents of earlier versions** stay as they are. Those whose last update stopped part way (hash `incomplete`) still
  have to be sent again: the text of that update was never stored.
- **Rolling updates work**, and you can go back to the previous version. Until every server is updated:
  - replace the old servers soon, and do not restart one: in a rare case, when servers of both versions stop while they write the
    same document, an old server that starts can give readers back whose access was withdrawn. Sending the document again corrects it
  - an old server that does not [check search results](#checked-results) yet can still find a document that was just deleted, moved
    or closed to somebody, if a new server stopped before it changed the index. A new server finishes that
  - an old server answers `unchanged` for a document that waits; a new one indexes it
  - an old server that starts can close a document again that a waiting change opened to more readers; send it again
  - an old server cannot repair its own interrupted update of a document that a new one wrote: the
    document keeps its narrower access until it is sent again
  - after going back, nothing indexes the documents that wait. Before you do, wait until `ragbox_documents_waiting` is 0,
    or send those documents again with another content hash. The next upgrade keeps what the old version wrote

### The text of each document is stored {#document-text}

From this version on, the database holds the [full text of every document](#stored-texts). Read what that
means for encryption, backups and disk use before you upgrade. There is nothing to set, and answers of
the API do not change.

- **Documents indexed earlier have no text yet.** Each gets it when it is next written, also when it is
  unchanged, and is not embedded again. Configured sources do this with their next run. Send documents
  that came through the API once more. An ingester that asks `POST /sync/check` first and skips
  unchanged documents has to send them all once.
- **The migration** adds empty columns and does not rewrite the table. It needs a short exclusive lock on
  `document_registry`, so do not start it during a long transaction on that table, such as a backup.
- **Rolling updates work.** Servers of the previous version can run on the migrated database, and you can go back to that
  version. When one of them writes a document, the text stored before no longer counts, and the next write
  through a new server replaces it. One case is not noticed: a client sends its own `contentHash`, and
  sends another text with the same hash and another collection or `readableBy` to an old server.
- **Texts over 50 MB are refused.** Set `MAX_DOCUMENT_TEXT_MB` if a source has longer ones.

### Large clean-ups at a source need approval

A run of a directory, web or S3 source used to remove every document the source no longer lists. It now
removes none of them when the source lists nothing, or when more than 20% of its documents (and at least
10) would go. An administrator approves such a removal with **Review removal** on the Ingestion page or
`POST /api/v1/ingest/run/{source}?maxRemovals=N`. To keep the old behaviour, set `removal-limit = false` on the
source. See [Limit on removals](guide/configuration.md#removal-limit).

`POST /api/v1/ingest/directory` can now hold back removals too, with the same limit. It still answers `200`: a script that
relies on the removal must check `removalsHeldBack` in the result. To approve the removal, send the request again with
`"maxRemovals": N`. This limit cannot be switched off. An earlier server ignores the field, and removes without a limit.

A page of a web source that answers `404` or `410` now counts as gone. Before, one dead link stopped every removal of the
source. So the first runs can remove pages that disappeared long ago, or hold them back for your approval. With
`removal-limit = false` there is no limit if the whole site answers `404` for a while.

### Directory ingestion through the API

The directory ingestion API now uses the normalised absolute path as the source ID.
If you used a relative path or a path with a trailing slash or `.` segment,
run a final sync with each original path and its usual file patterns before upgrading.
This removes entries for files already deleted from disk. After the upgrade, a sync
can update ownership only for files it still finds. Remove any stale entries left
under an old source ID manually.

### Minor Versions

```bash
# Pull latest image
docker compose pull

# Recreate the API container (brief downtime; run several replicas behind a load balancer for zero downtime)
docker compose up -d --no-deps api
```

### Major Versions

1. Read release notes for breaking changes
2. Backup database
3. Stop services
4. Update and restart; pending schema migrations are applied at startup (or run
   `--migrate-only` first, see [Schema migrations](#schema-migrations))

```bash
docker compose down
docker compose pull
docker compose up -d
```

### Re-indexing

The release that moves to llm4s 1.1.0 chunks text and extracts HTML differently. Existing documents
keep working as they are, and unchanged documents are not indexed again when you send them.

To index them the new way while searches go on, run the configured sources and send the other documents once more, so that
[the text of each is stored](#document-text). Then [rebuild the index](api/rebuild.md); no setting has to change for that.

Or start afresh. Searches then find nothing until the documents are back. Both ways call the embedding provider for every document:

1. Back up the database. Documents added through the API or upload are not kept anywhere else in
   their original form: make sure you can send them again.
2. Delete the documents: `DELETE /api/v1/documents?all=true` (administrators only; collections and
   their permissions are kept; the next start then takes the configured embedding model), or a batch at a time with `documentIds`.
3. Run the configured sources (`POST /api/v1/ingest/run`), and send the other documents again.
4. Wait until `documentsWaiting` is 0 for every source in `GET /api/v1/ingest/status`. A run only stores the documents. They are found once they
   are [indexed](#background-indexing).

After the same upgrade, check that:

- API clients that set `similarityThreshold` expect chunks found by keyword search only to be
  dropped (they used to be kept).
- custom `systemPrompt`s ask for `[n]` citations, if you want them.
- clients that name a `collection` only in a document's `metadata` expect the document in that
  collection (it used to go to `default`); see [Which collection](/api/documents#target-collection).
  A user who is not an administrator now gets `403` when their metadata uses the key `collection`
  for anything but a collection they can query: rename the key, or name the right one in the
  `collection` field.
- no ingester or script depends on an access token of a user you are about to delete: deleting a user
  now also deletes the [access tokens they created](/guide/access-tokens#deleted-users) (it used to
  fail with a `500`).
- WebSocket (`/ws`) clients expect the server to close the connection with code `3000` when their
  credentials expire or are revoked; it used to stay open. See
  [Who receives what](/api/websocket#who-receives-what).
- API clients send a `topK` of at most 100 with a search or query; a larger one is now a `400`.
- `RAG_TOP_K` (or `rag.search.top-k`) is between 1 and 100; the server no longer starts with another
  value, even where a `topK` saved in the runtime settings overrides it.
- `DATABASE_URL` has no `@` after the `?`, except in the value of a PostgreSQL JDBC driver parameter:
  the server no longer starts with one, as it means that the password contains an unencoded `?`.
  Change the password if it had an unencoded special character: the startup log could show part of it.
- no `url` or `web` source has a login in a URL (`https://user:password@host/`). Such URLs are refused,
  as before, but the log and the source listing used to show the login: remove it and change the
  password. Documents that an old version ingested from such a URL have the login in their id and
  metadata: delete them (`DELETE /api/v1/documents`, with their `documentIds`).
- no `url` or `web` source has a secret in the query of a URL (`?token=...`). The log and the source
  listing used to show it: change the secret if others can read them. Its documents
  [still contain it](/api/ingestion#sources), unless you name the parameter in the source's
  [`secret-query-params`](/guide/configuration#secret-query-params).
- no API client reads `rag.limitations` from `GET /api/v1/config` or `GET /api/v1/visibility/config`:
  it was always empty and is gone.
- you know the names of the users you deleted before this release, and do not give one to a new user
  yet: that user would still get the old one's chats and permissions. To
  [cut that link](/guide/permissions#deleted-users), create a user with the name, delete them, and then
  create the new one. For users deleted from this release on it happens by itself, once every server
  runs the new version.
- the log has no warning about access tokens with both the admin scope and a collection list. They
  can no longer be created; replace the ones it names. Through `AUTH_TRUSTED_PROXY_HEADERS=true`
  they now keep their list when they act for a user, so requests outside it get `403`: a gateway
  that must reach every collection needs the `API_KEY` or an admin token without a list.
- with `AUTH_TRUSTED_PROXY_HEADERS=true`, a gateway that signs in with an access token with the
  `admin` scope expects each user's own permissions (`queryableBy` and `readableBy`) to apply. They
  used to be ignored, so users will now see fewer collections and documents, and get `403` from the
  sync API, exactly as through the `API_KEY` (they can now also read the collection and
  configuration endpoints open to any user). Gateways that use the `API_KEY` see no change. A
  gateway that syncs documents must do so without `X-User-Id`.
