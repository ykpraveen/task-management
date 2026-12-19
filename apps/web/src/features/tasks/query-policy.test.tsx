/*
 * Query policy (T077, FR-026; contracts/ui-accessibility.md rows "Background refresh",
 * "Conflict or stale-data notice" and "Access denied after revocation").
 */
import { act, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { axe } from 'vitest-axe';
import { ASSIGNEE } from '../../test/fakeAuth';
import {
  ASSIGNEE_PERMISSIONS,
  TASK_ID,
  createTaskTestApp,
  liveRegion,
  makeTask,
  problem,
  taskResponse,
} from '../../test/taskApi';
import { ApiError, taskKeys } from './api';
import { STALE_MESSAGE } from './notices';
import { ACTIVE_POLL_MS, clearTaskContent, createQueryClient, retryRead } from './query-policy';
import { TaskDetails } from './TaskDetails';

const TASK_PATH = `/tasks/${TASK_ID}`;
const TITLE = 'Prepare quarterly report';
const DESCRIPTION = 'Collect the numbers from finance.';

async function renderDetails() {
  const app = await createTaskTestApp(ASSIGNEE);
  const task = makeTask({ title: TITLE, description: DESCRIPTION, permissions: ASSIGNEE_PERMISSIONS });
  app.server.on(`GET ${TASK_PATH}`, () => taskResponse(task));
  const { container } = app.render(<TaskDetails api={app.api} session={app.session} taskId={TASK_ID} />);
  await screen.findByRole('heading', { level: 1, name: TITLE });
  return { ...app, container, task, user: userEvent.setup() };
}

/** What a poll does: refetch every active query. */
async function backgroundRefresh(app: { queryClient: ReturnType<typeof createQueryClient> }) {
  await act(async () => {
    await app.queryClient.refetchQueries({ type: 'active' });
  });
}

describe('query policy defaults', () => {
  it('polls every 10 seconds, refetches on focus and reconnect, and never retries mutations', () => {
    const defaults = createQueryClient().getDefaultOptions();
    expect(ACTIVE_POLL_MS).toBe(10_000);
    expect(defaults.queries?.refetchInterval).toBe(10_000);
    expect(defaults.queries?.refetchIntervalInBackground).toBe(false);
    expect(defaults.queries?.refetchOnWindowFocus).toBe('always');
    expect(defaults.queries?.refetchOnReconnect).toBe('always');
    expect(defaults.mutations?.retry).toBe(0);
  });

  it('retries a read once after a server or network failure, never after a client error', () => {
    expect(retryRead(0, new ApiError(503, null))).toBe(true);
    expect(retryRead(0, new TypeError('Network request failed'))).toBe(true);
    expect(retryRead(1, new ApiError(503, null))).toBe(false);
    expect(retryRead(0, new ApiError(404, null))).toBe(false);
    expect(retryRead(0, new ApiError(403, null))).toBe(false);
  });
});

describe('background refresh of task details', () => {
  it('updates silently: no announcement and no focus change, and a comment draft is kept', async () => {
    const app = await renderDetails();
    const composer = screen.getByRole('textbox', { name: 'Comment' });
    await app.user.type(composer, 'Half-written thought');
    const announced = liveRegion().textContent;

    app.server.on(`GET ${TASK_PATH}`, () => taskResponse({ ...app.task, description: 'Changed meanwhile', version: '2' }));
    await backgroundRefresh(app);

    expect(await screen.findByText('Changed meanwhile')).toBeInTheDocument();
    expect(composer).toHaveFocus();
    expect(composer).toHaveValue('Half-written thought');
    expect(liveRegion().textContent).toBe(announced);
  });

  it('keeps the task and unsaved input on a failed refresh and shows a focusable stale-data notice', async () => {
    const app = await renderDetails();
    const composer = screen.getByRole('textbox', { name: 'Comment' });
    await app.user.type(composer, 'Draft');

    app.server.on(`GET ${TASK_PATH}`, () => problem(503, 'DEPENDENCY_UNAVAILABLE'));
    await backgroundRefresh(app);

    const notice = await screen.findByRole('region', { name: STALE_MESSAGE });
    expect(notice).toHaveAttribute('tabindex', '-1');
    expect(screen.getByRole('heading', { level: 1, name: TITLE })).toBeInTheDocument();
    expect(composer).toHaveFocus();
    expect(composer).toHaveValue('Draft');
    await waitFor(() => expect(liveRegion()).toHaveTextContent(STALE_MESSAGE));
    expect(await axe(app.container)).toHaveNoViolations();

    // Recovery removes the notice without further announcements.
    app.server.on(`GET ${TASK_PATH}`, () => taskResponse(app.task));
    await app.user.click(screen.getByRole('button', { name: 'Reload' }));
    await waitFor(() => expect(screen.queryByRole('region', { name: STALE_MESSAGE })).not.toBeInTheDocument());
    expect(composer).toHaveValue('Draft');
  });

  it('clears the task content and focuses the access-denied heading when a refresh is denied', async () => {
    const app = await renderDetails();
    const listKey = taskKeys.list(ASSIGNEE.id, 'assigned');
    app.queryClient.setQueryData(listKey, { pages: [{ items: [app.task], nextCursor: null }], pageParams: [undefined] });

    app.server.on(`GET ${TASK_PATH}`, () => problem(404, 'NOT_FOUND'));
    await backgroundRefresh(app);

    const heading = await screen.findByRole('heading', { level: 1, name: 'Task not available' });
    await waitFor(() => expect(heading).toHaveFocus());
    expect(screen.queryByText(TITLE)).not.toBeInTheDocument();
    expect(screen.queryByText(DESCRIPTION)).not.toBeInTheDocument();
    expect(screen.queryByRole('textbox', { name: 'Comment' })).not.toBeInTheDocument();

    expect(app.queryClient.getQueryData(taskKeys.detail(ASSIGNEE.id, TASK_ID))).toBeUndefined();
    expect(app.queryClient.getQueryData(taskKeys.comments(ASSIGNEE.id, TASK_ID))).toBeUndefined();
    expect(app.queryClient.getQueryData<{ pages: { items: unknown[] }[] }>(listKey)?.pages[0]?.items).toEqual([]);
    expect(await axe(app.container)).toHaveNoViolations();
  });

  it('switches to the access-denied view as soon as a task section is denied', async () => {
    const app = await renderDetails();
    app.server.on(`GET ${TASK_PATH}`, () => problem(404, 'NOT_FOUND'));
    app.server.on(`GET ${TASK_PATH}/comments`, () => problem(404, 'NOT_FOUND'));

    await act(async () => {
      await app.queryClient.refetchQueries({ queryKey: taskKeys.comments(ASSIGNEE.id, TASK_ID) });
    });

    expect(await screen.findByRole('heading', { level: 1, name: 'Task not available' })).toBeInTheDocument();
  });
});

describe('clearTaskContent', () => {
  it('leaves other tasks and other accounts untouched', async () => {
    const app = await createTaskTestApp(ASSIGNEE);
    const other = makeTask({ id: '9007199254740999', title: 'Other task' });
    const denied = makeTask();
    const listKey = taskKeys.list(ASSIGNEE.id, 'assigned');
    const otherAccount = taskKeys.detail('00000000-0000-4000-8000-000000000000', TASK_ID);
    app.queryClient.setQueryData(listKey, { pages: [{ items: [denied, other], nextCursor: null }], pageParams: [undefined] });
    app.queryClient.setQueryData(taskKeys.detail(ASSIGNEE.id, other.id), other);
    app.queryClient.setQueryData(otherAccount, denied);

    clearTaskContent(app.queryClient, ASSIGNEE.id, TASK_ID);

    const pages = app.queryClient.getQueryData<{ pages: { items: { id: string }[] }[] }>(listKey);
    expect(pages?.pages[0]?.items.map((t) => t.id)).toEqual([other.id]);
    expect(app.queryClient.getQueryData(taskKeys.detail(ASSIGNEE.id, other.id))).toEqual(other);
    expect(app.queryClient.getQueryData(otherAccount)).toEqual(denied);
  });
});
