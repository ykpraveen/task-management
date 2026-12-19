import type { ApiClients, Task, UserSummary } from '@task-management/api-client';
import { useEffect, useId, useRef, useState } from 'react';
import { PRIORITY_LABELS, STATUS_LABELS } from '../../a11y/StatusText';
import { useCurrentUser, type SessionController } from '../../auth/session';
import { useAttachments, useTaskHistory, type HistoryEntry } from './api';
import { REQUEST_STATE_LABELS } from './DeadlineRequestPanel';
import { formatDeadline, formatTimestamp, zoneLabel } from './time';
import { StaleDataNotice } from './notices';
import { refreshState } from './query-policy';

type HistoryChange = HistoryEntry['changes'][number];

/** What happened, as a sentence fragment after the actor's name. Unknown types fall back. */
const EVENT_LABELS: Record<string, string> = {
  task_created: 'created the task',
  task_edited: 'edited the task',
  task_reassigned: 'reassigned the task',
  status_changed: 'changed the status',
  task_reopened: 'reopened the task',
  task_cancelled: 'cancelled the task',
  deadline_request_submitted: 'requested a deadline change',
  deadline_request_approved: 'approved a deadline request',
  deadline_request_declined: 'declined a deadline request',
  deadline_request_withdrawn: 'withdrew a deadline request',
  deadline_request_superseded: 'superseded a deadline request',
  comment_added: 'added a comment',
  attachment_added: 'added an attachment',
};

const FIELD_LABELS: Record<string, string> = {
  title: 'Title',
  description: 'Description',
  priority: 'Priority',
  assignee_id: 'Assignee',
  due_at: 'Deadline',
  due_time_zone: 'Deadline time zone',
  status: 'Status',
  blocked_reason: 'Blocked reason',
  cancellation_reason: 'Cancellation reason',
  completed_at: 'Completed',
  proposed_due_at: 'Proposed deadline',
  proposed_time_zone: 'Proposed time zone',
  reason: 'Reason',
  state: 'Request state',
  resolution_cause: 'Superseded because',
};

const CAUSE_LABELS: Record<string, string> = {
  deadline_changed: 'the deadline was changed',
  deadline_removed: 'the deadline was removed',
  reassigned: 'the task was reassigned',
  completed: 'the task was completed',
  cancelled: 'the task was cancelled',
};

/** Zone fields are folded into the deadline they belong to rather than shown on their own line. */
const ZONE_FOR: Record<string, string> = {
  due_at: 'due_time_zone',
  proposed_due_at: 'proposed_time_zone',
};
const FOLDED_ZONES = new Set(Object.values(ZONE_FOR));

function lookup(labels: Record<string, string>, value: string): string {
  return labels[value] ?? value;
}

interface RenderContext {
  users: Map<string, UserSummary>;
  viewerZone: string | null | undefined;
  /** Names of the task's loaded ready attachments by ID. */
  attachmentNames: Map<string, string>;
}

/**
 * What the actor did. A file addition names the file when the attachment list has it; the
 * history entry itself carries only the attachment's ID.
 */
function eventText(entry: HistoryEntry, ctx: RenderContext): string {
  if (entry.type === 'attachment_added' && entry.attachmentId) {
    const name = ctx.attachmentNames.get(entry.attachmentId);
    if (name) return `added the attachment ${name}`;
  }
  return lookup(EVENT_LABELS, entry.type).replaceAll('_', ' ');
}

/**
 * One value as text. `zone` is the deadline's own zone from the same event; without it a
 * deadline is shown in the viewer's zone. An unresolvable user ID reads "Another user", so a
 * raw UUID never reaches the page.
 */
function valueText(field: string, value: string | null, zone: string | null, ctx: RenderContext): string {
  if (value === null || value === '') {
    if (field === 'due_at' || field === 'proposed_due_at') return 'No deadline';
    return 'None';
  }
  switch (field) {
    case 'status':
      return lookup(STATUS_LABELS, value);
    case 'priority':
      return lookup(PRIORITY_LABELS, value);
    case 'state':
      return lookup(REQUEST_STATE_LABELS, value);
    case 'resolution_cause':
      return lookup(CAUSE_LABELS, value);
    case 'assignee_id': {
      const user = ctx.users.get(value);
      return user ? `${user.displayName} (${user.email})` : 'Another user';
    }
    case 'due_at':
    case 'proposed_due_at':
      return zone ? formatDeadline(value, zone) : formatTimestamp(value, ctx.viewerZone);
    case 'completed_at':
      return formatTimestamp(value, ctx.viewerZone);
    case 'due_time_zone':
    case 'proposed_time_zone':
      return zoneLabel(value);
    default:
      return value;
  }
}

function ChangeLine({ change, changes, ctx }: { change: HistoryChange; changes: HistoryChange[]; ctx: RenderContext }) {
  const zoneField = ZONE_FOR[change.field];
  const zone = zoneField ? changes.find((c) => c.field === zoneField) : undefined;
  // Without a zone change, the deadline kept its zone: both sides use the new one if known.
  const previousZone = zone ? zone.previous : null;
  const newZone = zone ? zone.new : null;
  const label = lookup(FIELD_LABELS, change.field);
  const next = valueText(change.field, change.new, newZone, ctx);
  if (change.previous === null) {
    return (
      <li>
        {label}: {next}
      </li>
    );
  }
  const previous = valueText(change.field, change.previous, previousZone ?? newZone, ctx);
  return (
    <li>
      {label} changed from {previous} to {next}
    </li>
  );
}

function shownChanges(changes: HistoryChange[]): HistoryChange[] {
  const deadlineFields = new Set(changes.map((c) => c.field));
  // A zone is folded into its deadline only when the deadline itself is part of the event.
  return changes.filter((c) => {
    if (!FOLDED_ZONES.has(c.field)) return true;
    const deadline = Object.keys(ZONE_FOR).find((d) => ZONE_FOR[d] === c.field);
    return !deadline || !deadlineFields.has(deadline);
  });
}

/** Entries are focus targets for Load more only (tabIndex -1), never tab stops. */
function HistoryItem({ entry, ctx }: { entry: HistoryEntry; ctx: RenderContext }) {
  const actor = entry.actor ? entry.actor.displayName : 'System';
  const changes = shownChanges(entry.changes);
  return (
    <li className="history-entry" tabIndex={-1}>
      <p>
        <strong>{actor}</strong> {eventText(entry, ctx)}{' '}
        <span className="history-time">
          on <time dateTime={entry.occurredAt}>{formatTimestamp(entry.occurredAt, ctx.viewerZone)}</time>
        </span>
      </p>
      {changes.length > 0 ? (
        <ul className="history-changes">
          {changes.map((change) => (
            <ChangeLine key={change.field} change={change} changes={entry.changes} ctx={ctx} />
          ))}
        </ul>
      ) : null}
    </li>
  );
}

export interface TaskHistoryProps {
  api: ApiClients;
  session: SessionController;
  userId: string;
  task: Task;
}

/**
 * The task's chronological history as an ordered list (oldest first, as the server returns it).
 * Each entry names the actor and time as text and lists previous and new values. Load more
 * moves focus to the first newly loaded entry.
 */
export function TaskHistory({ api, session, userId, task }: TaskHistoryProps) {
  const history = useTaskHistory(api, userId, task.id);
  // Shares its cache entry with AttachmentPanel, so on the details page this is no extra request.
  const attachments = useAttachments(api, userId, task.id);
  const viewer = useCurrentUser(session);
  const headingId = useId();
  const listRef = useRef<HTMLOListElement>(null);
  const entries = history.data?.pages.flatMap((page) => page.items) ?? [];
  const [focusEntry, setFocusEntry] = useState<number | null>(null);

  useEffect(() => {
    if (focusEntry === null || entries.length <= focusEntry) return;
    listRef.current?.querySelectorAll<HTMLLIElement>(':scope > li')[focusEntry]?.focus();
    setFocusEntry(null);
  }, [focusEntry, entries.length]);

  const users = new Map<string, UserSummary>();
  for (const user of [task.creator, task.assignee, ...entries.flatMap((e) => (e.actor ? [e.actor] : []))]) {
    users.set(user.id, user);
  }
  const attachmentNames = new Map<string, string>();
  for (const attachment of attachments.data?.pages.flatMap((page) => page.items) ?? []) {
    attachmentNames.set(attachment.id, attachment.name);
  }
  const ctx: RenderContext = { users, viewerZone: viewer?.timeZone, attachmentNames };

  async function loadMore() {
    if (history.isFetchingNextPage) return;
    const shown = entries.length;
    const result = await history.fetchNextPage();
    if (!result.isError) setFocusEntry(shown);
  }

  let content;
  if (history.isPending) {
    content = <p>Loading history…</p>;
  } else if (history.isError && entries.length === 0) {
    content = (
      <>
        <p>History could not be loaded.</p>
        <button type="button" onClick={() => void history.refetch()}>
          Try again
        </button>
      </>
    );
  } else if (entries.length === 0) {
    content = <p>No history yet.</p>;
  } else {
    content = (
      <>
        <ol className="history-list" ref={listRef}>
          {entries.map((entry) => (
            <HistoryItem key={entry.id} entry={entry} ctx={ctx} />
          ))}
        </ol>
        {history.isFetchNextPageError ? (
          <p className="field-error">More history could not be loaded. Try again.</p>
        ) : null}
        {history.hasNextPage ? (
          <button type="button" aria-disabled={history.isFetchingNextPage || undefined} onClick={() => void loadMore()}>
            Load more history
          </button>
        ) : null}
      </>
    );
  }

  return (
    <section className="stack task-history" aria-labelledby={headingId}>
      <h2 id={headingId}>History</h2>
      {refreshState(history).stale ? (
        <StaleDataNotice what="History" onReload={() => void history.refetch()} />
      ) : null}
      {content}
    </section>
  );
}
