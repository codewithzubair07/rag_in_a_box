# RAG in a Box: Design

How the server is put together today. For what it does, see the [README](README.md); for what
is planned, the [ROADMAP](ROADMAP.md) and [DESIGN-NEXT.md](DESIGN-NEXT.md); for how to extend it,
[docs/EXTENDING.md](docs/EXTENDING.md).

## Goals

1. **Turnkey**: one container next to PostgreSQL + pgvector gives a working RAG API and admin UI.
2. **Good retrieval by default**: hybrid search, sensible chunking, tunable at runtime.
3. **Safe to share**: real authentication and authorization, permission-filtered retrieval,
   ingestion that cannot be turned against the host.
4. **An llm4s showcase**: use llm4s idiomatically for everything RAG-related; where it falls
   short, work around it in one place and raise an upstream issue.

## Architecture

```
                 ┌───────────────────────────── ragbox (one JVM, http4s Ember) ─────────────────────────────┐
 Browser ──/admin──▶ StaticRoutes (Vue admin UI from the classpath)                                         │
 Clients ──/api/v1─▶ RequestLogger ▶ CORS ▶ RequestSize ▶ RateLimit ▶ public routes                         │
 Ingesters         │                                                 └▶ Authenticator ▶ Authz.tokenAllowlist │
 /ws               │                                                       ▶ AuthedRoutes[Principal]        │
                   │                                                                                         │
                   │  Routes ──▶ RAGService ──▶ PipelinePool ──▶ llm4s RAG (Llm4sPipeline)                  │
                   │         │               ├─▶ ChunkingService / CollectionConfigRegistry                  │
                   │         │               ├─▶ DocumentRegistry, ChunkStore                                │
                   │         │               └─▶ llm4s SearchIndex                                           │
                   │         ├─▶ IngestionService (+ IngestionScheduler, IngestionPolicy)                    │
                   │         ├─▶ ExperimentService, SuggestionService, QueryLogRegistry                      │
                   │         ├─▶ ChatSessionRegistry, RuntimeConfigManager                                   │
                   │         └─▶ AuthService, UserRegistry, AccessTokenRegistry, OidcService                 │
                   └──────────────────────────────── one HikariCP pool ──────────────────────────────────────┘
                                                        │
                                   PostgreSQL + pgvector (Flyway-managed ragbox tables,
                                   llm4s-owned vector / keyword / permission tables)
                                                        │
                                   LLM, embedding and reranking providers (via llm4s)
```

## Technology

| Layer | Choice |
|---|---|
| Language, runtime | Scala 3.9 (LTS), Java 21 |
| HTTP | http4s (Ember server and client), circe |
| Effects | cats-effect 3 (`IO`, `Resource`, `Supervisor`) |
| RAG | llm4s 1.1.0 (`llm4s-rag` plus the OpenAI, Anthropic, Voyage and Ollama provider modules) |
| Database | PostgreSQL 15+ with pgvector (18 is bundled); plain JDBC over HikariCP; Flyway migrations |
| Admin UI | Vue 3, Vuetify 3, Pinia, Vite, Swagger UI (served at `/admin`) |
| Tests | ScalaTest, Testcontainers (PostgreSQL, Keycloak), Vitest, Playwright |
| Packaging | sbt-assembly fat JAR, multi-stage Docker image, Helm chart |

## Startup and wiring

`RagboxServer` is the program, as a value with the parts that can be replaced: the configuration, the
[group lookup](#authorization) and the llm4s `ProviderRegistry`. `Main`, which the standard image runs, is
`RagboxServer().run(args)`; [someone else's `main`](docs/EXTENDING.md#build-your-own-server) passes its own parts.

The image starts `Main` with a classpath of the fat JAR and then `/app/extensions/*`. `Extensions` reads what those jars register for
`ServiceLoader`: group lookups (`GroupLookupFactory` of `ragbox-api`; `GROUP_LOOKUP` selects one by name) and llm4s model
providers, which llm4s finds itself. See [Extend the standard image](docs/EXTENDING.md#extend-the-standard-image).

- Each registration file is loaded by itself, so that a failure can be blamed on its jar. Another extension point needs
  its interface and a call of the same function.
- Everything is on one classpath, with no class loader for each extension. The server comes first, so its classes win.
- Files that are merged or found across all jars (`application.conf`, `logback-test.xml`, `db/migration`, the server's sections in a `reference.conf`)
  could change the server by accident, so it refuses to start with a jar that has them. This also applies to `--migrate-only`,
  which otherwise ignores extensions.

It builds everything as a `Resource`, so shutdown releases it in reverse order. The selected group lookup is created before step 2, so that one
that does not work stops the start before the database is touched:

1. Load and validate `AppConfig` (`application.conf` + environment). Invalid combinations
   (basic mode without `JWT_SECRET`, placeholder secrets, Cohere reranking without a key, ...)
   stop startup with a list of errors.
2. Create the **connection pool** (`db/ConnectionPool`, HikariCP, `DB_POOL_SIZE`). A database that does not answer yet
   is waited for, up to a minute; one that refuses the connection stops the start.
3. Run **Flyway migrations** (`db/Migrations`) unless `DB_MIGRATE_ON_START=false`;
   `--migrate-only` runs them and exits, for deploy jobs.
4. Create the llm4s **`PgSearchIndex`** over the same pool, with its tables (collections, principals).
   If that fails, the server does not start: every query depends on them for access control.
   Its vector table is that of the active index (`search_indexes.table_name`), at first `PG_TABLE_NAME`.
5. Create `RuntimeConfigManager`, `PgCollectionConfigRegistry` and **`RAGService`**, which compares the index's settings
   with the configured ones ([`ActiveIndex`](#activeindex-the-settings-the-index-was-built-with)).
6. `RagboxApp.resource` builds the rest (registries, services, OIDC components in oauth mode,
   rate limiters) and assembles the routes; `RagboxApp.httpApp` is what Ember serves. Tests
   build the same `RagboxApp` over a Testcontainers database, so they exercise the real stack.
   It also starts the periodic check for runtime settings changed on other replicas.
7. The Ember server starts listening; before it, with `METRICS_PORT`, a second one that serves only
   `/metrics`, without sign-in.
8. Background tasks start under a `Supervisor`: startup ingestion if configured, the ingestion
   schedules, indexing the documents that wait, OAuth session cleanup, deleting old ingestion runs and, for metrics, reading the index's size, the readiness and the last ingestion runs.
   None of them holds up the others or readiness.

**Roles** (`SERVER_ROLE`, `ServerRole`): the default `all` does everything. A server with the role `api` starts no startup ingestion, no schedules and no indexing in the background; as that also
notices a switch to another index, it runs `followActiveIndex` instead. A `worker` has only the routes for health and metrics, behind the same middleware and authenticator, and does
not listen for live events. Everything else is the same in all roles, the clean-ups too: they are cheap, and a retention time must not depend on a worker.
[Which role does what](docs/production-deployment.md#server-roles). The servers never talk to each other. What they share is in the database.

On shutdown the server stops first: it accepts no new connections and waits up to
`SHUTDOWN_TIMEOUT_SECONDS` for open ones. Then the background tasks are cancelled, the periodic
settings check stops, and the connection pool closes last, so nothing uses it after that. There is
no delay for load balancers in the server; the Kubernetes deployments have a `preStop` sleep.

## HTTP stack

`RagboxApp.httpApp`, from the outside in:

0. **Request metrics** (`middleware/HttpMetrics`), when metrics are enabled: labelled with the
   template of the route (`routes/RouteTemplates`), never the path.
1. **Identity-header stripping**: `X-User-Id`, `X-Group-Ids` and `X-Admin` are removed unless
   `AUTH_TRUSTED_PROXY_HEADERS=true`.
2. **Request logger**: method, path, status and latency; credentials are redacted;
   `LOG_FORMAT=json` for structured logs.
3. **CORS**: same-origin only unless `ALLOWED_ORIGINS` (or `CORS_ALLOW_ALL_ORIGINS`) is set.
   The same list guards `/ws`: `WebSocketRoutes` refuses (403) a handshake whose `Origin` is
   neither the server's own origin nor allowed, since WebSockets bypass CORS.
4. **Request size**: bodies over `MAX_BODY_SIZE_MB` are rejected with 413 while streaming.
5. **Rate limiting**: an optional per-client limit, plus login throttling per IP and per
   username, both counted by each server for itself; client IPs come from `X-Forwarded-For` only for `RATE_LIMIT_TRUSTED_PROXIES`.
6. **Error handling** (`routes/ErrorHandling`), around all routes: body decode failures → 400
   (`details` names the field), wrong media type → 415, typed `ServiceError`s
   (`InvalidRequestError` 400, `ForbiddenError` 403, `NotFoundError` 404, `ConflictError` 409, `UnavailableError` 503, `LlmUnavailableError`
   400 `configuration_error`), anything else → a generic 500 whose cause is logged, never
   returned. Query parameters are validated by `routes/Params` (400 naming the parameter;
   paging clamped).
7. **Public routes**: health, `/api/v1/auth/login` and `/auth/mode`, OAuth endpoints (oauth
   mode), admin UI assets, and `/metrics` when `METRICS_REQUIRE_AUTH=false`.
8. **Authenticator** (`middleware/Authenticator`), in front of everything else.
9. **`Authz.tokenAllowlist`**: access tokens without the `admin` scope only reach documents,
   stats, sync, query/search, chat, `GET /api/v1/collections`, `/auth/me` and `/ws`.
10. **Routes**: `AuthedRoutes[Principal, IO]`, one object per area in `routes/`.

### Authentication

One `Authenticator` turns a request's credentials into a `Principal` (`auth/Principal`):

| Credential | Where | Modes |
|---|---|---|
| none | - | open mode without `API_KEY`: every request is `Principal.OpenModeAdmin` |
| static `API_KEY` | `X-API-Key`, or `Authorization: Bearer` | any mode where it is set |
| `rat_` access token | `Authorization: Bearer` | all (validated against `access_tokens`, last use recorded) |
| JWT | `Authorization: Bearer` | basic (HMAC-signed by `AuthService`; the user is re-read on every request, so deletions and demotions apply at once) |
| OIDC session cookie | `ragbox_session` | oauth (`OidcService` + `SessionRegistry`: sessions and logins in progress are in PostgreSQL, so any server can finish a login) |
| `?access_token=` | query string, `/ws` only | as the bearer credential it carries |

The first credential found is used, and an invalid one is a 401 even if another would have been
valid. With `AUTH_TRUSTED_PROXY_HEADERS=true`, an *admin* principal (a gateway holding the API
key) may act for an end user with `X-User-Id` / `X-Group-Ids`; `X-Admin: true` additionally
needs `ALLOW_ADMIN_HEADER=true`. That user has their own permissions whichever credential was used:
checks ask `Principal.isToken`, not how the request signed in.

**OIDC** (`auth/Oidc*`, `routes/OAuthRoutes`): authorization-code flow with PKCE, a state bound
to the browser by a pre-auth cookie, a nonce, ID-token validation against the provider's JWKS
(cached), and identities keyed by `iss|sub` (or a verified email). `ClaimMapper` turns claims into
the session's user and groups, so collection permissions apply; `OAUTH_ADMIN_GROUPS` makes
group members administrators. Provider presets: Google, Azure AD, Okta, Keycloak, custom.

### Authorization

`routes/Authz` holds the combinators the routes use:

- `requireAdmin`; `adminOnlyWhen(rule)` for whole groups (`/principals`, `/ingest`,
  `/visibility`, `/analytics`, `/experiments`) or for every mutating request in a group
  (`/collections`, `/config`, runtime-config history);
- `requireScope` for access-token scopes (`documents:read`, `documents:write`, `sync:read`,
  `sync:write`, `query`, `admin`);
- `retrievalPaths` for the groups that retrieve content (query, search, chat): the `query` scope;
- `requireIngester` (sync: admin, or a token with the sync scope);
- `requireCollection` / `requirePattern` for collection-restricted tokens.

Reads are filtered rather than refused where it makes sense: non-admins see only the
collections, documents and chat sessions they may see, and get 404 for the rest.

**Retrieval permissions** come from llm4s: every query runs with the caller's `UserAuthorization`
(`auth/PermissionContext`), built from the principal's user and groups, so the search index only
returns chunks from collections whose `queryableBy` admits them and documents whose `readableBy`
does. Administrators query unrestricted. The document endpoints apply the same rule to registry
entries (`DocumentRoutes.accessFilter`, `DocumentEntry.readableTo`).

**Groups from outside the sign-in**: `ragbox-api`'s `GroupLookup`, if an extension or a program brings one. `RagboxApp` wraps all
`AuthedRoutes` in `PermissionContext.withGroups`, which adds the groups found to the `Principal` before any route sees it. So no
route can miss them, there is one call per request, and streams and chats are refused before they begin.

- If the lookup fails or takes more than 5 seconds, the request is refused with a 503, also one that needs no groups. Going on
  without them would show too little, and with deny rules (#170) too much.
- Administrators and access tokens are not looked up. Neither is `/ws`, which sends only administrators anything.
- `GET /api/v1/oauth/userinfo` describes the OIDC session, so it has the sign-in's groups only. `/api/v1/auth/me` has all.

**What a search finds is then checked against the registry**, as vectors can be older than the document.
`VectorIndex.forSearches` wraps llm4s's `SearchIndex`, so this covers search, answers, chat and streams,
before reranking and before the model is called. A chunk is left out, for any caller, unless its document is
registered in the collection the chunk is in, and `readableTo` admits the caller:

- One query for each index search (a hybrid search has two), by primary keys. If it fails, the whole search fails.
- An access token searches as an administrator within its collections, so its limit is the collection check.
- Until a new version is indexed, only readers of both versions find the old one, and after a move nobody does.
- A document whose id was deleted before is left out until it is indexed, as the vectors can still be the deleted one's
  (`index_documents.indexed_revision` is null).
- No registry entry means deleted. At startup `DocumentIngestion.registerUnregistered` registers what early
  versions indexed without an entry, and logs the documents whose entry names another collection than their vectors are in.
- Dropped chunks are counted in `ragbox_search_chunks_dropped_total`. They are not replaced by others, so a search can
  return fewer than topK.

## Metrics

`metrics/AppMetrics` is a server's Prometheus registry, which llm4s's `PrometheusMetrics` reports the
model calls to as well. It belongs to the `RagboxApp`, so one JVM can run several. A scrape reads
memory only: a background task reads what needs the database. Labels come from fixed sets or the
configuration, never from a request, and collection names are limited. `RAGService` counts queries,
`IngestionService` its runs (the last success of each source, and whether it is paused, are read from the database, so they are right on every server) and the pools report through Hikari's tracker. The metrics are documented in
`docs/api/health.md`; `MetricsStackSpec` compares that list with `/metrics`.

## RAG pipeline

### `Llm4sPipeline`: building llm4s objects from configuration

Every provider is resolved through llm4s's **`ProviderRegistry`** (provider modules are found
with `ServiceLoader`): the LLM client from `LLM_MODEL` (`<provider>/<model>`), the embedding
provider config from `EMBEDDING_PROVIDER`/`EMBEDDING_MODEL`, the Cohere reranker config, and the
`RAGConfig` (hybrid PostgreSQL vector + keyword store, fusion strategy, system prompt, reranker,
query transform, tracing). ragbox never matches on provider names; tests register an in-process
embedder in the registry.

### `ActiveIndex`: the settings the index was built with

Vectors of two embedding models mean nothing to each other, also if they are equally long. So the embedding model belongs to
the index, not to the server. `search_indexes` has a row for each index: its embedding provider, model and
dimensions, its provider's address, its default chunking, its vector table and its state. Never a key, nor an address with a login, a query
or a fragment. Exactly one row is active; the
database enforces that.

- **At startup**, an index without vectors takes the configured settings, while no document is written (`DocumentLock.withAllLocked`).
  So the model can change until the first vector is stored, also with documents waiting. If servers start with
  different models, the last one wins, and all use its model.
- **Another model is configured** than the index has: questions and new documents are embedded with the index's. If that cannot
  be used any more, searches use keywords only and documents wait.
- **Another provider is configured:** the index's is called at the recorded address, and the warning says that it still gets the texts.
  It is not called if its key is gone, or if the address may not be used (`embedding_base_url_usable`): it could not be recorded, or
  an administrator stopped it. The server never guesses an address.
- **The same provider at another address:** the server was moved. The configured address is used, and recorded.
- **Other default chunking** only makes the index outdated: new documents get the current one.
- **An index from before V8** has no settings recorded. The first start takes the configured model if any vectors are as long as
  its own. Otherwise the model stays unknown, as if it could not be used.

The record is read from the database for each search and write, as another server can change it while the index is empty, or switch to another index. What
does not match is logged once, and shown in `GET /api/v1/visibility/config` and the metric
`ragbox_index_matches_configuration`.

### `IndexRebuild`: a second index, and the switch

An administrator starts a rebuild with the configured settings (`/api/v1/index`). It never starts by itself, as it sends every document to a provider.

| State | Who writes to it | Which chunking | Ends |
|---|---|---|---|
| `building` (at most one) | the background task of the servers | the default chunking recorded at its start | `active` when nothing waits, by a server; earlier only by an administrator. Or cancelled |
| `active` (exactly one) | each request, and the background task what a source's run stored or what failed | the current one | `retired` when another becomes active |
| `retired` | the background task of the servers | as `building` | `active` again, or removed, by an administrator |

- **Each index has its own vector table** (`<first table>_<id>`), HNSW index, rows in `index_documents` (what waits) and in `index_chunks`. Collections, principals and documents are
  shared. `VectorIndex.forSearches` checks the results of each against the registry.
- **A request only writes to the active index.** That the document waits in the others is recorded by a trigger on `document_registry`, in the same
  transaction. So no server can forget it, not even one of an earlier version. A provider that is down for another index changes nothing for a request.
- **The background task** ([Documents that wait](#documents-that-wait)) has a loop for each index, each with its own pauses in an outage. Other indexes wait while the active one is behind: a document that is due there failed before, or waits for
  more than 30 seconds, so it is not one that a request is indexing. They do not wait if the active one's provider is down.
- **The switch** is one transaction, which holds off writes to `document_registry` for a moment. It checks that nothing waits, and changes both states and the chunk counts. Documents
  without a stored text do not count: the administrator accepted at the start that they are missing.
- **Searches read which index is active when they begin**, and end on it: a pipeline is built for one index and its model, so vectors of two models never meet.
- **An index that was active a minute ago cannot be removed**, as a search may still use it. Its rows are deleted before its table is dropped, as searches on
  every index wait during the drop (it locks `llm4s_collections`).
- **A deleted collection** may still have vectors in an index that has not caught up. They are deleted first, as the database would refuse otherwise.

**Earlier versions** know only index 1, by the names `document_index` and `chunk_registry`. These tables are partitions of `index_documents` and `index_chunks`, with
the keys and defaults they had, so statements of those servers go on working. Such a server searches and writes index 1 until it is updated, also after a switch. The trigger tells the others.

### `PipelinePool`

An llm4s `RAG` fixes some settings when it is built (fusion, system prompt, reranker, query
transform). `PipelinePool` keeps one built pipeline per index, `PipelineSettings` value and embedding model:

- built on first use, builds serialised, failures not cached (retried after a cooldown, so a
  provider that is down at startup does not break the server until restart);
- every use holds a **lease**; a pipeline that is retired (settings moved on) or evicted (least
  recently used beyond the limit) is closed only when its last lease is released.

Experiments use the same pool: a variant with different settings gets its own pipeline.

### `RAGService`

The facade the routes use. It delegates to `RagPipelines` (runtime settings, LLM, embedder, chunkers
and the `PipelinePool`, shared by the others), `DocumentIngestion` (ingest, upsert, delete, prune;
chunk store and registry; collections), `QueryService` (search, answers and chat replies with their
metrics), `StatsService` (statistics, chunks, sync status) and `SystemInfoService` (health,
readiness, config views, providers). Methods such as `answer`, `searchAs`, `chatAs` and `upsertAs`
take the caller's principal and turn it into the authorization everything they read is filtered by.

- **Ingest**: store the document in the **`DocumentRegistry`** (text, metadata, collection, readers, source, hash and
  a new revision, in one transaction), then index it from what is stored: chunk it once, with the chunking its collection resolves to
  (`CollectionConfigRegistry.getEffective`: file-type override → collection config → runtime
  settings), embed the chunks, write them to llm4s (`SearchIndex.moveDocument`), record them
  in the **`ChunkStore`** (for visibility), and record that this revision is indexed. Unchanged
  content is skipped. If indexing fails, the answer is 202, and the document waits (see
  [Documents that wait](#documents-that-wait)). So does every document that a source's run stores.
- **Query**: `RAG.queryWithPermissionsAndAnswer` through a pooled pipeline, with the call's own
  top-K and completion options (the temperature), inside `QueryMetricsTracing.collect`, which
  attributes llm4s trace events (stage durations, embedding usage, completion usage, cost) to the
  request. The query log records latency per stage, tokens, cost, the experiment variant and
  failures. A similarity threshold is llm4s's `RAGQueryOptions.minScore`; `QueryService` converts it
  from the API's cosine to llm4s's `(1 + cosine) / 2`, and vector-only scores back.
- **Chat**: the same call, with the session's recent messages (`RAG_CHAT_HISTORY_MESSAGES`) as
  its `history`.
- **Streaming**: `/query/stream` and the chat message stream use the `...Streaming` form of the
  call: llm4s hands over the contexts before the model is called, then each piece of the answer
  as the provider sends it, and ragbox forwards them as Server-Sent Events.
- **Uploads**: `TikaDocumentExtractor` extracts text from PDF, DOCX, HTML and text formats.
- All llm4s calls are synchronous, so they run on the blocking pool (`IO.blocking`, or
  `IO.interruptible` for a stream, so a client that disconnects ends the model call).

### Runtime configuration

`RuntimeConfigManager` holds the settings that can change without a restart:

- **hot** (next query): `topK`, `fusionStrategy`, `rrfK`, `systemPrompt`, `llmTemperature`;
- **warm** (documents ingested afterwards): `chunkingStrategy`, `chunkSize`, `chunkOverlap`.

Reads are lock-free (`AtomicReference`); updates are serialised across replicas by a table lock,
applied to the stored settings, written to `runtime_config` and `config_history` in one
transaction, then published. Stored values override the configuration file. Each replica re-reads
`runtime_config` every 5 seconds and publishes it if a row changed. A change to a pipeline setting
retires the old pipeline in the pool.

## Ingestion

- **`IngestionService`** runs the configured sources (directory, URL, web crawler, database, S3)
  through llm4s loaders (`FileLoader`, `UrlLoader`, `WebCrawlerLoader`, `S3Loader`) and the
  one-shot `POST /ingest/directory` and `/ingest/url` requests. Every document is recorded with
  the **source that owns it**: a source's sync removes only its own documents that it no longer
  lists, so sources never delete each other's documents, and because the registry is in
  PostgreSQL this works across restarts. A run only stores and deletes documents, and ends then. Indexing is left to the
  [background](#documents-that-wait). One run of a source at a time (409 otherwise), and up to
  `INGEST_MAX_CONCURRENT_RUNS` sources at once on a server. Its start and end are
  broadcast on `/ws`, on every server (see [Live events](#live-events)).
- **`IngestionScheduler`** runs each source on its schedule, once for all servers, see [below](#schedules).
- **`IngestionHistory`** records the runs, see [below](#run-history).
- **`IngestionPolicy`**: directories only under allowed roots (`INGEST_ALLOWED_ROOTS`, default the
  configured directory sources), never following symlinks out; URLs only http(s), optionally only
  allowed hosts (`INGEST_URL_ALLOWED_HOSTS`), and resolving to public addresses unless
  `INGEST_URL_ALLOW_PRIVATE_NETWORKS=true` (checked with llm4s's `NetworkSecurity`). Violations
  are 400s.
- **External ingesters** use the document and sync APIs with `rat_` tokens (see the Python SDK).

### Schedules

`ingestion_schedules` has a row for each source: the configured schedule, the one set through the API in its place, whether it is paused, what intervals
count from, the next due time, and whether a run waits to begin. It is changed only in one step under a row lock (`IngestionSchedules.change`), as a pure function of
the row and the database's clock. No decision uses a server's own clock.

Every server but those with the role `api` looks every 5 seconds, and when the next run is due. A scheduled run then goes through these steps:

| Step | In one transaction | If the server dies after it |
|---|---|---|
| Due | | Another server sees the same due time |
| Claimed | `next_due_at` moves on, and `waiting` is set. Whoever comes later finds the next due time | The run waits until any server begins it |
| Begun, with the source's `IngestionLock` held | `waiting` is cleared, and the row in `ingestion_runs` written | The run is shown as interrupted. The source runs again when it is due next |

- **A trigger during a run is a waiting run.** There is one `waiting` for a source, so many triggers give one run. It is cleared before the source is read, so
  what arrives later gives another. Any run that begins clears it, also a manual one.
- **A due time seen more than a minute late was missed**, as a server that is there sees it within seconds. The scheduler skips it, or with `INGEST_RUN_MISSED` claims it as usual.
- **The configured schedule** is written by each server when it starts, and only a schedule that differs moves the due time. All servers go by the row, so
  servers with different configurations do not take turns moving it.
- **A run beyond the limit of a server, or whose lock is held,** stays waiting, for any server.
- **Cancelling** sets `cancel_requested` in the run's row. The server that runs it looks there before it reads the source, and then every 2 seconds.
- **A run of all sources** writes the rows of all of them at once, so that one that waits for its turn can be cancelled.
- **The run at startup** claims what is due or was missed, so that the schedule does not run it again.

### Run history

`ingestion_runs` has a row for each run of one source: what started it, start and end by the database's clock, the counts, the error and the first
documents that failed with their errors, with URLs, passwords and ids masked before it is stored. The source is a name, not a reference, so the history outlives the configuration.

| State | Written | By |
|---|---|---|
| `running` | Before the source is read, once the run holds its source's `IngestionLock` | The server that runs it |
| `succeeded`, `succeeded_with_failures` | When it reached its end | The same |
| `failed` | When it stopped with an error | The same |
| `cancelled` | When it was cancelled, through the API or at shutdown | The same |
| `interrupted` | Never: each read finds it out | |

So a run goes from `running` to one of the four ends, and nothing leaves an end. If its server dies, the row stays `running`, and is shown as `interrupted`.

- **A run is in progress only if its row is the newest of its source and the source's lock is held**, which `pg_locks` shows to every server. The
  lock is taken before the row is written, and released after the end is. So there are no heartbeats, and no clocks are compared.
- **A server that loses its lock but goes on** is shown as interrupted, also while another server runs the source. When it gets
  to its end, it writes that, which is then the truth.
- **A read sees the rows as they were when it began, but the locks as they are now.** A run that ends in between would look interrupted, so
  such runs are looked at again.
- **`POST /ingest/url` has no lock**, so its row is written at its end only.
- **A failed write changes nothing about the run.** Without a start, the whole row is written at the end. The end is tried
  twice; if that fails, the run is shown as interrupted.
- **The status** takes `running` from the locks alone, so it is right also for a server that writes no history.
- **Old rows** are deleted daily (`INGEST_HISTORY_RETENTION_DAYS`), but never the last and the last successful run of a source.

### Live events

`/ws` tells administrators' browsers when a run starts and ends, on whichever server it runs. `IngestionEvents` passes that on:

1. The server that runs the source gives the event to its own clients (`BroadcastHub`) directly.
2. It sends the event with `pg_notify`, with its own random id, from the pool.
3. Every server but a worker, which has no clients, listens on one dedicated connection. It ignores its own events and what is not an event, and gives the others to
   its own clients: only those who are administrators by *its* last check of their credentials.
4. The totals after a run are not sent. Each server with an administrator connected reads them from the database.

- **Events are hints.** The truth is in `ingestion_runs`, which the admin UI reads every few seconds with or without events. So a lost event
  only makes a page a little later, and there is no polling fallback for connections that do not pass notifications (a pooler in transaction mode).
- **Lost** are events while a server's listening connection is away (it is checked every 10 seconds, and opened again every 5), while the database cannot be
  reached, and those of 8,000 bytes or more, which PostgreSQL refuses. A message has at most 500 characters, so only a very long name reaches that.
- **Nothing fails because of an event**, neither a run nor the server.
- **Any role that may connect to the database can listen and notify**, whatever its rights on tables. So messages are masked as in the run history, and a
  forged event can only show a wrong line until the page reads the status.
- **Load:** two notifications for each run, however many documents it has.

## Persistence

- **One HikariCP pool** (`db/ConnectionPool`) is shared by every component, including the llm4s
  search index (`PgSearchIndex.fromDataSource`) and the stores of each pipeline (`Llm4sPipeline.stores`), which only deletes use. Outside it are the
  document locks (a pool of their own), one connection for each ingestion run and one for events. `docs/production-deployment.md` (Connection Pooling) has the sum. Nothing holds a connection between operations;
  `withConnection` / `withTransaction` run on the blocking pool.
- **Flyway** (`db/Migrations`, `ragbox-core/src/main/resources/db/migration`) owns ragbox's schema.
  Databases created before Flyway are baselined at version 0 and brought up to date by the
  idempotent `V1__baseline`. Replicas starting together are serialised by Flyway's lock.
- **llm4s owns** its tables: the vector tables (the first is `PG_TABLE_NAME`, default `rag_embeddings`), the
  keyword table and the permission tables (`llm4s_collections`, `llm4s_principals`, ...). It
  creates them after the migrations run.
- **`VectorIndex`** creates llm4s's HNSW index on an empty vector table at startup, under an
  advisory lock. It also repeats a vector search without the index when it found fewer than topK
  chunks: pgvector filters after its index scan, which gives up at a limit, so a user who may read
  few documents would lose results. Its wrapper also checks what searches find (see [Authorization](#authorization)).

| Table | Owner component |
|---|---|
| `document_registry`, `sync_status` | `PgDocumentRegistry` (content hashes, full texts, owning source, sync time) |
| `index_documents` | `PgDocumentRegistry` (for each index: which revision is indexed, and what waits). Partitions: `document_index` for index 1, `index_documents_other` |
| `search_indexes` | `PgIndexRegistry` (the settings each index was built with, and which one is active) |
| `index_chunks` | `PgChunkStore`. Partitions: `chunk_registry` for index 1, `index_chunks_other` |
| `runtime_config`, `config_history` | `RuntimeConfigManager` |
| `collection_configs` | `PgCollectionConfigRegistry` |
| `query_logs` | `QueryLogRegistry` |
| `ingestion_runs` | `IngestionHistory` |
| `ingestion_schedules` | `IngestionSchedules` (a run that begins clears `waiting`: `IngestionHistory`) |
| `users`, `access_tokens` | `UserRegistry`, `AccessTokenRegistry` |
| `experiments` | `ExperimentRegistry` |
| `chat_sessions`, `chat_messages` | `ChatSessionRegistry` |
| `oauth_sessions`, `oauth_auth_state` | `PgSessionRegistry` (session ids only as hashes) |

**The text of each document** is in `document_registry.full_text`, with a `revision` from a database
sequence. Searches still use only the chunks; no endpoint returns the text.

- It is written in the first step of an ingest, in the same statement as the rest of the document. Only indexing reads it.
- `text_hash` is the content hash that the text was stored for. **The text is that of the registered version
  only if `text_hash = content_hash`.** A server from before texts were stored writes the
  one but not the other, so its writes make the old text invalid.
- An unchanged document without a valid text gets it, and is not embedded again.
- A delete removes the text first.
- `MAX_DOCUMENT_TEXT_MB` limits it, checked before anything is stored.
- PostgreSQL cannot store the character U+0000, so it is left out.

### Documents that wait

`index_documents` has one row for each document and index, written in the same transaction as the document. `waiting_since` is set
while there is something to do:

| Registry entry | `waiting_since` | Meaning |
|---|---|---|
| yes | null | Indexed |
| yes | set | Stored, not indexed: the vectors and chunks are missing, or those of an older version |
| no | set | Deleted, vectors or chunks are left |
| yes | no row | Last written by an earlier version of ragbox; there is nothing to do |

A write that stops anywhere leaves one of these states, never a mix of access. The registry entry is the document from the first
step on, for the document endpoints and for the [check of what searches find](#authorization). When an attempt fails, or a source's run leaves
the document for later, vectors that are in another collection or admit someone the entry does not are deleted.

**`DocumentIngestion.indexWaiting`** runs on every server but those with the role `api`, and finishes what is due:

- Up to `INDEX_MAX_CONCURRENT_DOCUMENTS` documents at once in each index. It embeds them without a lock or a database connection, and takes the document's `DocumentLock` only to write, so a
  request never waits for the provider here.
- **A claim** keeps servers from embedding the same document: `next_attempt_at` goes 2 minutes ahead, and is extended while the server works on it. `claimed_until` has the
  same time, so that a claim can be told from a failure's delay. Whoever changes the document sets `next_attempt_at`, which ends the claim. The claim is taken under the
  document's lock, which is only tried. A synchronous request also takes a claim when it stores the document, releases the lock while
  embedding, then takes it again to check the claim and revision and write. Cancelling the request gives the claim back.
- If the document changed meanwhile, its revision differs, nothing is written, and it is due again. A server from before texts were stored leaves
  the revision as it is, so the hash, collection and readers are compared too. A failure is then not recorded either.
- Documents of a source's run (`from_run`) come after all others, but get every fourth turn.
- On shutdown the calls to the provider are interrupted, and the claims given back.
- Each failure doubles the time until that document's next attempt: from 30 seconds to 10 minutes, or to 6 hours if the document
  itself was refused.
- A failure that is not due to the document pauses the server's work on that index for 10 seconds, doubling
  up to 5 minutes. After a pause it tries a single document first. So an outage with thousands of waiting documents costs one call at a time.
- A rate limit (429) pauses it in the same way, or for as long as the error says (`LLMError.retryAfter`), but does not count as an attempt. llm4s's embedding
  providers do not pass on the `Retry-After` header yet.
- `last_error` has only the kind of error and its status, as messages can quote a document or a key.

**If a server loses the lock** (its connection dropped) while another writes the same document, it finds another revision
before it writes the vectors, and stops. If the other write came after that check, it finds that when it records the
revision, in the same statement as the comparison, and the document waits again. So an older version can be in the
vectors only until that next attempt, and only for those whom the registry entry admits. It stays only if the
server also dies between these two statements.

**Rows of earlier versions** are repaired at startup from their vectors, as before: entries without readers, those of
interrupted writes (hash `incomplete`, collection `(moving)`), and vectors without an entry or a collection. A document with
a row for index 1 is never touched by this, as its vectors can be older than its entry. But if an earlier version wrote the document while it waited,
its entry has another hash than its text, and its vectors are those of the entry. Then the row is removed, at startup or when the document is due.

## Evaluation

- **Query log** (`QueryLogRegistry`): every query and chat answer, with latency per stage,
  chunks, tokens, cost, rating, experiment and variant. Kept forever unless
  `QUERY_LOG_RETENTION_DAYS` is set; then a daily background task deletes older entries, except
  those of experiments that are running or ended within that age.
- **Analytics** (`AnalyticsRoutes`): filtered log, summary with p50/p95/p99 latency and cost.
- **Suggestions** (`SuggestionService`): rules over the log (latency, ratings, chunk use) that
  suggest chunking and search changes.
- **Experiments** (`ExperimentService`, `Statistics`): one running experiment at a time; each
  `/query` is assigned at random to baseline or variant by the traffic split, and runs with that
  variant's full configuration. Results compare latency (Welch's t-test), error rate and the
  share of positive ratings (two-proportion z-tests) at α = 0.05.

## Admin UI

A Vue 3 + Vuetify single-page app in `admin-ui/`, built by Vite into `admin-ui/dist`, copied
into the server's resources by sbt and served at `/admin` by `StaticRoutes`. It reads
`GET /api/v1/auth/mode` to choose its login (none, password, SSO or API key), and covers every
API area: dashboard, documents, upload, chat, collections and permissions, users, groups,
tokens, configuration, chunking preview, visibility, search index (rebuild and switch), ingestion (runs, schedules, history), analytics, suggestions,
experiments and the API docs (Swagger UI over `public/openapi.yaml`). A contract check in CI
keeps the UI's API calls in line with the backend; Playwright tests run it against a real
server.

## API contract

- Routes live in `routes/*.scala` of `ragbox-server`; request and response types in `model/` of `ragbox-core` (circe codecs).
- `admin-ui/public/openapi.yaml` documents every route; `OpenApiCoverageSpec` scans the route
  patterns in `routes/` and fails when a route is missing from the spec or the spec lists one
  that does not exist.
- Errors are JSON `ErrorResponse {error, message, details?}`, produced in one place
  (`ErrorHandling`); 413 and 429 from the size and rate-limit middleware have their own bodies.
- Models derive their circe codecs (`derives Codec.AsObject`); `ApiContractSpec` pins the JSON
  shapes the admin UI relies on.

## Project layout

```
ragbox-api/                     extension points: GroupLookup, and GroupLookupFactory for extensions of the image
ragbox-core/                    library, without HTTP
  src/main/scala/org/llm4s/ragbox/
    auth/                       principals, passwords and JWT, access tokens, OIDC settings, sessions
    config/                     AppConfig, DATABASE_URL parsing, runtime settings
    db/                         connection pool, Flyway migrations
    ingestion/                  sources, scheduler, ingestion policy
    metrics/                    AppMetrics, the server's Prometheus registry
    model/                      API models (with derived codecs)
    registry/                   PostgreSQL registries (documents, query log, chat, experiments, ...)
    service/                    RAGService facade and its services (RagPipelines,
                                DocumentIngestion, QueryService, StatsService,
                                SystemInfoService), ServiceError, Llm4sPipeline, PipelinePool,
                                tracing, chunking, experiments, suggestions, statistics
    store/                      chunk store
  src/main/resources/           db/migration
ragbox-server/                  the program; the fat JAR and the image are built from it
  src/main/scala/org/llm4s/ragbox/
    Main.scala                  the standard program: RagboxServer with nothing replaced
    RagboxServer.scala          startup and wiring, with the parts that can be replaced
    RagboxApp.scala             the HTTP stack
    Extensions.scala            what jars beside the server bring
    ConfigLoader.scala          reads AppConfig from application.conf and the environment
    auth/                       OIDC sign-in: OidcService, token validator, claim mapper
    middleware/                 authenticator, rate limit, request size, request logger
    routes/                     HTTP routes, Authz, ErrorHandling, Params
    validation/                 input validation
  src/main/resources/           application.conf, logback.xml
admin-ui/                       Vue admin UI (and public/openapi.yaml)
sdk/python/                     Python SDK
examples/extension/             an extension of the standard image
examples/custom-server/         a server of one's own, built from the published modules
deploy/                         Helm chart, Kubernetes manifests
docs/                           documentation site
```

`ragbox-server` depends on `ragbox-core`, which depends on `ragbox-api`, never the other way round. The API has only
cats-effect. Core has neither http4s nor a
logging backend nor a model provider, and `CoreClasspathSpec` fails if http4s gets on its classpath. The OIDC sign-in is
in the server because it is an HTTP client. Its package is `auth` all the same, as log lines show it.
