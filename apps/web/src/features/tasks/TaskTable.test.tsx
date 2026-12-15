import type { Task } from '@task-management/api-client';
import { createMemoryHistory } from '@tanstack/react-router';
import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it } from 'vitest';
import { axe } from 'vitest-axe';
import { App } from '../../app';
import { CREATOR, createTestApp } from '../../test/fakeAuth';
import { TASK_ID, createFakeTaskApi, json, makeTask, problem, taskResponse } from '../../test/taskApi';
import { storageKey } from './TaskTablePreferences';

/** The home page's single list, through the real router and generated client. */
async function renderList(url: string, respond: (query: URLSearchParams) => Response) {
  const app = await createTestApp({ signedInAs: CREATOR, history: createMemoryHistory({ initialEntries: [url] }) });
  const server = createFakeTaskApi(app.fetchImpl);
  server.on('GET /tasks', ({ query }) => respond(query));
  const view = render(<App queryClient={app.queryClient} router={app.router} />);
  await screen.findByRole('heading', { level: 1, name: 'My tasks' });
  return { ...app, ...view, server, user: userEvent.setup() };
}

function page(items: Task[], nextCursor: string | null = null) {
  return json({ items, nextCursor });
}

function listSection(name: string): HTMLElement {
  return screen.getByRole('region', { name });
}

afterEach(() => window.localStorage.clear());

describe('TaskTable', () => {
  it('shows a captioned table with column headers, aria-sort, text states and title links', async () => {
    const overdue = makeTask({ title: 'Send invoices', isOverdue: true, status: 'blocked', priority: 'high' });
    const undated = makeTask({ id: '9007199254740997', title: 'Tidy the wiki', dueAt: null, dueTimeZone: null });
    const { container } = await renderList('/', () => page([overdue, undated]));

    const table = await within(listSection('Assigned to me')).findByRole('table', { name: 'Tasks assigned to me' });
    const headers = within(table).getAllByRole('columnheader');
    expect(headers.map((th) => th.textContent)).toEqual(['Title', 'Created by', 'Assignee', 'Priority', 'Status', 'Deadline']);
    expect(headers.at(-1)).toHaveAttribute('aria-sort', 'ascending');
    expect(headers.slice(0, -1).every((th) => !th.hasAttribute('aria-sort'))).toBe(true);
    const [first, second] = within(table).getAllByRole('row').slice(1);
    expect(within(first!).getByRole('rowheader')).toHaveTextContent('Send invoices');
    expect(within(first!).getByRole('link', { name: 'Send invoices' })).toHaveAttribute('href', `/tasks/${TASK_ID}`);
    expect(first).toHaveTextContent('High');
    expect(first).toHaveTextContent('Blocked');
    expect(first).toHaveTextContent('Overdue');
    expect(second).toHaveTextContent('No deadline');
    expect(second).not.toHaveTextContent('Overdue');
    expect(await axe(container)).toHaveNoViolations();
  });

  it('marks a descending deadline sort on the column header', async () => {
    await renderList('/?sort=dueDesc', () => page([makeTask()]));
    const header = await screen.findByRole('columnheader', { name: 'Deadline' });
    expect(header).toHaveAttribute('aria-sort', 'descending');
  });

  it('switches lists with the Task lists navigation', async () => {
    const { server, user } = await renderList('/', (query) =>
      query.get('view') === 'created' ? page([]) : page([makeTask()]),
    );
    const nav = screen.getByRole('navigation', { name: 'Task lists' });
    expect(within(nav).getByRole('link', { name: 'Assigned to me' })).toHaveAttribute('aria-current', 'page');

    await user.click(within(nav).getByRole('link', { name: 'Created by me' }));

    expect(await within(listSection('Created by me')).findByText('You have not created any tasks.')).toBeVisible();
    expect(within(nav).getByRole('link', { name: 'Created by me' })).toHaveAttribute('aria-current', 'page');
    expect(server.calls('GET /tasks').at(-1)?.query.get('view')).toBe('created');
  });

  it('says a failed list could not be loaded, distinctly from an empty or unmatched one', async () => {
    const failed = await renderList('/', () => problem(503, 'DEPENDENCY_UNAVAILABLE'));
    expect(await screen.findByText('Your tasks could not be loaded.', {}, { timeout: 3000 })).toBeVisible();
    expect(within(listSection('Assigned to me')).getByRole('button', { name: 'Try again' })).toBeInTheDocument();
    expect(await axe(failed.container)).toHaveNoViolations();
    failed.unmount();

    const empty = await renderList('/', () => page([]));
    expect(await screen.findByText('No tasks are assigned to you.')).toBeVisible();
    empty.unmount();

    await renderList('/?priority=high', () => page([]));
    expect(await screen.findByText('No tasks match these filters and search.')).toBeVisible();
    expect(screen.queryByText('No tasks are assigned to you.')).not.toBeInTheDocument();
  });

  it('loads more with the cursor and moves focus to the first new row', async () => {
    const second = makeTask({ id: '9007199254740999', title: 'Second page task' });
    const { server, user } = await renderList('/', (query) =>
      query.get('cursor') === 'cursor-2' ? page([second]) : page([makeTask()], 'cursor-2'),
    );

    await user.click(await within(listSection('Assigned to me')).findByRole('button', { name: 'Load more tasks' }));

    const link = await screen.findByRole('link', { name: 'Second page task' });
    await waitFor(() => expect(link).toHaveFocus());
    expect(server.calls('GET /tasks').at(-1)?.query.get('cursor')).toBe('cursor-2');
    expect(within(listSection('Assigned to me')).queryByRole('button', { name: 'Load more tasks' })).not.toBeInTheDocument();
  });

  it('does not reorder rows under keyboard focus during a refresh', async () => {
    const a = makeTask({ id: '9007199254741011', title: 'Alpha' });
    const b = makeTask({ id: '9007199254741013', title: 'Bravo' });
    let order = [a, b];
    const { queryClient, server } = await renderList('/', () => page(order));
    const alpha = await screen.findByRole('link', { name: 'Alpha' });
    act(() => alpha.focus());

    order = [{ ...b, title: 'Bravo (renamed)' }, a];
    const calls = server.calls('GET /tasks').length;
    await act(async () => {
      await queryClient.refetchQueries({ queryKey: ['user', CREATOR.id, 'tasks', 'list'] });
    });
    await waitFor(() => expect(server.calls('GET /tasks').length).toBeGreaterThan(calls));
    await screen.findByRole('link', { name: 'Bravo (renamed)' });

    const titles = () => screen.getAllByRole('rowheader').map((th) => th.textContent);
    expect(titles()).toEqual(['Alpha', 'Bravo (renamed)']);
    expect(screen.getByRole('link', { name: 'Alpha' })).toHaveFocus();

    act(() => screen.getByRole('button', { name: 'Apply filters' }).focus());
    await waitFor(() => expect(titles()).toEqual(['Bravo (renamed)', 'Alpha']));
  });

  it('lays out columns from the saved preferences for this user and list', async () => {
    window.localStorage.setItem(
      storageKey(CREATOR.id, 'assigned'),
      JSON.stringify({
        version: 1,
        columns: [
          { id: 'title', visible: true },
          { id: 'deadline', visible: true },
          { id: 'status', visible: true },
          { id: 'priority', visible: false },
          { id: 'creator', visible: true },
          { id: 'assignee', visible: false },
        ],
      }),
    );
    const { user } = await renderList('/', () => page([makeTask()]));

    const table = await screen.findByRole('table', { name: 'Tasks assigned to me' });
    expect(within(table).getAllByRole('columnheader').map((th) => th.textContent)).toEqual([
      'Title',
      'Deadline',
      'Status',
      'Created by',
    ]);

    await user.click(screen.getByRole('button', { name: 'Customize columns' }));
    const dialog = await screen.findByRole('dialog', { name: 'Customize columns' });
    await user.click(within(dialog).getByRole('checkbox', { name: 'Show Priority' }));
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    expect(within(table).getAllByRole('columnheader').map((th) => th.textContent)).toContain('Priority');
  });

  it('opens the task details page from a title link', async () => {
    const { server, user } = await renderList('/', () => page([makeTask()]));
    server.on(`GET /tasks/${TASK_ID}`, () => taskResponse(makeTask()));

    await user.click(await screen.findByRole('link', { name: 'Prepare quarterly report' }));

    const heading = await screen.findByRole('heading', { level: 1, name: 'Prepare quarterly report' });
    await waitFor(() => expect(heading).toHaveFocus());
  });
});
