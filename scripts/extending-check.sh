#!/usr/bin/env bash
# Checks one of the two ways to add code of your own (docs/EXTENDING.md), with a group lookup that decides
# who sees a document:
#   custom-server  builds examples/custom-server against the published form of the modules, and starts it
#   extension      builds examples/extension, and starts the real image with its jar
# No model provider is needed: the document is stored, and waits to be indexed. Needs Docker, sbt, Java,
# curl and jq.
#
# It publishes to ~/.ivy2/local under a version of its own, starts its own containers, and removes them.
set -euo pipefail
cd "$(dirname "$0")/.."

what=${1:-}
case "$what" in custom-server | extension) ;; *) echo "Usage: $0 custom-server|extension"; exit 2 ;; esac

export RAGBOX_VERSION=0.0.0-extending-check
db="ragbox-extending-$$"
image="ragbox-extending-check:$$"
tmp=$(mktemp -d)
server=""

finish() {
  status=$?
  if [ -n "$server" ]; then
    kill "$server" 2>/dev/null || true
    wait "$server" 2>/dev/null || true
  fi
  docker rm -fv "$db" >/dev/null 2>&1 || true
  docker rmi "$image" "$image-base" >/dev/null 2>&1 || true
  rm -rf "$HOME"/.ivy2/local/org.llm4s/ragbox-{api,core,server}_3/"$RAGBOX_VERSION"
  rmdir "$HOME"/.ivy2/local/org.llm4s/ragbox-{api,core,server}_3 2>/dev/null || true
  if [ "$status" -ne 0 ]; then
    echo "The check of the $what FAILED"
    tail -n 100 "$tmp"/*.log || true
  fi
  rm -rf "$tmp"
  exit "$status"
}
trap finish EXIT

fail() { echo "$1"; exit 1; }

# The jars of a classpath that sbt printed, by name
jars() { grep '^/.*\.jar' "$1" | tail -n 1 | tr ':' '\n' | sed 's|.*/||' | sort; }

# 8080 is for the image, which shares the network of this container
docker run -d --name "$db" -p 127.0.0.1::5432 -p 127.0.0.1::8080 -e POSTGRES_PASSWORD=rag pgvector/pgvector:pg18 >/dev/null

# Nothing listens on port 9, so nothing is embedded
settings=(API_KEY=check-key AUTH_TRUSTED_PROXY_HEADERS=true
  EMBEDDING_PROVIDER=ollama EMBEDDING_MODEL=nomic-embed-text EMBEDDING_BASE_URL=http://127.0.0.1:9)
until_db_ready() { until docker exec "$db" pg_isready -q -h 127.0.0.1 -U postgres; do sleep 1; done; }

if [ "$what" = custom-server ]; then
  sbt -batch publishLocal "export server/Runtime/managedClasspath" > "$tmp/publish.log"
  (cd examples/custom-server && sbt -batch "export Runtime/fullClasspath") > "$tmp/build.log"

  # The versions the server is built and tested with, security fixes included, must reach whoever uses the modules
  missing=$(comm -23 <(jars "$tmp/publish.log") <(jars "$tmp/build.log"))
  [ -z "$missing" ] || fail "The example gets other versions of: $missing"
  echo "The example has all $(jars "$tmp/publish.log" | wc -l | tr -d ' ') libraries of the server, in the same versions"

  until_db_ready
  port=${CUSTOM_SERVER_PORT:-18090}
  env SERVER_HOST=127.0.0.1 SERVER_PORT="$port" DATABASE_URL="postgresql://postgres:rag@$(docker port "$db" 5432)/postgres" \
    "${settings[@]}" java -cp "$(grep '^/.*\.jar' "$tmp/build.log" | tail -n 1)" CustomServer > "$tmp/server.log" 2>&1 &
  url="http://127.0.0.1:$port"
else
  sbt -batch api/publishLocal > "$tmp/publish.log"
  rm -rf examples/extension/target/scala-*/*.jar
  (cd examples/extension && sbt -batch package) > "$tmp/build.log"
  # The builder may be one that does not see local images, but the Docker context's own does
  docker buildx build --load -t "$image-base" . > "$tmp/image.log" 2>&1
  sed "s|^FROM .*|FROM $image-base|" examples/extension/Dockerfile |
    docker buildx build --builder "$(docker context show)" --load -t "$image" -f - examples/extension >> "$tmp/image.log" 2>&1

  until_db_ready
  docker run --rm --network "container:$db" --read-only --tmpfs /tmp \
    -e DATABASE_URL=postgresql://postgres:rag@127.0.0.1:5432/postgres $(printf -- '-e %s ' "${settings[@]}") \
    -e GROUP_LOOKUP=example-directory -e EXAMPLE_ENGINEERS=anna "$image" > "$tmp/server.log" 2>&1 &
  url="http://$(docker port "$db" 8080)"
fi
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

if [ "$what" = extension ]; then
  listed=$(api "$url/api/v1/visibility/config" | jq -c '.extensions[] | [.kind, .name, .version, .inUse]')
  [ "$listed" = '["groupLookup","example-directory","1.0.0",true]' ] || fail "Administrators see the extensions: $listed"
fi
echo "The check of the $what passed"
