---
layout: page
title: Index Rebuild API
parent: API Reference
nav_order: 12
---

# Index Rebuild API
{: .no_toc }

Build the search index again with another embedding model or chunking, while the old one is searched, and switch to it.
{: .fs-6 .fw-300 }

## Table of Contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

Every endpoint here is for **administrators** only. For when and how to use them, see
[Changing the embedding model](/guide/configuration#changing-embedding-model).

An index is in one of three states:

| State | Searched | Kept up to date | How it ends |
|---|---|---|---|
| `building` | no | in the background | It becomes `active` by itself when nothing waits any more. Or cancel it |
| `active` | yes, by every server | with each write through the API, before its answer. What an ingestion run or a request with `indexLater` stored: in the background | Another index becomes active; then it is `retired` |
| `retired` | no | in the background | Remove it, or activate it again to go back |

There is one active index, at most one that is being built, and any number of retired ones.

## List the Indexes {#list}

```
GET /api/v1/index
```

```json
{
  "indexes": [
    {
      "id": 2,
      "state": "building",
      "paused": false,
      "since": "2026-01-15T10:30:00Z",
      "done": 4180,
      "waiting": 820,
      "failed": 1,
      "withoutText": 0,
      "oldestWaitingSince": "2026-01-15T10:30:00Z",
      "failures": [
        { "documentId": "manual.pdf", "error": "EmbeddingError (400)" }
      ],
      "index": { "id": 2, "embeddingModel": "text-embedding-3-large", "embeddingMatches": true, "warnings": [] }
    }
  ]
}
```

| Field | Meaning |
|---|---|
| `since` | Since when it is in this state |
| `done` | Documents that are up to date in this index |
| `waiting` | Documents that are not yet, and deleted ones that are still in it. The switch waits for these |
| `failed` | How many of the waiting ones failed at least once. `failures` names up to 10, and why. They are tried again by themselves, or [now](#retry) |
| `withoutText` | Documents that are missing or outdated until you send them again, as their text is not stored. The switch does not wait for them |
| `index` | The settings it was built with: the fields of `index` in the [Visibility API](/api/visibility#config) |

## Estimate a Rebuild {#estimate}

```
GET /api/v1/index/estimate
```

What a rebuild with the current configuration would take, and **where the text of every document would be sent**. Nothing is started or sent.

```json
{
  "embeddingProvider": "openai",
  "address": "https://api.openai.com/v1",
  "destination": "9f2c4e...",
  "embeddingModel": "text-embedding-3-large",
  "embeddingDimensions": 3072,
  "chunkingStrategy": "sentence",
  "chunkSize": 800,
  "chunkOverlap": 150,
  "documents": 5000,
  "characters": 12400000,
  "chunks": 19800,
  "embeddingCalls": 5100,
  "documentsWithoutText": 2,
  "withoutTextExamples": ["old-1", "old-2"]
}
```

`chunks` and `embeddingCalls` are rough: they are calculated from the lengths of the texts and the default chunking. Providers charge by tokens;
in English, a token is about 4 characters. The `semantic` chunking strategy needs further calls. The endpoint reads every text, so it can take a while.

`documentsWithoutText` were written by an old version of the server, which did not store texts. They cannot be rebuilt.

`400` if the configured model cannot be used, for example without a key.

## Start a Rebuild {#start}

```
POST /api/v1/index/rebuild
```

```json
{
  "acceptMissingDocuments": false,
  "embeddingProvider": "openai",
  "address": "https://api.openai.com/v1",
  "destination": "9f2c4e...",
  "embeddingModel": "text-embedding-3-large"
}
```

The body is required, but can be `{}`. Send `embeddingProvider`, `address`, `destination` and `embeddingModel` as the [estimate](#estimate) gave them. Then the documents
go nowhere else, also if a server with another configuration answers. Without them, the server uses its own configuration. The admin UI always sends them.

The answer is `202` with the new index, as in the [list](#list). From now on **every document is sent to the configured
embedding provider**, which can cost money. A rebuild never starts by itself, also not after a change of the configuration.

`409` if:

- the provider, address, destination or model is not the one that this server would use. The message names the latter. Estimate again
- an index is being built already
- documents have no stored text. The message names some. Send them again first, or set `acceptMissingDocuments` to `true` to go on
  without them: they are then not found after the switch

## Pause and Resume {#pause}

```
PUT /api/v1/index/{id}/pause
PUT /api/v1/index/{id}/resume
```

For an index that is being built. The pause also holds after a restart. `409` in another state.

## Switch, or Go Back {#activate}

```
PUT /api/v1/index/{id}/activate
```

```json
{ "evenIfIncomplete": false }
```

The body is required, but can be `{}`. You need this for two things:

- **To go back** to a retired index.
- **To switch without waiting** for documents that the new provider refuses. An index with such a document never becomes active by itself.

`409` if documents wait in the index; the message names some that failed. With `evenIfIncomplete` set to `true` it becomes active anyway. These documents
are then not found, or with their old text, until they are indexed.

## Try Failed Documents Again {#retry}

```
POST /api/v1/index/{id}/retry
```

```json
{ "documentId": "manual.pdf" }
```

The server tries failed documents again by itself, but later and later. After you have fixed the cause, this makes them due now: one, or with `{}` all
that failed in this index. The answer is `200` with the index, as in the [list](#list). They count as waiting, and no longer as failed, unless they fail again.

If the provider was down, the servers can still pause for up to 5 minutes before they go on, or for as long as the provider asked them to wait (at most an hour).

`409` if the document has not failed in this index, or is being indexed at the moment.

## Cancel or Remove {#remove}

```
DELETE /api/v1/index/{id}
```

Cancels a rebuild, or removes a retired index, with its vectors. The answer is `204`. The active index cannot be removed, nor one that was active
until a minute ago, as a search on another server may still use it (`409`).

Searches go on meanwhile. With a million chunks it takes some seconds, and writes wait for one or two of them.
