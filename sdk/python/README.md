# RAG in a Box Python Client

A Python SDK for interacting with [RAG in a Box](https://github.com/llm4s/rag_in_a_box) API.

## Installation

```bash
pip install ragbox-client
```

Or install from source:

```bash
cd sdk/python
pip install -e .
```

## Quick Start

```python
from ragbox import RagBoxClient, Document

# Connect to RAG in a Box (api_key may be omitted in open mode without API_KEY)
client = RagBoxClient("http://localhost:8080", api_key="rat_...")

# Upload a document
result = client.upload(
    content="PostgreSQL is a powerful open-source database...",
    filename="postgres-intro.txt",
    metadata={"source": "documentation"}
)
print(f"Uploaded: {result['documentId']}, {result['chunks']} chunks")

# Query with answer generation
result = client.query("What is PostgreSQL?")
print(f"Answer: {result.answer}")
print(f"Sources: {len(result.contexts)} contexts")

# Rate the answer (only the caller who asked, or an admin, may)
client.feedback(result.query_id, rating=5, comment="Spot on")
```

## Authentication

Pass a credential as `api_key`; it is sent as `Authorization: Bearer <api_key>`. Any
credential the server accepts in that header works:

- the server's static `API_KEY` (administrator),
- a `rat_` access token created in the admin UI or with `POST /api/v1/tokens` - the usual
  choice for ingesters; give it the scopes it needs (`documents:write`, `sync:read`,
  `sync:write`, `query`, ...), optionally restricted to collections,
- a JWT from `POST /api/v1/auth/login` (basic mode only).

If `api_key` is not given, the client reads the `RAGBOX_API_KEY` environment variable. With
neither, requests are sent unauthenticated, which only works in open mode without `API_KEY`.

```python
import os
client = RagBoxClient("https://rag.example.com", api_key=os.environ["RAGBOX_TOKEN"])
```

Error responses raise `ragbox.RagBoxError` (a `requests.HTTPError`) carrying the server's
`status_code`, `error`, `message` and `details`:

```python
from ragbox import RagBoxError

try:
    client.clear_all()
except RagBoxError as e:
    print(e.status_code, e.error, e.message)  # e.g. 403 forbidden Admin access required
```

## Chat Sessions

Chat sessions keep the conversation history on the server, so follow-up questions work:

```python
session = client.create_chat_session(title="Support", collection="docs/*")

reply = client.send_message(session.id, "What is PostgreSQL?")
print(reply.assistant_message.content)

# Later: read the history, rate an answer, clean up
detail = client.get_chat_session(session.id)
client.rate_message(reply.assistant_message.id, 5)
client.delete_chat_session(session.id)
```

## Streaming

`query_stream` and `send_message_stream` return an iterator of `StreamEvent` objects (`event`
name, parsed `data`, and `text` for `chunk`/`answer` events). Events arrive in order: `start`,
a `context` per chunk, a `chunk` per piece of the answer, then `answer`, `usage` (if reported)
and `complete`. A failure the server reports after the stream has started is an `error` event;
errors before it (bad request, auth, unknown session) raise `RagBoxError` as usual.

A dropped connection, or no data for `timeout` seconds (30 by default, counted for each wait for
data, not for the whole stream), raises a `requests` exception while you iterate
(`requests.ConnectionError`, `requests.Timeout`), not a `RagBoxError`. The server sends no
keep-alives, so a slow first token can reach the timeout: give a client you stream with a larger
one, for example `RagBoxClient("http://localhost:8080", timeout=120)`, and catch
`requests.RequestException` around the loop.

Both methods return an `EventStream`. To stop reading early, call `close()` on it, which also
works before the first event has been read, or use it in a `with` block; the connection is
released when the stream ends or fails on its own.

```python
with client.query_stream("What is PostgreSQL?") as stream:
    for event in stream:
        if event.event == "chunk":
            print(event.text, end="", flush=True)
```

An assistant `ChatMessage` carries the server's token usage as `prompt_tokens`,
`completion_tokens` and `total_tokens`, like `QueryResult`; they are `None` on a user message.
Its `citations` are the ordered one-based context numbers cited by the answer. They are
`[]` for an answer that cited none, and `None` when not recorded (including older messages).

```python
for event in client.query_stream("What is PostgreSQL?"):
    if event.event == "chunk":
        print(event.text, end="", flush=True)
    elif event.event == "error":
        raise RuntimeError(event.data["message"])

# The same in a chat session
for event in client.send_message_stream(session.id, "And how do I back it up?"):
    if event.event == "chunk":
        print(event.text, end="", flush=True)
```

## Uploading Files

`upload_file` sends a file to `POST /api/v1/documents/upload`; the server extracts the text
(PDF, DOCX, HTML, Markdown, JSON, XML, CSV, plain text):

```python
result = client.upload_file("handbook.pdf", collection="hr", metadata={"source": "intranet"})
print(result["documentId"], result["chunks"])
```

## Incremental Ingestion

The SDK supports efficient incremental ingestion using content hash tracking:

```python
from ragbox import RagBoxClient, Document

client = RagBoxClient("http://localhost:8080")

# Create documents
docs = [
    Document(id="doc-1", content="First document content"),
    Document(id="doc-2", content="Second document content"),
]

# Upsert documents (idempotent)
for doc in docs:
    result = client.upsert(doc)
    print(f"{doc.id}: {result.action}")  # "created", "updated", or "unchanged"

# On subsequent runs, unchanged documents are skipped
for doc in docs:
    result = client.upsert(doc)
    print(f"{doc.id}: {result.action}")  # "unchanged" for all
```

`result.indexed` is `False` if the server stored the document but could not index it yet, for example because the
embedding provider is down. The server goes on trying, so you do not have to send it again.

By default a call returns once the document is indexed. With `index_later=True`, `upload`, `upload_file`, `upsert` and
`upsert_batch` return as soon as it is stored, and the server indexes it in the background:

```python
results = client.upsert_batch(docs, index_later=True)  # result.indexed is False for new and changed documents
for doc in docs:
    client.wait_until_indexed(doc.id)  # only if you need to know when they can be found
```

## Sync and Prune

After upserting all documents, you can prune orphaned documents. Pruning is scoped to one
**sync source**: name your ingester with `source`, which every upsert records and `sync` prunes,
so it never deletes uploads or other ingesters' documents (without a `source` the server's
default source `api` is used):

```python
client = RagBoxClient("http://localhost:8080", api_key="rat_...", source="confluence")

# Upsert your current documents
doc_ids = []
for doc in my_documents:
    result = client.upsert(doc)
    doc_ids.append(doc.id)

# Preview, then prune documents that are no longer in your source
# (deletes this source's documents not in keep_ids, within the token's collections)
preview = client.sync(keep_ids=doc_ids, dry_run=True)
print(f"Would prune: {preview['prunedIds']}")
result = client.sync(keep_ids=doc_ids)
print(f"Pruned {result['prunedCount']} orphaned documents")
```

`dry_run=True` without `keep_ids` raises a `ValueError`: there is nothing to preview.

To guard against a list that is too short by mistake, say how many documents the sync may delete. If there are more, it
deletes none and is not marked complete:

```python
result = client.sync(keep_ids=doc_ids, max_removals=20)
if result["removalsHeldBack"]:
    print(result["removalsHeldBackReason"])
```

The server must know this option: an earlier one ignores it and deletes without a limit.

The sync endpoints are for ingesters: administrators, or `rat_` tokens with the `sync:read` /
`sync:write` scopes. `client.sync(keep_ids, scope="all")` prunes every document, whatever its
source (administrators only).

## API Reference

### RagBoxClient

```python
client = RagBoxClient(base_url="http://localhost:8080", timeout=30, api_key=None, session=None, source=None)
```

#### Document Operations

| Method | Endpoint | Description |
|--------|----------|-------------|
| `upload(content, filename, metadata, collection, readable_by, index_later)` | `POST /api/v1/documents` | Add a text document (server-assigned ID) |
| `upload_file(file, filename, metadata, collection, readable_by, index_later)` | `POST /api/v1/documents/upload` | Upload a file (multipart) |
| `upsert(doc: Document, index_later)` | `PUT /api/v1/documents/{id}` | Idempotent create/update |
| `upsert_batch(docs, index_later)` | `PUT /api/v1/documents/{id}` | Upsert multiple documents |
| `get_document(document_id)` | `GET /api/v1/documents/{id}` | A document's metadata |
| `wait_until_indexed(document_id, timeout, poll_interval)` | `GET /api/v1/documents/{id}` | Ask until the document is searchable; `TimeoutError` after `timeout` seconds (default 300) |
| `delete(document_id)` | `DELETE /api/v1/documents/{id}` | Delete a document |
| `delete_batch(document_ids, dry_run)` | `DELETE /api/v1/documents` | Delete several documents |
| `list_documents(page, page_size, collection, search)` | `GET /api/v1/documents` | One page of documents (`pageSize` default 50, max 500) |
| `iter_documents(page_size, collection, search)` | `GET /api/v1/documents` | Every document, following pages |
| `collections()` | `GET /api/v1/collections` | Collection names |
| `clear_all()` | `DELETE /api/v1/documents?all=true` | Delete all documents (admin only) |

#### Query Operations

| Method | Endpoint | Description |
|--------|----------|-------------|
| `query(question, top_k, collection, include_metadata, similarity_threshold, temperature, filter)` | `POST /api/v1/query` | Query with answer generation; `QueryResult.query_id` is the query-log id, `QueryResult.citations` the numbers (from 1) of the contexts the answer cites |
| `feedback(query_id, rating, comment, relevant_chunks)` | `POST /api/v1/feedback` | Rate one of your queries' answers |
| `query_stream(question, top_k, collection, include_metadata, similarity_threshold, temperature, filter)` | `POST /api/v1/query/stream` | Like `query`, the answer streamed as `StreamEvent`s (SSE) |
| `search(query, top_k, collection, filter)` | `POST /api/v1/search` | Search without LLM |

`filter` narrows a query or search to documents with the given metadata: for every field, one of the
values in its list. It needs a server that knows the option; an earlier one ignores it.

```python
client.query("How do refunds work?", filter={"lang": ["en"], "team": ["docs", "support"]})
```

#### Chat Operations

| Method | Endpoint | Description |
|--------|----------|-------------|
| `create_chat_session(title, collection)` | `POST /api/v1/chat/sessions` | Create a session (`ChatSession`) |
| `list_chat_sessions(limit, offset, include_archived)` | `GET /api/v1/chat/sessions` | One page of your sessions (`ChatSessionPage`) |
| `get_chat_session(session_id, limit, offset)` | `GET /api/v1/chat/sessions/{id}` | A session with its latest messages (`ChatSessionDetail`) |
| `update_chat_session(session_id, title, collection, is_archived)` | `PUT /api/v1/chat/sessions/{id}` | Change title, collection or archived flag |
| `delete_chat_session(session_id)` | `DELETE /api/v1/chat/sessions/{id}` | Delete a session |
| `send_message(session_id, content)` | `POST /api/v1/chat/sessions/{id}/messages` | Send a message, wait for the answer (`ChatReply`) |
| `send_message_stream(session_id, content)` | `POST /api/v1/chat/sessions/{id}/messages/stream` | Send a message, the answer streamed as `StreamEvent`s (SSE) |
| `rate_message(message_id, rating)` | `PUT /api/v1/chat/messages/{id}/rate` | Rate an answer, 1 to 5 |

#### Sync Operations

| Method | Endpoint | Description |
|--------|----------|-------------|
| `sync(keep_ids, dry_run, source, scope, max_removals)` | `POST /api/v1/sync` | Mark sync complete, optionally prune the source's documents (`scope="all"`: every document, admin only; `max_removals`: delete nothing if there are more) |
| `sync_status()` | `GET /api/v1/sync/status` | Get sync status |
| `synced_documents(include_hash, include_updated_at, since, source)` | `GET /api/v1/sync/documents` | Synced documents as `SyncedDocument`, with their `source` (follows the pages; `source` filters to one sync source) |
| `list_synced_documents(since, source)` | `GET /api/v1/sync/documents` | Synced document IDs |
| `get_synced_document(document_id)` | `GET /api/v1/sync/documents/{id}` | One document's hash and update time |
| `check_documents(document_ids)` | `POST /api/v1/sync/check` | Which of these IDs exist (`found` / `missing`) |

#### Health & Config Operations

| Method | Endpoint | Description |
|--------|----------|-------------|
| `health()` | `GET /health` | Basic health check (no auth) |
| `ready()` | `GET /health/ready` | Readiness check (includes DB) |
| `stats()` | `GET /api/v1/stats` | Get RAG statistics |
| `config()` | `GET /api/v1/config` | Get current configuration |
| `providers()` | `GET /api/v1/config/providers` | List available providers |

### Document

```python
doc = Document(
    id="unique-id",
    content="Document text content",
    metadata={"key": "value"},   # string values
    collection="docs",           # optional; default collection if omitted
    readable_by=["alice"],       # optional
)
```

### QueryResult

```python
@dataclass
class QueryResult:
    answer: str
    contexts: List[ContextItem]
    prompt_tokens: Optional[int]
    completion_tokens: Optional[int]
    total_tokens: Optional[int]
    query_id: Optional[str]
    citations: List[int]
    keyword_only: bool
```

`keyword_only` is `True` when the server could not embed the question (its embedding provider is down)
and used keyword matching alone, so relevant contexts may be missing. `SearchResult` and `ChatReply`
have it too; in a stream it is `event.data["keywordOnly"]` of the `answer` event.

### SearchResult

```python
@dataclass
class SearchResult:
    results: List[ContextItem]
    count: int
    keyword_only: bool
```

## Example: Custom Ingester

Build a custom ingester for any data source:

```python
from ragbox import RagBoxClient, Document
import my_custom_source

client = RagBoxClient("http://localhost:8080")  # api_key from $RAGBOX_API_KEY

# Ingest from custom source
doc_ids = []
for item in my_custom_source.fetch_all():
    doc = Document(
        id=item.id,
        content=item.text,
        metadata={
            "source": "custom",
            "updated": item.updated_at.isoformat()
        }
    )
    result = client.upsert(doc)
    doc_ids.append(doc.id)

    if result.action != "unchanged":
        print(f"Indexed {doc.id}: {result.action}")

# Prune deleted documents
client.sync(keep_ids=doc_ids)
print("Sync complete!")
```

## Development

```bash
cd sdk/python
pip install -e ".[dev]"
pytest
```

The tests mock the HTTP API with the `responses` library; CI runs them on Python 3.8 and 3.12 (the "Python SDK" jobs).

## License

MIT License
