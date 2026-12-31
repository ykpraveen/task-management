#!/bin/sh
# Shared helpers for the security-profile scanners (T106). POSIX sh; sourced, not executed.
#
# Each scan writes its report and a status file to reports/security/ (ignored by git):
#   reports/security/<scan>.<ext>          the scanner's own SARIF/JSON output
#   reports/security/<scan>.status.json    {scan, tool, version, revision, startedAt,
#                                           finishedAt, exitCode, outcome, reports}
# outcome is "completed" when the scanner ran to the end (with or without findings) and
# "error" when it failed. release-gate treats a missing or "error" status as a failed check.

REPORT_DIR=${REPORT_DIR:-/workspace/reports/security}

# Prints the checked-out commit without needing git in the scanner image.
revision() {
  gitdir=/workspace/.git
  [ -f "$gitdir/HEAD" ] || { echo unknown; return; }
  head=$(cat "$gitdir/HEAD")
  case "$head" in
    "ref: "*)
      ref=${head#ref: }
      if [ -f "$gitdir/$ref" ]; then
        cat "$gitdir/$ref"
      elif [ -f "$gitdir/packed-refs" ]; then
        awk -v r="$ref" '$2 == r { print $1; exit }' "$gitdir/packed-refs"
      else
        echo unknown
      fi
      ;;
    *) echo "$head" ;;
  esac
}

now() { date -u +%Y-%m-%dT%H:%M:%SZ; }

# start_scan NAME: prepares the report directory and remembers the start time.
start_scan() {
  SCAN_NAME=$1
  SCAN_STARTED=$(now)
  mkdir -p "$REPORT_DIR"
  rm -f "$REPORT_DIR/$SCAN_NAME.status.json"
}

# finish_scan TOOL VERSION EXIT_CODE REPORT...: writes the status file and exits with the
# scanner's exit code, so a failed scanner also fails the Compose run.
finish_scan() {
  tool=$1 version=$2 code=$3
  shift 3
  outcome=completed
  [ "$code" -eq 0 ] || outcome=error
  for r in "$@"; do
    [ -s "$REPORT_DIR/$r" ] || { outcome=error; echo "$SCAN_NAME: report $r is missing or empty" >&2; }
  done
  reports=""
  for r in "$@"; do reports="$reports${reports:+,}\"$r\""; done
  printf '{"scan":"%s","tool":"%s","version":"%s","revision":"%s","startedAt":"%s","finishedAt":"%s","exitCode":%s,"outcome":"%s","reports":[%s]}\n' \
    "$SCAN_NAME" "$tool" "$version" "$(revision)" "$SCAN_STARTED" "$(now)" "$code" "$outcome" "$reports" \
    > "$REPORT_DIR/$SCAN_NAME.status.json"
  echo "$SCAN_NAME: $outcome ($tool $version); reports in reports/security/"
  [ "$outcome" = completed ] || exit 1
  exit 0
}
