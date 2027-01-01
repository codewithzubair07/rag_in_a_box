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
instead. Administrators can also run, pause and schedule the sources on the
[Ingestion page](/guide/configuration#schedules) of the admin UI.
{: .fs-6 .fw-300 }

## Table of Contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

**Auth:** every endpoint is **Admin** only.

## Ingestion Result

Every ingestion answers with one or more results, **once everything is stored**. The server then indexes the documents in the
background, so a new one is found a little later. See [Documents that wait to be indexed](#waiting).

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
  "removalsHeldBackReason": null,
  "notStarted": false,
  "cancelled": false,
  "failures": []
}
```

`removalsHeldBack` is the number of documents that the source no longer lists and that the run kept
because of the source's [limit on removals](/guide/configuration#removal-limit) or `maxRemovals`;
`removalsHeldBackReason` says why. Such a run is not a failure: `error` is `null` and the status `200`.

If `removalsHeldBackReason` is set and `removalsHeldBack` is `0`, the run could not tell which documents are gone, so
it removed none: the crawl reached `max-pages`, or something could not be read. `maxRemovals` does not help then. See
[How sources are synced](/guide/configuration#how-sources-are-synced).

The other counts say what was stored: `documentsAdded` and `documentsUpdated` are not all indexed yet, and `documentsFailed` could not be read or
stored. What was deleted is gone from searches at once.

A result with an `error` is returned with status `500`.

### Why documents failed {#failures}

`failures` names the first 10 documents that failed, and why. `documentsFailed` counts all of them, and the server log has the reasons
for the first 100 of a run.

```json
"documentsFailed": 2,
"failures": [
  { "document": "/data/docs/broken.pdf", "error": "..." },
  { "document": "https://docs.example.com/page?token=****", "error": "HTTP 404: Not Found" }
]
```

`document` is the document's id, or the address it was read from if the source does not say which document it is. Secrets in URLs are hidden
[as in the log](#sources). The [history](#runs) keeps the list, and the admin UI shows it on the *Ingestion* page. Documents that
are stored but could not be indexed are not in it: see [the next section](#waiting).

### Documents that wait to be indexed {#waiting}

- [Sources](#sources) and the status say for each source how many of its documents wait (`documentsWaiting`), and how many of these
  could not be indexed so far (`documentsFailed`). `GET /api/v1/index` [names some of those](/api/rebuild#list), and why.
- The server tries them again by itself. To try at once, use [Try Failed Documents Again](/api/rebuild#retry).
- Until a changed document is indexed, searches find its previous version. A document that moved to another collection is not found in the old one any more, and in the new
  one once it is indexed.
- Documents sent through the API do not wait for those of a run: they are indexed with their request, or, with
  [`indexLater`](/api/documents#index-later), in the background before those of the run.
- Servers with the [role `api`](/production-deployment#server-roles) do not index them. With no others, they wait forever.
- One server indexes [several documents at once](/guide/configuration#background-indexing), and several servers share the work.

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
| `path` | | Directory on the **server** that gets the request, so with several servers on each of those that serve the API |
| `patterns` | `["*.md", "*.txt", "*.pdf"]` | Glob patterns |
| `recursive` | `true` | Include subdirectories |
| `metadata` | `{}` | Added to every document |
| `maxRemovals` | | Approves removals for this request only, as for [one source](#run-source). A whole number of at least 0, otherwise `400` |

The path must be inside an allowed root (`INGEST_ALLOWED_ROOTS`, comma-separated; by default the
configured directory sources such as `INGEST_DIR`). With no allowed roots the endpoint is
disabled. Paths are compared after resolving symlinks. A path outside the allowed roots answers
`400`. The normalised absolute path identifies the source, so `/data/docs` and `/data/docs/`
share a sync history: files that are gone from the directory are removed from the index.

The default [limit on removals](/guide/configuration#removal-limit) applies: if the directory has no matching files at all,
or more than 20% of its documents (and at least 10) are gone, the request removes nothing. The result says how many it
kept (`removalsHeldBack`) and why. Files that other `patterns` matched count as gone too. If they are really gone, send
the request again with `maxRemovals`.

Concurrent requests for the same source return `409 Conflict` on any replica.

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

Runs every enabled configured source, also [paused](#pause) ones, and answers with an array of results, one for each. A source that is being run
already, on this or another replica, is not started: its result has `"notStarted": true`, an `error` that says so, and only zeros. `409 Conflict` when
that is so for every source. Progress is broadcast on the [WebSocket](/api/websocket).

A server runs [a few sources at once](/guide/configuration#concurrent-runs); the others wait for their turn, and count as running.

```json
{ "error": "conflict", "message": "Source 'env-directory' is already being ingested by another run (on this or another instance)" }
```

## Run One Source {#run-source}

```
POST /api/v1/ingest/run/{source}?maxRemovals=120
POST /api/v1/ingest/run/{source}?followUp=true
```

| Parameter | Default | Description |
|-----------|---------|-------------|
| `maxRemovals` | | Approves removals for this run only: it may remove up to this many documents, in place of the source's [limit](/guide/configuration#removal-limit), also when the source lists nothing. If there are more, it removes none. A whole number of at least 0, otherwise `400`. No effect on `url` and `database` sources, which do not remove unlisted documents |
| `followUp` | `false` | If the source cannot run now, run it [as soon as it can](#follow-up). Not together with `maxRemovals` (`400`) |

One result; `404` for an unknown source name, `409` when the source is being run, by any replica, or this replica already
runs [as many sources as it may](/guide/configuration#concurrent-runs). A paused source runs too. The source configured from `INGEST_DIR` is named
`env-directory`.

### Follow-up runs {#follow-up}

With `followUp=true`, a source that is being run, on any replica, is run once more afterwards, so that nothing that changed at the source meanwhile is
missed. The request then does not wait, but answers `202 Accepted`:

```json
{ "source": "handbook", "message": "The source runs once more as soon as it can" }
```

However many such requests arrive, and scheduled runs that come due, there is one run more. It begins within about 5 seconds, on any replica, and uses the
source's own limit on removals. If the source is free, `followUp` changes nothing: it runs at once, and the request answers with its result.

## Cancel a Run {#cancel}

```
POST /api/v1/ingest/run/{source}/cancel
```

Stops the run of a source on whichever replica it is, usually within a few seconds. Answers `202 Accepted` at once, `409` if the source has no run in progress,
and `404` for an unknown source. The run is `cancelled` in the [history](#runs), and the request that started it gets its result
with `"cancelled": true` and an `error`.

- A source that waits for its turn in a [run of all sources](#run) can be cancelled too. It is then not read, and its result comes when its turn does.
- The run stops after the document it is at. What it stored stays. It removes documents only once it has listed the whole source, so a run cancelled
  before that removes none.
- A step that cannot be interrupted is waited for, such as the query of a `database` source.
- A [follow-up run](#follow-up) that was asked for still begins. The next scheduled one does too: [pause](#pause) the source to prevent that.
- A run whose start could not be recorded in the history cannot be cancelled, nor can `POST /api/v1/ingest/url` or a run on a replica of an older version.

---

## Schedule of a Source {#schedule}

```
PUT /api/v1/ingest/sources/{source}/schedule
```

```json
{ "schedule": "0 5 * * *", "timeZone": "Europe/London" }
```

| Field | Default | Description |
|-------|---------|-------------|
| `schedule` | | As in the [configuration](/guide/configuration#schedules): cron, `daily`, `6h`, `off`... |
| `timeZone` | the source's configured one | Time zone of a cron schedule |

It applies in place of the configured schedule, on every replica within about 5 seconds, and survives restarts, also if the configuration changes. As with
[runtime settings](/guide/configuration#runtime-settings), setting the configured schedule again removes the change: the source then follows the configuration. So does

```
DELETE /api/v1/ingest/sources/{source}/schedule
```

Both answer with the [source](#sources). `400` for an invalid schedule or time zone, `404` for an unknown source, `409` for one that is disabled in the configuration.

## Pause and Resume a Source {#pause}

```
POST /api/v1/ingest/sources/{source}/pause
POST /api/v1/ingest/sources/{source}/resume
```

A paused source has no scheduled runs, and is left out at startup (`INGEST_ON_STARTUP`), on every replica, until it is resumed. Requests still run it, alone or with all
sources. Pausing does not stop a run in progress: [cancel](#cancel) it. After resuming, the source runs when it is due next; what came due meanwhile is not made up for.
Answers and errors are those of a change of the schedule.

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

- `nextScheduledRun`: when the next source is due.
- `sources`: what each [source](#sources) does, and when it is due.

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
      "error": null,
      "failures": []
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
| `succeeded` | Everything is stored. Documents can still [wait to be indexed](#waiting). Removals can be held back |
| `succeeded_with_failures` | It reached its end, but `documentsFailed` documents could not be read or stored. [`failures`](#failures) says why |
| `failed` | It stopped, for example because the source could not be listed. `error` says why |
| `cancelled` | It was stopped before its end, because an administrator [cancelled](#cancel) it or the replica was shut down |
| `interrupted` | Nobody runs it any more, and its end is not known: its replica stopped suddenly, or lost its connection to the database |

| `trigger` | Started by |
|-----------|------------|
| `schedule`, `startup` | The source's [schedule](/guide/configuration#schedules), `INGEST_ON_STARTUP` |
| `manual_all` | `POST /api/v1/ingest/run` |
| `manual` | A request for this source alone, also a [follow-up run](#follow-up), `POST /api/v1/ingest/directory` and `/url` |

- **Counts** are `null` unless the run reached its end: what it did before is not known. `endedAt` is `null` while it runs
  and if it was interrupted. Times are from the database's clock.
- **`failures`** is empty unless the run reached its end, and for runs of versions that did not record it.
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
    "config": { "path": "/data", "patterns": "*.md,*.txt,*.pdf", "recursive": "true" },
    "running": false,
    "lastRun": { ...run... },
    "schedule": {
      "schedule": "0 5 * * *",
      "timeZone": "Europe/London",
      "origin": "api",
      "configured": { "schedule": "daily", "timeZone": "Europe/London" },
      "paused": false,
      "nextRun": "2026-01-16T05:00:00Z",
      "waiting": false
    },
    "documentsWaiting": 12,
    "documentsFailed": 2
  }
]
```

| Field | Description |
|-------|-------------|
| `running` | Whether the source is being run, on any replica, or waits for its turn in a run of all sources |
| `lastRun` | Its last [run](#runs) that is not in progress; `null` if there is none |
| `schedule` | `null` if the source is disabled in the configuration |
| `schedule.schedule`, `timeZone` | The schedule that applies; `off` if there is none |
| `schedule.origin` | Where it comes from: `source` (its own configuration), `default` (`INGEST_SCHEDULE`), `api` ([changed](#schedule)), or `null` if there is none |
| `schedule.configured` | What applies without the change |
| `schedule.paused` | Whether it is [paused](#pause) |
| `schedule.nextRun` | When it is due next; `null` if it is paused or `off` |
| `schedule.waiting` | Whether a run begins as soon as it can: it came due, or a [follow-up run](#follow-up) was asked for |
| `documentsWaiting` | Its documents that are stored, but [not indexed yet](#waiting) |
| `documentsFailed` | How many of these could not be indexed so far |

`sourceType` is `directory`, `url`, `database`, `web` or `s3`.

For `url` and `web` sources, `config["secret-query-params-configured"]` is the string
`"true"` if the `secret-query-params` list is non-empty, or `"false"` otherwise. The same flag
appears in the ingestion status. It does not list the configured parameter names or their values.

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
