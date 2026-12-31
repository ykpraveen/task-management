#!/bin/sh
# Release gate (T106; plan.md "Security", constitution IV).
#   docker compose --profile tools run --rm release-gate
#
# Fails (exit 1) when:
#   - any required scan (secrets, source, dependencies, images) is missing or failed;
#   - the scans ran on another revision than the checked-out tree (only changes to
#     docs/security/findings-register.md are allowed since the scanned revision);
#   - docs/security/findings-register.md is stale: its "Reviewed revision" is not the scanned
#     revision, or a scanner finding has no register row;
#   - a High or Critical finding is unresolved without an accepted, unexpired exception.
# Prints each check and its result; never prints report contents beyond IDs and paths.
set -eu
cd "$(dirname "$0")/.."
exec node scripts/lib/release-gate.mjs "$@"
