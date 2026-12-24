#!/usr/bin/env bash
# The requests of docs/getting-started/quickstart.md against a running server: add a document, ask a
# question, and get an answer that cites the document. Used by quickstart-check.sh and
# kubernetes-check.sh. Needs curl and jq.
set -euo pipefail
cd "$(dirname "$0")/.."

url=${1:?Usage: $0 <url of the server>}
quickstart=docs/getting-started/quickstart.md

fail() { echo "$1"; exit 1; }

# Runs the first bash block of a section of the quickstart, against this server
documented() {
  local step
  step=$(awk -v heading="## $1" '/^## /{s = $0 == heading} s && /^```$/{exit} c && s; s && /^```bash$/{c = 1}' "$quickstart" |
    sed "s|http://localhost:8080|$url|g")
  [ -n "$step" ] || fail "No bash block under '## $1' in $quickstart"
  bash -ec "$step"
}

documented "Verify"
echo
added=$(documented "Add a Document")
echo "Document: $added"
answer=$(documented "Ask a Question")
echo "Answer: $answer"
jq -en --argjson added "$added" --argjson answer "$answer" \
  '$answer | .contexts[.citations[0] - 1].documentId == ($added.documentId | strings)' >/dev/null 2>&1 ||
  fail "The answer does not cite the added document"
