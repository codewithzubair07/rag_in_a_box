---
layout: page
title: Ingestion API
parent: API Reference
nav_order: 13
---

# Ingestion API
{: .no_toc }

Server-side ingestion: one-shot directory and URL ingestion, and running the configured sources
(see [Configuration](/guide/configuration) and [S3 Ingestion](/guide/s3-ingestion)). External
systems that push documents use the [Documents](/api/documents) and [Sync](/api/sync) APIs
instead.
{: .fs-6 .fw-300 }

## Table of Contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

**Auth:** every endpoint is **Admin** only.

## Ingestion Result

Every ingestion answers with one or more results:

```json
{
  "sourceName": "env-directory",
  "sourceType": "directory",
  "documentsAdded": 12,
  "documentsUpdated": 3,
  "documentsDeleted": 1,
  "documentsUnchanged": 140,
  "documentsFailed": 0,
  "durationMs": 5321,
  "error": null,
  "removalsHeldBack": 0,
  "removalsHeldBackReason": null
}
```

`removalsHeldBack` is the number of documents that the source no longer lists and that the run kept
because of the source's [limit on removals](/guide/configuration#removal-limit) or `maxRemovals`;
`removalsHeldBackReason` says why. Such a run is not a failure: `error` is `null` and the status `200`.

A result with an `error` is returned with status `500`. The server log says why documents failed, for the
first 100 of a run.

---

## Ingest a Directory {#directory}

```
POST /api/v1/ingest/directory
```

```json
{ "path": "/data/handbook", "patterns": ["*.md", "*.pdf"], "recursive": true, "metadata": { "team": "hr" } }
```

| Field | Default | Description |
|-------|---------|-------------|
| `path` | | Directory on the **server** |
| `patterns` | `["*.md", "*.txt", "*.pdf"]` | Glob patterns |
| `recursive` | `true` | Include subdirectories |
| `metadata` | `{}` | Added to every document |

The path must be inside an allowed root (`INGEST_ALLOWED_ROOTS`, comma-separated; by default the
configured directory sources such as `INGEST_DIR`). With no allowed roots the endpoint is
disabled. Paths are compared after resolving symlinks. A path outside the allowed roots answers
`400`. The normalised absolute path identifies the source, so `/data/docs` and `/data/docs/`
share a sync history: files that are gone from the directory are removed from the index, without a
[limit](/guide/configuration#removal-limit). Concurrent requests for the same source return `409 Conflict` on any replica.

---

## Ingest URLs {#url}

```
POST /api/v1/ingest/url
```

```json
{ "urls": ["https://docs.example.com/guide.html"], "metadata": { "collection": "guides", "team": "docs" } }
```

The metadata key `collection` sets the collection of the documents; without it they go to the default
one. An unchanged page that is in another collection is moved, which embeds it again. For any other
unchanged page, new metadata is not stored.

URLs must be `http`/`https`. When `INGEST_URL_ALLOWED_HOSTS` is set (comma-separated;
`*.example.com` matches subdomains) only those hosts are allowed. Private, loopback and
link-local addresses are refused unless `INGEST_URL_ALLOW_PRIVATE_NETWORKS=true`. Refused URLs
answer `400`.

A URL with a secret in its query (`?token=...`) is [stored with its documents](#sources). To leave the
secret out, configure a source with
[`secret-query-params`](/guide/configuration#secret-query-params): this request has no such field.

---

## Run All Sources {#run}

```
POST /api/v1/ingest/run
```

Runs every enabled configured source and answers with an array of results. `409 Conflict` when
an ingestion run is already in progress on this replica, or any of the sources is being run
by another replica sharing the database (see
[Several replicas](/guide/configuration#several-replicas)); nothing is run then. Progress is
broadcast on the [WebSocket](/api/websocket).

```json
{ "error": "conflict", "message": "Source 'env-directory' is already being ingested by another run (on this or another instance)" }
```

## Run One Source {#run-source}

```
POST /api/v1/ingest/run/{source}?maxRemovals=120
```

| Parameter | Default | Description |
|-----------|---------|-------------|
| `maxRemovals` | | Approves removals for this run only: it may remove up to this many documents, in place of the source's [limit](/guide/configuration#removal-limit), also when the source lists nothing. If there are more, it removes none. A whole number of at least 0, otherwise `400`. No effect on `url` and `database` sources, which do not remove unlisted documents |

One result; `404` for an unknown source name, `409` when a run is in progress on this replica or
the source is being run by another replica. The source configured from `INGEST_DIR` is named
`env-directory`.

---

## Status {#status}

```
GET /api/v1/ingest/status
```

```json
{
  "running": false,
  "lastRun": "2026-01-15T10:30:00Z",
  "lastResults": [ { ...result... } ],
  "nextScheduledRun": "2026-01-15T11:30:00Z",
  "sources": [ { ...source... } ]
}
```

`running`, `lastRun` and `lastResults` describe the replica that answers. `lastResults` has the last
result of each source, from a run of all sources or of that one.

## Sources {#sources}

```
GET /api/v1/ingest/sources
```

```json
[
  {
    "name": "env-directory",
    "sourceType": "directory",
    "enabled": true,
    "config": { "path": "/data", "patterns": "*.md,*.txt,*.pdf", "recursive": "true" }
  }
]
```

`sourceType` is `directory`, `url`, `database`, `web` or `s3`.

Secrets in the listed URLs are shown as `****`, here and in the status:

- `database` sources: the passwords in the connection URL.
- `url` and `web` sources: the login, the value of every query parameter, and the fragment (after
  the `#`). `https://docs.example.com/page?token=abc&lang=en` is listed as
  `https://docs.example.com/page?token=****&lang=****`. When it is not clear where a secret ends,
  more is hidden: with a port and an `@` in the query, only `https://****` is left.

The log (also where it says why a document failed) and the `400` for a refused URL hide the same parts. The full URL is still what is fetched.

**Documents keep the full URL.** The id and metadata of a document from a `url` source or from
`POST /api/v1/ingest/url`, and the `url` metadata of one from a `web` source, contain the URL with its
query values. Everyone who can read the document can see them, also in search results. If a URL needs a
secret, name its parameter in the source's
[`secret-query-params`](/guide/configuration#secret-query-params), which leaves it out of both.
