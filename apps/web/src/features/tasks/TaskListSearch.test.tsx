/*
 * Assumed contract for URL-backed list search (T074 task-list-route.tsx, T075 TaskTable.tsx;
 * FR-009, FR-030, SC-016). Rendered through the real router, session and generated client.
 *
 * Page URL (home route "/"), validated by the route before anything is requested:
 * - `view` = assigned | created (default assigned); `status` and `priority` = comma-separated
 *   wire values (`status=todo,blocked`); `assignee` = a user UUID; `dueFrom`/`dueTo` = ISO
 *   calendar dates (YYYY-MM-DD, real dates); `noDeadline` = true; `sort` = dueAsc | dueDesc
 *   (default dueAsc). Values are written in that readable form, never as JSON.
 * - An invalid value or a contradiction (noDeadline with a date, dueFrom after dueTo) shows a
 *   heading "These list settings are not valid" with one line per problem and a link
 *   "Show all tasks" to the unfiltered view. No GET /tasks is sent for an invalid URL.
 * - Free text and paging positions never appear in the page URL: a `query`, `search` or
 *   `cursor` parameter in an opened URL is dropped (the URL is replaced without it) and is not
 *   sent to the API.
 *
 * Page: h1 "My tasks"; a nav "Task lists" with links "Assigned to me" and "Created by me"
 * (aria-current on the active one); a form named "Filter tasks" with a textbox "Search title
 * and description", fieldsets "Status" and "Priority" of checkboxes named by their labels, date
 * inputs "Due from" and "Due to", a checkbox "Only tasks without a deadline", a select "Sort by
 * deadline" with options "Earliest first"/"Latest first", and a button "Apply filters". Applying
 * pushes a history entry with the non-text settings and requests the first page (no cursor)
 * with GET /tasks?view&status*&priority*&assigneeId&dueFrom&dueTo&noDeadline&sort&query&limit.
 * The form shows the settings of the current URL, including after Back/Forward.
 * - Signing in as another account clears search text, cursors, URL filters and the previous
 *   account's cached lists before the next account's list is requested.
 */
import type { Task } from '@task-management/api-client';
import { createMemoryHistory } from '@tanstack/react-router';
import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { axe } from 'vitest-axe';
import { App } from '../../app';
import { ASSIGNEE, CREATOR, createTestApp } from '../../test/fakeAuth';
import { ASSIGNEE_SUMMARY, createFakeTaskApi, json, makeTask, type RecordedRequest } from '../../test/taskApi';

const LIST = 'GET /tasks';

async function renderAt(url: string, items: (request: RecordedRequest) => { items: Task[]; nextCursor: string | null } = () => ({
  items: [makeTask()],
  nextCursor: null,
})) {
  const history = createMemoryHistory({ initialEntries: [url] });
  const app = await createTestApp({ signedInAs: CREATOR, history });
  const server = createFakeTaskApi(app.fetchImpl);
  server.on(LIST, (request) => json(items(request)));
  const view = render(<App queryClient={app.queryClient} router={app.router} />);
  await screen.findByRole('heading', { level: 1, name: 'My tasks' });
  return { ...app, ...view, server, history, user: userEvent.setup() };
}

function filterForm(): HTMLElement {
  return screen.getByRole('form', { name: 'Filter tasks' });
}

function checkbox(group: string, name: string): HTMLInputElement {
  return within(screen.getByRole('group', { name: group })).getByRole('checkbox', { name }) as HTMLInputElement;
}

function sortSelect(): HTMLSelectElement {
  return within(filterForm()).getByRole('combobox', { name: 'Sort by deadline' }) as HTMLSelectElement;
}

function searchBox(): HTMLInputElement {
  return within(filterForm()).getByRole('textbox', { name: 'Search title and description' }) as HTMLInputElement;
}

function urlParams(app: { router: { state: { location: { searchStr: string } } } }): URLSearchParams {
  return new URLSearchParams(app.router.state.location.searchStr);
}

function lastList(server: { calls(key: string): RecordedRequest[] }): URLSearchParams {
  const call = server.calls(LIST).at(-1);
  expect(call, 'a list request was sent').toBeDefined();
  return call!.query;
}

describe('Task list search, filters and URL state', () => {
  it('applies validated URL filters to the form and the request', async () => {
    const app = await renderAt(
      `/?view=created&status=todo,blocked&priority=high&assignee=${ASSIGNEE_SUMMARY.id}&dueFrom=2026-11-01&dueTo=2026-11-30&sort=dueDesc`,
    );

    await waitFor(() => expect(app.server.calls(LIST)).toHaveLength(1));
    const query = lastList(app.server);
    expect(query.get('view')).toBe('created');
    expect(query.getAll('status').sort()).toEqual(['blocked', 'todo']);
    expect(query.getAll('priority')).toEqual(['high']);
    expect(query.get('assigneeId')).toBe(ASSIGNEE_SUMMARY.id);
    expect(query.get('dueFrom')).toBe('2026-11-01');
    expect(query.get('dueTo')).toBe('2026-11-30');
    expect(query.get('sort')).toBe('dueDesc');
    expect(query.has('cursor')).toBe(false);
    expect(query.has('query')).toBe(false);

    expect(screen.getByRole('link', { name: 'Created by me' })).toHaveAttribute('aria-current', 'page');
    expect(checkbox('Status', 'To do')).toBeChecked();
    expect(checkbox('Status', 'Blocked')).toBeChecked();
    expect(checkbox('Status', 'Done')).not.toBeChecked();
    expect(checkbox('Priority', 'High')).toBeChecked();
    expect(within(filterForm()).getByLabelText('Due from')).toHaveValue('2026-11-01');
    expect(within(filterForm()).getByLabelText('Due to')).toHaveValue('2026-11-30');
    expect(sortSelect()).toHaveDisplayValue('Latest first');
    expect(await axe(app.container)).toHaveNoViolations();
  });

  it.each([
    ['/?status=urgent', /status/i],
    ['/?priority=critical', /priority/i],
    ['/?view=everyone', /list|view/i],
    ['/?assignee=not-a-uuid', /assignee/i],
    ['/?dueTo=2026-02-30', /due to/i],
    ['/?sort=title', /sort/i],
    ['/?noDeadline=true&dueFrom=2026-11-01', /without a deadline/i],
    ['/?dueFrom=2026-11-30&dueTo=2026-11-01', /due from.*due to|due to.*due from/i],
  ])('shows a visible, actionable error for %s and runs no query', async (url, message) => {
    const app = await renderAt(url);

    const heading = await screen.findByRole('heading', { name: 'These list settings are not valid' });
    const section = heading.closest('section, div') as HTMLElement;
    expect(section).toHaveTextContent(message);
    expect(within(section).getByRole('link', { name: 'Show all tasks' })).toBeInTheDocument();
    expect(app.server.calls(LIST)).toHaveLength(0);
    expect(await axe(app.container)).toHaveNoViolations();

    await app.user.click(within(section).getByRole('link', { name: 'Show all tasks' }));
    await waitFor(() => expect(app.server.calls(LIST)).toHaveLength(1));
    expect(screen.queryByRole('heading', { name: 'These list settings are not valid' })).not.toBeInTheDocument();
  });

  it('drops free text and cursors found in an opened URL and never sends them', async () => {
    const app = await renderAt('/?view=assigned&query=salary%20review&cursor=abc&status=todo');

    await waitFor(() => expect(app.server.calls(LIST)).toHaveLength(1));
    const query = lastList(app.server);
    expect(query.has('query')).toBe(false);
    expect(query.has('cursor')).toBe(false);
    expect(query.getAll('status')).toEqual(['todo']);
    await waitFor(() => expect(urlParams(app).has('query')).toBe(false));
    expect(urlParams(app).has('cursor')).toBe(false);
    expect(urlParams(app).get('status')).toBe('todo');
    expect(searchBox()).toHaveValue('');
  });

  it('sends free text to the API but keeps it out of the URL', async () => {
    const app = await renderAt('/');
    await waitFor(() => expect(app.server.calls(LIST)).toHaveLength(1));

    await app.user.type(searchBox(), 'salary review');
    await app.user.click(checkbox('Priority', 'High'));
    await app.user.click(within(filterForm()).getByRole('button', { name: 'Apply filters' }));

    await waitFor(() => expect(app.server.calls(LIST)).toHaveLength(2));
    expect(lastList(app.server).get('query')).toBe('salary review');
    expect(lastList(app.server).getAll('priority')).toEqual(['high']);
    expect(urlParams(app).get('priority')).toBe('high');
    expect(app.router.state.location.href).not.toMatch(/salary/);
    expect(app.history.location.href).not.toMatch(/salary/);
    expect(searchBox()).toHaveValue('salary review');
  });

  it('restores filters and sorting on Back and Forward', async () => {
    const app = await renderAt('/');
    await waitFor(() => expect(app.server.calls(LIST)).toHaveLength(1));

    await app.user.click(checkbox('Status', 'Blocked'));
    await app.user.click(within(filterForm()).getByRole('button', { name: 'Apply filters' }));
    await waitFor(() => expect(urlParams(app).get('status')).toBe('blocked'));

    await app.user.selectOptions(sortSelect(), 'Latest first');
    await app.user.click(within(filterForm()).getByRole('button', { name: 'Apply filters' }));
    await waitFor(() => expect(urlParams(app).get('sort')).toBe('dueDesc'));

    act(() => app.history.back());
    await waitFor(() => expect(urlParams(app).has('sort')).toBe(false));
    await waitFor(() => expect(sortSelect()).toHaveDisplayValue('Earliest first'));
    expect(checkbox('Status', 'Blocked')).toBeChecked();
    await waitFor(() => expect(lastList(app.server).get('sort') ?? 'dueAsc').toBe('dueAsc'));
    expect(lastList(app.server).getAll('status')).toEqual(['blocked']);

    act(() => app.history.back());
    await waitFor(() => expect(checkbox('Status', 'Blocked')).not.toBeChecked());
    expect(urlParams(app).has('status')).toBe(false);

    act(() => app.history.forward());
    act(() => app.history.forward());
    await waitFor(() => expect(sortSelect()).toHaveDisplayValue('Latest first'));
    expect(checkbox('Status', 'Blocked')).toBeChecked();
  });

  it('starts from the first page whenever the conditions change', async () => {
    const page2 = makeTask({ id: '9007199254740999', title: 'Second page task' });
    const filtered = makeTask({ id: '9007199254741001', title: 'Only high priority task', priority: 'high' });
    const app = await renderAt('/', (request) => {
      if (request.query.get('cursor') === 'c1') return { items: [page2], nextCursor: null };
      if (request.query.getAll('priority').includes('high')) return { items: [filtered], nextCursor: null };
      return { items: [makeTask()], nextCursor: 'c1' };
    });

    await app.user.click(await screen.findByRole('button', { name: 'Load more tasks' }));
    expect(await screen.findByRole('link', { name: 'Second page task' })).toBeInTheDocument();
    expect(lastList(app.server).get('cursor')).toBe('c1');

    await app.user.click(checkbox('Priority', 'High'));
    await app.user.click(within(filterForm()).getByRole('button', { name: 'Apply filters' }));

    expect(await screen.findByRole('link', { name: 'Only high priority task' })).toBeInTheDocument();
    expect(lastList(app.server).has('cursor')).toBe(false);
    expect(screen.queryByRole('link', { name: 'Second page task' })).not.toBeInTheDocument();
    expect(urlParams(app).has('cursor')).toBe(false);
  });

  it('clears search, URL filters and cached lists when another account signs in', async () => {
    const app = await renderAt('/?view=created&status=blocked');
    await waitFor(() => expect(app.server.calls(LIST)).toHaveLength(1));
    await app.user.type(searchBox(), 'confidential merger');
    await app.user.click(within(filterForm()).getByRole('button', { name: 'Apply filters' }));
    await waitFor(() => expect(lastList(app.server).get('query')).toBe('confidential merger'));

    await act(async () => {
      await app.session.signIn(ASSIGNEE.email, ASSIGNEE.password);
    });
    await act(async () => {
      await app.router.navigate({ to: '/' });
    });

    await screen.findByRole('heading', { level: 1, name: 'My tasks' });
    await waitFor(() => expect(lastList(app.server).get('view')).toBe('assigned'));
    const query = lastList(app.server);
    expect(query.has('query')).toBe(false);
    expect(query.has('status')).toBe(false);
    expect(query.has('cursor')).toBe(false);
    expect(searchBox()).toHaveValue('');
    expect(checkbox('Status', 'Blocked')).not.toBeChecked();
    expect(urlParams(app).toString()).not.toMatch(/status|created/);
    expect(app.queryClient.getQueryCache().findAll({ queryKey: ['user', CREATOR.id] })).toHaveLength(0);
  });
});
