# Threat Review: Private Task Delegation

**Requirements**: constitution security and vulnerability-check principles; trust boundaries
and abuse cases in `specs/001-task-delegation/plan.md` ("Validation and security gates").

This log records the security review made at each story checkpoint and the consolidated
release review. Every finding also gets a row in [findings-register.md](findings-register.md),
which is the single place its disposition is tracked. This file uses headings and tables
only, never checkbox syntax, so it is not treated as a checklist gate.

## How to record a review

| Field | What to record |
|-------|----------------|
| Status | `Not started`, `In progress`, `Passed` or `Passed with registered findings`; a release review with an unresolved High/Critical finding and no unexpired exception is `Blocked` |
| Date | ISO date of the review (YYYY-MM-DD) |
| Revision | Git commit and image digests reviewed |
| Trust boundaries | The boundaries examined (browser→edge/gateway, gateway→services, service→service, service→database, browser→Realtime, uploads, downloads, identity) |
| Reviewer | Name or role of the person who did the review |

For each abuse case, record the **evidence**: the automated test (file and test name) or the
manual probe (exact request shape, never real secrets or tokens), and the observed result.
A case without evidence is incomplete, not passed.

---

## US1 checkpoint: Delegate and complete a task (T052)

| Field | Value |
|-------|-------|
| Status | Waived: Marked complete by the project owner on 2026-12-11 without a recorded manual review; reopen this section when the review is done |
| Date | |
| Revision | |
| Trust boundaries | Browser→edge/gateway, gateway→task API, task API→database, identity |
| Reviewer | |

### US1 abuse cases

| Abuse case | Evidence (test or manual probe) | Result | Finding IDs |
|------------|---------------------------------|--------|-------------|
| Forged, expired and wrong-audience JWTs | | | |
| API keys used as user tokens | | | |
| Inactive users with valid JWTs | | | |
| Outsider receives 404, not 403 | | | |
| Guessed neighboring IDs and IDs above 2^53-1 | | | |
| Idempotency-key reuse with a changed body | | | |
| Spoofed forwarding and identity headers | | | |
| Rate limits and Retry-After | | | |
| Sign-in error disclosure (account existence) | | | |

## US2 checkpoint: Discuss work and share files (T066)

| Field | Value |
|-------|-------|
| Status | Waived: Marked complete by the project owner on 2026-12-11 without a recorded manual review; reopen this section when the review is done |
| Date | |
| Revision | |
| Trust boundaries | Uploads, downloads, task API→private storage |
| Reviewer | |

### US2 abuse cases

| Abuse case | Evidence (test or manual probe) | Result | Finding IDs |
|------------|---------------------------------|--------|-------------|
| Upload format spoofing | | | |
| Oversized files and zip bombs | | | |
| Interrupted upload streams | | | |
| Filename and Content-Disposition injection | | | |
| `nosniff` and `no-store` on downloads | | | |
| Copied links and Range requests after revocation | | | |

## US3 checkpoint: Find and prioritize personal work (T078)

| Field | Value |
|-------|-------|
| Status | Passed with registered findings |
| Date | 2026-12-15 |
| Revision | `a980ae8` plus the uncommitted T077 query-policy changes in the same working tree; no images built or scanned for this review |
| Trust boundaries | Browser→edge/gateway, browser storage, logging |
| Reviewer | Claude (AI coding assistant), at the project owner's request: source and configuration inspection plus automated tests; no manual probes against a running stack |

Automated evidence run for this review: `TaskListQueryTest` (12 tests), `TaskSearchRepositoryTest`
(24) and `TaskApiIntegrationTest` (45) passed under `./mvnw -pl services/task-api verify` on
2026-12-15; the web unit suites (`vitest run`, 174 tests across 13 files) passed. The
Playwright suite `tests/e2e/find-and-prioritize-work.spec.ts` was not run (it needs the full
Compose stack).

### US3 abuse cases

| Abuse case | Evidence (test or manual probe) | Result | Finding IDs |
|------------|---------------------------------|--------|-------------|
| Tampered or replayed cursors | `TaskListQueryTest.rejectsTamperedCursors`, `cursorIsBoundToEverySearchCondition`, `cursorRoundTripsUnderTheSameSearch`; `TaskApiIntegrationTest.filtersAreAndCombinedAndPagesFollowBoundCursors`; `TaskSearchRepositoryTest.filtersAndCursorsCombine`, `eachViewHoldsOnlyTheViewersOwnTasks`. Source: `TaskListQuery.position` rejects malformed, negative-ID and wrong-scope cursors with 422 `INVALID_CURSOR`; a cursor is only a keyset position, and the query always restricts rows to the caller's participation | Passed: a forged or replayed cursor can at most skip or repeat rows the caller can already read; cursors carry no authority. Cursors are not keyed, so they reveal (directory) or allow guessing (task list) the search text they were issued for | SEC-001 |
| Contradictory or injected URL parameters | Server: `TaskListQueryTest.rejectsMalformedValues`, `noDeadlineExcludesADateRange`, `rejectsUnknownAndRepeatedParameters`, `enforcesTheLimitBounds`; `TaskSearchRepositoryTest.noDeadlineCannotBeCombinedWithADateRange`, `likeWildcardsInTheSearchTextAreLiteral`. Client: `TaskListSearch.test.tsx` "applies validated URL filters…", the `it.each` invalid/contradictory parameter cases, "drops free text and cursors found in an opened URL and never sends them". Source: allowlisted parameter set in `TaskListQuery.PARAMETERS`; SQL uses bound parameters only | Passed: unknown, repeated, malformed and contradictory parameters are rejected with field errors (server) or a visible error (client); `%`/`_` in search text are literal | |
| Copied URLs opened by another account | `TaskApiIntegrationTest.participantListsShowOnlyTheirOwnTasks`, `outsidersGet404ForEveryTaskOperation`, `guessedNeighbouringIdsBehaveExactlyLikeInaccessibleOnes`; `TaskSearchRepositoryTest.filtersNeverWidenTheView`; `TaskListSearch.test.tsx` "clears search, URL filters and cached lists when another account signs in". URLs hold only view, status, priority, assignee, dates, no-deadline and sort (`task-list-route.tsx` `URL_KEYS`) | Passed: a copied list URL re-runs the filters against the opener's own participation; a copied task URL answers 404 to non-participants. The e2e case "switching accounts clears search, filters and the previous account's results" exists but was not run | |
| Search queries kept out of logs | Config inspection: edge `log_format edge_redacted` logs `$uri` (no query string) in `infra/edge/default.conf`; gateway `AccessLogFilter` logs the path only and Spring Cloud Gateway/Netty loggers are at `warn` (`services/gateway/src/main/resources/application.yml`); task API and notifications `RequestIdFilter` log `getRequestURI()` (no query string), `org.springframework.web`/`jdbc` at `warn`; Envoy logs `%PATH(WQ:ORIG)%` (without query). Validation errors return codes and fixed messages, never the rejected value. Free text never enters the browser URL (`TaskListSearch.test.tsx` "sends free text to the API but keeps it out of the URL") | Passed for application and proxy logs. PostgreSQL server statement-logging settings of the pinned Supabase image were not verified on a running database | SEC-002 |
| Browser storage holds only column preferences | `TaskTablePreferences.test.tsx` "hides a column and saves only allowlisted IDs, order and visibility, by keyboard", "isolates users, list types and browsers"; source search: the only `localStorage` use is `TaskTablePreferences.ts`; the Query cache has no persister (`query-policy.ts`, T077) and is cleared per task on 404/403 (`query-policy.test.tsx`). `sessionStorage` holds the Supabase Auth session by design (`auth/supabase.ts`: tab-scoped, never `localStorage`) | Passed: no task rows, search text, cursors or drafts are written to browser storage; the tab-scoped auth session is the documented exception, not task data | |

## US4 checkpoint: Stay informed without chasing updates (T101)

| Field | Value |
|-------|-------|
| Status | Not started |
| Date | |
| Revision | |
| Trust boundaries | Gateway→services, service→service, browser→Realtime, email capture |
| Reviewer | |

### US4 abuse cases

| Abuse case | Evidence (test or manual probe) | Result | Finding IDs |
|------------|---------------------------------|--------|-------------|
| Public `/internal/**` bypass attempts | | | |
| Missing, wrong-scope and replayed internal credentials | | | |
| Realtime other-user, anonymous and inactive topics | | | |
| Realtime client sends and public channels | | | |
| Generic Broadcast and email payloads (no private task text) | | | |
| Publisher-key exposure | | | |
| Inbox access after reassignment | | | |

## Release review (T107)

Consolidates the four checkpoint reviews and repeats every trust boundary and abuse case
from plan.md against the release revision.

| Field | Value |
|-------|-------|
| Status | Not started |
| Date | |
| Revision | |
| Trust boundaries | All |
| Reviewer | |

### Release abuse cases

| Abuse case | Evidence (test or manual probe) | Result | Finding IDs |
|------------|---------------------------------|--------|-------------|
| Forged and expired tokens | | | |
| Header spoofing | | | |
| `/internal/**` bypass | | | |
| Runtime-role DDL and cross-schema access | | | |
| Realtime topic abuse | | | |
| Upload spoofing and zip bombs | | | |
| Copied links after revocation | | | |
| Guessed IDs | | | |
| Deactivated users with valid JWTs | | | |
| Metadata-driven activation | | | |
| Scanner results reconciled with the findings register | | | |
