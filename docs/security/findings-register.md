# Security Findings Register

The single tracked list of security findings from manual reviews
([threat-review.md](threat-review.md)) and from scanners (source, dependency, secret and
image scans). Every finding keeps its row after it is resolved. This file uses headings and
tables only.

## Fields

| Field | Meaning |
|-------|---------|
| ID | `SEC-NNN`, assigned in order and never reused |
| Source | `Manual review (<checkpoint task>)` or the scanner name and version |
| Severity | `Critical`, `High`, `Medium`, `Low` or `Informational` |
| Component | Service, module or path, plus the package and version or image digest where relevant |
| Evidence | Test name, probe description or scanner rule ID and report path; never secrets or tokens |
| Disposition | `Open`, `Fixed in <commit>`, `False positive` with a reason, or `Accepted` |
| Exception | For an accepted High or Critical finding only: rationale, owner, expiry date (YYYY-MM-DD) and mitigation |

An unresolved High or Critical finding without an unexpired exception blocks release.

## Findings

| ID | Source | Severity | Component | Evidence | Disposition | Exception |
|----|--------|----------|-----------|----------|-------------|-----------|
| SEC-001 | Manual review (T078) | Low | `services/task-api`: `RequestValues.cursor`, `TaskListQuery.scope`, `TaskController.users` | `TaskListQuery.scope` binds task-list cursors with an unkeyed SHA-256 of the search fingerprint, which includes the free text, so text can be confirmed or guessed offline from a cursor; the directory cursor embeds `users:<normalized search text>` in plain base64url. Cursors travel only in API query strings, which no proxy or service logs (see SEC-002 for the database), so exposure needs the request itself (devtools, HAR, a TLS-terminating proxy). Fix: bind the scope with an HMAC under a server-side key, or store no derivative of the text | Open | |
| SEC-002 | Manual review (T078) | Informational | Pinned Supabase PostgreSQL image (`infra/supabase/compose.yaml`) | Repository config sets no `log_statement`, `log_min_duration_statement` or `log_parameter_max_length*`; the image defaults were not checked on a running database, so it is unverified whether slow or failed search statements are logged with their bound parameters (search text). Check with `SHOW` on the running `db` service during the release review (T107) | Open | |
| SEC-003 | Manual review (T101) | Low | `services/notifications`: `OperatorPolicyController`, `OperatorDeliveryController`; `scripts/delivery-policy.sh` | The `actor` recorded with an email-policy change or a replay is declared by the caller (`--actor`/`OPERATOR_ACTOR`, defaulting to the host user name); every operator shares one `OPERATOR_TOKEN`, so the audit trail shows who claimed to act, not an authenticated identity. Changes still require the operator credential (`ApiBoundaryTest.protectsTheOperatorPolicyAndReplaySurfaces`). Fix: per-operator credentials, or derive the actor from the authenticated principal | Open | |
| SEC-004 | Manual review (T101) | Low | `services/task-api` and `services/notifications` internal callers (`InternalServiceSecurity`, `TaskApiClientConfiguration`) | Internal credentials are static bearer secrets (at least 16 characters, one per caller with explicit scopes) without expiry, audience binding or replay protection: a token captured from the private network or a container environment can be replayed until rotated. Mitigations in place: `/internal/**` is never routed publicly (`GatewayIntegrationTest.deniesPathsOutsideTheAllowlist`), user tokens are refused internally (`ApiBoundaryTest.doesNotAcceptUserTokensInternally`, both services), scopes are enforced per caller (task-api `ApiBoundaryTest.enforcesExplicitScopesPerCaller`), tokens are not logged. Fix: short-lived signed service tokens or mTLS; document rotation (re-run setup) in README (T102) | Open | |
| SEC-005 | Manual review (T101) | Medium | Realtime authorization on the pinned images (`supabase/realtime:v2.143.3`, Envoy gateway, `infra/supabase/migrations/V3__realtime_private_inbox.sql`) | Realtime authorization is proven at the SQL level only: `RealtimeInboxPolicyPostgresTest` runs the real migration over stand-ins for `realtime.messages`, `realtime.topic()` and `_realtime.tenants`. Not yet run on the pinned images: an end-to-end join, receipt of a published hint, refused other-user/anonymous/public joins, refused client Broadcast/Presence sends, and the tenant cache picking up `private_only`. contracts/delivery.md requires these end-to-end tests. Planned for the quickstart acceptance matrix (T108) | Open | |
| SEC-006 | Manual review (T101) | Medium | `SUPABASE_SECRET_KEY` in `compose.yaml` (task-api, notifications, demo-users, api-gw) | The self-hosted baseline has one secret API key; the gateway translates it to the service-role JWT, which carries Storage, Auth admin and Realtime Broadcast power and bypasses RLS. The notification service needs only Broadcast but holds the full key, so a compromised notification container could also read every attachment through Storage, and a compromised task-api could publish Broadcasts. Mitigations: the key is server-only (never in `config.json` or the web image), only the `apikey` header is sent, `RealtimeProperties`/`RealtimePublisher.toString` redact it (`RealtimePublisherTest.neverShowsTheKey`), the publisher refuses any URL but the gateway's broadcast route. Fix: separate keys per capability if a later Supabase baseline supports them; include the key in rotation checks (T106) | Open | |
