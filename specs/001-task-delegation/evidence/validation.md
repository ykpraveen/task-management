# Validation Evidence: Private Task Delegation (T108)

**Date**: 2026-12-31
**Revision**: `417c18c` plus the uncommitted T107–T110 changes in the working tree (listed at the end)
**Run by**: Claude (AI coding assistant) at the project owner's request, on the owner's machine
**Guide**: [quickstart.md](../quickstart.md)

This log records what was run, what it showed, and what was **not** run or is blocked. It
uses headings and tables only, never checkbox syntax. No secret, password or token value
appears here. Tokens were obtained inside the session and discarded.

## Environment

| Check | Command | Result |
|-------|---------|--------|
| Docker daemon | `docker info` | Usable. Server 29.5.2 on Colima (Ubuntu 24.04.4, aarch64, 4 CPUs, 7.7 GiB) |
| Docker CLI | `docker version` | Client 29.10.2, server 29.5.2 |
| Compose | `docker compose version` | 5.8.1 |
| Host | — | macOS (Darwin 27.0.0), so the Windows/WSL fallback did not apply |
| Configuration | `docker compose config -q` (all profiles) | Valid. Published ports: `web` 127.0.0.1:8080, `studio` 127.0.0.1:54323 (admin profile), `email-capture` 127.0.0.1:54324 (email-capture profile); nothing else is published. Data volumes: `supabase-db-data`, `supabase-db-config`, `supabase-storage-data` |

## Start, health and identity

| Step | Command | Result |
|------|---------|--------|
| Start | `docker compose up --build --wait` | All services healthy |
| Health | `curl http://localhost:8080/healthz` | `{"status":"UP"}` (gateway readiness through the edge) |
| Demo users | `docker compose --profile tools run --rm demo-users` | Updated the four demo accounts |
| Identity drift | `docker compose --profile tools run --rm identity-reconcile --check` | `checked=54 drifted=0 orphaned=0` |
| Migrations | `docker compose --profile tools run --rm check-migrations` | OK: task-api V1–V4, notifications V1–V2, bootstrap V1–V3; unique, gap-free and unchanged |

## Automated suites

| Suite | Command | Result |
|-------|---------|--------|
| Unit and integration | `docker compose --profile test run --rm test-unit` | **Passed** on the final run. Web typecheck, Vitest 29 + 198 (vitest-axe included). Java `./mvnw -B verify` in Linux with Testcontainers PostgreSQL: gateway 61, task API 468, notifications 186, identity tools 28. The first two runs failed, and the failures were fixed (see "Defects found and fixed") |
| Contract | `docker compose --profile test run --rm test-contract`, plus the 2 `@stack` cases on the host with `STACK_CONTROL` | **Passed**: 8 container cases and 2 stack cases (gateway restart, inactive account) against the pinned Realtime, Auth and Envoy images |
| End to end | `docker compose --profile test run --rm test-e2e`, gateway limits raised for the run (README, "Tests and security checks") | **Passed**: 42 of 42 (14 tests each in Chromium, Firefox and WebKit), with axe |
| Performance (SC-005) | `docker compose --profile test run --rm test-performance` at the **default** gateway limits | **Passed** twice. Seed: 50 users × 1,000 accessible tasks. 50 constant VUs for 3 minutes, 6,000 requests, 0 failed, 0 rate-limited. p95 by action on the second run: detail 30.66 ms, filter 33.01 ms, list 41.51 ms, search 41.48 ms (threshold 2,000 ms). Summary in `reports/performance/summary.json` |
| Reminder matrix (SC-004) | Part of `test-unit`: `ReminderMatrixTest.everyEligibleReminderArrivesOnceWithinFiveMinutesAndNothingElseArrives` | **Passed**: 100 parameterized cases on a controllable clock |
| Secrets | `docker compose --profile security run --rm scan-secrets` | Completed (Gitleaks v8.30.1, 16 commits): 1 finding, SEC-007 (false positive) |
| Source | `… scan-source` | Completed (Semgrep 1.190.0, 645 rules, 287 files): 0 findings, 1 partial-parse warning |
| Dependencies | `… scan-dependencies` | Completed (Trivy 0.77.0, Maven and npm with transitive and dev dependencies): 0 findings |
| Images | `… scan-images` | Completed (Trivy 0.77.0): the 7 locally built images have 0 findings; the 8 pinned upstream images have open Critical/High findings (SEC-013 to SEC-020) |
| Release gate | `docker compose --profile tools run --rm release-gate` | **Failed, as expected** (35 failing checks). All four scans pass the completeness checks and the register's reviewed revision matches. It fails because (1) the working tree differs from the scanned commit `417c18c` outside the register, (2) SEC-013 to SEC-020 are open Critical/High without an exception, and (3) the per-CVE matches for SEC-019 and SEC-020 |

## Quickstart scenarios

| Scenario | Evidence | Result |
|----------|----------|--------|
| 1 Create, describe, comment, attach; outsider cannot discover | E2E `delegate-complete-task.spec.ts` and `discuss-and-share-files.spec.ts` (three browsers); live probes in threat-review.md (outsider gets 404 for the task and every sub-resource) | Passed |
| 2 Deadline, progress, block, request, approve, Done; cancel and reopen | E2E `delegate-complete-task.spec.ts`: both long flows, including decline and withdraw, and history in order | Passed after the deadline-request fix (D3) |
| 3 Two sessions, refresh within 15 s, generic hints, badge from HTTP | E2E `find-and-prioritize-work.spec.ts` (refresh without focus moves or announcements; draft kept); contract "an active user receives a generic hint on their own private topic and reconciles over HTTP"; web `NotificationInbox.test.tsx`, `realtime.test.ts`. The browser-level `@stack` file `notification-recovery.spec.ts` did not run (see "Blocked or not executed") | Passed, except the browser recovery flows |
| 4 Reassignment; copied URL and range request fail for the former assignee | E2E `discuss-and-share-files.spec.ts`; `TaskContentIntegrationTest.aFormerAssigneeIsDeniedNewPlainAndRangeRequestsOnACopiedUrl` | Passed |
| 5 Stale version, idempotency, interrupted upload, bad files, inactive user, invalid token, empty search, failed dependencies | Unit and integration suites; E2E rejection and retry steps; live token and inactive-user probes; live failed-dependency probe | Passed after the failed-dependency fix (D1, SEC-023) |
| 6 Columns by keyboard, reload, reset; URLs without free text | E2E `find-and-prioritize-work.spec.ts` | Passed |
| 7 Dirty forms during background updates; stale results; storage holds only preferences | E2E `find-and-prioritize-work.spec.ts`, web unit suites (`query-policy.test.tsx`, `TaskForm.test.tsx`) | Passed |
| 8 Realtime authorization | Contract suite (10 cases) on the pinned images | Passed |
| 9 Sign in, out, switch; deep links; session scope; profile time zone | E2E `sign-in.spec.ts` | Passed |
| 10 Deactivation and reconcile | Live: ban → directory inactive, JWT refused with 401, gone from search; unban restores. Reconcile: a hand-made directory drift (display name and `active` changed by the bootstrap superuser; `postgres` itself was denied) → `--check` exit 2 `drifted=1` → `--repair` → `--check` exit 0 `drifted=0`, row restored | Passed |

## Crash, persistence and delivery (live)

Script: `reports/debug/crash-delivery.sh` (ignored directory), run against the stack.

| Step | Observation |
|------|-------------|
| `docker compose stop notifications` | Task creation returned 201, and the assignee could read the task (200). One history row and a `task_assigned` outbox row were `pending`; no notification row yet |
| Inbox while notifications is stopped | First run: **500** with Spring's default body (defect D1). After the fix: 503 `DEPENDENCY_UNAVAILABLE` `application/problem+json` |
| `docker compose start notifications` | Inbox caught up in 12 s on the first run and 28 s on the second (bound: 5 minutes). Outbox `acknowledged`; exactly 1 notification; 0 duplicates 20 s later; the task appears in the assignee's unread list |
| `docker compose stop realtime` | Inbox polling 200; a comment posted (201) still produced its notification |
| `docker compose start realtime` | Inbox 200 with the new count. Client rejoin and reload after missed hints: contract `@stack` "the client rejoins after the gateway restarts and missed hints are reconciled over HTTP" (passed on the host). The browser-level E2E version did not run |
| `docker compose down` then `docker compose up -d --wait` (never `-v`) | All counts identical before and after: users 54, directory 55, tasks 26,212 (max ID 26,212), history 1,704, comments 72, ready attachments 131, storage objects 131, notifications 26,643. The three data volumes were kept; `/healthz` UP |
| Read state across recreation | Marked notification 26,643 read through the API (200), then a second `down`/`up --wait`: `read_at` unchanged |
| Reminder catch-up after downtime | Automated: `OutboxReminderServiceTest.afterDowntimeOnlyTheOverdueReminderIsGenerated`; worker crash and lease tests `NotificationConsumerPostgresTest.workCommittedBeforeACrashIsStillClaimableAndNotDuplicatedByRedelivery`, `anAbandonedLeaseIsReclaimedWithANewTokenAndFencesTheOldOne`; `AttachmentServiceTest.aStageAbandonedByACrashIsInProgressUntilItTimesOutAndThenRestarts` |
| Disabled email and recovery | Automated: `NotificationConsumerPostgresTest.emailIsDisabledByDefaultSoNoEmailWorkIsCreated`; `NotificationWorkerPostgresTest.onlyEventsInsideTheEnabledEpochGetEmailAndDisablingSuppressesPendingEmail`, `reEnablingNeverRevivesSuppressedOrOldEpochWork`; `EmailDeliveryServiceTest.anAmbiguousSubmissionIsUnknownNotRetryable` |

## IDs above 2^53-1

Not exercised on the live stack: the demo sequence is at about 26,000, and advancing it past
2^53 would permanently change the demo data (the quickstart forbids resetting demo sequences
for fixtures). Covered by automated tests on real PostgreSQL and in the clients:
`NotificationConsumerPostgresTest` and `NotificationIntegrationTest` (task and event IDs
9,007,199,254,740,993 and above), `TaskApiIntegrationTest.idsAbove2To53AreParsedExactlyAndStillRequireAccess`
(2^53, 2^53+1 and the int64 maximum), `GatewayIntegrationTest.routesTaskAndUserPathsToTheTaskApi`
(routes `/tasks/9007199254740993/comments` unchanged), `realtime.test.ts` and the web API
helpers (decimal strings, no `Number` conversion), and the sequence tests in
`TaskRepositoryPostgresTest` (generated keys, rollback gaps, concurrency, no reseeding by the
runtime role).

## Defects found and fixed during validation

| ID | Defect | Fix | Evidence |
|----|--------|-----|----------|
| D1 | The gateway answered 500 (generic body) when an upstream was down; the contract requires 503 `DEPENDENCY_UNAVAILABLE` | `UpstreamUnavailableHandler` (SEC-023) | `UnavailableUpstreamTest` (2 tests); live probe 503 |
| D2 | The edge doubled `X-Content-Type-Options` (and would have doubled CSP and Referrer-Policy) on proxied responses | `proxy_hide_header` for the three headers (SEC-024) | E2E header assertion |
| D3 | Withdrawing a deadline request right after submitting it failed with a stale version: submitting advances the task version, but the page kept the old one | `DeadlineRequestPanel` reloads the task before showing the new request | `TaskDetails.test.tsx` "withdraws right after submitting with the version the submission advanced to"; E2E |
| D4 | A notification-count announcement could replace the user's own outcome in the live region | Count messages wait `OUTCOME_HOLD_MS` after an outcome (A11Y-R02) | `primitives.test.tsx`; E2E |
| D5 | 320 CSS px reflow failure; "New task" missing from the main navigation | CSS `min-width: 0` and a table scroll region; nav link restored (A11Y-R01, R03) | E2E reflow and navigation |
| D6 | The attachment bucket was not provisioned on a fresh stack, so every upload failed with 503 | `db-bootstrap` creates the private `task-attachments` bucket (10 MB limit) idempotently | Bucket row `task-attachments\|f\|10000000`; E2E uploads |
| D7 | Test-only: `GatewayIntegrationTest` stub WebSocket closed before the proxied frame arrived (intermittent); `NotificationWorkerPostgresTest` compared nanosecond and microsecond instants on Linux | Stub stays open until the client leaves; test instant truncated to microseconds | Three consecutive gateway runs; final `test-unit` green |
| D8 | Test-only: E2E locators matched history text as well as the field, and helpers assumed list links in the main navigation | Exact matches; `openTaskList`; shortest-direction tabbing; an explicit wait for the re-sorted list | E2E 42 of 42 |

## Blocked or not executed

| Check | Status | Reason |
|-------|--------|--------|
| `release-gate` | **Fails** | Uncommitted changes since the scanned commit, and SEC-013 to SEC-020 (pinned upstream Supabase, Envoy and Mailpit images) are open Critical/High without a maintainer exception. Claude does not grant exceptions |
| CI pipeline (`.github/workflows/ci.yml`) | **Not executed** | Never pushed or run on GitHub; only validated as YAML. Its jobs mirror the local commands above |
| Multi-arch image builds | **Not executed** | Only the host architecture (arm64) was built locally; the CI `images` job (buildx, amd64 and arm64) has not run |
| Manual keyboard and screen-reader release review | **Waived** by the project owner (evidence/accessibility.md); not performed | — |
| E2E `@stack` recovery (`notification-recovery.spec.ts`: worker crash recovered exactly once within five minutes, obsolete reminders not delivered, polling while Realtime is down) | **Not executed** | Runs from the host (`npm run test:e2e:recovery`). The host's Playwright browser cache holds build 1243, but the installed Playwright 1.64.1 needs 1248, so the browser failed to launch before any step. Nothing was installed. The same behaviours are covered by the live crash script above and by the worker tests, not by this browser suite |
| Safari (not WebKit) | **Not executed** | Playwright WebKit only |
| Email capture end to end | **Not executed live** | The `email-capture` profile was not started in this session; email behaviour is covered by the automated tests listed above |
| Live IDs above 2^53-1 | **Not executed live** | See above; automated coverage only |
| Token refresh, expiry and key rotation on the pinned images | **Partly**: refresh passes (contract "the channel stays authorized across a token refresh"); signing-key rotation was not exercised | — |

## Uncommitted changes at the time of this run

`apps/web/src/a11y/LiveRegion.tsx`, `apps/web/src/a11y/primitives.test.tsx`, `apps/web/src/app.tsx`,
`apps/web/src/features/tasks/DeadlineRequestPanel.tsx`, `apps/web/src/features/tasks/TaskDetails.test.tsx`,
`apps/web/src/styles/app.css`, `compose.yaml`, `infra/database/bootstrap/run.sh`, `infra/edge/default.conf`,
`services/gateway/src/main/java/com/example/gateway/web/UpstreamUnavailableHandler.java` (new),
`services/gateway/src/test/java/com/example/gateway/UnavailableUpstreamTest.java` (new),
`services/gateway/src/test/java/com/example/gateway/GatewayIntegrationTest.java`,
`services/notifications/src/test/java/com/example/notifications/worker/NotificationWorkerPostgresTest.java`,
`tests/e2e/*.spec.ts`, `tests/e2e/support/keyboard.ts`, `.github/workflows/ci.yml`, `README.md`, and the docs
and evidence files.
