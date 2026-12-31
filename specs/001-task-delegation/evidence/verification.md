# Verification: Private Task Delegation (T109)

**Date**: 2026-12-31
**Revision**: `417c18c` plus the uncommitted T107–T110 changes (see [validation.md](validation.md))
**Verified by**: Claude (AI coding assistant) at the project owner's request

Each requirement from [spec.md](../spec.md) maps to the evidence that exercised it on this
revision. Status values:
- **Verified**: automated tests or live probes ran and passed on this revision.
- **Partly verified**: some aspect is unexercised; the gap is named.
- **Not verified**: the check needs something that was not available, such as people for a usability study or a manual assistive-technology pass.

Suite totals for this revision: test-unit (Java 743, web 227), contract 10, E2E 42 (three
browsers), k6 SC-005 run, four security scans. All passed except the release gate (see
validation.md). This file uses headings and tables only, never checkbox syntax.

## Functional requirements

| ID | Status | Evidence |
|----|--------|----------|
| FR-001 | Verified | Supabase Auth sign-in only, no task-specific enrollment: E2E `sign-in.spec.ts`; `SupabaseJwtDecodersTest` (task-api, notifications), `GatewayJwtValidatorTest`; directory projection `DirectorySyncPostgresTest`; demo accounts provisioned by `demo-users` (`DemoUsersCommandTest`) |
| FR-002 | Verified | `TaskServiceTest`, `TaskApiIntegrationTest`, `TaskRepositoryPostgresTest.titleMustBeTrimmedAndNonEmpty`, `titleIsAtMost200Characters`, `priorityAndStatusAreClosedSets`; `TaskForm.test.tsx`; E2E create and assign (undated, default Normal) |
| FR-003 | Verified | `TaskServiceTest`, `TaskApiIntegrationTest`, `TaskRepositoryPostgresTest.blockedRequiresAReasonOf1To2000Characters`, `onlyDoneHasACompletionTime`; E2E progress, block, done and reopen |
| FR-004 | Verified | `TaskApiIntegrationTest`, `TaskContentIntegrationTest`, `NotificationIntegrationTest.neverShowsAnotherRecipientsEntries`, `listsOnlyEntriesWhoseTaskTheRecipientCanAccessNow`; contract "another user’s topic is denied"; E2E three-account privacy; live outsider probes (404 everywhere, threat-review.md) |
| FR-005 | Verified | `TaskApiIntegrationTest.reassignmentRevokesTheFormerAssignee`; E2E "assignee … cannot edit task fields" and reassignment; `TaskDetails.test.tsx` (no edit controls for the assignee) |
| FR-006 | Verified | `TaskContentIntegrationTest`, `CommentThread.test.tsx`; E2E "both participants comment by keyboard; the thread is ordered oldest first" |
| FR-007 | Verified | `TaskContentIntegrationTest`, `AttachmentServiceTest`, `AttachmentPanel.test.tsx`; E2E upload of every format and authenticated download |
| FR-008 | Verified | `AttachmentServiceTest` (type detection, mismatch, zip bomb, inflated sizes, interrupted upload); E2E rejections (disguised PDF, empty, oversized) and retry with the same Idempotency-Key; private 10 MB bucket provisioned by `db-bootstrap` (defect D6 fixed) |
| FR-009 | Verified | `TaskSearchRepositoryTest`, `TaskListQueryTest`, `TaskTable.test.tsx`, `TaskListSearch.test.tsx`; E2E search, filters, deadline sort with undated last, paging |
| FR-010 | Verified | `TaskServiceTest` (including `rejectsAnAmbiguousLocalTimeInADstOverlapUnlessAnOffsetIsGiven`), `TaskApiIntegrationTest` (date-only deadlines stored as 23:59 local), `TaskRepositoryPostgresTest.deadlineAndZoneAreBothPresentOrBothAbsent`; E2E profile time-zone change, then date-only deadline |
| FR-011 | Verified | `TaskApiIntegrationTest` past-deadline confirmation; E2E "creator edits description, priority and a past deadline after confirmation (FR-011)"; approval with `PAST_DEADLINE_CONFIRMATION_REQUIRED` in `DeadlineRequestPanel` tests |
| FR-012 | Verified | `NotificationConsumerPostgresTest`, `NotificationIntegrationTest`, `NotificationInbox.test.tsx`; live crash probe (assignment notification delivered once). The browser `@stack` recovery suite did not run (validation.md) |
| FR-013 | Verified | `ReminderMatrixTest` (100 cases), `OutboxReminderServiceTest` (`aSelfAssignedTaskGetsOneReminderPerTypeAndDeadline`, `repeatedEvaluationNeverDuplicatesAnOutstandingReminder`, `afterDowntimeOnlyTheOverdueReminderIsGenerated`) |
| FR-014 | Verified | `OutboxReminderServiceTest.completionAndCancellationSuppressPendingReminders`, `restoringADeadlineWhoseReminderWasDeliveredDoesNotRepeatIt`, `restoringADeadlineWhoseReminderWasSuppressedRequeuesItUnderTheSameIdentity`, `reopeningDoesNotRepeatADeliveredOverdueReminder` |
| FR-015 | Verified | `TaskRepositoryPostgresTest.eventsAreAppendOnlyForTheRuntimeRole`, `TaskHistory.test.tsx`; E2E "history records every transition in order" and "history shows the comment and file additions" |
| FR-016 | Verified | Persistence across `docker compose down`/`up --wait` (identical counts, read state kept; validation.md); idempotency `TaskRepositoryPostgresTest.keyIsUniquePerActorAndOperation`, `TaskApiIntegrationTest`; E2E failure states (upload not uploaded, retry) |
| FR-017 | Verified | `TaskRepositoryPostgresTest.staleVersionUpdatesAffectNoRows`, `taskRowLockSerializesConcurrentMutations`; `TaskDetails.test.tsx` conflict handling. Defect D3 (stale version after a deadline request) found and fixed this revision |
| FR-018 | Verified | `ApiBoundaryTest.rejectsInactiveUsersOnEveryRequest`, `NotificationIntegrationTest.rejectsInactiveUsersEvenWithAValidToken`, `OutboxReminderServiceTest.inactiveRecipientsGetNoReminderIdentity`, `DirectorySyncPostgresTest.banDeactivatesAndUnbanReactivates`; live ban and unban probe |
| FR-019 | Verified | `ActiveUserDirectoryTest`, `TaskApiIntegrationTest` (user search, empty query 422); `GatewayIntegrationTest.limitsUserSearchesSeparately`; live: the banned user disappeared from search |
| FR-020 | Verified | `TaskApiIntegrationTest`, `TaskRepositoryPostgresTest.onlyOnePendingRequestPerTask`, `TaskDetails.test.tsx` (submit, withdraw, withdraw right after submit); E2E request, decline and withdraw |
| FR-021 | Verified | `TaskApiIntegrationTest.deadlineRequestDecisionsUseTheTaskVersion`, `TaskRepositoryPostgresTest.stateIsAClosedSet`, `OutboxReminderServiceTest.removingADeadlineClearsOverdueAndRemindersAndSupersedesTheRequest`; E2E approve, decline and withdraw |
| FR-022 | Partly verified | `EmailDeliveryServiceTest` (templates per eligible type, generic content, authenticated link only), `NotificationWorkerPostgresTest`. Not exercised live: the `email-capture` profile was not started in this session |
| FR-023 | Verified (automated) | `NotificationConsumerPostgresTest.emailIsDisabledByDefaultSoNoEmailWorkIsCreated`, `NotificationWorkerPostgresTest.onlyEventsInsideTheEnabledEpochGetEmailAndDisablingSuppressesPendingEmail`, `reEnablingNeverRevivesSuppressedOrOldEpochWork`, `enablingAdvancesTheEpochAndRecordsWhoAndWhen`; `delivery-policy` operator command |
| FR-024 | Verified | `TaskApiIntegrationTest`, `TaskRepositoryPostgresTest.cancelledRequiresAReasonOf1To2000Characters`, `OutboxReminderServiceTest.completionAndCancellationSuppressPendingReminders`; E2E "only the creator cancels with a reason and reopens a cancelled task" |
| FR-025 | Verified | `OutboxReminderServiceTest.removingADeadlineClearsOverdueAndRemindersAndSupersedesTheRequest`, `undatedTasksAndRemovedDeadlinesGetNoReminders`; E2E deadline add and remove |
| FR-026 | Verified | `query-policy.test.tsx` (refresh interval, focus refresh, dirty values kept); E2E "lists refresh within 15 seconds without moving focus, announcing, or losing typed input", "a comment draft survives refreshes of the task page" |
| FR-027 | Verified | `TaskContentIntegrationTest` (the new assignee reads earlier comments and files); E2E reassignment: the replacement sees historical content |
| FR-028 | Verified | Live: notifications stopped → task created (201), outbox `pending`, history written, then delivered once after restart; `NotificationConsumerPostgresTest.workCommittedBeforeACrashIsStillClaimableAndNotDuplicatedByRedelivery`; `InternalDeliveryIntegrationTest` |
| FR-029 | Verified | `TaskTablePreferences.test.tsx`; E2E column customization (keyboard reorder, hide, reset; Title always visible) |
| FR-030 | Verified | `TaskListSearch.test.tsx`, `query-policy.test.tsx`; E2E "Back restores the previous filters; Forward reapplies the sort", "an invalid or contradictory URL is rejected visibly", free text never in the URL |
| FR-031 | Partly verified | Automated: axe in the web unit suites and in all E2E flows in three browsers, with no violations; keyboard-only E2E; reflow at 320 CSS px. Not verified: the manual keyboard and screen-reader pass (waived by the project owner; evidence/accessibility.md) |

## Success criteria

| ID | Status | Evidence |
|----|--------|----------|
| SC-001 | Not verified | Needs a usability study with at least 10 representative employees; none was run. The E2E keyboard flow completes the task, but it is not a measurement of human task time |
| SC-002 | Not verified | As SC-001 |
| SC-003 | Verified | FR-004 and FR-005 evidence; live guessed-ID and outsider probes; copied-link denial for the former assignee (`TaskContentIntegrationTest.aFormerAssigneeIsDeniedNewPlainAndRangeRequestsOnACopiedUrl`); inbox entries hidden after reassignment (`NotificationIntegrationTest.hidesEntriesAfterReassignmentAndDoesNotLetTheNewAssigneeSeeThem`) |
| SC-004 | Verified | `ReminderMatrixTest`: 100 parameterized cases on a controllable clock, all passing |
| SC-005 | Verified | k6 at the default limits: 50 VUs, 1,000 accessible tasks per user, p95 of 30–42 ms per action against a 2,000 ms threshold, 0 failures (`reports/performance/summary.json`). Local single-machine run (Colima, 4 CPUs) |
| SC-006 | Verified | Persistence across recreation (validation.md); history tests (FR-015); E2E history order |
| SC-007 | Verified | E2E deadline-request steps assert after each submission that the effective deadline is unchanged; blocked reason required, decline and withdraw; `TaskApiIntegrationTest.deadlineRequestDecisionsUseTheTaskVersion` |
| SC-008 | Partly verified | Automated email tests (FR-022, FR-023), including SMTP ambiguity (`EmailDeliveryServiceTest.anAmbiguousSubmissionIsUnknownNotRetryable`). Not exercised live with `email-capture` |
| SC-009 | Verified | FR-024 evidence |
| SC-010 | Verified | `OutboxReminderServiceTest.undatedTasksAndRemovedDeadlinesGetNoReminders`; E2E undated task shows "No deadline"; deadline sort keeps undated tasks last in both directions |
| SC-011 | Verified | `docker compose up --build --wait` with all services healthy; `/healthz` UP; the two-user flows pass in E2E. Documented in README.md. The setup was run on macOS with Colima; Linux and WSL were not tried in this session |
| SC-012 | Verified | FR-026 evidence |
| SC-013 | Verified | FR-027 and SC-003 evidence; E2E copied URL and range request after reassignment |
| SC-014 | Verified | Live stop and start of `notifications` (caught up in 12–28 s, no duplicates) and `realtime` (polling kept working); `down`/`up` persistence; contract gateway-restart case; crash and lease tests |
| SC-015 | Verified | FR-029 evidence; per-account and per-list isolation in `TaskTablePreferences.test.tsx` |
| SC-016 | Verified | FR-030 evidence |
| SC-017 | Partly verified | Automated: zero axe WCAG 2.1 A/AA violations across the core workflows in three browsers. Not verified: the required manual keyboard and screen-reader review (waived by the project owner). Three accessibility defects found by the automated suites were fixed (A11Y-R01 to R03) |

## Failed or unavailable validation gates

| Gate | State |
|------|-------|
| `release-gate` | Fails: uncommitted changes since the scanned commit; SEC-013 to SEC-020 open (upstream images) without maintainer exceptions |
| CI on GitHub | Not run (not pushed) |
| Multi-arch image builds | Not run (arm64 only, locally) |
| Manual accessibility release review | Waived by the owner; not performed |
| Usability study (SC-001, SC-002) | Not run |
| Live email capture | Not run in this session |
| E2E `@stack` recovery suite (`notification-recovery.spec.ts`) | Not run: host Playwright browser build mismatch |

## Cross-service contract gaps

| Gap | Resolution |
|-----|------------|
| Gateway returned a generic 500 for an unavailable upstream instead of the contract's 503 `DEPENDENCY_UNAVAILABLE` problem (contracts/http-api.md) | Resolved: `UpstreamUnavailableHandler`, `UnavailableUpstreamTest`, live probe (SEC-023) |
| Edge duplicated security headers already set by the services | Resolved: the edge hides the upstream copies (SEC-024) |
| Submitting a deadline request returns only the request, while the task version advances; the web client kept a stale version | Resolved on the client: it reloads the task after submitting (D3). The HTTP contract is unchanged |
| Storage bucket expected by task-api (`ATTACHMENT_BUCKET`) was not created by any bootstrap step | Resolved: `db-bootstrap` provisions it (D6) |
| Auth admin path reachable through the public edge | Resolved at the edge (SEC-021). Open follow-up (Low): also exclude `/auth/v1/admin/**` in the gateway's `supabase-auth` route for defense in depth |
