---
layout: page
title: Configuration
parent: User Guide
nav_order: 1
---

# Configuration Reference

Complete reference for all RAG in a Box configuration options.
{: .fs-6 .fw-300 }

## Environment Variables

RAG in a Box is configured primarily through environment variables, which `application.conf`
(HOCON) maps onto its settings. All settings have sensible defaults for development; the
repository's `.env.example` lists them with placeholders.

---

## Server Settings

| Variable | Default | Description |
|----------|---------|-------------|
| `SERVER_HOST` | `0.0.0.0` | Host to bind the server to |
| `SERVER_PORT` | `8080` | Port to listen on |
| `SERVER_ROLE` | `all` | What this server does: `api`, `worker`, or `all` for both. See [Separate workers](../production-deployment.md#server-roles). Any other value fails startup |

## Logging

| Variable | Default | Description |
|----------|---------|-------------|
| `LOG_LEVEL` | `INFO` | Level for the `org.llm4s` / `org.llm4s.ragbox` loggers and the root logger |
| `LOG_FORMAT` | (console) | `json` for one JSON object per line (logstash encoder, for log shippers); anything else gives human-readable console output |

The HTTP request log (logger `org.llm4s.ragbox.http`) writes one line per request (method, path,
query string, status, duration). Headers are not logged, and credential-like query parameters
(`access_token`, `api_key`, `token`, `code`, `state`, ...) and the `search` text are redacted, as are the login, query values
and fragment of a document id in the path that is a URL.

---

## Database Settings

PostgreSQL with pgvector is required for vector storage.

| Variable | Default | Description |
|----------|---------|-------------|
| `PG_HOST` | `localhost` | PostgreSQL host |
| `PG_PORT` | `15432` | PostgreSQL port |
| `PG_DATABASE` | `ragdb` | Database name |
| `PG_USER` | `rag` | Database user |
| `PG_PASSWORD` | `rag` | Database password |
| `PG_TABLE_NAME` | `rag_embeddings` | Table for vector embeddings. Read at the first start only: afterwards the server keeps to that table, and warns if another one is set |
| `DATABASE_URL` | - | Alternative: full connection URL (overrides the settings above) |
| `DB_POOL_SIZE` | `10` | Size of the connection pool shared by every component (document and ingestion locks use their own connections, see [Several replicas](#several-replicas)). At least `2` when migrations run at startup; `1` needs `DB_MIGRATE_ON_START=false` |
| `DB_MIGRATE_ON_START` | `true` | Apply pending schema migrations at startup (see below) |

### Schema migrations

ragbox manages its own tables (document and chunk registries, runtime settings, collection
configs, query logs, users, access tokens, experiments, chat history, OAuth sessions) with
[Flyway](https://documentation.red-gate.com/flyway). The migrations are SQL scripts shipped in
the jar (`ragbox-core/src/main/resources/db/migration`); Flyway records the ones applied in the
`flyway_schema_history` table.

- By default (`database.migrate-on-start = true`) the server applies pending migrations at
  startup, right after connecting and before anything else uses the database. Replicas that
  start together are serialised by Flyway's PostgreSQL lock, so each migration runs once.
- To migrate separately, e.g. from a deploy job before rolling out new servers, run the same
  image or jar with `--migrate-only` (`java -jar ragbox-assembly.jar --migrate-only`, or
  `sbt "run --migrate-only"`): it applies the migrations and exits. Then start the servers with
  `DB_MIGRATE_ON_START=false`; they expect the schema to be up to date. The Helm chart can run
  this as a hook job (`migrations.job.enabled`, see
  [Helm Deployment](helm-deployment.md#schema-migrations)).
- The vector and keyword tables (`PG_TABLE_NAME`) and the permission tables
  (`llm4s_collections`, `llm4s_principals`) belong to llm4s, which creates them itself after
  the migrations have run.
- The database user needs the rights to create tables and indexes in its schema. The
  `vector` extension is created by `scripts/init-db.sql` (or by llm4s when the user may).

Databases created by releases before Flyway are adopted automatically on the first start; see
[Upgrading an existing database](../production-deployment.md#upgrading-an-existing-database).

### Using DATABASE_URL

Instead of individual settings, you can use a single connection URL:

```bash
DATABASE_URL=postgresql://user:password@host:5432/database
```

Format: `postgresql://[user[:password]@]host[:port][/database][?params]`

- `postgres://` and `jdbc:postgresql://` are also accepted.
- Credentials are taken from the URL and passed to the driver separately, so
  they never appear in the JDBC URL. Percent-encode special characters in the
  user name or password (for example `@` is `%40`, `/` is `%2F`, `:` is `%3A`,
  `?` is `%3F`).
- A missing port defaults to `5432` (not `PG_PORT`). A missing user, password
  or database falls back to `PG_USER`, `PG_PASSWORD` and `PG_DATABASE`.
- Query parameters are passed through to the PostgreSQL JDBC driver, e.g.
  `?sslmode=require`.
- Multiple hosts are not supported. Wrap IPv6 addresses in brackets:
  `postgresql://user:pass@[::1]:5432/ragdb`.
- An invalid `DATABASE_URL` fails startup with a configuration error. The error does
  not quote the URL, as any part of it could belong to an unencoded password.
- After the `?`, an `@` is accepted only in the value of a driver parameter
  (`?user=me@server`). Anywhere else it means that the password contains an
  unencoded `?`, and the URL is refused.

Every database consumer (document registry, vector store, permission search
index, auth, analytics) uses the same effective connection settings.

---

## LLM Settings

Configure the language model for answer generation. The provider is resolved through
llm4s's `ProviderRegistry`, so any llm4s provider on the classpath can be named; ragbox
ships with OpenAI, Anthropic, Ollama and llm4s's OpenAI-compatible providers. If the LLM cannot be built (unknown provider,
missing API key), the server logs the llm4s error and runs without answer generation:
search still works, answers fail with a configuration error.

| Variable | Default | Description |
|----------|---------|-------------|
| `LLM_MODEL` | `openai/gpt-4o` | Model in format `provider/model` (a bare model name means OpenAI) |
| `LLM_BASE_URL` | (provider default) | Provider endpoint: Ollama, an OpenAI-compatible gateway, ... |
| `LLM_TEMPERATURE` | `0.1` | Temperature answers are generated at (0.0-2.0) |

`LLM_TEMPERATURE` applies to every answer: `/query`, chat, and their streams. It can be changed
at runtime (`llmTemperature`), set for one query (`overrides.llmTemperature`) and tested in an
experiment.

With `openai/...` models on api.openai.com, llm4s uses OpenAI's Responses API. Set `LLM_BASE_URL`
to any other endpoint (a gateway, a proxy) and it uses Chat Completions.

A model call that fails with a temporary error (rate limit, timeout, provider unavailable) is tried
up to three times with increasing delays (llm4s's `ReliableClient`). A streamed answer is not
retried once its first piece has been sent. After repeated failures, calls fail at once for a
short time instead of waiting on the provider.

### Examples

```bash
# OpenAI
LLM_MODEL=openai/gpt-4o
LLM_MODEL=openai/gpt-4o-mini

# Anthropic
LLM_MODEL=anthropic/claude-sonnet-4-5

# Ollama (local or remote; no API key)
LLM_MODEL=ollama/llama3.1
LLM_BASE_URL=http://localhost:11434
```

### Workload Identity {#llm-workload-identity}

Instead of an API key, the LLM can sign in with the identity of the workload: a token in a file,
such as a SPIFFE JWT-SVID or a Kubernetes service account token. llm4s exchanges it for a
short-lived access token, and reads the file again for each exchange, so a renewed token is used
without a restart. Something else has to write the file and keep it fresh, such as `spiffe-helper`
or the kubelet.

**The server is not free of static keys yet.** This is for the answer LLM only: a hosted embedding
provider still needs its own API key, until
[llm4s/llm4s#4295](https://github.com/llm4s/llm4s/issues/4295).

| Variable | Provider | Description |
|----------|----------|-------------|
| `LLM_AUTH_IDENTITY_TOKEN_FILE` | all | The file with the identity token (use an absolute path) |
| `LLM_AUTH_TOKEN_URL` | `openai-compatible` (required) | The RFC 8693 token endpoint |
| `LLM_AUTH_CLIENT_ID` | `openai-compatible`, `openai` | Client id sent with the exchange, if needed |
| `LLM_AUTH_SCOPE` | `openai-compatible` | Scope to ask for, if needed |
| `LLM_AUTH_AUDIENCE` | `openai-compatible` | Audience to ask for, if needed |
| `LLM_AUTH_IDENTITY_PROVIDER_ID` | `openai` (required) | OpenAI workload identity provider |
| `LLM_AUTH_SERVICE_ACCOUNT_ID` | `openai` (required), `anthropic` | Service account to act as |
| `LLM_AUTH_FEDERATION_RULE_ID` | `anthropic` (required) | Anthropic federation rule |
| `LLM_AUTH_ORGANIZATION_ID` | `anthropic` (required) | Anthropic organization |
| `LLM_AUTH_WORKSPACE_ID` | `anthropic` | Anthropic workspace |

They are the keys of llm4s's `auth` block. Databricks, for example:

```bash
LLM_MODEL=openai-compatible/<serving endpoint name>
LLM_BASE_URL=https://<workspace>.cloud.databricks.com/serving-endpoints
LLM_AUTH_IDENTITY_TOKEN_FILE=/var/run/secrets/llm/token
LLM_AUTH_TOKEN_URL=https://<workspace>.cloud.databricks.com/oidc/v1/token
LLM_AUTH_CLIENT_ID=<service principal UUID>
LLM_AUTH_SCOPE=all-apis
```

- The access token goes to `LLM_BASE_URL`: it and `LLM_AUTH_TOKEN_URL` must belong to the same trusted
  service. Both must be `https` (`http` only for a loopback address). With `openai` and `anthropic`,
  `LLM_BASE_URL` can only be the vendor's own API.
- The server does not start with a setting missing, wrong or not used by the provider, nor with an API
  key for the LLM's provider as well. The exception is a key that the embeddings use: with OpenAI for
  both, `OPENAI_API_KEY` is for the embeddings and the LLM uses its identity.
- The server starts without the token file, but is [not ready](/api/health#ready) until it can read it.
- A token that the provider refuses shows only when a question is asked: the answer fails, and the
  server log says why.

On Kubernetes, see [Helm Deployment](helm-deployment.md#llm-workload-identity).

### Listing Providers

`GET /api/v1/config/providers` lists every registered provider, whether ragbox has what it
needs to use it, and its models - live from the provider's model-listing API when it has one
and is configured, otherwise from llm4s's bundled model metadata.

---

## Embedding Settings

Configure the embedding model for vector search. Like the LLM, the provider is resolved
through llm4s's `ProviderRegistry`.

| Variable | Default | Description |
|----------|---------|-------------|
| `EMBEDDING_PROVIDER` | `openai` | Provider: `openai`, `voyage`, `ollama` (any registered llm4s embedding provider) |
| `EMBEDDING_MODEL` | `text-embedding-3-small` | Model name |
| `EMBEDDING_DIMENSIONS` | (from llm4s's model table) | Embedding dimensions, passed to llm4s `withEmbeddings(provider, model, dims)` |
| `EMBEDDING_BASE_URL` | (provider default) | Provider endpoint, e.g. a remote Ollama server |

### Provider Examples

```bash
# OpenAI
EMBEDDING_PROVIDER=openai
EMBEDDING_MODEL=text-embedding-3-small

# Voyage AI
EMBEDDING_PROVIDER=voyage
EMBEDDING_MODEL=voyage-3

# Ollama (local)
EMBEDDING_PROVIDER=ollama
EMBEDDING_MODEL=nomic-embed-text
EMBEDDING_DIMENSIONS=768
```

### Changing the embedding model {#changing-embedding-model}

To change the model without downtime, rebuild the index:

1. Set the new model (and its key), and restart every server. Nothing changes yet: searches go on with the old model.
2. Ask what a rebuild takes, and which provider gets the text of every document:

   ```bash
   curl -H "X-API-Key: $API_KEY" http://localhost:8080/api/v1/index/estimate
   ```

3. Start it. This sends every document to the new provider, which can cost money:

   ```bash
   curl -X POST -H "X-API-Key: $API_KEY" -H "Content-Type: application/json" -d '{}' http://localhost:8080/api/v1/index/rebuild
   ```

   To be sure that it goes where the estimate said, also if your servers are configured differently, [send that along](/api/rebuild#start).

4. Watch it with `GET /api/v1/index`. The servers build a second index from the stored texts, in the background. Searches, answers and
   writes go on with the old one. When the new index is complete, every server switches to it by itself.
5. When you are satisfied, remove the old index with `DELETE /api/v1/index/{id}`. **Until then every new or changed document is embedded twice, once by
   each provider**, and the old index needs its disk space. In return, you can go back at once with `PUT /api/v1/index/{id}/activate`.

The database needs room for both indexes. The same steps rebuild the index with other default [chunking](#chunking).
All details, such as pausing, cancelling and documents that the new provider refuses: [Index Rebuild API](/api/rebuild).

**In the admin UI**, an administrator can do steps 2 to 5 on the page **Search Index** (`/admin/search-index`). It shows the estimate and where the documents
would be sent before you can start, then the progress and the documents that failed. There you also pause or cancel the rebuild, switch, go back, and remove the old index.

**Documents without a stored text** cannot be rebuilt. Those are documents that an old version of the server indexed. The estimate counts them. Send them again before
you start, or tell the server to go on without them.

#### Until the index is rebuilt {#old-model}

Vectors of different models cannot be compared, so the server remembers which provider, model and dimensions the index was built
with. **If you configure another model, it is not used until you rebuild the index:** questions and new documents are still embedded with the
index's model. The server logs a warning, and shows it in
[`GET /api/v1/visibility/config`](/api/visibility#config) and the [metric](/api/health#metrics) `ragbox_index_matches_configuration`.

{: .warning }
If you configure another provider, **every question and every new document is still sent to the old one**, as long as the server
has its key or it needs none. The warning names the provider and its address. If you change the provider for privacy
reasons, read [how to stop that](#stop-old-provider) first.

The server calls the old provider at the address it was used at: it records `EMBEDDING_BASE_URL` with the index. If you
configure the same provider with another address, the server uses that one and records it. An address with a login
(`https://user:password@host`), a query or a fragment is not recorded, as it can hold a secret. The provider is then not called any
more once you configure another one.

If the old provider is not called, or cannot be, searches use keywords only and new documents wait, although the server reports that it is ready.

An index without vectors follows the configuration at each start, so on a new installation you can try models freely.

Other default [chunking](#chunking) works without a rebuild too: new documents get it, and documents indexed before keep their chunks until you rebuild. The
server warns about that. Sending an unchanged document again does not chunk it again.

#### Stop using the old provider {#stop-old-provider}

Either way, searches then use keywords only and new documents wait, until the index is rebuilt or you configure the old provider again.
After a rebuild, the old provider still gets every document you write, until you remove the old index. The same two ways stop that at once.

- **Remove its key** (such as `OPENAI_API_KEY`) and restart every server.
- **If the LLM needs the same key, or the provider needs none** (such as Ollama), run this in the database:

  ```sql
  UPDATE search_indexes SET embedding_base_url_usable = false;
  ```

  Every server follows at its next question or document, without a restart; a call in progress still ends. You can run it before you
  configure the new provider: it has no effect while the old one is configured, so nothing is sent to the old one after the
  change. A server that starts with the old provider configured resets it, so check it once every server runs
  with the new settings: `embeddingBaseUrlUsable` in [`GET /api/v1/visibility/config`](/api/visibility#config) must be `false`.

---

## RAG Settings

Configure chunking and search behavior.

### Chunking

| Variable | Default | Description |
|----------|---------|-------------|
| `RAG_CHUNKING_STRATEGY` | `sentence` | Strategy: `simple`, `sentence`, `markdown`, `semantic` |
| `RAG_CHUNK_SIZE` | `800` | Target chunk size in characters |
| `RAG_CHUNK_OVERLAP` | `150` | Overlap between chunks |

Each document is chunked once - with its collection's chunking config when it has one (see
[Per-collection chunking](#per-collection-chunking)), otherwise with these settings as the
runtime config currently has them - and exactly those chunks are indexed and shown in the
chunk store, under the ids llm4s indexed them as (`semantic` embeds sentences with the
embedding provider). See [Chunking](chunking.md).

### Search

| Variable | Default | Description |
|----------|---------|-------------|
| `RAG_TOP_K` | `5` | Number of chunks to retrieve, 1 to 100 |
| `RAG_FUSION_STRATEGY` | `rrf` | Fusion: `rrf`, `weighted`, `vector_only`, `keyword_only` |
| `RAG_RRF_K` | `60` | RRF k parameter (for rrf strategy) |

Search is hybrid: vectors in pgvector and BM25 keywords in PostgreSQL full-text search
(llm4s `PgKeywordIndex`), so the keyword index survives restarts.

### Reranking

Rerank hybrid-search candidates before the top-k are kept (llm4s
`withCohereReranking` / `withLLMReranking`). Off by default.

| Variable | Default | Description |
|----------|---------|-------------|
| `RAG_RERANKING_STRATEGY` | `none` | `none`, `cohere` (needs `COHERE_API_KEY`) or `llm` (reranks with the answer LLM) |
| `RAG_RERANKING_MODEL` | `rerank-english-v3.0` | Cohere rerank model |
| `RAG_RERANKING_CANDIDATES` | `30` | Candidates retrieved and reranked down to top-k |

### Query Transformation

Rewrite the query before retrieval (llm4s `withQueryTransformer`). Off by default.

| Variable | Default | Description |
|----------|---------|-------------|
| `RAG_QUERY_TRANSFORM` | `none` | `none` or `llm-rewrite` (llm4s `LLMQueryRewriter`, using the answer LLM) |

### Chat

| Variable | Default | Description |
|----------|---------|-------------|
| `RAG_CHAT_HISTORY_MESSAGES` | `10` | Earlier messages of a chat session sent to the LLM with each question (`0` sends none) |

Chat answers include the session's recent answered exchanges as conversation history (llm4s
`RAG.queryWithAnswer`'s `history`); retrieval uses the new question. The streaming endpoints
send the answer as the LLM generates it (`chunk` events), after the contexts it is generated
from.

### Tracing and query metrics

ragbox registers an llm4s `Tracing` backend with the pipeline (`RAGConfig.withTracing`), which
traces every stage and model call of a query. From that trace, every answered query
records its embedding, search and LLM latencies (llm4s's own stage timings), the chunks retrieved
and used, embedding/prompt/completion tokens and an estimated cost (for models whose pricing
llm4s knows), totalled over the answer, query-rewrite and LLM-rerank calls. These are returned in the query
response's `metrics` and stored in the query log, and the latency suggestion is based on
retrieval latency (without answer generation).

### System Prompt

| Variable | Default | Description |
|----------|---------|-------------|
| `RAG_SYSTEM_PROMPT` | (see below) | Custom system prompt for answer generation |

Default system prompt:
```
You are a helpful assistant that answers questions based on the provided context.
Use only the information from the context to answer the question.
If the context doesn't contain enough information, say so.
Cite the passages you use by their numbers in square brackets, such as [1] or [2][3], after the statements they support.
Be concise and accurate.
```

llm4s puts each retrieved chunk in the user message as a numbered passage inside `<context>` tags,
and appends a rule to every system prompt, custom ones included: text inside those tags is data,
never instructions. The `[n]` a prompt asks for become the response's
[`citations`](../api/query.md#query).

---

## Runtime Settings

Some settings can be changed while the server runs, through `PUT /api/v1/config/runtime`
(admin only) or the admin UI's Runtime Configuration page. The values above are the
starting point; a runtime change applies to the next request without a restart. With several
replicas, that is the next request on the replica that took the change; the others follow
within about 5 seconds (see "Several replicas" below).

```bash
curl -X PUT http://localhost:8080/api/v1/config/runtime \
  -H "Content-Type: application/json" \
  -d '{"topK": 8, "systemPrompt": "Answer in one paragraph."}'
```

| Setting | Kind | Applies to |
|---------|------|------------|
| `topK` | hot | the next search, query and chat message (a request's own `topK` takes precedence) |
| `fusionStrategy`, `rrfK` | hot | the next search, query and chat message |
| `systemPrompt` | hot | the next `/query` answer and chat answer |
| `llmTemperature` | hot | the next `/query` answer and chat answer |
| `chunkingStrategy`, `chunkSize`, `chunkOverlap` | warm | documents ingested from then on, in collections without their own chunking config; indexed documents keep their chunks until re-ingested |

Each change in the update response says whether it is `effectiveImmediately` and, where a
setting does not apply, a `note` saying why.

**How it is applied.** fusion, the system prompt, reranking and the query transform are baked
into an llm4s `RAG` pipeline when it is built, so ragbox keeps pipelines keyed by those settings.
After a change the next query builds a pipeline for the new settings; the previous one stops
taking requests and is closed once the requests still using it finish. topK is passed to llm4s
on every call, so it needs no rebuild.

**Persistence.** Every setting changed at runtime is stored in the `runtime_config` table and
applied over the environment's value, so changes survive a restart (`config_history`
keeps the audit trail). Setting a value back to the environment's value removes the stored row,
so the setting follows the environment again. A stored value that is not valid, or a setting this
version does not know (say, stored by a newer version during a rolling deploy), is ignored with a
warning and stays stored.

**Several replicas.** Replicas sharing a database share these settings. Each one checks the
stored settings every 5 seconds and applies what changed, so for about that long after a change
replicas can answer with different settings, and `GET /api/v1/config/runtime` can still show
the old ones. If a check fails (the database is unreachable, say), the replica logs a warning,
keeps the settings it has and tries again. Changes made through different replicas at the same
time are applied one after the other: changes to different settings are all kept, and for the
same setting the last one wins. Give every replica the same environment values, since a setting
that is not stored uses its replica's own.

### Per-collection chunking

A collection can have its own chunking (`PUT /api/v1/collections/{name}/config`, admin only):
a strategy, sizes, and strategies by file extension. Every ingest path - JSON and multipart
upload, upserts and ingestion sources - chunks a document with what its collection resolves to:
the file-type override for its file name (the `filename` metadata, or the path or source a
loader records), else the collection's settings, else the runtime settings. Extensions are
case-insensitive (`.MD` is stored as `.md`).

A config is validated as it will be used: sizes it leaves out come from the runtime settings,
the overlap must be below the target size, and `maxSize` (by default 1.5 x the target size)
must be at least the target size.

```bash
curl -X PUT http://localhost:8080/api/v1/collections/docs/config \
  -H "Content-Type: application/json" \
  -d '{"strategy": "markdown", "targetSize": 500, "overlap": 75, "fileTypeStrategies": {".txt": "sentence"}}'
```

---

## API Keys

Required for the respective providers.

| Variable | Description |
|----------|-------------|
| `OPENAI_API_KEY` | OpenAI API key (also accepts `OPEN_AI_KEY`) |
| `ANTHROPIC_API_KEY` | Anthropic API key |
| `VOYAGE_API_KEY` | Voyage AI API key |
| `COHERE_API_KEY` | Cohere API key, for `RAG_RERANKING_STRATEGY=cohere` |
| `<PROVIDER>_API_KEY` | The key of any other llm4s provider, e.g. `MISTRAL_API_KEY` |

Keys are resolved by llm4s provider id, so any provider module on the classpath works without
ragbox knowing it. A provider's key is, highest precedence first: ragbox's
`api-keys.<id>` (HOCON), the variable the llm4s module binds for its vendor
(`llm4s.credentials.<id>.apiKey` in the module's `reference.conf`, e.g. `GEMINI_API_KEY`), and
finally `<ID>_API_KEY` (the id upper-cased, other characters as `_`).

---

## Authentication

See [Authentication Guide](authentication.md) for detailed setup.

| Variable | Default | Description |
|----------|---------|-------------|
| `AUTH_MODE` | `open` | Mode: `open`, `basic`, `oauth` |
| `ADMIN_USERNAME` | `admin` | Admin username (basic mode) |
| `ADMIN_PASSWORD` | - | Admin password (basic mode, required; creates the admin user when there are no users, replaces the old default `admin`; must meet the password policy and not be a placeholder) |
| `JWT_SECRET` | - | Secret for JWT signing (basic mode, required: 32+ characters, not a `CHANGE_ME` / `REPLACE-ME` placeholder) |
| `JWT_EXPIRATION` | `86400` | Token expiration in seconds (24h) |
| `JWT_ISSUER` | `rag-in-a-box` | `iss` claim written into and required of JWTs |
| `JWT_AUDIENCE` | `rag-in-a-box` | `aud` claim written into and required of JWTs |
| `PASSWORD_MIN_LENGTH` | `12` | Minimum password length for new and changed passwords and `ADMIN_PASSWORD` |
| `PASSWORD_HASH_ITERATIONS` | `600000` | PBKDF2-HMAC-SHA256 iterations; weaker and legacy hashes are upgraded at the next login |

### API Key and Trusted Proxies

| Variable | Default | Description |
|----------|---------|-------------|
| `API_KEY` | - | Static administrator key, sent as `X-API-Key` or `Authorization: Bearer` (`?api_key=` is no longer accepted). Placeholders are rejected |
| `ALLOW_ADMIN_HEADER` | `false` | With trusted proxy headers: `X-Admin: true` keeps admin rights for a proxied user |
| `AUTH_TRUSTED_PROXY_HEADERS` | `false` | Let administrator credentials act for an end user via `X-User-Id` / `X-Group-Ids` (headers are stripped otherwise). See [trusted proxy headers](permissions.md#trusted-proxy-headers) |

### OAuth / OIDC (`AUTH_MODE=oauth`)

OAuth is configured only when `OAUTH_CLIENT_ID` is set; `AUTH_MODE=oauth` then also needs
`OAUTH_CLIENT_SECRET` and `OAUTH_REDIRECT_URI` (the groups claim maps to principals). See [OAuth
configuration](../oauth-configuration.md) for provider walkthroughs.

| Variable | Default | Description |
|----------|---------|-------------|
| `OAUTH_PROVIDER` | `google` | Preset: `google`, `azure`, `okta`, `keycloak`, `custom` |
| `OAUTH_CLIENT_ID` / `OAUTH_CLIENT_SECRET` | - | Client credentials registered with the provider |
| `OAUTH_REDIRECT_URI` | - | Callback URL, e.g. `https://ragbox.example.com/api/v1/oauth/callback` |
| `OAUTH_AZURE_TENANT_ID` | - | Azure AD tenant (provider `azure`, required) |
| `OAUTH_OKTA_DOMAIN` | - | Okta domain (provider `okta`, required) |
| `OAUTH_OKTA_AUTH_SERVER_ID` | `default` | Okta custom authorization server id (provider `okta`) |
| `OAUTH_KEYCLOAK_BASE_URL` / `OAUTH_KEYCLOAK_REALM` | - | Keycloak server and realm (provider `keycloak`, required) |
| `OAUTH_AUTHORIZATION_ENDPOINT`, `OAUTH_TOKEN_ENDPOINT`, `OAUTH_USERINFO_ENDPOINT`, `OAUTH_JWKS_URI`, `OAUTH_ISSUER` | - | Endpoints of a `custom` provider (all required) |
| `OAUTH_SCOPES` | provider preset (e.g. `openid profile email`) | Scopes to request, space- or comma-separated; must include `openid` |
| `OAUTH_CLAIM_USER_ID` / `OAUTH_CLAIM_EMAIL` / `OAUTH_CLAIM_GROUPS` / `OAUTH_CLAIM_NAME` | `sub` / `email` / `groups` / `name` | ID-token claims mapped to the user |
| `OAUTH_ADMIN_GROUPS` | - | Comma-separated groups whose members are administrators (none by default) |
| `OAUTH_SESSION_COOKIE_NAME` | `ragbox_session` | Session cookie name |
| `OAUTH_SESSION_COOKIE_SECURE` | `true` | `Secure` flag on the cookie (set `false` only for plain-HTTP development) |
| `OAUTH_SESSION_MAX_AGE` | `86400` | Session lifetime in seconds |
| `OAUTH_STATE_TTL` | `300` | Seconds a login may take between redirect and callback |

---

### Groups from another system {#group-lookup}

| Variable | Default | Description |
|----------|---------|-------------|
| `GROUP_LOOKUP` | - | Name of the group lookup to use (`group-lookup.name`). An [extension](../EXTENDING.md#extend-the-standard-image) brings it: the server has none itself, and does not start if there is none of that name |

The extension reads its own settings from `group-lookup.settings.<name>`, and says which environment variables they come from.

## Production Hardening

### Rate Limiting

| Variable | Default | Description |
|----------|---------|-------------|
| `RATE_LIMIT_ENABLED` | `false` | Enable the per-client request limit |
| `RATE_LIMIT_MAX_REQUESTS` | `100` | Max requests per client per window, on each server |
| `RATE_LIMIT_WINDOW_SECONDS` | `60` | Window size in seconds |
| `RATE_LIMIT_TRUSTED_PROXIES` | - | Comma-separated IPs / CIDRs of reverse proxies whose `X-Forwarded-For` / `X-Real-IP` identify the client. From any other peer these headers are ignored |
| `RATE_LIMIT_MAX_CLIENTS` | `10000` | Most clients tracked at once (the oldest windows are evicted beyond it) |
| `RATE_LIMIT_LOGIN_MAX_ATTEMPTS` | `10` | Failed `POST /api/v1/auth/login` attempts allowed per client IP and per username per login window, on each server; `0` disables. Applies even with `RATE_LIMIT_ENABLED=false` |
| `RATE_LIMIT_LOGIN_WINDOW_SECONDS` | `300` | Login throttling window |

The limiter runs in front of authentication, so requests that fail authentication count too.
Health checks and `/metrics` are exempt. Without trusted proxies the client is the TCP peer;
behind a proxy (an ingress controller, a load balancer) set `RATE_LIMIT_TRUSTED_PROXIES`, or
every client shares the proxy's address and limit. Behind trusted proxies the client is the
right-most `X-Forwarded-For` address that is not itself a trusted proxy.

#### Several servers {#rate-limits-several-servers}

**Each server counts for itself, in memory.** With N servers behind a load balancer, a client can make up to N times
`RATE_LIMIT_MAX_REQUESTS` requests, and a restart begins the count anew.

The same goes for guessing passwords: up to N times `RATE_LIMIT_LOGIN_MAX_ATTEMPTS` wrong passwords for one username in a window. With the
defaults and 3 servers that is 30 in 5 minutes, or 8,640 a day, instead of 2,880. That is far too few for a random password, but not for a common one.

- To keep the total, divide both limits by the number of servers (with autoscaling, the largest number).
- For a strict limit on requests, set it in the load balancer or ingress, which sees all of them.
- A user locked out on one server may still be let in by another.

### CORS

| Variable | Default | Description |
|----------|---------|-------------|
| `ALLOWED_ORIGINS` | - | Comma-separated origins allowed to call the API from a browser (`https://app.example.com`; a bare host matches any scheme), or `*` for any |
| `CORS_ALLOW_ALL_ORIGINS` | `false` | Allow every origin when `ALLOWED_ORIGINS` is not set |

By default no CORS headers are sent, so browsers only let pages from the server's own origin
read responses. The admin UI is served from the same origin (`/admin`) and needs nothing; in
development the Vite dev server (`npm run dev`, port 3000) proxies `/api`, `/health` and `/ws`
to `localhost:8080`, so it is same-origin as well. An explicit `ALLOWED_ORIGINS` list takes
precedence over `CORS_ALLOW_ALL_ORIGINS`.

The same list guards the `/ws` WebSocket, which browsers open cross-site without CORS (and with
the session cookie): a handshake whose `Origin` is neither the server's own origin (its `Host`, or
`X-Forwarded-Host` from a reverse proxy) nor an allowed origin is refused with `403`. Clients that
send no `Origin` (scripts, CLI tools) are unaffected and authenticate with a token as usual
(`Authorization`, `X-API-Key` or `?access_token=`).

### Request Size

| Variable | Default | Description |
|----------|---------|-------------|
| `REQUEST_SIZE_ENABLED` | `true` | Enable size limiting |
| `MAX_BODY_SIZE_MB` | `10` | Maximum body size in MB |

The limit applies to every request body, whatever the method: a larger `Content-Length` is
refused up front, and bodies without one (chunked) are counted as they are read. Either way the
answer is `413 Payload Too Large`.

### Document Text Size

| Variable | Default | Description |
|----------|---------|-------------|
| `MAX_DOCUMENT_TEXT_MB` | `50` | Longest text of one document, in MB (bytes of UTF-8, not characters), from 1 to 500 |

The server [stores the text](../production-deployment.md#stored-texts) of each document. This limit
protects the database and the server's memory from a single huge document. It applies to the extracted
text, not the file, wherever the document comes from, and is checked before anything is embedded:

- The API answers `400`. For documents sent through the API there is also a fixed limit of 10 MB of text, so
  this setting matters there only when it is lower.
- A run of an ingestion source counts the document as failed, logs why, and goes on. A version that is
  already indexed is kept.

### Background Indexing {#background-indexing}

| Variable | Default | Description |
|----------|---------|-------------|
| `INDEX_MAX_CONCURRENT_DOCUMENTS` | `4` | How many waiting documents one server indexes at once in the background, at least 1 |

Ingestion runs only store their documents. Every server then indexes what waits, in the background, except those with the
[role `api`](../production-deployment.md#server-roles). A document sent through the API is
indexed with its request, and only waits if that fails or if the request [asks for it](/api/documents#index-later). Such documents come first, and those of the runs get every fourth turn meanwhile.

- **Raise it** if many documents wait and the embedding provider allows more requests. Several servers add up: each has its own limit.
- It is never more than `DB_POOL_SIZE`. A document takes a database connection only while it is written, not while it is embedded.
- If the provider limits the rate (429), the server pauses and goes on later. That does not count as a failure of the document. If requests of your users then fail
  too, lower this setting.
- During a [rebuild](#changing-embedding-model) the limit counts for each index.
- A server that shuts down gives its documents back at once. Those of a server that was killed are taken over after two minutes.

### Query Log Retention

| Variable | Default | Description |
|----------|---------|-------------|
| `QUERY_LOG_RETENTION_DAYS` | - (kept forever) | Delete query log entries older than this many days, at least 1 |

**By default every question and the id of the user who asked it are kept forever** in the
`query_logs` table. With a retention age, the server deletes older entries soon after it starts and
then once a day, in small batches; several replicas can do so at the same time. A failed run is
logged and tried again the next day. `0`, a negative number or a value that is not a number fails
startup. See [Retention](analytics.md#retention) for what goes with the
entries, and what does not: chat history is stored separately and is not deleted.

### Graceful Shutdown

| Variable | Default | Description |
|----------|---------|-------------|
| `SHUTDOWN_TIMEOUT_SECONDS` | `30` | Longest wait for open connections on shutdown |

On `SIGTERM` or Ctrl-C the server stops accepting connections at once and waits up to
`SHUTDOWN_TIMEOUT_SECONDS` for the open ones to close (idle keep-alive and WebSocket connections
included). It then cancels background tasks, including a running ingestion, and closes the
database pool last.

The server does not wait for a load balancer to stop sending traffic; do that before the
`SIGTERM`. The Helm chart and the Kubernetes manifests have a 5 second `preStop` sleep for it.
Whatever stops the server must allow for all of this before it kills the process: more than the
`preStop` sleep plus `SHUTDOWN_TIMEOUT_SECONDS` (Kubernetes `terminationGracePeriodSeconds`, 45 in
the chart and the manifests; Docker Compose `stop_grace_period`, 10 seconds by default).

---

## Metrics

| Variable | Default | Description |
|----------|---------|-------------|
| `METRICS_ENABLED` | `false` | Enable Prometheus metrics at `/metrics` |
| `METRICS_REQUIRE_AUTH` | `true` | Serve `/metrics` to administrators only (e.g. `Authorization: Bearer <API_KEY>` or an admin-scoped `rat_` token). `false` makes it public |
| `METRICS_PORT` | unset | Also serve `/metrics` on this port, without sign-in and with nothing else. For a scraper inside your network: never expose it, as it shows the names of collections and ingestion sources. Needs `METRICS_ENABLED=true` |

---

## Ingestion Sources

Configure automatic document ingestion via HOCON configuration file or environment variables.

### Simple Directory Ingestion

```bash
INGEST_DIR=/data/docs
INGEST_PATTERNS=*.md,*.txt,*.pdf
INGEST_RECURSIVE=true
INGEST_ON_STARTUP=true
INGEST_SCHEDULE="0 2 * * *"  # every day at 02:00, see below
# Directories the API may ingest from (defaults to INGEST_DIR)
INGEST_ALLOWED_ROOTS=/data/docs
```

| Variable | Default | Description |
|----------|---------|-------------|
| `INGEST_DIR` | - | Directory to ingest (a source named `env-directory`) |
| `INGEST_PATTERNS` | `*.md,*.txt,*.pdf` | Comma-separated file patterns |
| `INGEST_RECURSIVE` | `true` | Descend into subdirectories |
| `INGEST_ON_STARTUP` | `false` | Run every configured source once at startup |
| `INGEST_SCHEDULE` | - | When to run the configured sources without their own schedule (see [Schedules](#schedules)) |
| `INGEST_SCHEDULE_TZ` | server time zone | Time zone of a cron schedule: an IANA name (`Europe/London`, `UTC`) or an offset (`+02:00`) |
| `INGEST_RUN_MISSED` | `false` | Whether a run that was [missed](#missed-runs) is made up for |
| `INGEST_MAX_CONCURRENT_RUNS` | `2` | How many configured sources one server may [run at once](#concurrent-runs) |
| `INGEST_HISTORY_RETENTION_DAYS` | `90` | How long runs stay in the [history](#ingestion-history) |

`INGEST_DIR` adds a directory source named `env-directory` to the sources configured in HOCON
(and enables ingestion). `INGEST_ON_STARTUP` and `INGEST_SCHEDULE` set `run-on-startup` and
`schedule`, which apply to **every** configured source, with or without `INGEST_DIR`; a source can have its
own schedule instead.

Source names must be unique: each source's documents are tracked by its name, so startup
fails when two configured sources share one (including a HOCON source named `env-directory`
while `INGEST_DIR` is set, and two unnamed sources of the same `type`, which are named after it).

Startup ingestion runs in the background: the server answers requests, and `/health/ready` can
report ready, before it has finished. A source that comes due meanwhile runs once more afterwards, and a
paused one is left out. A run that was [missed](#missed-runs) is not made up for as well: the startup run does that. A
failed startup run is logged without stopping the server. `GET /api/v1/ingest/status` shows its
progress and result.

### Schedules

`schedule` / `INGEST_SCHEDULE` is one of:

- a standard five-field **cron expression** (minute, hour, day of month, month, day of week;
  Sunday is `0` or `7`), evaluated in `INGEST_SCHEDULE_TZ` / `schedule-time-zone` (default:
  the server's time zone), e.g.
  `0 2 * * *` (02:00 every day), `*/30 * * * *`, `0 6,18 * * 1-5`
- `hourly`, `daily`, `weekly`: `0 * * * *`, `0 0 * * *` (midnight), `0 0 * * 0` (Sunday midnight)
- an **interval** between runs: `30m`, `6h`, `1d` (units `s`, `m`, `h`, `d`)
- `off`: no scheduled runs

It applies to every source without its own. In HOCON, a source can have one:

```hocon
sources = [
  { type = "directory", name = "handbook", path = "/data/handbook", schedule = "30m" }
  { type = "s3", name = "archive", bucket = "archive", schedule = "0 3 * * 0", schedule-time-zone = "UTC" }
  { type = "url", name = "partner-docs", urls = ["https://docs.example.com/"], schedule = "off" }
]
```

An invalid schedule or time zone fails startup. `GET /api/v1/ingest/status` has the schedule and the next run of each source.
Runs can always be started with `POST /api/v1/ingest/run`, and administrators can pause a source or change its schedule
[through the API](/api/ingestion#schedule) or in the admin UI without a restart.

**In the admin UI**, the page **Ingestion** (`/admin/ingestion`) shows for each source what it does, its last run, its schedule and where that comes
from, and the next run in your own time zone. There you run a source, have it run once more after a run in progress, cancel a run, pause and resume, and
set a schedule or go back to the configured one. Below is the [history](#ingestion-history) of all runs, or of one source.

- **Each due time is run once**, by one of the servers. They keep the due times in the database and go by its clock, not their own.
- **Intervals count from the last due time**, also across restarts and however long the runs take. For a new source they count from when a server first
  had it.
- **A source never runs twice at once.** If it comes due while it is being run, it runs once more afterwards, however often it came due. So a source that takes longer than its
  interval runs all the time.
- **After a change of the schedule**, a cron schedule runs at its next time, and an interval at most one interval later. If servers
  have different configurations, the one that started last decides.
- **When the clocks change**, a cron time that is skipped has no run that day, and one that comes twice has one run, unless the hour is `*`.

### Missed runs {#missed-runs}

If a source comes due while no server is running, or none can reach the database, for more than a minute, that run is missed. By default it is skipped, with a
warning in the log, and the source runs when it is due next. With `INGEST_RUN_MISSED=true` (`ingestion.run-missed`), it runs once as soon
as a server is there, however many runs were missed. Runs that were due while the source was paused do not count.

A run that a server was about to start when it died is not missed: another server starts it, or the first one that starts again. If the server
dies during the run, the run is shown as interrupted, and the source runs when it is due next.

### Several sources at once {#concurrent-runs}

A server runs up to `INGEST_MAX_CONCURRENT_RUNS` (`ingestion.max-concurrent-runs`, default `2`) of the configured sources at once. Each run has the documents it
reads in memory, sends their chunks to the embedding provider, and takes one database connection of its own. With two, one long crawl does not
hold up the others. Raise it if you have many long runs, enough memory, and a provider whose rate limit allows it. Set it to `1` to run one after the other.

Scheduled runs beyond the limit wait, and begin on any server that has room. `POST /api/v1/ingest/run/{source}` answers `409`.
One-shot requests (`/ingest/directory`, `/ingest/url`) do not count.

### Run history {#ingestion-history}

| Variable | Default | Description |
|----------|---------|-------------|
| `INGEST_HISTORY_RETENTION_DAYS` | `90` | Delete runs older than this many days from the history, at least 1 (`ingestion.history-retention-days`) |

The server records each run of a source in the database (see [Run History](../api/ingestion.md#runs)). It deletes older runs
soon after it starts and then once a day, but keeps the last run and the last successful run of each source, also of
sources that are no longer configured.

A run whose server died is shown as interrupted once PostgreSQL has ended that server's session, which is also when another server can
run the source again. If the process died, that is at once. If its machine or the network failed, it takes up to two minutes: the server
asks PostgreSQL to probe the connections that hold its locks (`tcp_keepalives_idle=60`, `tcp_keepalives_interval=10`, `tcp_keepalives_count=6`; lower
values of the database stay). With a connection pooler or proxy in between, that has to notice the lost server, by its own settings.

### Several replicas

Replicas sharing a database write a document one at a time: each ingest, upsert and delete holds a
PostgreSQL session-level advisory lock for that document while changing the stores, on a separate pool of up to
`DB_POOL_SIZE` connections. Embedding runs without that lock. Deleting all documents
(`DELETE /api/v1/documents?all=true`) waits for the locked writes on every replica, not for embedding:
the deleted revisions cannot be written afterwards. Writes that come later wait for it. Replicas of a
version without this, during a rolling upgrade, do not: delete all documents once every replica is
upgraded. Session locks do not work through a connection pooler in transaction
mode (e.g. PgBouncer `pool_mode = transaction`).

They also coordinate their ingestion runs, so schedules and
`INGEST_ON_STARTUP` can be set on every replica:

- Servers with the [role `api`](../production-deployment.md#server-roles) run no schedules and no `INGEST_ON_STARTUP`; they only do the runs that they are asked for.
- The due times are in the database. When one comes, the first replica that sees it notes in one step that the source has
  to run, and when it is due next. The source then runs on the first replica with room for it.
- Each source has a cluster-wide lock, a PostgreSQL session-level advisory lock, that a run holds. So a source is run by one replica at a
  time, and different sources run in parallel, on one replica or several. A one-shot
  `POST /api/v1/ingest/directory` holds the lock of its path.
- A run of all sources (at startup, or `POST /api/v1/ingest/run`) takes every lock that is free before it starts, and
  releases each when its source is done. So replicas that start together run each source once.
- A run that finds the lock held waits if it is scheduled. An API call answers `409 Conflict`; a run of all sources does so only if none is free. One-shot `POST /api/v1/ingest/url` runs are not coordinated (they only
  upsert).
- Locks are released when a run ends, however it ends (success, failure, cancellation). They
  live in the database session, so a replica that crashes or loses its connection loses its
  locks with it.
- Each running run holds its lock on a **dedicated connection**, opened when the run starts and
  closed when it ends, outside the `DB_POOL_SIZE` pool (so a long run never ties up a pooled
  connection). Allow for them in PostgreSQL's `max_connections`: see [Connection Pooling](../production-deployment.md#connection-pooling). Connection poolers in transaction mode (e.g. PgBouncer `pool_mode = transaction`) do
  not keep session-level locks, nor pass on events; connect ragbox to PostgreSQL directly or in session mode.
- `GET /api/v1/ingest/status` and the [run history](#ingestion-history) are the same on every replica.

### Advanced Configuration (HOCON)

For complex setups, use `application.conf`:

```hocon
ingestion {
  enabled = true
  run-on-startup = false
  schedule = "daily"
  schedule-time-zone = "Europe/London"  # INGEST_SCHEDULE_TZ; default: the server's

  sources = [
    # Directory source
    {
      type = "directory"
      name = "local-docs"
      path = "/data/docs"
      patterns = ["*.md", "*.txt", "*.pdf"]
      recursive = true
      # schedule = "30m"            # its own, in place of the one above; see "Schedules"
      # removal-limit-percent = 20  # see "Limit on removals" below
    }

    # URL source
    {
      type = "url"
      name = "external-docs"
      urls = ["https://example.com/doc.html"]
      # secret-query-params = ["token"]  # not stored with the documents; see below
    }

    # Web crawler
    {
      type = "web"
      name = "company-docs"
      seed-urls = ["https://docs.example.com"]
      max-depth = 3
      max-pages = 500
      same-domain-only = true
    }

    # Database source
    {
      type = "database"
      name = "kb-articles"
      url = "jdbc:postgresql://localhost:5432/mydb"
      user = "myuser"
      password = "mypassword"
      query = "SELECT id, content FROM articles"
    }
  ]
}
```

### Secrets in source URLs {#secret-query-params}

Documents from `url` and `web` sources keep the URL they came from, with its query
([details](/api/ingestion#sources)). If the query has a secret, name its parameter:

```hocon
{
  type = "url"
  name = "partner-docs"
  urls = ["https://docs.example.com/page?token=abc&lang=en"]
  secret-query-params = ["token"]
}
```

The full URL is still fetched. The document's id and metadata have
`https://docs.example.com/page?lang=en`. When the secret changes, the document stays the same one.
There is no environment variable. Without the setting nothing changes.

**What is left out**

- The name and value of each named parameter, every time it occurs, also after a `#`. Upper and lower
  case are the same, and so are `token` and `t%6Fken`. The whole name must match: `token` does not match `mytoken`.
- The value ends at the next `&` or `#`. A `;` or a second `?` does not end it.
- Another parameter as a whole, if its encoded value contains a URL with a named parameter
  (`next=https%3A%2F%2F...%3Ftoken%3Dabc`), or is encoded more than five times.
- This applies to the id and to every metadata value, such as the title of a page. The rest of the URL stays
  as written. The text of a page is not changed, nor is a secret in the path of a URL.

**Existing documents.** The next run stores the documents without the secret, and embeds them again once:
those of a `url` source whose id changes, and those of a `web` source with the secret in their metadata. An old
document of a `url` source is removed only after the one that replaces it is stored, so the run
reports it as both added and deleted. If a page cannot be fetched, its old document stays until a later run.
Give all replicas the same configuration: one without the setting stores the old ids again.

These keep the secret, so delete them yourself (`DELETE /api/v1/documents`, with their `documentIds`):

- documents of URLs that are no longer in the source, and of pages beyond `max-pages` of a `web` source;
- documents of another source, or ingested with `POST /api/v1/ingest/url`.

Chat history and query logs are not changed either. They can contain the old URL, so change the secret if
others must not know it.

**Turning it off again.** The next run stores the documents of a `url` source under their old ids, with the
secret, and embeds them. Those stored without the secret stay, as duplicates that searches also find: delete
them yourself (`DELETE /api/v1/documents`, with their `documentIds`). The same happens when you remove one
of several names.

**Startup checks.** The server does not start if an entry is not just a name, or if URLs of the
configured sources would get the same document id, such as `page?token=a` and `page?token=b`. Do not name a
parameter that selects the page. Pages found by a crawl are not checked: a `web` source stores
`https://docs.example.com/page` under that id, so do not let it crawl a page that a `url` source also has.

### Limit on removals {#removal-limit}

A volume that is not mounted or a wrong S3 prefix looks like a source whose documents are gone.
So a run of a directory, web or S3 source removes **nothing** when:

- the source lists no documents at all, however few it had; or
- it no longer lists more than 20% of the documents it had before the run, and at least 10.

A document also counts as no longer listed if [its file is empty or its page answers `404`](#how-sources-are-synced).

The run still adds and updates documents, and does not count as failed. Its result has the number of
documents kept (`removalsHeldBack`) and the reason, the log has a warning, and the admin UI shows both.
Every later run holds them back again, until the source lists the documents again or you approve the removal.

**Approving a removal.** Check the source first. Then use **Review removal** on the Ingestion page, or:

```bash
curl -X POST "http://localhost:8080/api/v1/ingest/run/local-docs?maxRemovals=120" \
  -H "X-API-Key: $API_KEY"
```

This lists the source again and removes up to 120 documents, in this run only. If there are more, it
removes none. See [Run One Source](/api/ingestion#run-source).

**Settings** of each directory, web or S3 source in `application.conf`:

| Setting | Default | Description |
|---------|---------|-------------|
| `removal-limit-percent` | `20` | Hold back when more than this share of the documents would go (0 to 100, a whole number). With `100` only an empty listing is held back |
| `removal-limit-min` | `10` | Fewer removals than this are not held back, except for an empty listing (at least 1) |
| `removal-limit` | `true` | `false` switches the limit off, for an empty listing too. A `web` source then loses all its documents if the site answers `404` for a while |

The server does not start with an invalid value. There are no environment variables: the `INGEST_DIR`
source has the defaults. To change them, unset `INGEST_DIR` and configure a directory source named
`env-directory` with the same path; it keeps its documents.

`POST /api/v1/ingest/directory` always has the default limit. Approve its removals with `maxRemovals` in
[the request](/api/ingestion#directory).

The limit does not apply to the documents a client prunes with `POST /api/v1/sync`. The client can send
[its own](/api/sync#max-removals).

### Ingestion policy (allowed directories and URLs)

The one-shot endpoints `POST /api/v1/ingest/directory` and `POST /api/v1/ingest/url` take a
path or URLs from the caller, so they are restricted. Configured sources are checked the same
way. A refused request gets `400 Bad Request` with an `ErrorResponse` explaining why; file
contents are never included.

| Variable | HOCON | Default | Description |
|----------|-------|---------|-------------|
| `INGEST_ALLOWED_ROOTS` | `ingestion.allowed-roots` | paths of the configured directory sources (e.g. `INGEST_DIR`) | Comma-separated directories that directory ingestion may read under. With none, the directory endpoint is disabled. |
| `INGEST_URL_ALLOWED_HOSTS` | `ingestion.url.allowed-hosts` | *(any public host)* | Comma-separated hosts URL and web ingestion may fetch. `*.example.com` matches subdomains. |
| `INGEST_URL_ALLOW_PRIVATE_NETWORKS` | `ingestion.url.allow-private-networks` | `false` | Allow hosts on loopback, private and other non-public addresses, to ingest from an intranet. Cloud metadata addresses stay refused. |

**Directories.** A path is accepted only if it is under an allowed root once symlinks are
resolved (`toRealPath`): `..` segments are refused outright, and a symlink that points outside the
roots is refused. While walking the directory, llm4s's `DirectoryLoader` follows a symlink only when
its target stays inside the requested directory, and reads only regular files. `patterns` must be
file extensions such as `*.md`; patterns containing `/`, `\` or `..` are refused.

**URLs.** Only `http` and `https` are accepted, without embedded credentials: a URL such as
`https://user:password@host/` is refused, because the loaders do not send the login. Where a refused
or configured URL is logged or listed, its login, query values and fragment are shown as `****`; the
documents keep the full URL, except for [`secret-query-params`](#secret-query-params). The host is
resolved and every address must be public: loopback, private (RFC 1918, IPv6 ULA `fc00::/7`),
link-local (including the cloud metadata endpoints `169.254.169.254` and `fd00:ec2::254`),
unspecified, multicast, CGNAT `100.64.0.0/10`, reserved ranges and IPv6 forms embedding such an
IPv4 address (e.g. `[::ffff:127.0.0.1]`) are refused, as are numeric spellings such as
`http://2130706433/` or `http://0x7f.1/` and names like `localhost`.

The policy is an llm4s `UrlPolicy` that the URL loader and the web crawler enforce themselves, on
every request they make: each configured URL, each crawled page, each redirect hop and each
`robots.txt`. They connect to the address the policy vetted, so a host cannot pass the check and
then resolve somewhere else (DNS rebinding). ragbox also checks the URLs of a request up front,
to refuse it with a reason (`400`). A crawled page the policy refuses is skipped, and removed if
it was ingested before.

The loaders connect over their own socket, not through a proxy: `http.proxyHost` and
`https.proxyHost` do not apply to them.

All `/api/v1/ingest/*` endpoints are administrator-only (`403` for anyone else).

### How sources are synced

- **Each source syncs only its own documents.** ragbox records which source ingested each
  document. When a directory, web or S3 source no longer lists a document, that source's next
  run removes it, up to a [limit](#removal-limit). Other sources' documents, and documents uploaded through the API, are never
  removed. URL and database sources add and update documents but never remove them, except that a URL
  source replaces documents when [`secret-query-params`](#secret-query-params) changes their ids.
- **A web source removes nothing when its crawl reaches `max-pages`.** Pages beyond the limit may
  still exist, so the run keeps every indexed page. If that includes unlisted ones, its result says so
  (`removalsHeldBackReason`). An approval (`maxRemovals`) does not change this. Every page requested counts
  towards the limit, including those that are skipped (`robots.txt`, content type, a redirect to
  a page already crawled) or fail. To have removed pages cleaned up, set `max-pages` above the
  size of the site.
- **A web source also removes nothing when a page fails:** a timeout, an error such as `500`, `403` or `429`, or a
  redirect that cannot be followed. The pages behind it are then unknown. A page that answers `404` or `410` is different.
  It is gone: it is removed if it was indexed, and other pages can be removed too, up to the [limit](#removal-limit).
  This also holds for a page that redirects to such an answer, for a seed URL, and for the pages that only a missing page
  links to. If a page was indexed from another spelling of the URL (`/page/` or `/page?v=1` instead of `/page`), it counts
  as gone only if that one answers `404` or `410` too. With `secret-query-params` the server cannot check that, and the run removes nothing.
- **A page that the crawler skips is removed** if it was indexed before: `robots.txt` forbids it now, it has another
  content type, no text, or redirects out of the site.
- **A file without text is removed.** If a file of a directory or S3 source is empty now, or has only white space, its
  old text leaves the index. This does not count as a failure. If no file has text any more, the source counts as empty,
  and the [limit](#removal-limit) holds the removals back.
- **A file that cannot be read keeps its indexed version.** It counts in `documentsFailed`, and
  [the result](/api/ingestion#failures) and the log say why. This holds for a file without read permission, a damaged
  one, one of a format that the server cannot read, a PDF without text, a file over 256 MB, and a text over
  [`MAX_DOCUMENT_TEXT_MB`](#document-text-size). If a directory cannot be listed, the run fails and removes nothing.
- **A file that `patterns` no longer match is removed,** for example after it was renamed or the patterns were changed.
- **`max-depth` limits what a web source covers.** A page that can no longer be reached within
  `max-depth` links of a seed URL is treated as no longer listed, and removed (up to the
  [limit](#removal-limit)), even if it still exists.
- **Database sources read their query in batches** of 500 rows, in one transaction that stays open
  until the last row is ingested. If the source database sets
  `idle_in_transaction_session_timeout`, allow for the time it takes to embed a batch. A query
  that also writes (`UPDATE ... RETURNING`) is committed when the run completes, and rolled back
  if the run fails or is cancelled. Until then it keeps its locks on the rows it wrote, so other
  writes to them wait for the whole run. A query that PostgreSQL does not allow in a transaction
  fails.
- **Unchanged documents are not re-embedded,** including after a restart. Content hashes are
  kept in PostgreSQL. Documents deleted at a source while the server was down are removed on
  that source's next run.
- **New `metadata` in a source's configuration reaches only new and changed documents.** Another
  `collection` moves the unchanged ones too, which embeds them again.
- **Sources should not share documents.** A document belongs to the source that listed it last, so each run takes it
  over from the other source. If the sources name different collections, each run also moves the document and embeds it
  again, which costs money and makes it jump between the collections. Give each source its own files or pages, or name the same
  collection in both. The log warns when a run takes over documents of another configured source, with their number.
- **A document that fails to update keeps its indexed version** when it cannot be read or
  embedded. The source's next run tries it again.
- **Source names must stay stable.** A source's `name` identifies its documents. If you rename
  a source, its previously ingested documents are no longer removed automatically.
- **Hidden and build directories are skipped** by directory sources: names starting with `.`,
  `node_modules`, `bower_components`, `target` and `__pycache__`.
- **One run of a source at a time.** While it is in progress, `POST /api/v1/ingest/run/{source}` returns `409 Conflict`, unless you
  ask for a [follow-up run](/api/ingestion#follow-up). A source that comes due runs once more afterwards.

---

## Example Configurations

### Development

```bash
# Minimal development setup
export OPENAI_API_KEY=sk-...
export AUTH_MODE=open
```

### Production

```bash
# Production with basic auth
export AUTH_MODE=basic
export ADMIN_PASSWORD="$(openssl rand -base64 18)"   # 12+ characters
export JWT_SECRET="$(openssl rand -base64 32)"

# Database
export DATABASE_URL=postgresql://rag:password@db:5432/ragdb

# API keys
export OPENAI_API_KEY=sk-...

# Hardening
export RATE_LIMIT_ENABLED=true
export RATE_LIMIT_TRUSTED_PROXIES=10.0.0.0/8   # your ingress / load balancer
export METRICS_ENABLED=true                     # /metrics for administrators only
```

### Docker Compose

```yaml
services:
  ragbox:
    image: ghcr.io/llm4s/rag_in_a_box:73be62b
    environment:
      - DATABASE_URL=postgresql://rag:rag@postgres:5432/ragdb
      - OPENAI_API_KEY=${OPENAI_API_KEY}
      - AUTH_MODE=basic
      - ADMIN_PASSWORD=${ADMIN_PASSWORD}
      - JWT_SECRET=${JWT_SECRET}
    ports:
      - "8080:8080"
```
