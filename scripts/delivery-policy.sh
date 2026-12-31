#!/bin/sh
# Operator command for the global email delivery policy (T100; contracts/delivery.md "Email").
#
#   docker compose --profile tools run --rm delivery-policy email enable-capture
#   docker compose --profile tools run --rm delivery-policy email disable
#   docker compose --profile tools run --rm delivery-policy email status
#
# Options (after the action): --actor NAME   who is making the change (default: $OPERATOR_ACTOR)
#
# Calls the notification service's internal operator API with the operator credential
# ($OPERATOR_TOKEN). The service records the actor and time, advances the policy epoch, and on
# disable suppresses every pending email. `enable-capture` sends only through the local
# synthetic-only capture SMTP; there is no real-email mode. Repeating a change is a no-op.
#
# The token is read from the environment by the HTTP client and is never printed or passed on a
# command line. Exit codes: 0 done, 1 refused or failed, 2 usage error.
set -eu

usage() {
  cat >&2 <<'EOF'
Usage: delivery-policy email {enable-capture|disable|status} [--actor NAME]
EOF
  exit 2
}

[ "$#" -ge 2 ] || usage
[ "$1" = "email" ] || usage
action=$2
shift 2

actor=${OPERATOR_ACTOR:-}
while [ "$#" -gt 0 ]; do
  case "$1" in
    --actor)
      [ "$#" -ge 2 ] || usage
      actor=$2
      shift 2
      ;;
    *) usage ;;
  esac
done

case "$action" in
  enable-capture) method=PUT; mode=capture ;;
  disable) method=PUT; mode=disabled ;;
  status) method=GET; mode= ;;
  *) usage ;;
esac

if [ "$method" = "PUT" ]; then
  if ! printf '%s' "$actor" | grep -Eq '^[A-Za-z0-9._@+-]{1,200}$'; then
    echo "delivery-policy: name the operator with --actor or OPERATOR_ACTOR (letters, digits and . _ @ + -, at most 200)." >&2
    exit 2
  fi
fi

if [ -z "${OPERATOR_TOKEN:-}" ]; then
  echo "delivery-policy: OPERATOR_TOKEN is not set; run the setup tool first." >&2
  exit 1
fi

: "${NOTIFICATIONS_URL:=http://notifications:8080}"

METHOD=$method MODE=$mode ACTOR=$actor exec node --input-type=module -e '
const base = process.env.NOTIFICATIONS_URL.replace(/\/+$/, "");
const url = `${base}/internal/v1/operator/delivery-policy/email`;
const init = {
  method: process.env.METHOD,
  headers: { Authorization: `Bearer ${process.env.OPERATOR_TOKEN}`, Accept: "application/json" },
  signal: AbortSignal.timeout(5000),
};
if (init.method === "PUT") {
  init.headers["Content-Type"] = "application/json";
  init.body = JSON.stringify({ mode: process.env.MODE, actor: process.env.ACTOR });
}
let response;
try {
  response = await fetch(url, init);
} catch (error) {
  console.error(`delivery-policy: the notification service is unreachable (${error.name}). Is the stack running?`);
  process.exit(1);
}
let body = null;
try { body = await response.json(); } catch { /* no JSON body */ }
if (!response.ok) {
  // Problem details carry a generic code and message, never secrets.
  const code = body && typeof body.code === "string" ? body.code : "HTTP_" + response.status;
  const detail = body && typeof body.detail === "string" ? ": " + body.detail : "";
  console.error(`delivery-policy: refused (${response.status} ${code})${detail}`);
  process.exit(1);
}
const s = body ?? {};
const who = s.updatedBy ? ` by ${s.updatedBy}` : "";
if (init.method === "GET") {
  console.log(`email: ${s.mode} (epoch ${s.epoch}, last changed ${s.updatedAt}${who})`);
} else if (s.changed) {
  const suppressed = s.mode === "disabled" ? `; ${s.suppressedPending} pending email(s) suppressed` : "";
  console.log(`email: ${s.mode} (epoch ${s.epoch}, changed ${s.updatedAt}${who})${suppressed}`);
} else {
  console.log(`email: already ${s.mode} (epoch ${s.epoch}); nothing changed`);
}
'
