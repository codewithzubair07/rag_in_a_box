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

Every replica answers the same, also after a restart, as this is read from the database:

- `running`: a configured source is being run, on any replica.
- `lastResults`: for each configured source, the result of its last run that is not in progress. If that run was
  cancelled or [interrupted](#runs), `error` says so.
- `lastRun`: when the latest of these runs ended.

Only `nextScheduledRun` is the answering replica's own.

An `error` here and in the history can differ from the one that the run itself answered with: it is shortened to 500
characters, and what could be a secret in it is `****`.

## Run History {#runs}

```
GET /api/v1/ingest/runs?source=handbook&page=1&pageSize=50
```

| Parameter | Default | Description |
|-----------|---------|-------------|
| `source` | all | Only the runs of this source. It need not be configured any more |
| `page` | `1` | Page, from 1 |
| `pageSize` | `50` | Runs on a page, at most 100 |

One entry for each run of one source, newest first. `total` counts all pages.

```json
{
  "runs": [
    {
      "id": 42,
      "source": "handbook",
      "sourceType": "directory",
      "trigger": "schedule",
      "state": "succeeded",
      "startedAt": "2026-01-15T10:30:00.120Z",
      "endedAt": "2026-01-15T10:30:05.441Z",
      "documentsAdded": 12,
      "documentsUpdated": 3,
      "documentsDeleted": 1,
      "documentsUnchanged": 140,
      "documentsFailed": 0,
      "removalsHeldBack": 0,
      "removalsHeldBackReason": null,
      "error": null
    }
  ],
  "total": 1,
  "page": 1,
  "pageSize": 50
}
```

| `state` | Meaning |
|---------|---------|
| `running` | In progress, on any replica |
| `succeeded` | It reached its end, and no document failed. Removals can be held back |
| `succeeded_with_failures` | It reached its end, but `documentsFailed` documents could not be ingested |
| `failed` | It stopped, for example because the source could not be listed. `error` says why |
| `cancelled` | It was stopped before its end, for example because the replica was shut down |
| `interrupted` | Nobody runs it any more, and its end is not known: its replica stopped suddenly, or lost its connection to the database |

| `trigger` | Started by |
|-----------|------------|
| `schedule`, `startup` | `INGEST_SCHEDULE`, `INGEST_ON_STARTUP` |
| `manual_all` | `POST /api/v1/ingest/run` |
| `manual` | A request for this source alone, also `POST /api/v1/ingest/directory` and `/url` |

- **Counts** are `null` unless the run reached its end: what it did before is not known. `endedAt` is `null` while it runs
  and if it was interrupted. Times are from the database's clock.
- **One-shot requests** have the source `api:directory:<path>` or `api:url`. Those for URLs are there only once they ended,
  so one whose replica died is missing. Requests that are refused (`400`, `409`) are not runs.
- **An interrupted run** is noticed when the database notices that the replica's connection is gone. That is at once if the
  process died, but if its machine or network failed it can take
  [as long as TCP needs](/guide/configuration#ingestion-history). A replica that lost only its connection may still
  finish: the run then shows its result.
- **Old runs** are deleted after [`INGEST_HISTORY_RETENTION_DAYS`](/guide/configuration#ingestion-history).
- **If the history cannot be written**, the run goes on and answers as usual, and the log has a warning. A run without
  a recorded start is added at its end. One without a recorded end is shown as `interrupted`.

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
