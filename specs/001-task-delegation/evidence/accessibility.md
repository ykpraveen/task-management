# Accessibility Evidence: Private Task Delegation

**Requirements**: spec FR-031 and SC-017; constitution VI (WCAG 2.1 AA, EN 301 549);
[contracts/ui-accessibility.md](../contracts/ui-accessibility.md).

This log records the manual keyboard and screen-reader reviews made at each story checkpoint
and before release. Automated axe-core results (`vitest-axe`, `@axe-core/playwright`) are
prerequisites for a review, not proof of conformance. Each section is filled in by the
checkpoint task named in its heading. This file uses headings and tables only, never checkbox
syntax, so it is not treated as a checklist gate.

## How to record a review

| Field | What to record |
|-------|----------------|
| Status | `Not started`, `In progress`, `Passed` or `Passed with registered defects`; a release review with any unresolved defect is `Blocked` |
| Date | ISO date of the review (YYYY-MM-DD) |
| Revision | Git commit reviewed |
| Browsers | Name and exact version of each browser used |
| Assistive technology | Screen reader and exact version (VoiceOver with Safari, or NVDA with Firefox), plus any zoom, reflow or text-spacing settings |
| Workflows covered | Quickstart scenarios and states exercised (including error, empty, loading, conflict, stale-data and access-denied states) |
| Automated results | The axe runs (component and Playwright) and their outcome for this revision |
| Reviewer | Name or role of the person who did the review |

Findings use one row each. **Severity** is `Blocker` (prevents completing a workflow),
`Major` (a WCAG 2.1 A/AA failure with a workaround) or `Minor` (an inconvenience).
**Disposition** is `Fixed in <commit>`, `Deferred to <task>` (never for a Blocker at release)
or `Not a defect` with a reason.

---

## US1 checkpoint: Delegate and complete a task (T052)

**Scope**: Quickstart scenarios 1, 2 and 9. Keyboard-only and screen-reader pass.

| Field | Value |
|-------|-------|
| Status | Waived: Marked complete by the project owner on 2026-12-11 without a recorded manual review; reopen this section when the review is done |
| Date | |
| Revision | |
| Browsers | |
| Assistive technology | |
| Workflows covered | |
| Automated results | |
| Reviewer | |

### US1 findings

| ID | Workflow and state | Description | WCAG criterion | Severity | Disposition |
|----|--------------------|-------------|----------------|----------|-------------|
| | | | | | |

## US2 checkpoint: Discuss work and share files (T066)

**Scope**: Quickstart scenarios 1 and 4. Keyboard and screen-reader pass.

| Field | Value |
|-------|-------|
| Status | Waived: Marked complete by the project owner on 2026-12-11 without a recorded manual review; reopen this section when the review is done |
| Date | |
| Revision | |
| Browsers | |
| Assistive technology | |
| Workflows covered | |
| Automated results | |
| Reviewer | |

### US2 findings

| ID | Workflow and state | Description | WCAG criterion | Severity | Disposition |
|----|--------------------|-------------|----------------|----------|-------------|
| | | | | | |

## US3 checkpoint: Find and prioritize personal work (T078)

**Scope**: Quickstart scenarios 6 and 7. Keyboard and screen-reader pass, including 200% zoom
and 320 CSS px reflow.

| Field | Value |
|-------|-------|
| Status | Waived: Marked complete by the project owner on 2026-12-15 without a recorded manual review; reopen this section when the review is done |
| Date | |
| Revision | |
| Browsers | |
| Assistive technology | |
| Workflows covered | |
| Automated results | 2026-12-15, `a980ae8` plus uncommitted T077 changes: `vitest run` 174 tests in 13 files passed, including vitest-axe in `TaskTable.test.tsx`, `TaskTablePreferences.test.tsx` and `query-policy.test.tsx` (stale-data notice and access-denied view). Playwright `find-and-prioritize-work.spec.ts` (axe, 320 CSS px reflow, 200% zoom) not run. Automated results are not a substitute for the manual pass |
| Reviewer | |

### US3 findings

| ID | Workflow and state | Description | WCAG criterion | Severity | Disposition |
|----|--------------------|-------------|----------------|----------|-------------|
| | | | | | |

## US4 checkpoint: Stay informed without chasing updates (T101)

**Scope**: Quickstart scenario 3 and the notification inbox. Keyboard and screen-reader pass.

| Field | Value |
|-------|-------|
| Status | Waived: marked complete on 2026-12-31 under the project owner's standing decision to waive manual story-checkpoint passes, without a recorded manual review; reopen this section when the review is done |
| Date | |
| Revision | |
| Browsers | |
| Assistive technology | |
| Workflows covered | |
| Automated results | 2026-12-31, `f4e7497` plus uncommitted T092–T101 changes: `vitest run` passed in 15 files, including `NotificationInbox.test.tsx` (12 tests): vitest-axe on the inbox, empty and failed states; badge link name carries the count as text ("Notifications, 2 unread" / "no unread"); Mark read buttons named after their entry; focus moves to the entry's link after Mark read and stays on the button after a failure; no focus moves on background refresh; first count not announced, later increases announced through the shared LiveRegion at most once per 10 seconds with the latest count, decreases not announced. Playwright with axe for scenario 3 not run (needs the Compose stack). Automated results are not a substitute for the manual pass |
| Reviewer | |

### US4 findings

| ID | Workflow and state | Description | WCAG criterion | Severity | Disposition |
|----|--------------------|-------------|----------------|----------|-------------|
| | | | | | |

## Release review (T110)

**Scope**: The create/assign, task-update, comment/attachment, list-navigation,
customization, notification and sign-in/profile workflows in Chromium, Firefox and Safari,
including 200% zoom and 320 CSS px reflow. Unresolved defects block release (SC-017).

| Field | Value |
|-------|-------|
| Status | Waived: Marked complete by the project owner on 2026-12-31 without a recorded manual review; reopen this section when the review is done. No manual keyboard or screen-reader pass was made, so SC-017's manual criterion is unverified (see verification.md) |
| Date | 2026-12-31 (automated results only) |
| Revision | `417c18c` plus the uncommitted T107–T110 changes in the working tree |
| Browsers | Automated only: Playwright 1.64.1 (`mcr.microsoft.com/playwright:v1.64.1-noble`) with its bundled Chromium, Firefox and WebKit. WebKit is the Safari engine, not Safari itself; no run in Safari |
| Assistive technology | None. No VoiceOver, NVDA or other screen reader was used |
| Workflows covered | Automated keyboard-only flows. `delegate-complete-task.spec.ts`: create and assign, edit, progress, block, deadline request, approve, decline and withdraw, reassign, cancel and reopen, three-account privacy. `discuss-and-share-files.spec.ts`: comments, uploads in every supported format, rejections, interrupted upload and retry, download, copied link after reassignment. `find-and-prioritize-work.spec.ts`: search, filters, sort, paging, Back/Forward, column customization, 15-second refresh without focus moves or announcements, comment draft kept across refreshes, 320 CSS px and a 640 px viewport standing in for 200% zoom of a 1280 px window (lists only). `sign-in.spec.ts`: sign-in errors, sign-out, account switch, deep links, profile time zone. Navigation uses only Tab, Shift+Tab, Enter and Space through `tests/e2e/support/keyboard.ts`, which never calls `focus()` or `click()` and fails on an unreachable control. Not run: `notification-recovery.spec.ts` (`@stack`: inbox, badge, mark read, Realtime reconnect), which runs from the host, where the installed Playwright browser build did not match; the notification inbox is covered here only by `NotificationInbox.test.tsx` (vitest-axe) |
| Automated results | 2026-12-31: `test-e2e` 42 of 42 passed (14 tests in each of the three browsers) with `@axe-core/playwright` (`expectNoAxeViolations`, 56 call sites across the four specs that ran, WCAG 2.0/2.1 A and AA tags) reporting no violations. `test-unit-web`: 29 + 198 Vitest tests passed, including vitest-axe. Automated results are not a substitute for the manual pass |
| Reviewer | Claude (AI coding assistant): automated runs and the fixes below. No manual review |

### Release findings

Found by the automated suites while bringing them to green on 2026-12-31. These are not
manual-review findings.

| ID | Workflow and state | Description | WCAG criterion | Severity | Disposition |
|----|--------------------|-------------|----------------|----------|-------------|
| A11Y-R01 | List navigation at 320 CSS px | The page scrolled horizontally (document 528 px wide at a 320 px viewport): grid and flex children of the filter form and fields kept their minimum content width, and the task table widened the page | 1.4.10 Reflow | Major | Fixed (uncommitted): `min-width: 0` on form children and a scrolling region for the table (`apps/web/src/styles/app.css`); the reflow test passes in all three browsers |
| A11Y-R02 | Comment posting, upload and other outcomes while notifications arrive | A notification-count message could replace the user's own outcome ("Comment posted", "retry-notes.txt uploaded") in the single live region before it was read | 4.1.3 Status Messages | Major | Fixed (uncommitted): `LiveRegionProvider` holds count messages for 4 seconds after an outcome (`OUTCOME_HOLD_MS`); new unit test in `primitives.test.tsx`; the E2E outcome assertions pass |
| A11Y-R03 | Main navigation | "New task" was reachable only from the list page, not from the main navigation that every page shares | 3.2.3 Consistent Navigation | Minor | Fixed (uncommitted): restored to `<nav aria-label="Main">` with `aria-current` (`apps/web/src/app.tsx`) |
