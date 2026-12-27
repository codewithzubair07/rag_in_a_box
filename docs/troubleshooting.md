---
layout: page
title: Troubleshooting
parent: Operations
nav_order: 3
---

# Troubleshooting Guide

Common issues and solutions for RAG in a Box.

The `curl` examples assume `AUTH_MODE=open` without `API_KEY`. Otherwise add a credential,
e.g. `-H "Authorization: Bearer $API_KEY"` (or a `rat_` access token, or a JWT in basic mode).

Error responses have the body `{"error": "<code>", "message": "<text>", "details": "<optional>"}`
(`ErrorResponse`). A `500` never carries the cause: its message is always `Internal server error`
and the exception is in the server log (with the request's method and path), so check the log.

## Health Check Failures

### `/health/ready` returns `ready: false`

Check which component is failing:

```bash
curl -s http://localhost:8080/health/ready | jq
```

The endpoint answers `503` while not ready. Only the `database` and `rag_instance` checks
decide readiness, and `llm_identity` with workload identity for the LLM (`error`: the file
`LLM_AUTH_IDENTITY_TOKEN_FILE` is not there, is empty or cannot be read; the server log says which).
`api_keys` is informational (`warning` when no provider key is set).

Response example:
```json
{
  "ready": false,
  "checks": {
    "database": {"status": "error", "message": "Database unreachable: Connection refused"},
    "rag_instance": {"status": "ok"},
    "api_keys": {"status": "ok"}
  }
}
```

#### Database Check Failed

**Symptoms:**
- `database` status is `error`
- Message mentions connection refused or timeout

**Solutions:**

1. Verify PostgreSQL is running:
   ```bash
   # Docker Compose
   docker compose ps postgres
   docker compose logs postgres

   # Kubernetes
   kubectl get pods -l app.kubernetes.io/component=postgres -n ragbox
   kubectl logs -l app.kubernetes.io/component=postgres -n ragbox
   ```

2. Check database connectivity:
   ```bash
   # From API container
   docker compose exec api sh -c 'curl -sv telnet://postgres:5432 --max-time 3'

   # Direct connection test
   psql -h localhost -p 15432 -U rag -d ragdb -c 'SELECT 1'
   ```

3. Verify environment variables:
   ```bash
   docker compose exec api env | grep -E 'PG_|DATABASE_URL'
   ```
   `DATABASE_URL`, when set, overrides the `PG_*` settings.

4. Check for connection pool exhaustion:
   - Check PostgreSQL `max_connections` against servers x (2 x `DB_POOL_SIZE` + `INGEST_MAX_CONCURRENT_RUNS` + 4): see
     [Connection Pooling](production-deployment.md#connection-pooling)

#### RAG Instance Failed

**Symptoms:**
- `rag_instance` status is `error`; its `message` says why the llm4s pipeline could not be built

The pipeline is rebuilt on the next readiness check or request (at most every few seconds), so
the check recovers by itself once the cause is fixed.

**Solutions:**

1. Check API key configuration:
   ```bash
   # Verify keys are set (shows if empty or not)
   docker compose exec api sh -c 'echo "OPENAI: ${OPENAI_API_KEY:+set}"'
   ```

2. Check the configured providers are known and configured:
   ```bash
   curl -s http://localhost:8080/api/v1/config/providers | jq
   ```

3. Test the embedding provider with a search (it embeds the query):
   ```bash
   curl -X POST http://localhost:8080/api/v1/search \
     -H "Content-Type: application/json" \
     -d '{"query": "test"}'
   ```

4. Check logs for initialization errors:
   ```bash
   docker compose logs api | grep -i "error\|failed\|exception"
   ```

If the answer LLM cannot be built (for example `LLM_MODEL` names an Anthropic model but
`ANTHROPIC_API_KEY` is unset), the server logs a warning and runs without answer generation:
search works, `/api/v1/query` and chat fail with a configuration error.

#### API Keys Check Failed

**Symptoms:**
- `api_keys` status is `warning` or `error`

**Solutions:**

1. Verify the API keys for your providers are set:
   - OpenAI (LLM or embeddings): `OPENAI_API_KEY`
   - Anthropic (LLM): `ANTHROPIC_API_KEY`
   - Voyage (embeddings): `VOYAGE_API_KEY`
   - Cohere (reranking): `COHERE_API_KEY`
   - Ollama needs no key

2. Test the API key directly:
   ```bash
   # OpenAI
   curl https://api.openai.com/v1/models \
     -H "Authorization: Bearer $OPENAI_API_KEY"
   ```

## Startup Issues

### Service fails to start

**Check logs:**
```bash
docker compose logs api
# or
kubectl logs -l app.kubernetes.io/component=api -n ragbox
```

**Common causes:**

1. **Missing or invalid settings:** every problem is logged as `Configuration error: ...`,
   followed by
   ```
   Configuration validation failed: JWT_SECRET must be explicitly set when auth mode is 'basic' (for multi-instance deployments), ...
   ```
   Solution: Set the named environment variable. In basic mode `JWT_SECRET` (32+ characters)
   and `ADMIN_PASSWORD` are required; in oauth mode `OAUTH_CLIENT_ID`, `OAUTH_CLIENT_SECRET` and
   `OAUTH_REDIRECT_URI`.

   Placeholder values from the templates (`CHANGE_ME...`, `REPLACE-ME`) are rejected as well, as
   are an `ADMIN_PASSWORD` of `admin` or one shorter than `PASSWORD_MIN_LENGTH` (12).

2. **Database not ready:** the server waits up to a minute for it, and logs
   ```
   The database at postgres:5432 does not answer. Waiting up to 1 minute for it
   ```
   Then it stops with the reason, such as `Connection refused`. A wrong password or an unknown database stops it at once.
   Solution: Check `PG_HOST` and `PG_PORT`, and that PostgreSQL is healthy before the API starts:
   ```yaml
   depends_on:
     postgres:
       condition: service_healthy
   ```

3. **Port already in use:**
   ```
   Address already in use
   ```
   Solution: Change `SERVER_PORT` or stop conflicting service.

4. **Invalid configuration values:** a value of the wrong type (e.g. `SERVER_PORT=abc`) or an
   unknown `AUTH_MODE` / `OAUTH_PROVIDER` fails startup with an exception naming the setting.
   Solution: Check environment variable values and types.

5. **Schema migration failed:** Flyway logs the failing migration; the transaction is rolled
   back and the server does not start. The database user needs permission to create tables, and
   the `vector` extension must exist (`scripts/init-db.sql` creates it; it needs a superuser).

6. **The search index and its permission tables could not be created:**
   ```
   Cannot start: the search index and its permission tables could not be set up in the database: ...
   ```
   Solution: Install the `vector` extension (`CREATE EXTENSION vector`, as a superuser) and let the
   database user create tables in the schema (`GRANT CREATE ON SCHEMA public TO <user>`). Tables that
   are already there must belong to that user.

7. **`Documents indexed without permissions name collections that cannot hold documents`:** see
   [Permissions always apply](production-deployment.md#always-permissions).

### Slow startup

**Symptoms:**
- Takes > 60 seconds to start
- Health checks failing during startup

**Solutions:**

1. Increase startup probe timeout (Kubernetes):
   ```yaml
   startupProbe:
     failureThreshold: 60
     periodSeconds: 5
   ```

2. Pending schema migrations run before the server listens; a large first migration of an
   old database can take a while. Run them separately with `--migrate-only` if needed.

3. Check database connection time:
   - Ensure the database is in the same network/region

## Query Issues

### Queries return empty results

**Symptoms:**
- `/api/v1/query` returns answer but no relevant chunks
- `/api/v1/search` returns empty results

**Solutions:**

1. Verify documents are indexed:
   ```bash
   curl http://localhost:8080/api/v1/documents
   curl http://localhost:8080/api/v1/stats  # documentCount, chunkCount, collections
   ```

2. Check permissions: a non-admin caller only sees collections it may query, and an access token
   restricted to collections only those. `GET /api/v1/auth/me` shows who the server thinks you are.

3. Check collection filter:
   ```bash
   # Query without collection filter
   curl -X POST http://localhost:8080/api/v1/search \
     -H "Content-Type: application/json" \
     -d '{"query": "your search term"}'
   ```

4. Increase `topK`:
   ```bash
   curl -X POST http://localhost:8080/api/v1/search \
     -H "Content-Type: application/json" \
     -d '{"query": "your search term", "topK": 20}'
   ```

5. Check the vector table has rows:
   ```sql
   SELECT COUNT(*) FROM rag_embeddings;
   ```

### My document is not found

Ask for the document by its id, as an administrator:

```bash
curl -H "Authorization: Bearer $API_KEY" http://localhost:8080/api/v1/documents/my-doc-001
```

- **`404`**: it was never accepted, or it was deleted. Send it again.
- **`"indexed": false`**: it is stored, but not searchable yet. `waitingSince` says since when, and `indexingError` why the last
  attempt failed. The server tries again by itself, at least every 10 minutes (every 6 hours if the provider refused this
  document). To try at once, send the same document again, or use *Try again* on the admin UI's *Search Index* page. Without an `indexingError` it
  has not failed: it waits for its turn after an ingestion run or an upload with `indexLater`, or because the provider limits the rate (429). The log then says
  `Indexing the waiting documents pauses`, and why. A used-up quota can look the same. Typical errors:
  - `EmbeddingError (401)`: the embedding provider's key
  - `NetworkError`, `TimeoutError`: the provider cannot be reached
  - `EmbeddingError (400)`: the provider refuses the text. Often another chunk size helps; then send the document again
  - `the index needs …, which cannot be used` or `it is not known which embedding model …`: see [below](#other-embedding-model)
  - `the text of this version is not stored`: a server of an earlier version stopped while it wrote the document. Send it again
- **`"indexed": true` with `"chunkCount": 0`**: its text has nothing to index.
- **`"indexed": true`**: check who asks. The caller must be allowed to query its `collection`, and be in its `readableBy` if
  that names anyone. Otherwise the question does not match it well: raise `topK`, or lower the similarity threshold.

If all documents of runs and of uploads with `indexLater` wait and no server logs a failure, check `SERVER_ROLE`: one server at least must be a
[`worker` or `all`](/production-deployment#server-roles).

How many documents wait: `ragbox_documents_waiting` in the [metrics](/api/health#metrics).

### The configured embedding model is not used {#other-embedding-model}

The log says `The index was built with …, not with the configured …`. The server keeps to the model the index was built with,
because vectors of different models cannot be compared. `GET /api/v1/visibility/config` shows both, and what to do.

- **You did not want to change the model:** configure the one the message names, and restart.
- **It says `STILL SENT to …`:** the old provider still gets every question and new document. See
  [how to stop that](guide/configuration.md#stop-old-provider).
- **You want the new model:** rebuild the index, see [Changing the embedding model](guide/configuration.md#changing-embedding-model).
- **It also says `Searches use keywords only`:** the index's model cannot be called, and the message says why. Usually its
  key was removed: set it again, and restart. If its address was not recorded or its use was stopped, configure that provider
  again. Waiting documents are then indexed by themselves.
- **`an unknown embedding model`:** after an [upgrade](production-deployment.md#index-record), no vector is as long as
  the configured model's. Configure the model the documents were indexed with, or correct `EMBEDDING_DIMENSIONS`, and restart.

### A rebuild does not finish {#rebuild-stuck}

Look at the index with the state `building` on the page Search Index of the admin UI, or in [`GET /api/v1/index`](/api/rebuild#list):

- **`paused` is `true`:** resume it.
- **`failures` name documents with `(400)`, `(413)` or `(422)`:** the new provider refuses them. The server does not switch by itself without them. Change or delete
  these documents, cancel and start again with a smaller chunk size, or [switch anyway](/api/rebuild#activate).
- **Other failures**, such as `EmbeddingError (401)`: the provider's key, its limits, or an outage. The rebuild goes on by itself afterwards. Searches and writes are not affected.
- **`done` does not grow and there are no failures:** documents that wait in the active index for more than 30 seconds go first (`ragbox_documents_waiting`). Also check `warnings`:
  a server without the new provider's key leaves the work to the others.

### Queries are slow

**Symptoms:**
- Query latency > 5 seconds
- Timeouts on search requests

**Solutions:**

1. Check index status:
   ```sql
   SELECT indexname, indexdef FROM pg_indexes
   WHERE tablename = 'rag_embeddings';
   ```

   One of them should be a `USING hnsw` index. If not, see
   [Vector Index](production-deployment.md#vector-index).

2. Analyze table:
   ```sql
   ANALYZE rag_embeddings;
   ```

3. Look at where the time goes: `/api/v1/query` responses include per-stage timings, and the
   [analytics](guide/analytics.md) endpoints aggregate them. Most of the time is usually the
   LLM call; reranking (`RAG_RERANKING_STRATEGY`) and query rewriting (`RAG_QUERY_TRANSFORM`)
   add further LLM or Cohere calls.

4. Reduce `topK`

## Document Ingestion Issues

### Documents fail to ingest

**Check the response:**
```bash
curl -X POST http://localhost:8080/api/v1/documents \
  -H "Content-Type: application/json" \
  -d '{"content": "test", "filename": "test.txt"}' \
  -w "\n%{http_code}"
```

`POST /api/v1/documents` assigns a new id to every document; use
`PUT /api/v1/documents/{id}` to choose the id (and update in place).

**Common errors:**

1. **Request too large (413):**
   - Increase `MAX_BODY_SIZE_MB`
   - Split large documents
   - `400` with `Document text too large`: the text is over `MAX_DOCUMENT_TEXT_MB`

2. **Rate limited (429):**
   - Wait and retry (the response has a `Retry-After` header)
   - Increase `RATE_LIMIT_MAX_REQUESTS`

3. **Forbidden (403):** the caller is not an administrator, or an access token lacks the
   `documents:write` scope or may not use that collection.

4. **Ingestion policy (400)** for `POST /api/v1/ingest/directory` or `/ingest/url`: the path
   is not under `INGEST_ALLOWED_ROOTS` (by default the configured directory sources; with none,
   directory ingestion is disabled), or the URL's host is not in `INGEST_URL_ALLOWED_HOSTS` or
   resolves to a private address (`INGEST_URL_ALLOW_PRIVATE_NETWORKS`).

5. **Accepted (202), `"indexed": false`:** this is no error. The document is stored, but the embedding provider or the
   database failed. The server tries again: see [My document is not found](#my-document-is-not-found).

### A run says that documents failed

Open the *Ingestion* page: the run in the history, and the last run of the source, say which documents failed and why. The API has the same in
[`failures`](api/ingestion.md#failures). It names the first 10 documents of a run, and the server log the first 100.

Runs of versions that did not record this yet have only the number. Run the source again to see the reasons.

### Documents gone from a source are still found

The run may have held back the removals because the source listed nothing, or far fewer documents than
before. The result has `removalsHeldBack` and `removalsHeldBackReason`, and the log a warning. If the
source is wrong (a volume that is not mounted, a wrong S3 prefix), fix it and run it again. If the
documents are really gone, approve the removal (for `POST /api/v1/ingest/directory` with `maxRemovals` in the request): see
[Limit on removals](guide/configuration.md#removal-limit).

If `removalsHeldBack` is `0` but there is a reason, the run could not tell what is gone, and an approval does not help.
Raise `max-pages` of the source, or see [`failures`](api/ingestion.md#failures) and the log for what could not be read. A page that answers `404` or `410` does not cause this.

### Duplicate documents

**Symptoms:**
- Same document appears multiple times
- Document count higher than expected

`POST /api/v1/documents` always creates a new document. Re-ingesting the same content with it
creates duplicates.

**Solutions:**

1. Use stable document IDs with `PUT` (unchanged content is detected by hash and skipped):
   ```bash
   curl -X PUT http://localhost:8080/api/v1/documents/my-doc-id \
     -H "Content-Type: application/json" \
     -d '{"content": "updated content"}'
   ```

2. For external systems, use the [sync API](api/sync.md), which also removes documents that
   no longer exist at the source.

## Authentication Issues

### JWT token expired

**Symptoms:**
- 401 Unauthorized after token was working
- Error: "Token expired"

**Solutions:**

1. Re-authenticate:
   ```bash
   curl -X POST http://localhost:8080/api/v1/auth/login \
     -H "Content-Type: application/json" \
     -d '{"username": "admin", "password": "your-password"}'
   ```

2. Increase token expiration:
   - Set `JWT_EXPIRATION` (seconds)
   - Default is 86400 (24 hours)

### Multi-instance JWT failures

**Symptoms:**
- Token works on one instance but not another
- Intermittent 401 errors behind load balancer

**Solutions:**

1. Ensure `JWT_SECRET` (and `JWT_ISSUER` / `JWT_AUDIENCE`, if set) is identical across all instances

### 401 with a valid-looking credential

- A request carrying an invalid credential is rejected even if another credential on it would
  be valid; send only one.
- JWTs are only accepted in `AUTH_MODE=basic`.
- `?api_key=` is not accepted; use `X-API-Key` or `Authorization: Bearer`. `?access_token=` only
  works on the WebSocket endpoint `/ws`.
- A JWT stops working when its user is deleted, or their password is changed or reset.

### 403 Forbidden

- Administrative endpoints need an administrator (admin user, `API_KEY`, admin-scoped token,
  or a member of `OAUTH_ADMIN_GROUPS`).
- An access token without the `admin` scope may only use documents, sync, query/search, chat,
  `/api/v1/auth/me` and `/ws`, and only with the matching scope. See
  [Access Tokens](guide/access-tokens.md).
- A warning at startup about access tokens with "both the admin scope and a collection list" names
  tokens whose list does not really limit them. See
  [Collection restrictions](guide/access-tokens.md#collection-restrictions).

### Login throttled (429)

Failed `POST /api/v1/auth/login` attempts are limited per client IP and per username
(`RATE_LIMIT_LOGIN_MAX_ATTEMPTS`, default 10 per `RATE_LIMIT_LOGIN_WINDOW_SECONDS`, default
300), even when `RATE_LIMIT_ENABLED=false`. Behind a reverse proxy, set
`RATE_LIMIT_TRUSTED_PROXIES` so clients are told apart by `X-Forwarded-For` rather than all
sharing the proxy's address. Each server counts for itself, so with several servers a login can be throttled on one
and work on another.

## Memory Issues

### OutOfMemoryError

**Symptoms:**
- Container killed (OOMKilled)
- `java.lang.OutOfMemoryError`

**Solutions:**

1. Increase container memory:
   ```yaml
   resources:
     limits:
       memory: "4Gi"
   ```

2. Adjust the JVM heap. The image sets `JAVA_OPTS="-XX:MaxRAMPercentage=75"` (heap relative
   to the container limit); override it, e.g.:
   ```bash
   JAVA_OPTS="-XX:MaxRAMPercentage=60"
   ```

3. Monitor memory usage (with `METRICS_ENABLED=true`; `/metrics` needs an admin credential
   unless `METRICS_REQUIRE_AUTH=false`):
   ```bash
   curl -H "Authorization: Bearer $API_KEY" http://localhost:8080/metrics | grep jvm_memory
   ```

### High GC pressure

**Symptoms:**
- Slow response times
- High CPU usage
- `ragbox_jvm_gc_collection_seconds_total` increasing rapidly

**Solutions:**

1. Increase heap size
2. Review chunk size settings (smaller chunks = more objects)
3. Consider G1GC tuning:
   ```bash
   JAVA_OPTS="-XX:+UseG1GC -XX:MaxGCPauseMillis=200"
   ```

## Network Issues

### Connection timeouts

**Symptoms:**
- Requests timeout
- "Connection timed out" errors

**Solutions:**

1. Check network connectivity:
   ```bash
   # From API container to database
   curl -sv telnet://postgres:5432 --max-time 3

   # To embedding provider
   curl -v https://api.openai.com
   ```

2. Check firewall rules / security groups

3. The database connection timeout is 30 seconds (HikariCP); `SHUTDOWN_TIMEOUT_SECONDS` only
   affects graceful shutdown.

### CORS errors

**Symptoms:**
- Browser console shows CORS errors
- Preflight requests fail

By default ragbox sends no CORS headers: only pages served from its own origin (such as the
admin UI at `/admin`) can read API responses.

**Solutions:**

1. Configure allowed origins:
   ```bash
   ALLOWED_ORIGINS="https://app.example.com,https://admin.example.com"
   ```

2. For admin UI development, use the Vite dev server (`cd admin-ui && npm run dev`): it proxies
   `/api`, `/health` and `/ws` to `localhost:8080`, so no CORS is needed. To call the API from
   another local origin, allow it explicitly (`ALLOWED_ORIGINS="http://localhost:5173"`), or
   allow all origins in development only:
   ```bash
   ALLOWED_ORIGINS="*"
   ```

## Logging

### Enable debug logging

```bash
LOG_LEVEL=DEBUG docker compose up
```

### JSON logging for production

```bash
LOG_FORMAT=json
```

### View specific log categories

```bash
# Filter for errors
docker compose logs api 2>&1 | grep -i error

# Filter for database
docker compose logs api 2>&1 | grep -i "database\|postgres\|jdbc"

# Filter for embeddings
docker compose logs api 2>&1 | grep -i "embed\|openai\|vector"
```

## Getting Help

If you're still having issues:

1. Check the [GitHub Issues](https://github.com/llm4s/rag_in_a_box/issues)
2. Review the [API documentation](api/index.md)
3. Open a new issue with:
   - RAG in a Box version
   - Environment (Docker, Kubernetes, etc.)
   - Relevant logs
   - Steps to reproduce
