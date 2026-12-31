#!/bin/sh
# Secret detection over the full git history with Gitleaks (T106).
#   docker compose --profile security run --rm scan-secrets
# Scans committed history only, so the ignored local `.env` is never read. Findings are
# redacted in the report; triage each one into docs/security/findings-register.md.
set -u
. /workspace/scripts/security/lib.sh

start_scan secrets
git config --global --add safe.directory /workspace 2>/dev/null || true
version=$(gitleaks version 2>/dev/null || echo unknown)
gitleaks git /workspace \
  --redact \
  --no-banner \
  --exit-code 0 \
  --report-format json \
  --report-path "$REPORT_DIR/secrets.json"
code=$?
finish_scan gitleaks "$version" "$code" secrets.json
