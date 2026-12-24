# RAG in a Box: where the design is going

**Status: agreed, being built.** [DESIGN.md](DESIGN.md) describes the server as it is. This document
describes what it should become, for [#179](https://github.com/llm4s/rag_in_a_box/issues/179).
As each part is built, its description moves to DESIGN.md. This file is deleted at the end.

## Goals

1. **Still in a box.** One container next to PostgreSQL, running in minutes.
2. **A base for larger systems.** Several servers, separate workers, own connectors, own rules.
3. **Nothing lost, nothing shown to the wrong person.** Also when a server dies halfway, and while an
   index is being rebuilt.

Not goals: keeping index data across versions, other databases than PostgreSQL, a message broker, and
splitting the server into many services.

## 1. Documents are the truth, indexes are derived

Today the server keeps a document's chunks but not its text. The vectors, the chunk store and the
registry are written one after the other, and a special hash marks a document whose write stopped
halfway. A document pushed through the API can be repaired only when the client sends it again.

In future a document is stored first, in one row. Everything used for searching is built from that row.

| Kept: must be backed up | Derived: can be deleted and rebuilt |
|---|---|
| Documents: text, metadata, collection, readers, source | Chunks |
| Users, tokens, sign-in sessions | Vectors and keyword indexes |
| Collections and principals | A knowledge graph, later |
| Collection and runtime settings | |
| Chats, query log, experiments, run history | |

Collections and principals are kept, although they live in tables that llm4s creates
(`llm4s_collections`, `llm4s_principals`). "Delete the index" must never touch them.

### Tables

Names are for illustration.

- **`documents`**: id, text, metadata, collection, readers, source, content hash, and a **revision**: a
  number from a database sequence that changes with every write. A deleted document stays as a row
  without text until all indexes have removed it.
- **`indexes`**: one row for each index version, with the settings it is built with (embedding model and
  dimensions, chunking, language), its table name, and its state: building, active or retired.
- **`document_index`**: one row for each document in each index: the revision that is indexed, attempts,
  last error, and who is working on it until when.

A document needs work when its indexed revision is behind its revision.

### This is also the queue

[#175](https://github.com/llm4s/rag_in_a_box/issues/175) asks for a durable queue. With these tables
most of it is there already:

| Asked for | Where it comes from |
|---|---|
| Survives a crash | The document is stored before any work starts |
| Several changes to one document are merged, the latest wins | There is one row for each document and index |
| Order without trusting clocks | The revision comes from the database |
| No two workers on one document | A worker claims the row, for a limited time |
| A worker that stalled cannot overwrite newer work | It writes only if its claim is still valid, checked under the document lock |
| Retries and a failed list | Attempts and last error on the row |

What remains for a queue of its own is reading from a source: "fetch these documents that a listing has
found". That is needed only for sources that can list without reading (llm4s/llm4s#4290), so it can
come later.

### Access must never lag behind

Indexing may run late. Withdrawing access may not.

- A delete, and a change that takes readers away or moves a document to another collection, takes effect
  in every index before the request is answered. Until llm4s can change the readers of an indexed
  document without embedding it again, the document is removed from the index and added again by
  the normal work. It is then missing for a moment, which is the safe side.
- Search results are checked against `documents` before they are returned: does the document still exist,
  and may this user read it? This is a second check. The first stays inside the search query, as
  filtering only afterwards would return too few results.
- Adding readers may lag.

### What a write through the API returns

Today a successful answer means the document is searchable. That stays the default: the server stores the
document, indexes it at once, and answers.

If indexing fails, for example because the embedding provider is down, the document is stored
and will be tried again. The answer says so: accepted, not yet searchable. **This is a change:** today
the request fails and the client has to repeat it. A client can also ask not to wait, and check the state later.

### Cost

Rough estimate for the default settings (800 characters in a chunk, 1,536 dimensions), for each chunk:
about 6 KB for the vector, 8 KB for the vector index, and 1.6 KB for the two copies of the text that
exist today. The stored document adds about 0.8 KB, or some 5%.

So disk space is not the issue. Sensitive text is: there is one more place to protect and to delete.
Stored text is returned under the same rules as search results, and deleting a document removes its text at once.

## 2. Rebuilding an index

A change of embedding model, dimensions, chunking or language needs a new index
([#183](https://github.com/llm4s/rag_in_a_box/issues/183)):

1. Create a new row in `indexes` and its table. Every document is now behind in the new index.
2. Workers fill it, at a lower priority than normal changes. New writes go to both indexes.
3. When nothing is behind, make it active, in one database update.
4. Servers notice within seconds, as they do for runtime settings today. Until then they use the old index,
   which is still kept up to date, so no query fails.
5. An administrator retires the old index. Until then, going back is one update.

The embedding model belongs to the index, not to the server's settings, so a query is always embedded with the
model of the index it searches.

A rebuild costs embedding calls. The server shows how many before it starts.

**Tested with llm4s 1.1.0:** two `PgSearchIndex` instances with different tables and different dimensions share the same
collections and principals, and each applies the permissions. Deleting a document in one leaves it in the other, so every
delete has to go to all indexes. A collection cannot be deleted while any index table still holds its documents, so
a retired index has to be emptied or dropped, not forgotten.

## 3. One permission mode

**Done** (#198). The server always uses the permission-aware index
([#181](https://github.com/llm4s/rag_in_a_box/issues/181)). A simple setup has one default collection that everyone
may read, so nobody has to think about permissions before they need them. If the permission
tables cannot be created, the server does not start.

This came first, as it removed the second path through ingestion, search and statistics before they are changed.

## 4. One image, several roles

| Role | Does |
|---|---|
| `api` | HTTP, admin UI, searches, answers |
| `worker` | Indexing, scheduled source runs |

**Done** (`SERVER_ROLE`, #175). By default a server does both. For more load, run the same image as two deployments. Every server cleans up, whatever its role:
that is cheap, and a retention time must not depend on a worker. The servers never talk to each
other. They share the database: rows are claimed with `FOR UPDATE SKIP LOCKED`, a scheduled run is claimed by its due
time, and settings are read again every few seconds.

In a server with both roles, answers come first: indexing has its own small limits for threads, connections and
calls to the embedding provider.

State that several servers need is in the database ([#187](https://github.com/llm4s/rag_in_a_box/issues/187)), **done**: sign-in sessions, the ingestion
status, and live events, which pass through it. Rate limits and login throttling stay in each server, as sharing them would cost a write for each request.

**The limit of this design is one PostgreSQL primary.** It serves searches, indexing and the queue. Read replicas for
searches are a possible next step, but a replica lags, and withdrawn access must not. Measure before going there.

## 5. Modules

| Module | Contains | Depends on |
|---|---|---|
| `ragbox-api` | Extension points: the group lookup, later others | cats-effect, Typesafe Config; the llm4s loader contract once connectors come |
| `ragbox-core` | Documents, indexing, search, ingestion, users, permissions | `ragbox-api`, llm4s |
| `ragbox-server` | HTTP, admin UI, configuration, the default program | `ragbox-core` |

Connectors depend on llm4s's loader contract only. They work without this server.

**What belongs where:** llm4s has the building blocks, such as search, fusion, chunking, loaders and models. Everything
that runs as a service is here: stored documents, workers, schedules, users and operations. When
something here would be useful to any llm4s application, it moves there.

## 6. Making it your own

Use the first level that is enough:

1. **Configure** the standard image.
2. **Push documents** through the API, from any language.
3. **Extend** the standard image with a jar ([#171](https://github.com/llm4s/rag_in_a_box/issues/171)). **Done** for group lookups
   and llm4s model providers (`examples/extension`). Connectors will be found and selected in the same way.
4. **Build your own server** from the modules ([#185](https://github.com/llm4s/rag_in_a_box/issues/185),
   [#186](https://github.com/llm4s/rag_in_a_box/issues/186)).

Extension points, each added only when two real uses need it:

| Extension point | First uses |
|---|---|
| Connector | Git, Confluence |
| Group lookup (**done**) | Groups kept outside the sign-in system |
| Authorizer | Decisions made elsewhere ([#170](https://github.com/llm4s/rag_in_a_box/issues/170)) |
| Changing documents before indexing | None yet, so not planned |

**What we promise:** at first only that the standard image keeps working, and that changes to `ragbox-api` are in the
release notes. It becomes stable after two connectors that we did not write for ourselves.

## 7. Order of work

Each step is released and useful by itself.

1. One permission mode (#181). **Done.**
2. Store documents and index from them, inside the server (#182). The hash for interrupted writes goes away.
   **Done, but for the clean-up:** each document is stored first, and indexed from what is stored; every server finishes
   what failed (`document_index`). What is left: the startup repairs for documents of
   earlier versions, and their hash `incomplete`.
3. Index versions and rebuild (#183). **Done:** the index has a record of its settings (`search_indexes`), and its
   embedding model is used whatever is configured. A second index is built next to it from the stored texts, and the servers switch without downtime
   (`/api/v1/index`, and the page Search Index in the admin UI).
4. Split into modules (#185), when the code that would have moved twice is gone. **Done, but for publishing:**
   `ragbox-api`, `ragbox-core` and `ragbox-server` are modules, and a server can be started from another `main` with its own
   group lookup and model providers (`examples/custom-server`). What is left: Maven Central.
5. Connector contract, Git, Confluence (llm4s/llm4s#4290, #172, #188, #189).
6. Schedules for each source and run history (#174). **Done, but for incremental runs:** `ingestion_runs` has each run, and status and metrics are
   read from it. `ingestion_schedules` has the schedule of each source, shared by all servers: one run for each due time, follow-up runs, pausing, cancelling. The page Ingestion in the admin UI shows and
   changes them. What is left: separate schedules for incremental runs, once the loaders support those (llm4s/llm4s#4290).
7. Worker role, limits and the failed list (#175, #187). **Done.**

**Upgrading existing installations:** documents indexed by an older version have no stored text. Configured sources bring
theirs back with their next run. Documents pushed through the API have to be sent again. Users, tokens, collections,
permissions and chats stay.

## 8. Decisions

| # | Question | Decision |
|---|---|---|
| 1 | Embedding fails during an API write: fail, or accept and try again later? | Accept, and say that it is not searchable yet |
| 2 | Store the text of every document, or let a source opt out? | Every document at first. Without the text, a rebuild depends on the source |
| 3 | Large texts in PostgreSQL or in object storage? | PostgreSQL, with a size limit |
| 4 | Keep the original files (PDF, Office)? | No, only the extracted text |
| 5 | Experiments, suggestions and analytics: part of the core? | They stay as they are, and become optional only if they get in the way |
