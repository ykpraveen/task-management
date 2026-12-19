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
