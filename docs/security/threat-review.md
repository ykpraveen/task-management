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
| Status | Passed with registered findings |
| Date | 2026-12-31 |
| Revision | `f4e7497` plus the uncommitted T092–T101 changes in the same working tree; no images built or scanned for this review |
| Trust boundaries | Browser→edge/gateway, gateway→services, service→service (notifications→task API), operator→notifications, notifications→Supabase gateway→Realtime, browser→Realtime, service→database, email capture |
| Reviewer | Claude (AI coding assistant), at the project owner's request: source and configuration inspection plus automated tests; no manual probes against a running stack |

Automated evidence run for this review on 2026-12-31: `./mvnw -pl services/notifications verify`
(100 unit tests including `RealtimePublisherTest` 21 and `ApiBoundaryTest` 12; 85 integration
tests including `NotificationIntegrationTest`, `NotificationConsumerPostgresTest` and
`NotificationWorkerPostgresTest` 18), `./mvnw -pl services/gateway verify` (84),
`./mvnw -pl tools/identity verify` (28, including `RealtimeInboxPolicyPostgresTest` 9), and the
web unit suites (`vitest run`, 15 files) including `realtime.test.ts` and
`NotificationInbox.test.tsx`. Nothing was run against the pinned Supabase images (SEC-005).

### US4 abuse cases

| Abuse case | Evidence (test or manual probe) | Result | Finding IDs |
|------------|---------------------------------|--------|-------------|
| Public `/internal/**` bypass attempts | `GatewayIntegrationTest.deniesPathsOutsideTheAllowlist` (GET, POST and PUT to `/internal/v1/outbox/claim`, `/internal/v1/authorization/check`, `/internal/v1/operator/delivery-policy/email`, `/internal/v1/operator/delivery-work/1/replay`, `/realtime/v1/api/broadcast`, `/realtime/v1/api/tenants` all 404) and `deniesUnroutedApiPathsEvenWithAValidToken`. Config: the gateway has an allowlist and no catch-all or `/internal/**` route; the edge (`infra/edge/default.conf`) proxies only `/api/v1/`, `/auth/v1/` and the exact `/realtime/v1/websocket`, and everything else falls to static files. Services: notifications and task-api `ApiBoundaryTest.rejectsPublicRequestsCarryingInternalHeaders` (spoofed `X-Internal-Caller` on public routes is refused) | Passed: no public route reaches an internal endpoint or the Broadcast REST API | |
| Missing, wrong-scope and replayed internal credentials | Notifications `ApiBoundaryTest.requiresInternalCredentials`, `doesNotAcceptUserTokensInternally`, `allowsOnlyTheOperatorSurface` (operator token refused on `/internal/v1/outbox/claim`), `ignoresCredentialsShorterThanSixteenCharacters`, `protectsTheOperatorPolicyAndReplaySurfaces` (new: no credential, user token and wrong token refused on the policy and replay paths); task-api `ApiBoundaryTest.requiresInternalCredentials`, `doesNotAcceptUserTokensInternally`, `enforcesExplicitScopesPerCaller`. The worker's client sends only its own credential and never forwards bodies of failed calls (`NotificationIntegrationTest.serverErrorsAndRateLimitsAreDependencyFailuresThatLeakNothing`) | Passed for missing and wrong-scope credentials. Replay: internal tokens are static and replayable until rotated; the operator actor is self-declared | SEC-003, SEC-004 |
| Realtime other-user, anonymous and inactive topics | `RealtimeInboxPolicyPostgresTest` (real V3 migration via Flyway over Realtime stand-ins): `anActiveUserReceivesOnlyBroadcastOnTheirOwnTopic`, `anotherUsersTopicIsDenied`, `theRealtimePrefixOrAnyOtherTopicShapeIsDenied`, `anAuthenticatedSessionWithoutASubjectSeesNothing`, `theAnonRoleHasNoAccessAtAll`, `deactivatedAndDeletedAccountsAreDenied`. Publisher side: `RealtimePublisherTest.inactiveRecipientIsSuppressedWithoutPublishing`, `revokedTaskAccessIsSuppressedWithoutPublishing`. Client: `realtime.test.ts` "never opens a channel without a signed-in user" (the SDK would otherwise fall back to the public API key), "switches channels on an account switch and ignores hints from the old one", "removes the channel on sign-out". During this review the first policy draft compared only the joined channel with the user; a session for its own topic could then read other users' stored rows. Fixed before commit by also binding each row's `topic` | Passed at the SQL and client level; not yet verified on the pinned Realtime image. By design (contracts/delivery.md) an existing channel keeps its cached authorization until rejoin or a new JWT, so a just-deactivated user may still receive generic hints until then; hints carry no data and every read rechecks access | SEC-005 |
| Realtime client sends and public channels | `RealtimeInboxPolicyPostgresTest.browsersCannotSendOrChangeMessages` (INSERT/UPDATE/DELETE as `authenticated`: permission denied), `theOnlyPolicyIsTheReceiveOnlySelectPolicy`, `theTenantStaysPrivateOnlyAcrossReseedsAndUpdates` (the image re-seeds the tenant on every boot; a trigger keeps `private_only`); `realtime.test.ts` "never sends Broadcast or Presence", "joins only the user’s own private topic" (`{config:{private:true}}`); the public Broadcast REST route is not routed (first row) | Passed at the SQL and client level; end-to-end refusal of a public join and of a client send on the pinned image is part of SEC-005 | SEC-005 |
| Generic Broadcast and email payloads (no private task text) | `RealtimePublisherTest.sendsOneGenericPrivateMessageToTheOwnUserTopicThroughTheGatewayRoute` (body has exactly `messages[{topic,event,private,payload}]`, payload exactly `signalId` as a decimal string and `occurredAt`; `private:true`; no task ID, title or count); `realtime.test.ts` "invalidates only this user’s inbox queries for a valid hint, and ignores malformed ones". Email: `EmailDeliveryServiceTest.sendsOnlyTheGenericTemplateAddressKeyAndAuthenticatedLink`, `mapsEveryEligibleNotificationTypeToItsTemplate`; templates in `EmailTemplate` are fixed text plus the sign-in link. Inbox entries carry only IDs, type and times (`NotificationInbox.test.tsx` renders generic labels) | Passed | |
| Publisher-key exposure | Source and config inspection: `SUPABASE_SECRET_KEY` is set only on task-api, notifications, demo-users and api-gw in `compose.yaml`; the web image gets `config.json` with the publishable key only (`infra/edge/default.conf`, `auth/supabase.ts`); no secret appears in `apps/web/src`. `RealtimePublisher` sends it only as the `apikey` header to the gateway (`RealtimePublisherTest` asserts no `Authorization` header and no query string), refuses any URL but `/realtime/v1/api/broadcast` on the gateway (`refusesAnyUrlButTheGatewayBroadcastRoute`, including Realtime's own `:4000/api/broadcast`), never logs it, and redacts it in `toString` (`neverShowsTheKey`; `DeliveryConfiguration.RealtimeProperties.toString`). Actuator exposes only health and metrics. Envoy and edge logs omit query strings | Passed for exposure; the single key is broader than the publisher needs | SEC-006 |
| Inbox access after reassignment | `NotificationIntegrationTest.hidesEntriesAfterReassignmentAndDoesNotLetTheNewAssigneeSeeThem`, `listsOnlyEntriesWhoseTaskTheRecipientCanAccessNow`, `neverShowsAnotherRecipientsEntries`, `answers503WithoutEntriesWhenTheAuthorizationCheckFails`, `doesNotMarkReadWhenCurrentAccessCannotBeChecked`; delivery rechecks access before each send (`RealtimePublisherTest.revokedTaskAccessIsSuppressedWithoutPublishing`, `EmailDeliveryServiceTest` access cases). Client: a failed inbox read shows no entries rather than stale ones (`NotificationInbox.test.tsx` "distinguishes an empty inbox from one that failed to load") | Passed | |

## Release review (T107)

Consolidates the four checkpoint reviews and repeats every trust boundary and abuse case
from plan.md against the release revision.

| Field | Value |
|-------|-------|
| Status | Blocked: unresolved Critical/High findings in pinned upstream images (SEC-013 to SEC-020) have no maintainer-approved exception, and the reviewed revision is not committed, so `release-gate` cannot pass |
| Date | 2026-12-31 |
| Revision | `417c18c` plus the uncommitted T107–T110 changes in the same working tree (SEC-023 and SEC-024 fixes, the deadline-request and live-region fixes, test fixes); images built from that tree (`task-management/*:local`) and the upstream digests listed in the findings register |
| Trust boundaries | All: browser→edge, edge→gateway, gateway→task API and notifications, service→service (notifications→task API internal), service→database (runtime roles), browser→Realtime through the gateway, uploads and downloads (Storage), identity (Supabase Auth→directory projection), operator tools |
| Reviewer | Claude (AI coding assistant), at the project owner's request: source and configuration inspection, the automated suites below, and live probes against the running Compose stack. Not a substitute for a human maintainer's sign-off |

**Checkpoint consolidation.** US2 (T066), US3 (T078) and US4 (T101) are recorded above with
evidence and status `Passed with registered findings`. The US1 checkpoint (T052) is recorded as
waived by the project owner without a review; its abuse cases (tokens, API keys as tokens,
inactive users, 404 for outsiders, guessed and large IDs, idempotency reuse, header spoofing,
rate limits) are covered by the live probes and tests in the table below, so this release
review stands in for it. It does not retroactively turn the waived checkpoint into a review.

**Automated evidence run for this review (2026-12-31):**

- `docker compose --profile test run --rm test-unit`: Java `./mvnw -B verify` in a Linux container. Gateway 61, task API 468, notifications 186, identity tools 28 tests, all passing (real PostgreSQL through Testcontainers). Web typecheck plus Vitest 29 + 198 with vitest-axe, all passing.
- `test-contract`: the 8 container cases plus the 2 `@stack` cases (gateway restart, inactive account), all passing against the pinned Realtime, Auth and Envoy images.
- `test-e2e`: 42 of 42 passing in Chromium, Firefox and WebKit, axe included.
- Live probes against the stack: the commands are below. No secret or token value is recorded; tokens were minted or obtained inside the session and discarded.

### Release abuse cases

| Abuse case | Evidence (test or manual probe) | Result | Finding IDs |
|------------|---------------------------------|--------|-------------|
| Forged and expired tokens | Live, through the edge, with `GET /api/v1/tasks`: tokens signed by an unknown ES256 key, expired, not yet valid (`nbf`), wrong `aud`, wrong `iss`, `role=anon`, non-UUID `sub`, HS256 signed with the public JWK (algorithm confusion), `alg=none`, the publishable API key used as a bearer, and a tampered payload. Every one returned 401 `UNAUTHENTICATED`. Tests: `GatewayJwtValidatorTest`, the task-api and notifications `SupabaseJwtDecodersTest.rejectsWrongIssuerAudienceRoleSubjectAndExpiry`, `GatewayIntegrationTest.rejectsInvalidTokens` and `rejectsMissingTokensWithAProblem`; contract "a forged access token cannot join" | Passed | |
| Header spoofing | Live: the outsider sent `X-User-Id`, `X-Forwarded-User`, `X-Internal-Caller`, `X-Forwarded-For`, `X-Real-IP` and `Forwarded` naming the creator, and listed the creator's task: 0 items (the creator control saw 1). Tests: `ClientHeaderStrippingTest.stripsForwardingAndIdentityHeaders` (parameterized over the forwarding and identity prefixes), `filtersAllValuesOfStrippedHeaders`, `GatewayIntegrationTest.stripsClientForwardingAndIdentityHeaders`, task-api and notifications `ApiBoundaryTest.rejectsPublicRequestsCarryingInternalHeaders`. The edge overwrites `X-Forwarded-For`, `X-Real-IP`, `X-Forwarded-Proto` and clears `Forwarded` | Passed | |
| `/internal/**` bypass | Live through the edge: `/internal/v1/outbox/claim`, `/internal/v1/authorization/check` and `/internal/v1/operator/delivery-policy/email` returned the SPA's static HTML or 405, never a service response; `/api/v1/internal/...` returned 401; `/api/v1//internal` returned 400. Auth admin: `/auth/v1/admin/users` first reached Supabase Auth (403 with the publishable key, 401 with a user token); after the edge fix it and its encoded and doubled-slash variants return 404. Tests: `GatewayIntegrationTest.deniesPathsOutsideTheAllowlist`, `deniesUnroutedApiPathsEvenWithAValidToken`, `doesNotRouteRealtimeWithoutAWebSocketUpgrade`; internal credential tests listed under US4 | Passed after the SEC-021 fix | SEC-003, SEC-004, SEC-021 |
| Runtime-role DDL and cross-schema access | Live, `psql` as the `task_app` and `notification_app` runtime roles: `ALTER TABLE ... ADD COLUMN`, `DROP TABLE`, `GRANT ALL ... TO public`, `CREATE SCHEMA`, and reads of the other service's schema, `auth.users` and `identity.directory_user` were all denied; only the `identity.directory` view is readable. `postgres` (not the owner) could not even update `identity.directory_user`. Tests: `TaskRepositoryPostgresTest.cannotRunDdlOrChangePrivileges`, `cannotGrantItsPrivilegesToOthers`, `isNeitherOwnerNorSuperuser`, `cannotReadOtherServiceSchemasOrSupabaseAuth`, `runtimeRoleCannotReseedSequences`; `NotificationConsumerPostgresTest.theRuntimeRoleHasNoAccessToTheTaskSchema`; `scripts/check-migrations.sh` OK | Passed | |
| Realtime topic abuse | Contract suite against the pinned images, all passing: "another user’s topic is denied and leaks nothing", "an anonymous client cannot join any user topic", "a forged access token cannot join", "public channels are refused by the private-only tenant", "a browser cannot send Broadcast messages, even to its own topic", "a browser cannot use Presence on its topic", "an inactive account is denied its own topic even with an unexpired token", "the channel stays authorized across a token refresh", "the client rejoins after the gateway restarts and missed hints are reconciled over HTTP". Gateway: upgrades without the allowed Origin are refused (`rejectsRealtimeUpgradesWithoutTheAllowedOrigin`; cross-site WebSocket hijacking), 10 new connections per minute per client address (`limitsNewRealtimeConnectionsPerClientAddress`) | Passed end to end on the pinned images; SEC-005 is closed by this evidence. Cached channel authorization until rejoin is the documented design | SEC-005, SEC-022 |
| Upload spoofing and zip bombs | Tests: `AttachmentServiceTest.rejectsAZipBombWhoseEntryExpandsBeyondTheBound`, `countsInflatedBytesInsteadOfTrustingDeclaredSizes`, `rejectsContentThatDoesNotMatchTheExtension`, `aDeclaredContentTypeMustAgreeWithTheDetectedType`, `anInterruptedUploadLeavesNoObjectOrAttachmentAndCanBeRetried`. E2E (three browsers): `disguised.pdf` (non-PDF bytes) is rejected with an explained message and no retry, an empty file is refused, an oversized file is refused before upload, and an interrupted upload retried with the same `Idempotency-Key` is stored once. Live: the attachment bucket is private (`public=false`, 10 MB limit); content is served with `X-Content-Type-Options: nosniff` (now once, SEC-024) | Passed | SEC-024 |
| Copied links after revocation | Test: `TaskContentIntegrationTest.aFormerAssigneeIsDeniedNewPlainAndRangeRequestsOnACopiedUrl`, `TaskApiIntegrationTest.reassignmentRevokesTheFormerAssignee`. E2E: the assignee copies the content URL and it works for plain and range requests; after reassignment the same URL and a new range request fail for the former assignee. Downloads need the bearer token: there are no signed public object URLs | Passed. Files already saved by the former assignee cannot be revoked, as the spec states | |
| Guessed IDs | Live, as the outsider: the creator's task, its history, comments, attachments and content all returned 404 (the same as a non-existent ID); malformed, negative, `1e3` and above-`int64` IDs returned 422; `2^53+1` returned 404. E2E: the outsider cannot open the task or a guessed neighbouring ID, or find it in either list. Tests: `TaskApiIntegrationTest.malformedAndOutOfRangeIdsAreValidationErrors`, `idsAbove2To53AreParsedExactlyAndStillRequireAccess` | Passed | |
| Deactivated users with valid JWTs | Live: banned the outsider through the Auth admin API inside Compose. The directory flipped to inactive in the same transaction, the still-unexpired JWT got 401 on the next API request, the outsider disappeared from assignee search, and a self-service metadata write returned 403. Unbanning restored access. Tests: task-api `ApiBoundaryTest.rejectsInactiveUsersOnEveryRequest`, `NotificationIntegrationTest.rejectsInactiveUsersEvenWithAValidToken`, `DirectorySyncPostgresTest.banDeactivatesAndUnbanReactivates`; contract "an inactive account is denied its own topic even with an unexpired token" | Passed | |
| Metadata-driven activation | Test: `DirectorySyncPostgresTest.metadataCannotActivateAnAccount`. Live: writing `role`, `active` and `is_active` into the outsider's `raw_user_meta_data` left the directory row unchanged and gave no extra access. The probe keys were then removed with SQL; the account again has only `time_zone`, `display_name` and `email_verified`. `identity-reconcile` detected a hand-made directory drift (exit 2, `drifted=1`), `--repair` fixed it, and the next `--check` was clean | Passed | |
| Failed dependencies return explicit errors | Live: with `notifications` stopped, the inbox returned 500 with Spring's default body. Fixed in this review: it now returns 503 `DEPENDENCY_UNAVAILABLE` (`UnavailableUpstreamTest`); task creation kept working and the outbox delivered after restart with no duplicates | Passed after the SEC-023 fix | SEC-023 |
| Scanner results reconciled with the findings register | Gitleaks v8.30.1, Semgrep 1.190.0, and Trivy 0.77.0 (`fs` over Maven and npm, plus every runtime image) were run through the `security` profile. Every finding has a register row: SEC-007 (false positive), SEC-008 to SEC-011 (dependency CVEs, fixed by upgrades), SEC-012 (own images, fixed by rebased and upgraded images), SEC-013 to SEC-020 (pinned upstream Supabase, Envoy and Mailpit images, open). `release-gate` evaluates the reports against the register | Blocked: SEC-013 to SEC-020 are open Critical/High findings without an exception. A maintainer must upgrade those images or approve time-limited exceptions; this review does not approve any | SEC-007 to SEC-020 |

**What would unblock release.** Commit the reviewed tree. Re-run the four scans on that
commit and update the register's `Reviewed revision:`. For each of SEC-013 to SEC-020, either
move to a fixed upstream digest or have a maintainer record an exception (rationale, owner,
expiry, mitigation) in the register. Then run `docker compose --profile tools run --rm release-gate`.
