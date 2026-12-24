---
layout: page
title: Health & Metrics API
parent: API Reference
nav_order: 16
---

# Health & Metrics API
{: .no_toc }

Health checks for load balancers and Kubernetes, and the Prometheus metrics endpoint. These
paths are served at the server root, not under `/api/v1`, and are exempt from rate limiting.
{: .fs-6 .fw-300 }

## Table of Contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

## Health Check {#health}

```
GET /health
```

**Auth:** Public.

```json
{
  "status": "healthy",
  "version": "0.1.0",
  "uptime": 123456,
  "system": {
    "memoryUsedMb": 180,
    "memoryMaxMb": 4096,
    "memoryFreePercent": 95,
    "cpuCount": 8,
    "javaVersion": "21.0.4"
  }
}
```

`version` is the build's version, from its git tag (`v0.2.0` gives `0.2.0`; a build after the
tag adds the commit, e.g. `0.2.0+3-1a2b3c4d`). `uptime` is in milliseconds. This endpoint does
not check dependencies; use
[`/health/ready`](#ready) for that.

---

## Readiness Check {#ready}

```
GET /health/ready
```

**Auth:** Public. Answers `200` when ready, `503 Service Unavailable` otherwise.

The service is ready when the database answers a query **and** the llm4s RAG pipeline could be
built (`database` and `rag_instance` are `ok`). `api_keys` is informational: `warning` when no
provider API key is configured. With [workload identity](/guide/configuration#llm-workload-identity)
for the LLM there is also `llm_identity`, which must be `ok` too: the token file can be read.

A [worker](/production-deployment#server-roles) has the same health endpoints and metrics. It answers no questions, so it has no `llm_identity` check.

```json
{
  "ready": true,
  "checks": {
    "database": { "status": "ok", "message": null },
    "rag_instance": { "status": "ok", "message": null },
    "api_keys": { "status": "ok", "message": null }
  }
}
```

Not ready (`503`):

```json
{
  "ready": false,
  "checks": {
    "database": { "status": "error", "message": "Database unreachable: Connection refused" },
    "rag_instance": { "status": "ok", "message": null },
    "api_keys": { "status": "warning", "message": "No API keys configured" }
  }
}
```

A failed RAG pipeline build is retried on the next readiness check.

---

## Liveness Check {#live}

```
GET /health/live
```

**Auth:** Public.

```json
{ "status": "ok" }
```

---

## Prometheus Metrics {#metrics}

```
GET /metrics
```

Only served when `METRICS_ENABLED=true` (default `false`; `404` otherwise).

**Auth:** Admin by default (`METRICS_REQUIRE_AUTH=true`): scrape with
`Authorization: Bearer <API_KEY>` or an access token with the `admin` scope. With
`METRICS_REQUIRE_AUTH=false` it is public, e.g. when only reachable on an internal network.

With `METRICS_PORT` set, the same metrics are also served on that port, at `/metrics`, **without
sign-in**; every other path there is `404`. It is for a scraper inside your network: never expose the
port, as it shows the names of collections, ingestion sources and models, the version and how much the server is used.

The response is Prometheus text format (`text/plain`). Names and labels are a stable interface.

| Metric | Type | Description |
|--------|------|-------------|
| `ragbox_info{version}` | gauge | Build info (the version `/health` reports); always 1 |
| `ragbox_uptime_seconds` | gauge | Time since start |
| `ragbox_healthy` | gauge | 1 when the last read of the index's size worked |
| `ragbox_ready` | gauge | Readiness (1/0) |
| `ragbox_component_status{component}` | gauge | Readiness check results (1 = ok) |
| `ragbox_documents_total` | gauge | Documents, indexed or waiting |
| `ragbox_chunks_total` | gauge | Chunks in the index |
| `ragbox_vectors_total` | gauge | Vectors in the index |
| `ragbox_collections_total` | gauge | Collections with documents |
| `ragbox_collection_documents{collection}` | gauge | Documents, for each collection |
| `ragbox_collection_chunks{collection}` | gauge | Chunks, for each collection |
| `ragbox_documents_waiting` | gauge | Documents that are stored but not indexed yet, and deleted ones whose vectors are not removed yet |
| `ragbox_documents_oldest_waiting_seconds` | gauge | How long the oldest of them waits; 0 if none does |
| `ragbox_documents_without_text` | gauge | Documents an earlier version wrote, whose text is not stored: they cannot be indexed again until they are sent again |
| `ragbox_index_matches_configuration{setting}` | gauge | `setting` is `embedding` or `chunking`. 0 if the index was built with another [embedding model](/guide/configuration#changing-embedding-model) than the configured one, which is then not used, or if it has documents from before the default chunking changed |
| `ragbox_index_documents{state,status}` | gauge | Documents in the `active`, `building` and `retired` [index](/api/rebuild). `status` is `done`, `waiting`, `failed` (those of `waiting` that failed at least once) or `without_text`. Several retired indexes are added up |
| `ragbox_index_state_since_timestamp_seconds{state}` | gauge | Since when there is an index in this state (Unix time) |
| `ragbox_index_paused{state}` | gauge | 1 while the rebuild is paused |
| `ragbox_stats_available` | gauge | 0 when the index's size could not be read; the last counts then stay |
| `ragbox_stats_last_refresh_timestamp_seconds` | gauge | When the index's size was last read (Unix time) |
| `ragbox_http_requests_total{route,method,status}` | counter | Requests answered |
| `ragbox_http_request_duration_seconds{route,method}` | histogram | Time until the response is ready; for a streamed answer, until its stream ends |
| `ragbox_http_requests_in_progress{route,method}` | gauge | Requests being answered, open streams included |
| `ragbox_queries_total{kind,outcome}` | counter | Queries, by how they ended |
| `ragbox_queries_keyword_only_total` | counter | Queries answered from keyword matches alone, because embedding the question failed |
| `ragbox_search_chunks_dropped_total` | counter | Chunks that a search found and left out, because the stored document no longer admits them |
| `ragbox_query_stage_duration_seconds{stage}` | histogram | Time an answered query or a search spent in each stage |
| `ragbox_ingestion_runs_total{source,outcome}` | counter | Ingestion runs, by how they ended |
| `ragbox_ingestion_last_success_timestamp_seconds{source}` | gauge | When the last run of the source that reached its end did so, on any server (Unix time) |
| `ragbox_ingestion_last_run_duration_seconds{source}` | gauge | Duration of the last run, successful or not |
| `ragbox_ingestion_documents_total{source,result}` | counter | Documents of completed runs: `added`, `updated`, `unchanged`, `deleted` or `failed` |
| `ragbox_ingestion_paused{source}` | gauge | `1` if the source is [paused](/api/ingestion#pause), otherwise `0`, on any server |
| `ragbox_ingestion_removals_held_back{source}` | gauge | Documents the last run that reached its end kept, on any server, because of the source's removal limit |
| `ragbox_db_pool_active_connections{pool}` | gauge | Database connections in use |
| `ragbox_db_pool_idle_connections{pool}` | gauge | Database connections open and not in use |
| `ragbox_db_pool_max_connections{pool}` | gauge | Most connections the pool opens |
| `ragbox_db_pool_waiting_requests{pool}` | gauge | Requests waiting for a connection |
| `ragbox_db_pool_wait_seconds{pool}` | histogram | Time to get a connection, timeouts included |
| `ragbox_db_pool_timeouts_total{pool}` | counter | Requests that got no connection in time |
| `ragbox_rejected_credentials_total{credential}` | counter | Requests refused (401) because their credential is wrong, expired or revoked |
| `ragbox_jvm_memory_used_bytes{area}` | gauge | JVM memory in use (`heap`, `nonheap`) |
| `ragbox_jvm_memory_max_bytes{area}` | gauge | JVM memory limit (`heap`) |
| `ragbox_jvm_memory_committed_bytes{area}` | gauge | JVM memory reserved (`heap`, `nonheap`) |
| `ragbox_jvm_threads_current` | gauge | JVM threads |
| `ragbox_jvm_threads_daemon` | gauge | JVM daemon threads |
| `ragbox_jvm_threads_peak` | gauge | Most JVM threads so far |
| `ragbox_jvm_gc_collection_seconds_total{gc}` | counter | Time spent in garbage collection |
| `ragbox_jvm_gc_collection_count_total{gc}` | counter | Garbage collections |
| `ragbox_jvm_available_processors` | gauge | CPU cores |
| `llm4s_requests_total{provider,model,status}` | counter | Calls to the answer model, retries included |
| `llm4s_request_duration_seconds{provider,model}` | histogram | Duration of those calls |
| `llm4s_tokens_total{provider,model,type}` | counter | Tokens used (`input`, `output`) |
| `llm4s_cost_usd_total{provider,model}` | counter | Estimated cost, for models with a known price |
| `llm4s_errors_total{provider,error_type}` | counter | Failed calls |
| `llm4s_retries_total{provider}` | counter | Retries |
| `llm4s_circuit_breaker_transitions_total{provider,state}` | counter | Changes of the circuit breaker (`open`, `half-open`, `closed`) |
| `llm4s_reliability_errors_total{provider,error_type}` | counter | Calls given up: retries used up, or refused by the open circuit breaker |

A series with labels appears when there is something to report: `llm4s_*` with the first model call.

- **Read in the background.** A scrape runs no count queries. Each server reads the index's size and
  its readiness every 30 seconds; until the first time, shortly after the start, those metrics are
  missing. If they stop being read, `ragbox_stats_last_refresh_timestamp_seconds` stops too.
- **Waiting documents.** After a run of an ingestion source, all that it stored waits until the server has indexed it. That can take
  long after a large run, and is normal while `ragbox_documents_waiting` goes down. If it does not, or
  `ragbox_index_documents{state="active",status="failed"}` is not 0, the embedding provider or the database is failing or limits the rate, or no server indexes in the background (all have the [role `api`](/production-deployment#server-roles)):
  `GET /api/v1/index` tells administrators which documents failed and why, and the log has it too.
  Suggested alert: `max(ragbox_documents_oldest_waiting_seconds) > 900`, or longer than your largest run takes to be indexed. Every server counts the
  same documents, so do not add them up.
- **`collection`** has the 100 collections with the most documents. The others are added up as
  `(other)`, which cannot be a collection's name.
- **`route`** is the route's template, such as `/api/v1/documents/{id}`, never the path itself. A
  request that no route serves has `unmatched`. **`method`** is the HTTP method, or `other` for one
  that is not in common use.
- **Streams.** A streamed answer is counted when it starts, with the status 200 even if it fails
  later, and is in progress until it ends or the server notices that the client is gone. A WebSocket
  (`/ws`, status 101) is timed and in progress for its handshake only.
- **`provider`** and **`model`** are the configured ones.
- **Queries.** `kind` is `query`, `search` or `chat`, streamed or not. `outcome` is `ok`, `no_results`
  (nothing relevant was found), `error`, or `cancelled` (the client of a streamed answer left before it
  was complete). A request that is refused as invalid is not a query.
- **`stage`** is `rewrite`, `embedding`, `search`, `rerank` or `answer`, for those that ran, as llm4s
  measured them for the query log. A query that failed or was cancelled has no stage durations.
- **Dropped chunks.** What a search finds is checked against the stored documents: a chunk is left out if
  its document is deleted, in another collection, or closed to the caller. A few while documents change are
  normal. If the number keeps rising, the index and the documents disagree: the log names documents, at
  most once a minute. Delete them by id and send them again. A chunk found by meaning and by keywords counts twice.
- **Ingestion.** `source` is the name of a configured source, or `api:directory` or `api:url` for all
  runs requested with `POST /api/v1/ingest/directory` or `/url`. `outcome` is `ok`, `error` or
  `cancelled`. As in the API, a run is `ok` when it reached its end, even if documents failed: watch
  `result="failed"` too. The documents of a run that did not reach its end are not counted.
  Documents sent with `/api/v1/documents` and `/api/v1/sync` are not runs.
- **The last success and the removals held back** of the configured sources are the same on every server, also after a
  restart: each server reads them from the [run history](/api/ingestion#runs) shortly after its start and then every 30
  seconds. With several servers use `max by (source) (...)`, do not add them up. A source without a success has none.
- **The other ingestion metrics cover only the runs that the server made itself since it started.** After a restart the
  counters of a configured source are 0. A run whose server died is in no counter: watch the last success too.
- **`pool`** is `ragbox-pool`, which everything shares, or `ragbox-document-lock`, whose connections each
  hold the lock of a document being written. The gauges can be a second old.
- **`credential`** is `api_key` (or an unknown kind of token), `access_token`, `login_token` (from the
  password login) or `session` (OIDC). A request without a credential is not counted.

### Refused requests {#refused-requests}

The HTTP metrics already count the other refusals, so they have no metrics of their own:

| Question | Query |
|----------|-------|
| Failed password logins | `rate(ragbox_http_requests_total{route="/api/v1/auth/login",status="401"}[5m])` |
| Failed OIDC logins | `rate(ragbox_http_requests_total{route="/api/v1/oauth/callback",status=~"4..\|5.."}[5m])` |
| Refused permissions | `sum by (route) (rate(ragbox_http_requests_total{status="403"}[5m]))` |
| Rate-limited requests | `sum by (route) (rate(ragbox_http_requests_total{status="429"}[5m]))` |

A failed login counts the same whether or not the user exists. On the login route, 429 is mostly the
limit on failed logins, but the general rate limit, if enabled, applies there too.

Example scrape config:

```yaml
scrape_configs:
  - job_name: ragbox
    metrics_path: /metrics
    authorization:
      type: Bearer
      credentials_file: /etc/prometheus/ragbox-api-key
    static_configs:
      - targets: ["ragbox:8080"]
```

With `METRICS_PORT=9090`, leave out `authorization` and use `ragbox:9090`.

---

## Kubernetes Probes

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

The Helm chart in `deploy/helm` configures these for you (see
[Helm Deployment](/guide/helm-deployment)).
