#!/usr/bin/env bash
# Builds examples/custom-server against the published form of the modules, starts it and checks that its
# group lookup decides who sees a document. No model provider is needed: the document is stored, and
# waits to be indexed. Needs Docker, sbt, Java, curl and jq.
#
# It publishes to ~/.ivy2/local under a version of its own, starts its own PostgreSQL, and removes both.
set -euo pipefail
cd "$(dirname "$0")/.."

export RAGBOX_VERSION=0.0.0-custom-server-check
port=${CUSTOM_SERVER_PORT:-18090}
url="http://127.0.0.1:$port"
db="ragbox-custom-server-$$"
tmp=$(mktemp -d)
server=""

finish() {
  status=$?
  if [ -n "$server" ]; then
    kill "$server" 2>/dev/null || true
    wait "$server" 2>/dev/null || true
  fi
  docker rm -fv "$db" >/dev/null 2>&1 || true
  rm -rf "$HOME"/.ivy2/local/org.llm4s/ragbox-{api,core,server}_3/"$RAGBOX_VERSION"
  rmdir "$HOME"/.ivy2/local/org.llm4s/ragbox-{api,core,server}_3 2>/dev/null || true
  if [ "$status" -ne 0 ]; then
    echo "Custom server check FAILED"
    tail -n 100 "$tmp"/*.log || true
  fi
  rm -rf "$tmp"
  exit "$status"
}
trap finish EXIT

fail() { echo "$1"; exit 1; }

# The jars of a classpath that sbt printed, by name
jars() { grep '^/.*\.jar' "$1" | tail -n 1 | tr ':' '\n' | sed 's|.*/||' | sort; }

docker run -d --name "$db" -p 127.0.0.1::5432 -e POSTGRES_PASSWORD=rag pgvector/pgvector:pg18 >/dev/null

sbt -batch publishLocal "export server/Runtime/managedClasspath" > "$tmp/publish.log"
(cd examples/custom-server && sbt -batch "export Runtime/fullClasspath") > "$tmp/build.log"

# The versions the server is built and tested with, security fixes included, must reach whoever uses the modules
missing=$(comm -23 <(jars "$tmp/publish.log") <(jars "$tmp/build.log"))
[ -z "$missing" ] || fail "The example gets other versions of: $missing"
echo "The example has all $(jars "$tmp/publish.log" | wc -l | tr -d ' ') libraries of the server, in the same versions"

until docker exec "$db" pg_isready -q -h 127.0.0.1 -U postgres; do sleep 1; done

# Nothing listens on port 9, so nothing is embedded
env SERVER_HOST=127.0.0.1 SERVER_PORT="$port" DATABASE_URL="postgresql://postgres:rag@$(docker port "$db" 5432)/postgres" \
  API_KEY=check-key AUTH_TRUSTED_PROXY_HEADERS=true \
  EMBEDDING_PROVIDER=ollama EMBEDDING_MODEL=nomic-embed-text EMBEDDING_BASE_URL=http://127.0.0.1:9 \
  java -cp "$(grep '^/.*\.jar' "$tmp/build.log" | tail -n 1)" CustomServer > "$tmp/server.log" 2>&1 &
server=$!
SECONDS=0
until curl -fs -m 5 -o /dev/null "$url/health/live"; do
  kill -0 "$server" 2>/dev/null || fail "The server ended"
  [ "$SECONDS" -lt 60 ] || fail "The server did not start"
  sleep 1
done

api() { curl -fsS -m 30 -H "X-API-Key: check-key" -H "Content-Type: application/json" "$@"; }
api -o /dev/null "$url/api/v1/collections" -d '{"path": "plans", "queryableBy": ["group:engineering"]}'
api -o /dev/null -X PUT "$url/api/v1/documents/plan" -d '{"content": "The plan", "collection": "plans"}'

# The requests name the user only. Which groups they are in, only the lookup knows
sees() { api -H "X-User-Id: $1" "$url/api/v1/documents" | jq -c '[.documents[].id]'; }
[ "$(sees anna)" = '["plan"]' ] || fail "anna, in the group by the lookup, sees $(sees anna)"
[ "$(sees bob)" = '[]' ] || fail "bob, not in the group, sees $(sees bob)"
echo "Custom server check passed"
