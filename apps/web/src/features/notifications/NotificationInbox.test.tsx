/*
 * Assumed contract for the notification inbox (T098/T099; contracts/ui-accessibility.md rows
 * "Notifications" and "New notifications arriving"; contracts/http-api.md "Notifications API").
 * Tested through the real router, session and generated client, like TaskTable.
 *
 * - The signed-in header's "Main" nav has a link to `/notifications` whose accessible name carries
 *   the unread count as text: "Notifications, 2 unread", or "Notifications, no unread". The count
 *   comes from GET /notifications/unread-count. Color or a dot is never the only signal.
 * - `/notifications` has the h1 "Notifications" and the title "Notifications – Tasks". Entries
 *   come from GET /notifications, newest first, as a list of items. Each item has a link to
 *   `/tasks/{taskId}` (the ID string kept exactly), whose text starts with the type's label
 *   (for example "You were assigned a task", "New comment on a task", "A task is due within 24
 *   hours", "A task is overdue") followed by the time; a `time` element with `dateTime` set to
 *   `createdAt`; and the state as text, "Unread" or "Read". No task text is ever shown: entries
 *   carry none.
 * - An unread item has a button named "Mark read: <the item's link text>". It sends
 *   POST /notifications/{id}/read with a UUID Idempotency-Key. On success the item says "Read",
 *   the button goes, focus moves to that item's link, the badge updates and "Notification marked
 *   as read" is announced. On failure the button stays focused, and "Could not mark the
 *   notification as read." is shown and announced.
 * - No entries shows "You have no notifications."; a failed read (e.g. 503 when access cannot be
 *   checked) shows "Notifications could not be loaded." and no entries.
 * - The first count after sign-in is not announced. When a later refresh (poll or Realtime hint)
 *   finds more unread entries, the badge's name updates and "You have N unread notifications"
 *   ("1 unread notification" when N is 1) is announced through the shared LiveRegion as a
 *   `notification-count` message: at most one announcement per 10 seconds, the latest count
 *   winning. Fewer unread entries are not announced.
 *
 * The fake Auth client has no Realtime channel, so these tests exercise HTTP polling only;
 * `refetchQueries` stands in for a poll or a hint.
 */
import type { NotificationsApi } from '@task-management/api-client';
import { createMemoryHistory } from '@tanstack/react-router';
import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { axe } from 'vitest-axe';
import { NOTIFICATION_COUNT_INTERVAL_MS } from '../../a11y/LiveRegion';
import { App } from '../../app';
import { ASSIGNEE, createTestApp } from '../../test/fakeAuth';
import {
  OUTSIDE_LIVE_REGION,
  TASK_ID,
  UUID,
  createFakeTaskApi,
  deferred,
  json,
  liveRegion,
  problem,
} from '../../test/taskApi';

type Notification = NotificationsApi.components['schemas']['Notification'];

const OTHER_TASK_ID = '9007199254740997';
const ENTRY_A = '9007199254741001';
const ENTRY_B = '9007199254741003';
const ENTRY_C = '9007199254741005';

function entry(id: string, overrides: Partial<Notification> = {}): Notification {
  return { id, type: 'assigned', taskId: TASK_ID, createdAt: '2026-11-20T09:00:00Z', readAt: null, ...overrides };
}

const INBOX: Notification[] = [
  entry(ENTRY_C, { type: 'overdue', taskId: OTHER_TASK_ID, createdAt: '2026-11-20T10:00:00Z' }),
  entry(ENTRY_B, { type: 'comment_added', createdAt: '2026-11-20T09:30:00Z' }),
  entry(ENTRY_A, { type: 'assigned', readAt: '2026-11-20T09:10:00Z' }),
];

async function renderInbox(options: { url?: string; items?: Notification[]; count?: number } = {}) {
  const app = await createTestApp({
    signedInAs: ASSIGNEE,
    history: createMemoryHistory({ initialEntries: [options.url ?? '/notifications'] }),
  });
  const server = createFakeTaskApi(app.fetchImpl);
  const state = { items: options.items ?? INBOX, count: options.count ?? 2 };
  server.on('GET /notifications', () => json({ items: state.items, nextCursor: null }));
  server.on('GET /notifications/unread-count', () => json({ count: state.count }));
  server.on('GET /tasks', () => json({ items: [], nextCursor: null }));
  const view = render(<App queryClient={app.queryClient} router={app.router} />);
  // The router's first render is asynchronous; wait for the signed-in header.
  await screen.findByRole('navigation', { name: 'Main' });
  return { ...app, ...view, server, state, user: userEvent.setup() };
}

async function inboxItems(): Promise<HTMLElement[]> {
  const main = await screen.findByRole('main');
  const list = await within(main).findByRole('list');
  return within(list).getAllByRole('listitem');
}

function badge(name: string | RegExp) {
  return within(screen.getByRole('navigation', { name: 'Main' })).findByRole('link', { name });
}

/** What a poll or a Realtime hint does: refetch every active query. */
async function refresh(app: { queryClient: { refetchQueries(filters: { type: 'active' }): Promise<unknown> } }) {
  await act(async () => {
    await app.queryClient.refetchQueries({ type: 'active' });
  });
}

afterEach(() => {
  vi.useRealTimers();
});

describe('NotificationInbox', () => {
  it('is a page of links with read and unread state as text, without axe violations', async () => {
    const { container } = await renderInbox();

    expect(await screen.findByRole('heading', { level: 1, name: 'Notifications' })).toBeInTheDocument();
    expect(document.title).toBe('Notifications – Tasks');
    const items = await inboxItems();
    expect(items).toHaveLength(3);

    const overdue = within(items[0]!).getByRole('link', { name: /^A task is overdue/ });
    expect(overdue).toHaveAttribute('href', `/tasks/${OTHER_TASK_ID}`);
    expect(within(items[0]!).getByText('Unread', { exact: true })).toBeInTheDocument();
    expect(items[0]!.querySelector('time')).toHaveAttribute('dateTime', '2026-11-20T10:00:00Z');

    expect(within(items[1]!).getByRole('link', { name: /^New comment on a task/ })).toHaveAttribute(
      'href',
      `/tasks/${TASK_ID}`,
    );
    expect(within(items[1]!).getByText('Unread', { exact: true })).toBeInTheDocument();

    expect(within(items[2]!).getByRole('link', { name: /^You were assigned a task/ })).toBeInTheDocument();
    expect(within(items[2]!).getByText('Read', { exact: true })).toBeInTheDocument();
    expect(within(items[2]!).queryByRole('button')).not.toBeInTheDocument();

    expect(await axe(container)).toHaveNoViolations();
  });

  it('names each Mark read button after its own notification', async () => {
    await renderInbox();
    const items = await inboxItems();

    for (const item of items.slice(0, 2)) {
      const link = within(item).getByRole('link');
      const linkName = link.textContent?.replace(/\s+/g, ' ').trim() ?? '';
      expect(within(item).getByRole('button', { name: `Mark read: ${linkName}` })).toBeInTheDocument();
    }
    const names = screen.getAllByRole('button', { name: /^Mark read: / }).map((b) => b.getAttribute('aria-label') ?? b.textContent);
    expect(new Set(names).size).toBe(names.length);
  });

  it('shows the unread count in the badge link’s accessible name', async () => {
    await renderInbox({ count: 2 });

    const link = await badge('Notifications, 2 unread');
    expect(link).toHaveAttribute('href', '/notifications');
  });

  it('says when nothing is unread instead of relying on the badge’s absence', async () => {
    await renderInbox({ count: 0, items: [entry(ENTRY_A, { readAt: '2026-11-20T09:10:00Z' })] });

    expect(await badge('Notifications, no unread')).toBeInTheDocument();
  });

  it('shows the badge on every signed-in page', async () => {
    await renderInbox({ url: '/', count: 3 });

    await screen.findByRole('heading', { level: 1, name: 'My tasks' });
    expect(await badge('Notifications, 3 unread')).toBeInTheDocument();
  });

  it('marks a notification read, keeps the ID exact and moves focus to its link', async () => {
    const app = await renderInbox();
    const [, comment] = await inboxItems();
    app.server.on(`POST /notifications/${ENTRY_B}/read`, () => {
      app.state.count = 1;
      return json(entry(ENTRY_B, { type: 'comment_added', readAt: '2026-11-20T11:00:00Z' }));
    });
    app.state.items = INBOX.map((n) => (n.id === ENTRY_B ? { ...n, readAt: '2026-11-20T11:00:00Z' } : n));

    await app.user.click(within(comment!).getByRole('button', { name: /^Mark read: / }));

    const [call] = app.server.calls(`POST /notifications/${ENTRY_B}/read`);
    expect(call).toBeDefined();
    expect(call!.headers.get('Idempotency-Key')).toMatch(UUID);
    const items = await inboxItems();
    await waitFor(() => expect(within(items[1]!).getByText('Read', { exact: true })).toBeInTheDocument());
    expect(within(items[1]!).queryByRole('button')).not.toBeInTheDocument();
    expect(within(items[1]!).getByRole('link')).toHaveFocus();
    expect(await badge('Notifications, 1 unread')).toBeInTheDocument();
    await waitFor(() => expect(liveRegion()).toHaveTextContent('Notification marked as read'));
  });

  it('keeps the button and focus when marking read fails, and says so', async () => {
    const app = await renderInbox();
    const [overdue] = await inboxItems();
    const pending = deferred();
    app.server.once(`POST /notifications/${ENTRY_C}/read`, () => pending.promise);

    const button = within(overdue!).getByRole('button', { name: /^Mark read: / });
    await app.user.click(button);
    pending.resolve(problem(503, 'DEPENDENCY_UNAVAILABLE'));

    expect(await screen.findByText('Could not mark the notification as read.', OUTSIDE_LIVE_REGION)).toBeInTheDocument();
    expect(within(overdue!).getByText('Unread', { exact: true })).toBeInTheDocument();
    expect(button).toHaveFocus();
    await waitFor(() => expect(liveRegion()).toHaveTextContent('Could not mark the notification as read.'));
  });

  it('distinguishes an empty inbox from one that failed to load', async () => {
    const empty = await renderInbox({ items: [], count: 0 });
    expect(await screen.findByText('You have no notifications.')).toBeInTheDocument();
    expect(screen.queryByText('Notifications could not be loaded.')).not.toBeInTheDocument();
    expect(await axe(empty.container)).toHaveNoViolations();
    empty.unmount();

    const failed = await renderInbox();
    failed.server.on('GET /notifications', () => problem(503, 'DEPENDENCY_UNAVAILABLE'));
    await refresh(failed);
    expect(await screen.findByText('Notifications could not be loaded.')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /^A task is overdue/ })).not.toBeInTheDocument();
    expect(screen.queryByText('You have no notifications.')).not.toBeInTheDocument();
    expect(await axe(failed.container)).toHaveNoViolations();
  });

  it('does not announce the first count after sign-in', async () => {
    await renderInbox({ count: 2 });
    await badge('Notifications, 2 unread');

    await new Promise((resolve) => setTimeout(resolve, 200));
    expect(liveRegion()).toHaveTextContent('');
  });

  it('announces new arrivals at most once per 10 seconds, the latest count winning', async () => {
    const app = await renderInbox({ count: 2 });
    await badge('Notifications, 2 unread');
    vi.useFakeTimers({ shouldAdvanceTime: true, toFake: ['setTimeout', 'clearTimeout', 'Date'] });

    app.state.count = 3;
    await refresh(app);
    expect(await badge('Notifications, 3 unread')).toBeInTheDocument();
    act(() => vi.advanceTimersByTime(100));
    expect(liveRegion()).toHaveTextContent('You have 3 unread notifications');

    app.state.count = 4;
    await refresh(app);
    app.state.count = 5;
    await refresh(app);
    expect(await badge('Notifications, 5 unread')).toBeInTheDocument();
    act(() => vi.advanceTimersByTime(5_000));
    expect(liveRegion()).toHaveTextContent('You have 3 unread notifications');

    act(() => vi.advanceTimersByTime(NOTIFICATION_COUNT_INTERVAL_MS));
    expect(liveRegion()).toHaveTextContent('You have 5 unread notifications');
    expect(liveRegion()).not.toHaveTextContent('4');
  });

  it('uses the singular for one unread notification and stays quiet when the count drops', async () => {
    const app = await renderInbox({ count: 0, items: [] });
    await badge('Notifications, no unread');
    vi.useFakeTimers({ shouldAdvanceTime: true, toFake: ['setTimeout', 'clearTimeout', 'Date'] });

    app.state.count = 1;
    await refresh(app);
    act(() => vi.advanceTimersByTime(100));
    expect(liveRegion()).toHaveTextContent('You have 1 unread notification');

    act(() => vi.advanceTimersByTime(NOTIFICATION_COUNT_INTERVAL_MS));
    app.state.count = 0;
    await refresh(app);
    expect(await badge('Notifications, no unread')).toBeInTheDocument();
    act(() => vi.advanceTimersByTime(NOTIFICATION_COUNT_INTERVAL_MS));
    expect(liveRegion()).toHaveTextContent('You have 1 unread notification');
  });

  it('never moves focus when a background refresh changes the inbox', async () => {
    const app = await renderInbox();
    const [first] = await inboxItems();
    const link = within(first!).getByRole('link');
    link.focus();

    app.state.items = [entry('9007199254741007', { type: 'due_soon', createdAt: '2026-11-20T12:00:00Z' }), ...INBOX];
    app.state.count = 3;
    await refresh(app);

    await waitFor(async () => expect(await inboxItems()).toHaveLength(4));
    expect(link).toHaveFocus();
  });
});
