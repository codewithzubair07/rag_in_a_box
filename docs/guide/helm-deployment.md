---
layout: page
title: Helm Deployment
parent: Operations
nav_order: 2
---

# Helm Deployment Guide

Deploy RAG in a Box to Kubernetes using the official Helm chart.

## Prerequisites

- Kubernetes 1.23+
- Helm 3.8+
- kubectl configured to access your cluster
- PV provisioner support (for PostgreSQL persistence)

## Quick Start

### 1. Get the chart

The chart is not published to a Helm repository yet; install it from the repository checkout:

```bash
git clone https://github.com/llm4s/rag_in_a_box.git
cd rag_in_a_box
```

### 2. Create a values file

`jwtSecret`, `adminPassword` and the database password may be left empty: they are then generated
on install and kept across upgrades.

```bash
cat > my-values.yaml <<EOF
postgresql:
  auth:
    password: "your-secure-db-password"
secrets:
  security:
    jwtSecret: "<output of: openssl rand -base64 32>"     # placeholders are rejected
    adminPassword: "<a password of 12+ characters>"
  apiKeys:
    openai: "sk-your-openai-api-key"
EOF
```

### 3. Install the chart

```bash
helm install ragbox ./deploy/helm/ragbox -f my-values.yaml
```

### 4. Access the application

```bash
kubectl port-forward svc/ragbox 8080:80
```

The admin UI is at [http://localhost:8080/admin](http://localhost:8080/admin) (the image
includes the built UI); the API is under `/api/v1`.

## Configuration

### Authentication Mode

RAG in a Box supports three authentication modes:

```yaml
config:
  auth:
    mode: "basic"  # Options: open, basic, oauth
```

### OAuth Configuration

```yaml
config:
  auth:
    mode: oauth
    oauth:
      provider: keycloak            # google, azure, okta, keycloak, custom
      clientId: ragbox
      redirectUri: https://ragbox.example.com/api/v1/oauth/callback
      keycloakBaseUrl: https://sso.example.com
      keycloakRealm: corp
      scopes: "openid profile email groups"
      adminGroups: ragbox-admins
secrets:
  oauth:
    clientSecret: "..."
```

With `secrets.existingSecret`, put the client secret under the key `oauth-client-secret` (and an
optional static API key under `api-key`).

### Reverse proxies, rate limiting and CORS

The app believes `X-Forwarded-For` only from `config.rateLimit.trustedProxies`. The default
trusts the private address ranges, where an in-cluster ingress controller runs; narrow it to your
ingress controller's or load balancer's range where you can. Failed logins are throttled per
client IP and per username (`loginMaxAttempts` per `loginWindowSeconds`).

Cross-origin browser access is off by default (the admin UI is same-origin); list origins in
`config.cors.allowedOrigins` if a browser app on another origin calls the API.

### Metrics

`/metrics` is for administrators only (`config.metrics.requireAuth: true`): scrape it with a bearer
credential (the API key or an admin-scoped `rat_` token, e.g. in a ServiceMonitor's
`authorization`). For a Prometheus that finds pods by their annotations, which cannot send
credentials, turn on the separate metrics port:

```yaml
config:
  metrics:
    port: 9090
```

It serves `/metrics` without sign-in and nothing else, and the chart points the `prometheus.io/*` pod
annotations at it (without the port, they are set only with `requireAuth: false`). The port is not
in the Service or the ingress. Keep it inside the cluster, with a NetworkPolicy if other workloads
should not read it: the metrics show the names of collections and ingestion sources.

### Using an External Database

To connect to an existing PostgreSQL instance:

```yaml
postgresql:
  enabled: false

externalDatabase:
  host: "your-postgres-host"
  port: 5432
  database: "ragdb"
  existingSecret: "your-db-secret"   # or set username / password directly
  userKey: "pg-user"                  # keys in that secret (these are the defaults)
  passwordKey: "pg-password"
```

The database needs the `vector` extension (pgvector). The server applies its schema migrations
(Flyway) at startup; see [Configuration](configuration.md#schema-migrations) and
[Schema migrations](#schema-migrations) below.

### Schema migrations

By default every server pod applies pending migrations when it starts
(`database.migrateOnStart: true`, the `DB_MIGRATE_ON_START` environment variable); replicas
starting together are serialised by Flyway's lock, and once the schema is current this is a
no-op.

To migrate once, before the new pods roll out, enable the migration job:

```yaml
migrations:
  job:
    enabled: true
database:
  migrateOnStart: false   # optional: the servers then expect the schema to be up to date
```

The job is a Helm hook that runs the release's image with `--migrate-only` (apply the migrations,
then exit) using the same database settings and credential secrets as the deployment. A failed
job fails the `helm upgrade` before any pod is replaced, and is kept for its logs
(`kubectl logs job/<release>-ragbox-migrate`); a successful one is deleted. `backoffLimit`,
`activeDeadlineSeconds`, `resources` and `annotations` are under `migrations.job`.

Helm hooks run before the release's own resources are created, so when the job runs depends on
where the database and its credentials come from:

| Database | The job runs | First install |
|----------|--------------|---------------|
| Bundled (`postgresql.enabled: true`) | before each upgrade (`pre-upgrade`) | the servers migrate: keep `database.migrateOnStart: true` for the install, then set it to `false` |
| External, credentials in the chart's secret (`externalDatabase.password`) | before each upgrade (`pre-upgrade`) | as above |
| External, credentials in `externalDatabase.existingSecret` | before the install and each upgrade (`pre-install,pre-upgrade`) | the job migrates; `database.migrateOnStart: false` is safe from the start |

`helm install` prints a warning when `database.migrateOnStart` is `false` and nothing would
migrate before the first install. Leaving `migrateOnStart: true` together with the job is also
fine: the job does the work and the servers find nothing to apply.

### Extensions

The simplest way to add [an extension](../EXTENDING.md#extend-the-standard-image) is an image of your own, set as `image.repository` and
`image.tag`. Otherwise mount a volume with the jars. Settings and secrets go into `extraEnv`:

```yaml
extraVolumes:
  - name: extensions
    persistentVolumeClaim:
      claimName: ragbox-extensions
extraVolumeMounts:
  - name: extensions
    mountPath: /app/extensions
    readOnly: true
extraEnv:
  - name: GROUP_LOOKUP
    value: acme-directory
  - name: ACME_DIRECTORY_PASSWORD
    valueFrom:
      secretKeyRef:
        name: acme-directory
        key: password
```

The migration job does not need the extension.

### Ingestion

The `ingestion` block sets the ingestion environment variables (see
[Configuration: Ingestion Sources](configuration.md#ingestion-sources)); anything left unset is not rendered, so the
app's defaults apply. To ingest a directory, mount it and point `ingestion.dir` at it:

```yaml
ingestion:
  dir: /data/docs                 # INGEST_DIR: a directory source named env-directory
  patterns: ["*.md", "*.pdf"]     # INGEST_PATTERNS
  recursive: true                 # INGEST_RECURSIVE
  schedule: "0 2 * * *"           # INGEST_SCHEDULE: cron, hourly/daily/weekly, or e.g. "6h"
  scheduleTimeZone: Europe/London # INGEST_SCHEDULE_TZ
  onStartup: false                # INGEST_ON_STARTUP
  historyRetentionDays: 90        # INGEST_HISTORY_RETENTION_DAYS
  runMissed: false                # INGEST_RUN_MISSED
  maxConcurrentRuns: 2            # INGEST_MAX_CONCURRENT_RUNS, for each replica
  allowedRoots: []                # INGEST_ALLOWED_ROOTS (default: the directory sources)
  url:
    allowedHosts: ["docs.example.com", "*.example.org"]  # INGEST_URL_ALLOWED_HOSTS
    allowPrivateNetworks: false   # INGEST_URL_ALLOW_PRIVATE_NETWORKS

extraVolumes:
  - name: docs
    persistentVolumeClaim:
      claimName: ragbox-docs
extraVolumeMounts:
  - name: docs
    mountPath: /data/docs
    readOnly: true
```

List values may also be comma-separated strings. The schedule and startup ingestion are safe with
any `replicaCount`: replicas coordinate through PostgreSQL, so each due time is run once, by one of
them, and a source never runs twice at the same time. See
[Configuration: Several replicas](configuration.md#several-replicas). Triggering runs from
outside instead (e.g. a CronJob calling `POST /api/v1/ingest/run`, with no `schedule`) still
works if you prefer it; it runs the sources that are free, and gets `409 Conflict` if none is.
The chart sets the schedule for all sources: change that of one with [the API](../api/ingestion.md#schedule).

### Runtime settings

[Runtime settings](configuration.md#runtime-settings) changed through the API or the admin UI are
stored in PostgreSQL and work with any `replicaCount`: every replica applies a change within about
5 seconds.

### Extra environment variables

`extraEnv` (a list of `EnvVar`s) and `extraEnvFrom` (a list of `envFrom` sources) add
variables the chart has no value for, e.g. `RAG_RERANKING_STRATEGY` or `JAVA_TOOL_OPTIONS`:

```yaml
extraEnv:
  - name: RAG_RERANKING_STRATEGY
    value: cohere
  - name: COHERE_API_KEY
    valueFrom:
      secretKeyRef:
        name: cohere
        key: api-key
extraEnvFrom:
  - secretRef:
      name: ragbox-extra-env
```

Both apply to the server container and to the migration job (so database settings stay the
same for both). `extraEnv` comes after the chart's variables and `extraEnvFrom` after its
ConfigMap, so a variable set there overrides the chart's. The migration job runs before the
install / upgrade, so anything it references must already exist.

### LLM workload identity

The LLM can sign in with a service account token instead of an API key (see
[Configuration: Workload Identity](configuration.md#llm-workload-identity)). The kubelet writes the token and
renews it; the provider must trust the cluster's OIDC issuer. Embeddings still need their own key.

```yaml
config:
  llm:
    model: openai-compatible/<serving endpoint name>
extraEnv:
  - name: LLM_BASE_URL
    value: https://<workspace>.cloud.databricks.com/serving-endpoints
  - name: LLM_AUTH_IDENTITY_TOKEN_FILE
    value: /var/run/secrets/llm/token
  - name: LLM_AUTH_TOKEN_URL
    value: https://<workspace>.cloud.databricks.com/oidc/v1/token
  - name: LLM_AUTH_CLIENT_ID
    value: <service principal UUID>
  - name: LLM_AUTH_SCOPE
    value: all-apis
extraVolumes:
  - name: llm-identity
    projected:
      sources:
        - serviceAccountToken:
            path: token
            audience: <audience the provider expects>
            expirationSeconds: 3600
extraVolumeMounts:
  - name: llm-identity
    mountPath: /var/run/secrets/llm
    readOnly: true
```

**With SPIFFE**, `spiffe-helper` writes the token instead. It runs beside the server, in the same pod, and shares a volume with it.
Put its settings into a ConfigMap:

```bash
cat > helper.conf <<'EOF'
agent_address = "/spiffe-workload-api/spire-agent.sock"
cert_dir = "/var/run/secrets/llm"
jwt_svids = [{jwt_audience = "<audience the provider expects>", jwt_svid_file_name = "token"}]
EOF
kubectl create configmap spiffe-helper --from-file=helper.conf
```

Keep `config` and `extraEnv` from above, and replace the rest:

```yaml
extraContainers:
  - name: spiffe-helper
    image: ghcr.io/spiffe/spiffe-helper:0.12.4
    args: ["-config", "/etc/spiffe-helper/helper.conf"]
    securityContext:
      allowPrivilegeEscalation: false
      readOnlyRootFilesystem: true
      capabilities:
        drop: ["ALL"]
    volumeMounts:
      - name: spiffe-helper
        mountPath: /etc/spiffe-helper
      - name: spiffe-workload-api
        mountPath: /spiffe-workload-api
        readOnly: true
      - name: llm-identity
        mountPath: /var/run/secrets/llm
extraVolumes:
  - name: spiffe-helper
    configMap:
      name: spiffe-helper
  - name: spiffe-workload-api
    csi:
      driver: csi.spiffe.io
      readOnly: true
  - name: llm-identity
    emptyDir:
      medium: Memory
extraVolumeMounts:
  - name: llm-identity
    mountPath: /var/run/secrets/llm
    readOnly: true
```

The cluster needs a SPIRE agent and its CSI driver, and the pods' service account needs a registration entry in SPIRE. The name of the socket depends on how the agent
is set up. Extra containers run in the pods of the API and of the workers, but not in the migration job, which does not call the LLM.

### Ingress Configuration

Enable ingress with TLS:

```yaml
ingress:
  enabled: true
  className: nginx
  annotations:
    cert-manager.io/cluster-issuer: letsencrypt-prod
  hosts:
    - host: ragbox.example.com
      paths:
        - path: /
          pathType: Prefix
  tls:
    - secretName: ragbox-tls
      hosts:
        - ragbox.example.com
```

### Resource Limits

Configure resource requests and limits:

```yaml
resources:
  requests:
    cpu: 250m
    memory: 512Mi
  limits:
    cpu: 2000m
    memory: 2Gi
```

### Autoscaling

Enable horizontal pod autoscaling:

```yaml
autoscaling:
  enabled: true
  minReplicas: 2
  maxReplicas: 10
  targetCPUUtilizationPercentage: 80
```

PostgreSQL must allow the connections of all servers: with the defaults up to 42 for each, workers included. That is more than the 100 of the bundled PostgreSQL from three
servers on. See [Connection Pooling](../production-deployment.md#connection-pooling) for the sum and how to raise the limit.

### Workers {#workers}

To index documents and run the ingestion schedules on [servers of their own](../production-deployment.md#server-roles):

```yaml
worker:
  enabled: true
  replicaCount: 2
  resources: {}   # empty: the same as `resources`
```

- This adds the deployment `<release>-ragbox-worker`, and gives the existing one the role `api`. Both have the same image, settings, secrets, service account, extra variables and volumes.
- **With an `image.tag` of your own from before server roles**, the workers would be full servers. `helm` cannot check that.
- **First upgrade the image, then enable the workers** in a second `helm upgrade`.
- Workers are not behind the Service or the ingress. The PodDisruptionBudget and `autoscaling` are for the `api` servers only: change `worker.replicaCount` yourself.
- A worker that stops gives its documents back, and another one goes on. `terminationGracePeriodSeconds` applies to it too.

## Full Values Reference

| Parameter | Description | Default |
|-----------|-------------|---------|
| `replicaCount` | Number of API replicas | `2` |
| `worker.enabled` | Separate [workers](#workers) for indexing and ingestion schedules | `false` |
| `worker.replicaCount` | Number of workers | `1` |
| `worker.resources` | Resources of a worker | those of the server |
| `image.repository` | Container image | `ghcr.io/llm4s/rag_in_a_box` |
| `image.tag` | Image tag | `Chart.AppVersion` |
| `config.auth.mode` | Auth mode (open/basic/oauth) | `basic` |
| `config.llm.model` | LLM model | `openai/gpt-4o` |
| `config.embedding.provider` | Embedding provider | `openai` |
| `config.embedding.model` | Embedding model | `text-embedding-3-small` |
| `config.rag.chunkingStrategy` | Chunking strategy | `sentence` |
| `config.rag.topK` | Chunks to retrieve | `5` |
| `postgresql.enabled` | Deploy bundled PostgreSQL + pgvector StatefulSet | `true` |
| `postgresql.persistence.size` | PVC size | `10Gi` |
| `ingress.enabled` | Enable ingress | `false` |
| `secrets.security.jwtSecret` | JWT signing secret (32+ characters) | generated if empty |
| `secrets.security.adminPassword` | Admin password (basic auth, 12+ characters) | generated if empty |
| `postgresql.auth.password` | Bundled PostgreSQL password | generated if empty |
| `secrets.security.apiKey` | Static administrator API key | none |
| `secrets.oauth.clientSecret` | OAuth client secret (oauth mode) | none |
| `config.auth.oauth.*` | OAuth provider, client ID, redirect URI, scopes, admin groups, ... | see values.yaml |
| `config.cors.allowedOrigins` | Origins allowed to call the API from a browser (`*` for any) | same-origin only |
| `config.rateLimit.trustedProxies` | Proxies whose `X-Forwarded-For` is believed | private ranges |
| `config.rateLimit.loginMaxAttempts` | Failed logins per IP and per username per window | `10` |
| `config.queryLog.retentionDays` | Delete query log entries (questions and user ids) older than this many days | kept forever |
| `config.shutdown.timeoutSeconds` | Longest wait for open connections on shutdown | `30` |
| `terminationGracePeriodSeconds` | Keep above the 5s `preStop` sleep plus `config.shutdown.timeoutSeconds` | `45` |
| `config.metrics.enabled` | Enable `/metrics` | `true` |
| `config.metrics.requireAuth` | `/metrics` for administrators only | `true` |
| `config.metrics.port` | Also serve `/metrics` without sign-in on this container port | off |
| `config.logging.format` | `json` or `text` (`LOG_FORMAT`) | `json` |
| `database.migrateOnStart` | Servers apply pending migrations at startup (`DB_MIGRATE_ON_START`) | `true` |
| `migrations.job.enabled` | Run the migrations in a pre-upgrade (and, with an external database's existing secret, pre-install) Job | `false` |
| `ingestion.*` | Ingestion settings (`INGEST_DIR`, `INGEST_SCHEDULE`, `INGEST_URL_ALLOWED_HOSTS`, ...) | unset |
| `extraEnv` / `extraEnvFrom` | Extra variables / envFrom sources for the server and the migration job | `[]` |
| `extraVolumes` / `extraVolumeMounts` | Extra volumes and mounts for the server pod (e.g. documents for `ingestion.dir`) | `[]` |
| `extraContainers` | Extra containers in the server and worker pods (e.g. `spiffe-helper`) | `[]` |

See the [values.yaml](https://github.com/llm4s/rag_in_a_box/blob/main/deploy/helm/ragbox/values.yaml) for all configuration options.

## Upgrading

```bash
helm upgrade ragbox ./deploy/helm/ragbox -f my-values.yaml
```

The bundled PostgreSQL is now version 18. It does not start on the volume of an older version: first
[move the data](../production-deployment.md#postgres-18), or stay on 15 with `postgresql.image.tag: pg15`.

Before you upgrade, read the notes for the image you come from: [`0c8cfdb`](../production-deployment.md#from-0c8cfdb)
(chart 0.5.0) or [`9e5427d`](../production-deployment.md#from-9e5427d) (chart 0.4.0).

## Uninstalling

```bash
helm uninstall ragbox
```

**Note**: PVCs are not deleted automatically. To fully clean up:

```bash
kubectl delete pvc -l app.kubernetes.io/instance=ragbox
```

## Troubleshooting

### Pod not starting

Check the pod logs:

```bash
kubectl logs -l app.kubernetes.io/name=ragbox
```

### Database connection issues

Verify the PostgreSQL service is running:

```bash
kubectl get pods -l app.kubernetes.io/component=postgresql
```

### Health check failures

The API has three health endpoints:

- `/health/live` - Liveness probe
- `/health/ready` - Readiness probe
- `/health` - General health status

Check them directly:

```bash
kubectl exec -it deployment/ragbox -- curl localhost:8080/health/ready
```
