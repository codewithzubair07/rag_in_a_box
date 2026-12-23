---
layout: page
title: Health & Metrics API
parent: API Reference
nav_order: 15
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
provider API key is configured.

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
port, as it shows collection names, model names, the version and how much the server is used.

The response is Prometheus text format (`text/plain`). Names and labels are a stable interface.

| Metric | Type | Description |
|--------|------|-------------|
| `ragbox_info{version}` | gauge | Build info (the version `/health` reports); always 1 |
| `ragbox_uptime_seconds` | gauge | Time since start |
| `ragbox_healthy` | gauge | 1 when the last read of the index's size worked |
| `ragbox_ready` | gauge | Readiness (1/0) |
| `ragbox_component_status{component}` | gauge | Readiness check results (1 = ok) |
| `ragbox_documents_total` | gauge | Documents in the index |
| `ragbox_chunks_total` | gauge | Chunks in the index |
| `ragbox_vectors_total` | gauge | Vectors in the index |
| `ragbox_collections_total` | gauge | Collections with documents |
| `ragbox_collection_documents{collection}` | gauge | Documents, for each collection |
| `ragbox_collection_chunks{collection}` | gauge | Chunks, for each collection |
| `ragbox_stats_available` | gauge | 0 when the index's size could not be read; the last counts then stay |
| `ragbox_stats_last_refresh_timestamp_seconds` | gauge | When the index's size was last read (Unix time) |
| `ragbox_http_requests_total{route,method,status}` | counter | Requests answered |
| `ragbox_http_request_duration_seconds{route,method}` | histogram | Time until the response is ready; for a streamed answer, until its stream ends |
| `ragbox_http_requests_in_progress{route,method}` | gauge | Requests being answered, open streams included |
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
- **`collection`** has the 100 collections with the most documents. The others are added up as
  `(other)`, which cannot be a collection's name.
- **`route`** is the route's template, such as `/api/v1/documents/{id}`, never the path itself. A
  request that no route serves has `unmatched`. **`method`** is the HTTP method, or `other` for one
  that is not in common use.
- **Streams.** A streamed answer is counted when it starts, with the status 200 even if it fails
  later, and is in progress until it ends or the server notices that the client is gone. A WebSocket
  (`/ws`, status 101) is timed and in progress for its handshake only.
- **`provider`** and **`model`** are the configured ones.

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
