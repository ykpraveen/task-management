#!/bin/sh
# Maven and npm dependency vulnerability scan, including transitive dependencies, with Trivy (T106).
#   docker compose --profile security run --rm scan-dependencies
# Trivy resolves each pom.xml's transitive dependencies from Maven Central and reads the root
# package-lock.json, development dependencies included. Network access is needed for the
# vulnerability database and for Maven resolution.
set -u
. /workspace/scripts/security/lib.sh

start_scan dependencies
version=$(trivy --version 2>/dev/null | awk '/^Version:/ { print $2; exit }')
trivy fs \
  --scanners vuln \
  --include-dev-deps \
  --skip-dirs node_modules --skip-dirs '**/node_modules' --skip-dirs '**/target' --skip-dirs reports \
  --exit-code 0 \
  --format json \
  --output "$REPORT_DIR/dependencies.json" \
  /workspace
code=$?
finish_scan trivy "${version:-unknown}" "$code" dependencies.json
