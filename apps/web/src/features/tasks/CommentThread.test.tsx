/*
 * Assumed contract for CommentThread (T063). Rendered inside QueryClientProvider and
 * LiveRegionProvider but outside the router.
 *
 *   <CommentThread api={ApiClients} session={SessionController} userId={string} task={Task} />
 *
 * - A region named by its h2 "Comments". Comments load from GET /tasks/{id}/comments and
 *   render oldest first as an `ol`; each item shows the author's display name, the time in a
 *   `time` element with `dateTime` set to `createdAt`, and the text as plain text (never HTML).
 *   No comments shows "No comments yet."; a failed read shows "Comments could not be loaded."
 * - With `task.permissions.comment` there is a composer: a textarea labeled "Comment" whose
 *   accessible description states "Up to 10,000 characters", and a submit button
 *   "Post comment". Without the permission there is no composer.
 * - Whitespace-only text or more than 10,000 characters marks the textarea aria-invalid with a
 *   described error and sends nothing; focus stays in the textarea.
 * - Posting sends POST /tasks/{id}/comments with `{ text }` (trimmed) and a UUID
 *   Idempotency-Key, and no If-Match. A retry of the same text reuses the key.
 * - Success appends the comment, clears the textarea, keeps focus in it and announces
 *   "Comment posted" politely. Nothing is shown as posted before the server answers 2xx.
 * - Failure keeps the typed text and focus in the textarea, shows text containing
 *   "Comment not posted" and announces it.
 */
import type { TaskApi } from '@task-management/api-client';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { axe } from 'vitest-axe';
import { ASSIGNEE, CREATOR, type FakeAccount } from '../../test/fakeAuth';
import {
  ASSIGNEE_PERMISSIONS,
  ASSIGNEE_SUMMARY,
  CREATOR_SUMMARY,
  OUTSIDE_LIVE_REGION,
  TASK_ID,
  UUID,
  createTaskTestApp,
  deferred,
  json,
  liveRegion,
  makeTask,
  problem,
  type FakeTaskApi,
} from '../../test/taskApi';
import { CommentThread } from './CommentThread';

type Comment = TaskApi.components['schemas']['Comment'];
type Task = ReturnType<typeof makeTask>;

const COMMENTS = `/tasks/${TASK_ID}/comments`;
const LIMIT = 10_000;

function comment(id: string, overrides: Partial<Comment> = {}): Comment {
  return {
    id,
    taskId: TASK_ID,
    author: CREATOR_SUMMARY,
    text: `Comment ${id}`,
    createdAt: '2026-11-01T09:00:00Z',
    ...overrides,
  };
}

async function renderThread(
  options: { account?: FakeAccount; task?: Task; setup?: (server: FakeTaskApi) => void } = {},
) {
  const account = options.account ?? CREATOR;
  const app = await createTaskTestApp(account);
  options.setup?.(app.server);
  const view = app.render(
    <CommentThread api={app.api} session={app.session} userId={account.id} task={options.task ?? makeTask()} />,
  );
  return { ...app, view };
}

function region(): HTMLElement {
  return screen.getByRole('region', { name: 'Comments' });
}

function threadItems(): HTMLElement[] {
  const list = region().querySelector(':scope ol');
  if (!list) return [];
  return Array.from(list.children) as HTMLElement[];
}

function composer(): HTMLTextAreaElement {
  return screen.getByRole('textbox', { name: 'Comment' }) as HTMLTextAreaElement;
}

describe('CommentThread', () => {
  it('lists comments oldest first as an ordered list with author and time as text', async () => {
    const { view } = await renderThread({
      setup: (server) =>
        server.on(`GET ${COMMENTS}`, () =>
          json({
            items: [
              comment('11', { text: 'First <b>note</b>' }),
              comment('12', { author: ASSIGNEE_SUMMARY, createdAt: '2026-11-02T09:00:00Z', text: 'Second note' }),
            ],
            nextCursor: null,
          }),
        ),
    });

    await waitFor(() => expect(threadItems()).toHaveLength(2));
    const [first, second] = threadItems() as [HTMLElement, HTMLElement];
    expect(region().querySelector('ol')?.tagName).toBe('OL');
    expect(first).toHaveTextContent('Casey Creator');
    expect(first.querySelector('time')).toHaveAttribute('dateTime', '2026-11-01T09:00:00Z');
    // Plain text: markup in a comment is shown, never interpreted.
    expect(first).toHaveTextContent('First <b>note</b>');
    expect(first.querySelector('b')).toBeNull();
    expect(second).toHaveTextContent('Avery Assignee');
    expect(second).toHaveTextContent('Second note');

    expect(await axe(view.container)).toHaveNoViolations();
  });

  it('distinguishes an empty thread from a failed read', async () => {
    const empty = await renderThread();
    expect(await within(region()).findByText('No comments yet.')).toBeInTheDocument();
    empty.view.unmount();

    await renderThread({ setup: (server) => server.on(`GET ${COMMENTS}`, () => problem(403, 'FORBIDDEN')) });
    expect(await within(region()).findByText('Comments could not be loaded.')).toBeInTheDocument();
  });

  it('labels the composer and announces its character limit', async () => {
    const { view } = await renderThread();
    const textarea = composer();
    expect(textarea.tagName).toBe('TEXTAREA');
    expect(textarea).toHaveAccessibleDescription(/Up to 10,000 characters/);
    expect(screen.getByRole('button', { name: 'Post comment' })).toBeInTheDocument();
    expect(await axe(view.container)).toHaveNoViolations();
  });

  it('offers no composer without the comment permission', async () => {
    await renderThread({ task: makeTask({ permissions: { ...ASSIGNEE_PERMISSIONS, comment: false } }) });
    await within(region()).findByText('No comments yet.');
    expect(screen.queryByRole('textbox', { name: 'Comment' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Post comment' })).not.toBeInTheDocument();
  });

  it('allows the assignee to comment on a done task', async () => {
    const { server } = await renderThread({
      account: ASSIGNEE,
      task: makeTask({ status: 'done', permissions: ASSIGNEE_PERMISSIONS }),
      setup: (server) =>
        server.on(`POST ${COMMENTS}`, ({ body }) =>
          json(comment('21', { author: ASSIGNEE_SUMMARY, text: (body as { text: string }).text }), 201),
        ),
    });
    await userEvent.type(composer(), 'Follow-up after completion');
    await userEvent.click(screen.getByRole('button', { name: 'Post comment' }));
    await waitFor(() => expect(server.calls(`POST ${COMMENTS}`)).toHaveLength(1));
  });

  it('rejects whitespace-only text without sending and keeps focus in the composer', async () => {
    const { server, view } = await renderThread();
    await userEvent.type(composer(), '   ');
    await userEvent.click(screen.getByRole('button', { name: 'Post comment' }));

    await waitFor(() => expect(composer()).toHaveAttribute('aria-invalid', 'true'));
    expect(composer()).toHaveAccessibleDescription(/comment/i);
    expect(composer()).toHaveFocus();
    expect(server.mutations()).toHaveLength(0);
    expect(await axe(view.container)).toHaveNoViolations();
  });

  it('rejects text over the limit without sending', async () => {
    const { server } = await renderThread();
    const textarea = composer();
    // Paste rather than type 10,001 characters one by one.
    textarea.focus();
    await userEvent.paste('x'.repeat(LIMIT + 1));
    await userEvent.click(screen.getByRole('button', { name: 'Post comment' }));

    await waitFor(() => expect(composer()).toHaveAttribute('aria-invalid', 'true'));
    expect(composer()).toHaveAccessibleDescription(/10,000 characters/);
    expect(server.mutations()).toHaveLength(0);
  });

  it('posts trimmed text with an Idempotency-Key, then clears, keeps focus and announces', async () => {
    const response = deferred();
    const { server } = await renderThread({
      setup: (server) => server.once(`POST ${COMMENTS}`, () => response.promise),
    });

    await userEvent.type(composer(), '  Numbers are in the shared folder  ');
    await userEvent.click(screen.getByRole('button', { name: 'Post comment' }));

    const [request] = server.calls(`POST ${COMMENTS}`);
    expect(request?.body).toEqual({ text: 'Numbers are in the shared folder' });
    expect(request?.headers.get('Idempotency-Key')).toMatch(UUID);
    expect(request?.headers.get('If-Match')).toBeNull();
    // Pending: nothing is shown or announced as posted yet.
    expect(threadItems()).toHaveLength(0);
    expect(liveRegion()).not.toHaveTextContent('Comment posted');

    response.resolve(json(comment('31', { text: 'Numbers are in the shared folder' }), 201));

    await waitFor(() => expect(liveRegion()).toHaveTextContent('Comment posted'));
    await waitFor(() => expect(threadItems()).toHaveLength(1));
    expect(threadItems()[0]).toHaveTextContent('Numbers are in the shared folder');
    expect(composer()).toHaveValue('');
    expect(composer()).toHaveFocus();
  });

  it('keeps the text and focus after a failed submission and announces the failure', async () => {
    const { server, view } = await renderThread({
      setup: (server) => server.once(`POST ${COMMENTS}`, () => problem(503, 'DEPENDENCY_UNAVAILABLE')),
    });

    await userEvent.type(composer(), 'Please check the totals');
    await userEvent.click(screen.getByRole('button', { name: 'Post comment' }));

    await waitFor(() => expect(liveRegion()).toHaveTextContent(/Comment not posted/));
    expect(screen.getByText(/Comment not posted/, OUTSIDE_LIVE_REGION)).toBeInTheDocument();
    expect(composer()).toHaveValue('Please check the totals');
    expect(composer()).toHaveFocus();
    expect(threadItems()).toHaveLength(0);
    expect(await axe(view.container)).toHaveNoViolations();

    // Retrying the identical comment reuses the key so a lost response cannot post it twice.
    server.once(`POST ${COMMENTS}`, () => json(comment('41', { text: 'Please check the totals' }), 201));
    await userEvent.click(screen.getByRole('button', { name: 'Post comment' }));
    await waitFor(() => expect(server.calls(`POST ${COMMENTS}`)).toHaveLength(2));
    const [first, second] = server.calls(`POST ${COMMENTS}`);
    expect(second?.headers.get('Idempotency-Key')).toBe(first?.headers.get('Idempotency-Key'));
    await waitFor(() => expect(liveRegion()).toHaveTextContent('Comment posted'));
  });
});
