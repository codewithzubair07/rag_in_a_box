# Contributing to RAG in a Box

Thank you for your interest in contributing to RAG in a Box! This document provides guidelines and instructions for contributing.

## Development Setup

### Prerequisites

- Java 21 (Temurin/Eclipse recommended)
- sbt 1.9+
- Node.js 26, as in CI and the Docker image (22.22.2+ and 24.15+ also work)
- Docker and Docker Compose
- PostgreSQL with pgvector (or use Docker)

### Getting Started

1. **Clone the repository**
   ```bash
   git clone https://github.com/llm4s/rag_in_a_box.git
   cd rag_in_a_box
   ```

2. **Start PostgreSQL with pgvector**
   ```bash
   docker run -d --name ragbox-postgres \
     -e POSTGRES_USER=rag \
     -e POSTGRES_PASSWORD=rag \
     -e POSTGRES_DB=ragdb \
     -v $(pwd)/scripts/init-db.sql:/docker-entrypoint-initdb.d/01-init.sql \
     -p 15432:5432 \
     pgvector/pgvector:pg18
   ```

3. **Configure environment**
   ```bash
   cp .env.example .env
   # Edit .env and add your OPENAI_API_KEY
   ```

4. **Run the backend**
   ```bash
   sbt run
   ```

5. **Run the admin UI (development mode)**
   ```bash
   cd admin-ui
   npm install
   npm run dev
   ```

## Project Structure

```
rag_in_a_box/
├── ragbox-api/             # Scala extension points; the only module that promises anything to others
├── ragbox-core/            # Scala library, without HTTP: documents, indexing, search,
│                           # ingestion, users, permissions, database migrations
├── ragbox-server/          # Scala server: HTTP routes, configuration loading, RagboxServer, Main
├── examples/               # A server of one's own and an extension of the image, each a project of its own
├── admin-ui/               # Vue.js admin interface
│   ├── src/
│   │   ├── api/           # API client functions
│   │   ├── components/    # Reusable Vue components
│   │   ├── composables/   # Vue composables (hooks)
│   │   ├── stores/        # Pinia state stores
│   │   ├── types/         # TypeScript type definitions
│   │   └── views/         # Page components
│   └── package.json
├── scripts/                # Database init script, checks of the quickstart and the examples
├── sdk/python/            # Python SDK
├── docker-compose.yml     # Docker orchestration
├── Dockerfile             # Multi-stage Docker build
└── build.sbt              # Scala build configuration
```

## Making Changes

### Backend (Scala)

1. **Compile and check**
   ```bash
   sbt compile
   ```

2. **Run tests**
   ```bash
   sbt test
   ```
   The database tests start PostgreSQL 18 in Docker. CI also runs `org.llm4s.ragbox.integration.*`
   on the oldest supported version; to do the same, set `TEST_PG_VERSION=15`.

   Commands without a module run in all. `sbt core/test` or `sbt server/test` runs the tests of one. A
   spec belongs to `ragbox-core` unless it needs something of the server, such as a route.

3. **Build fat JAR**
   ```bash
   sbt assembly
   ```

### Admin UI (Vue/TypeScript)

1. **Install dependencies**
   ```bash
   cd admin-ui
   npm install
   ```

2. **Run linting**
   ```bash
   npm run lint        # Fix issues automatically
   npm run lint:check  # Check only (used in CI)
   ```

3. **Type check**
   ```bash
   npx vue-tsc --noEmit
   ```

4. **Build for production**
   ```bash
   npm run build
   ```

5. **End-to-end tests (Playwright)**

   The e2e suite (`admin-ui/e2e`) drives the built UI against a real backend and
   PostgreSQL. A small stub (`e2e/support/stub-llm.mjs`) stands in for the OpenAI API,
   so no API key is needed and nothing is billed. Playwright starts the stub, the backend
   (`sbt -batch run`, open auth mode, port 18080) and the UI (`vite build` + `vite preview`,
   port 14173); you only start the database:
   ```bash
   npm run test:e2e:db               # throwaway pgvector container on port 15433
   npx playwright install chromium   # once
   npm run test:e2e                  # or: npm run test:e2e:ui
   docker stop ragbox-e2e-pg         # when done (the container is removed on stop)
   ```
   Servers already running on those ports are reused, so you can keep a backend
   running between runs (with `INGEST_DIR` as in `playwright.config.ts`). Ports and the backend command can be changed with
   `E2E_PG_PORT`, `E2E_BACKEND_PORT`, `E2E_UI_PORT`, `E2E_STUB_PORT` and
   `E2E_BACKEND_CMD` (see `playwright.config.ts`). Tests create uniquely named data and
   do not need an empty database. CI runs the suite in the `E2E` job.

### Docker

Build the complete Docker image:
```bash
docker compose build
```

Check that the [quickstart](docs/getting-started/quickstart.md) works with this image, with a fake
model provider (needs `jq`). The CI job `Quickstart` runs the same script, which runs the commands
of the quickstart's "Verify", "Add a Document" and "Ask a Question" sections as written there, and
sets the limits for the time to become ready and the image size:
```bash
scripts/quickstart-check.sh
```

### The published modules

`sbt publishLocal` puts `ragbox-api`, `ragbox-core` and `ragbox-server` in `~/.ivy2/local`. Build the admin UI first
(`npm run build` in `admin-ui`), or the server's jar has none; sbt only warns. The modules are not on Maven Central yet.

This builds [`examples/custom-server`](examples/custom-server) with them, checks that it gets the same library versions as the
server, and that its group lookup works. It is a step of the CI job `E2E`:
```bash
scripts/extending-check.sh custom-server
```

And this builds [`examples/extension`](examples/extension) against `ragbox-api`, puts its jar into the image as its Dockerfile does, and
checks that its group lookup works there. It is a step of the CI job `Quickstart`, which has the image already:
```bash
scripts/extending-check.sh extension
```

A change to `ragbox-api` has to be named in the release notes.

### The image in the Helm chart and the Kubernetes manifests

They name a published image by its commit, as `latest` would change without notice. A change to the
server therefore reaches them only when somebody updates the tag. Do this after merging something they
depend on, such as a new setting in the chart, and before a release:

1. Take the newest commit on `main` whose `Docker Build & Push` job passed.
2. Put its short SHA in `appVersion` in `deploy/helm/ragbox/Chart.yaml`, `deploy/kubernetes/api.yaml` and
   `docs/guide/configuration.md`, and raise the chart's `version`.
3. Install the chart on a test cluster, and upgrade a release of the previous chart.

### Database migrations

ragbox's schema is managed by [Flyway](https://documentation.red-gate.com/flyway). Components
never run DDL themselves; every table, column, index and constraint comes from the SQL scripts
in `ragbox-core/src/main/resources/db/migration`, which `Main` applies at startup (and `--migrate-only`
applies on its own). Tables owned by llm4s (the vector/keyword table, `llm4s_collections`,
`llm4s_principals`) are not in the migrations.

To change the schema:

1. Add a new file `V<next>__<what_it_does>.sql` (e.g. `V3__add_documents_language.sql`, two
   underscores), one higher than the latest version. **Never edit a migration that has been
   merged**: deployed databases have already run it, and Flyway rejects a changed checksum.
2. Write plain PostgreSQL. Each migration runs in one transaction, so a failure leaves the
   database unchanged. Avoid `CREATE INDEX CONCURRENTLY` (it cannot run in a transaction) unless
   the migration is split out and configured for it. Do not use `${...}`: Flyway treats it as a
   placeholder.
3. Think about existing data: give new `NOT NULL` columns a default, and backfill in the same
   migration where needed.
4. Update the code that reads and writes the table, and extend `MigrationSpec` (it checks that
   a fresh database and an upgraded legacy one end with the same schema) or the integration
   spec of the component you changed. Every Postgres integration test runs against a database
   built by the real migrations (`PgVectorFixture.freshDatabase`).

`V1__baseline.sql` is special: it also upgrades databases created before Flyway (which are
baselined at version 0), so it is idempotent. Later migrations only ever run on databases
that have completed every earlier one, so they need not be.

## Code Style

### Scala
- Follow standard Scala conventions
- Use meaningful names for variables and functions
- Add comments for complex logic

### TypeScript/Vue
- Use TypeScript strict mode
- Follow Vue 3 Composition API patterns
- Use Pinia for state management
- Keep components focused and small

## Pull Request Process

1. **Create a feature branch**
   ```bash
   git checkout -b feature/your-feature-name
   ```

2. **Make your changes**
   - Write clear, focused commits
   - Include tests for new functionality
   - Update documentation as needed

3. **Ensure CI passes**
   - All linting checks pass
   - TypeScript compiles without errors
   - Tests pass
   - Docker build succeeds

4. **Submit a pull request**
   - Provide a clear description of changes
   - Reference any related issues
   - Request review from maintainers

## Reporting Issues

When reporting issues, please include:

- Clear description of the problem
- Steps to reproduce
- Expected vs actual behavior
- Environment details (OS, versions)
- Relevant logs or error messages

## License

By contributing, you agree that your contributions will be licensed under the MIT License.
