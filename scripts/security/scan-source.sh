#!/bin/sh
# Source security analysis with Semgrep (T106).
#   docker compose --profile security run --rm scan-source
# Uses the Semgrep Registry rule packs below (network access needed to fetch them); metrics
# are off. Exit code 0 with findings; a non-zero exit means the scan itself failed.
set -u
. /workspace/scripts/security/lib.sh

start_scan source
version=$(semgrep --version 2>/dev/null || echo unknown)
cd /workspace
semgrep scan \
  --metrics=off \
  --disable-version-check \
  --config p/default \
  --config p/java \
  --config p/typescript \
  --config p/dockerfile \
  --config p/secrets \
  --exclude node_modules --exclude target --exclude dist --exclude reports \
  --exclude .specify --exclude .claude --exclude .github/skills \
  --json --output "$REPORT_DIR/source.json" \
  --sarif-output "$REPORT_DIR/source.sarif" \
  .
code=$?
finish_scan semgrep "$version" "$code" source.json source.sarif
