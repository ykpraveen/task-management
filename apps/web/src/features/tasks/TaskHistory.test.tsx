import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { axe } from 'vitest-axe';
import { CREATOR } from '../../test/fakeAuth';
import {
  ASSIGNEE_SUMMARY,
  CREATOR_SUMMARY,
  OTHER_SUMMARY,
  REQUEST_ID,
  TASK_ID,
  createTaskTestApp,
  json,
  makeTask,
  problem,
  type FakeTaskApi,
} from '../../test/taskApi';
import type { HistoryEntry } from './api';
import { TaskHistory } from './TaskHistory';

const HISTORY = `GET /tasks/${TASK_ID}/history`;

function entry(id: string, overrides: Partial<HistoryEntry>): HistoryEntry {
  return {
    id,
    actor: CREATOR_SUMMARY,
    type: 'task_edited',
    occurredAt: '2026-11-01T09:00:00Z',
    changes: [],
    ...overrides,
  };
}

const ENTRIES: HistoryEntry[] = [
  entry('101', {
    type: 'task_created',
    changes: [
      { field: 'title', previous: null, new: 'Prepare quarterly report' },
      { field: 'priority', previous: null, new: 'normal' },
      { field: 'assignee_id', previous: null, new: OTHER_SUMMARY.id },
    ],
  }),
  entry('102', {
    type: 'task_reassigned',
    occurredAt: '2026-11-02T09:00:00Z',
    changes: [
      {
        field: 'assignee_id',
        previous: OTHER_SUMMARY.id,
        new: ASSIGNEE_SUMMARY.id,
      },
    ],
  }),
  entry('103', {
    actor: ASSIGNEE_SUMMARY,
    type: 'status_changed',
    occurredAt: '2026-11-03T09:00:00Z',
    changes: [
      { field: 'status', previous: 'todo', new: 'blocked' },
      { field: 'blocked_reason', previous: null, new: 'Waiting on finance' },
    ],
  }),
  entry('104', {
    type: 'task_edited',
    occurredAt: '2026-11-04T09:00:00Z',
    changes: [
      { field: 'due_at', previous: null, new: '2026-12-04T22:59:00Z' },
      { field: 'due_time_zone', previous: null, new: 'Europe/Berlin' },
    ],
  }),
  entry('105', {
    actor: ASSIGNEE_SUMMARY,
    type: 'deadline_request_submitted',
    occurredAt: '2026-11-05T09:00:00Z',
    deadlineRequestId: REQUEST_ID,
    changes: [
      { field: 'state', previous: null, new: 'pending' },
      { field: 'proposed_due_at', previous: null, new: '2026-12-11T22:59:00Z' },
      { field: 'proposed_time_zone', previous: null, new: 'Europe/Berlin' },
      { field: 'reason', previous: null, new: 'Finance closes later' },
    ],
  }),
  entry('106', {
    type: 'deadline_request_superseded',
    occurredAt: '2026-11-06T09:00:00Z',
    deadlineRequestId: REQUEST_ID,
    changes: [
      { field: 'state', previous: 'pending', new: 'superseded' },
      { field: 'resolution_cause', previous: null, new: 'deadline_changed' },
    ],
  }),
];

async function renderHistory(setup: (server: FakeTaskApi) => void = () => {}) {
  const app = await createTaskTestApp(CREATOR);
  setup(app.server);
  const view = app.render(<TaskHistory api={app.api} session={app.session} userId={CREATOR.id} task={makeTask()} />);
  return { ...app, view };
}

function items(): HTMLElement[] {
  const region = screen.getByRole('region', { name: 'History' });
  const list = region.querySelector(':scope > ol');
  expect(list).not.toBeNull();
  return within(region)
    .getAllByRole('listitem')
    .filter((li) => li.parentElement === list);
}

describe('TaskHistory', () => {
  it('renders an ordered list with actor, time and previous and new values as text', async () => {
    const { view } = await renderHistory((server) =>
      server.on(HISTORY, () => json({ items: ENTRIES, nextCursor: null })),
    );

    await waitFor(() => expect(items()).toHaveLength(6));
    const [created, reassigned, status, edited, submitted, superseded] = items() as [
      HTMLElement,
      HTMLElement,
      HTMLElement,
      HTMLElement,
      HTMLElement,
      HTMLElement,
    ];

    expect(created).toHaveTextContent('Casey Creator created the task');
    expect(created.querySelector('time')).toHaveAttribute('dateTime', '2026-11-01T09:00:00Z');
    expect(created).toHaveTextContent('Title: Prepare quarterly report');
    expect(created).toHaveTextContent('Priority: Normal');
    // A user no longer a participant is not resolvable; no raw UUID reaches the page.
    expect(created).toHaveTextContent('Assignee: Another user');
    expect(view.container).not.toHaveTextContent(OTHER_SUMMARY.id);

    expect(reassigned).toHaveTextContent(
      `Assignee changed from Another user to ${ASSIGNEE_SUMMARY.displayName} (${ASSIGNEE_SUMMARY.email})`,
    );
    expect(status).toHaveTextContent('Avery Assignee changed the status');
    expect(status).toHaveTextContent('Status changed from To do to Blocked');
    expect(status).toHaveTextContent('Blocked reason: Waiting on finance');
    // The zone is folded into the deadline text instead of its own line.
    expect(edited).toHaveTextContent(/Deadline: .*\(Europe\/Berlin\)/);
    expect(edited).not.toHaveTextContent('Deadline time zone');
    expect(submitted).toHaveTextContent('requested a deadline change');
    expect(submitted).toHaveTextContent('Request state: Pending');
    expect(submitted).toHaveTextContent(/Proposed deadline: .*\(Europe\/Berlin\)/);
    expect(submitted).toHaveTextContent('Reason: Finance closes later');
    expect(superseded).toHaveTextContent('Request state changed from Pending to Superseded');
    expect(superseded).toHaveTextContent('Superseded because: the deadline was changed');

    expect(await axe(view.container)).toHaveNoViolations();
  });

  it('shows previous and new deadline values when a deadline is removed', async () => {
    await renderHistory((server) =>
      server.on(HISTORY, () =>
        json({
          items: [
            entry('201', {
              changes: [
                {
                  field: 'due_at',
                  previous: '2026-12-04T22:59:00Z',
                  new: null,
                },
                {
                  field: 'due_time_zone',
                  previous: 'Europe/Berlin',
                  new: null,
                },
              ],
            }),
          ],
          nextCursor: null,
        }),
      ),
    );
    await waitFor(() => expect(items()).toHaveLength(1));
    expect(items()[0]).toHaveTextContent(/Deadline changed from .*\(Europe\/Berlin\) to No deadline/);
  });

  it('labels system events and keeps them as text', async () => {
    await renderHistory((server) =>
      server.on(HISTORY, () =>
        json({
          items: [entry('301', { actor: null, type: 'reminder_sent' })],
          nextCursor: null,
        }),
      ),
    );
    await waitFor(() => expect(items()).toHaveLength(1));
    expect(items()[0]).toHaveTextContent('System reminder sent');
  });

  it('renders comment and attachment additions with actor, time and the file name', async () => {
    const { view } = await renderHistory((server) => {
      server.on(HISTORY, () =>
        json({
          items: [
            entry('401', {
              actor: ASSIGNEE_SUMMARY,
              type: 'comment_added',
              occurredAt: '2026-11-04T09:00:00Z',
              commentId: '501',
            }),
            entry('402', {
              actor: ASSIGNEE_SUMMARY,
              type: 'attachment_added',
              occurredAt: '2026-11-04T10:00:00Z',
              attachmentId: '601',
            }),
            entry('403', { type: 'attachment_added', occurredAt: '2026-11-04T11:00:00Z', attachmentId: '602' }),
          ],
          nextCursor: null,
        }),
      );
      server.on(`GET /tasks/${TASK_ID}/attachments`, () =>
        json({
          items: [
            {
              id: '601',
              taskId: TASK_ID,
              name: 'budget <draft>.xlsx',
              contentType: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
              sizeBytes: 4096,
              uploader: ASSIGNEE_SUMMARY,
              createdAt: '2026-11-04T10:00:00Z',
            },
          ],
          nextCursor: null,
        }),
      );
    });

    await waitFor(() => expect(items()).toHaveLength(3));
    const [commented, named, unnamed] = items() as [HTMLElement, HTMLElement, HTMLElement];
    expect(commented).toHaveTextContent('Avery Assignee added a comment');
    expect(commented.querySelector('time')).toHaveAttribute('dateTime', '2026-11-04T09:00:00Z');
    await waitFor(() => expect(named).toHaveTextContent('Avery Assignee added the attachment budget <draft>.xlsx'));
    expect(named.querySelector('time')).toHaveAttribute('dateTime', '2026-11-04T10:00:00Z');
    // A file not in the loaded attachment list still reads as a sentence, never as a raw ID.
    expect(unnamed).toHaveTextContent('Casey Creator added an attachment');
    expect(unnamed).not.toHaveTextContent('602');
    expect(await axe(view.container)).toHaveNoViolations();
  });

  it('says when there is no history and when it could not be loaded', async () => {
    const empty = await renderHistory();
    expect(await screen.findByText('No history yet.')).toBeInTheDocument();
    empty.view.unmount();

    // A 5xx read is retried once before the failure shows.
    const failing = await renderHistory((server) => server.on(HISTORY, () => problem(503, 'DEPENDENCY_UNAVAILABLE')));
    expect(
      await screen.findByText('History could not be loaded.', undefined, {
        timeout: 4000,
      }),
    ).toBeInTheDocument();
    failing.server.on(HISTORY, () => json({ items: ENTRIES.slice(0, 1), nextCursor: null }));
    await userEvent.click(screen.getByRole('button', { name: 'Try again' }));
    await waitFor(() => expect(items()).toHaveLength(1));
  });

  it('loads more entries in order and focuses the first new one', async () => {
    await renderHistory((server) => {
      server.once(HISTORY, () => json({ items: ENTRIES.slice(0, 3), nextCursor: 'c1' }));
      server.once(HISTORY, ({ query }) => {
        expect(query.get('cursor')).toBe('c1');
        return json({ items: ENTRIES.slice(3), nextCursor: null });
      });
    });

    await waitFor(() => expect(items()).toHaveLength(3));
    await userEvent.click(screen.getByRole('button', { name: 'Load more history' }));
    await waitFor(() => expect(items()).toHaveLength(6));
    await waitFor(() => expect(items()[3]).toHaveFocus());
    expect(screen.queryByRole('button', { name: 'Load more history' })).not.toBeInTheDocument();
  });
});
