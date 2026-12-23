#!/usr/bin/env bash
# Follows docs/getting-started/quickstart.md (Docker Compose) with a fake model provider: start,
# add a document, ask a question, get an answer that cites the document. Also fails when the server
# is slow to become ready or the image has grown too large. Needs Docker, curl and jq.
#
# It uses its own compose project, a free port and its own settings file, so it touches neither a
# running ragbox nor your .env, and it removes what it created.
set -euo pipefail
cd "$(dirname "$0")/.."

max_ready_seconds=120
max_image_mb=650

quickstart=docs/getting-started/quickstart.md
tmp=$(mktemp -d)
export QUICKSTART_ENV_FILE="$tmp/env"
# The documented curl calls, without a progress meter in the log
export CURL_HOME="$tmp"
printf 'silent\nshow-error\n' > "$tmp/.curlrc"

compose() {
  docker compose -p "ragbox-quickstart-$$" --env-file "$QUICKSTART_ENV_FILE" \
    -f docker-compose.yml -f scripts/quickstart-check.compose.yml "$@"
}

finish() {
  status=$?
  if [ "$status" -ne 0 ]; then
    echo "Quickstart check FAILED. Containers and logs:"
    compose ps -a || true
    compose logs --no-color --tail 200 || true
  fi
  compose down -v --rmi local >/dev/null 2>&1 || echo "Could not remove project ragbox-quickstart-$$"
  rm -rf "$tmp"
  exit "$status"
}
trap finish EXIT

fail() { echo "$1"; exit 1; }

# Runs the first bash block of a section of the quickstart, against this server
documented() {
  awk -v heading="## $1" '/^## /{s = $0 == heading} s && /^```$/{exit} c && s; s && /^```bash$/{c = 1}' "$quickstart" |
    sed "s|http://localhost:8080|$url|g" > "$tmp/step.sh"
  [ -s "$tmp/step.sh" ] || fail "No bash block under '## $1' in $quickstart"
  bash -e "$tmp/step.sh"
}

# The documented settings, plus the provider's address
sed 's/^OPENAI_API_KEY=$/OPENAI_API_KEY=fake-key/' .env.example > "$QUICKSTART_ENV_FILE"
cat >> "$QUICKSTART_ENV_FILE" <<EOF
LLM_BASE_URL=http://provider:18081/v1
EMBEDDING_BASE_URL=http://provider:18081/v1
EOF

compose up -d --build

# From here, so that the time to build and pull the images does not count
SECONDS=0
url="http://$(compose port api 8080)"
until curl -fsS -m 5 -o /dev/null "$url/health/ready" 2>/dev/null; do
  [ "$SECONDS" -lt "$max_ready_seconds" ] || fail "Not ready after $max_ready_seconds s"
  sleep 1
done
echo "Ready after $SECONDS s (limit $max_ready_seconds s)"

# The unpacked files: 'docker image inspect' reports another size with another image store
image_mb=$(($(docker export "$(compose ps -q api)" | wc -c) / 1000000))
echo "Image size $image_mb MB (limit $max_image_mb MB)"
[ "$image_mb" -le "$max_image_mb" ] || fail "The image is too large"

documented "Verify"
echo
added=$(documented "Add a Document")
echo "Document: $added"
answer=$(documented "Ask a Question")
echo "Answer: $answer"
jq -en --argjson added "$added" --argjson answer "$answer" \
  '$answer | .contexts[.citations[0] - 1].documentId == ($added.documentId | strings)' >/dev/null 2>&1 ||
  fail "The answer does not cite the added document"
echo "Quickstart check passed"
