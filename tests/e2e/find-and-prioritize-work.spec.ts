import { expect, test, type APIRequestContext, type Locator, type Page } from '@playwright/test';
import { expectNoAxeViolations } from './support/a11y';
import { DEMO_ACCOUNTS, signIn, signOut, signedInContext } from './support/accounts';
import { tabAndPress, tabTo } from './support/keyboard';

/*
 * US3 checkpoint (quickstart scenarios 6 and 7; spec User Story 3, FR-009, FR-026, FR-030,
 * SC-005, SC-016): find and prioritize personal work by keyboard, with axe on every state.
 *
 * Assumed UI contract (T074-T077; see TaskListSearch.test.tsx and TaskTablePreferences.test.tsx):
 * - Home (h1 "My tasks") has a nav "Task lists" with links "Assigned to me" / "Created by me",
 *   a form "Filter tasks" (textbox "Search title and description", fieldsets "Status" and
 *   "Priority" of checkboxes, "Due from", "Due to", checkbox "Only tasks without a deadline",
 *   select "Sort by deadline" with "Earliest first"/"Latest first", button "Apply filters") and
 *   a captioned table whose sorted column has aria-sort. "Load more tasks" moves focus to the
 *   first new row's title link. Non-text settings live in the URL; free text never does.
 * - Active queries refresh every 10 seconds without moving focus, announcing anything or
 *   replacing typed but unapplied input. A 404/403 on refresh clears the task's content and
 *   moves focus to the heading "Task not available".
 *
 * Seeding uses the task API directly with each demo user's own access token; every task title
 * carries a per-run prefix so concurrent projects and earlier runs never interfere.
 */

const REFRESH_BOUND_MS = 15_000;
const UI_PAGE_SIZE = 50;

interface SeededTask {
  id: string;
  title: string;
  version: string;
}

/** The signed-in user's Supabase access token from tab-scoped session storage. */
async function accessToken(page: Page): Promise<string> {
  const token = await page.evaluate(() => {
    for (let i = 0; i < sessionStorage.length; i += 1) {
      const key = sessionStorage.key(i);
      if (key && /auth-token$/.test(key)) {
        const value = JSON.parse(sessionStorage.getItem(key) ?? 'null') as { access_token?: string } | null;
        if (value?.access_token) return value.access_token;
      }
    }
    return null;
  });
  if (!token) throw new Error('No access token in session storage');
  return token;
}

class TaskApi {
  constructor(
    private readonly request: APIRequestContext,
    private readonly token: string,
  ) {}

  private headers(extra: Record<string, string> = {}) {
    return { Authorization: `Bearer ${this.token}`, 'Idempotency-Key': crypto.randomUUID(), ...extra };
  }

  async create(body: Record<string, unknown>): Promise<SeededTask> {
    const response = await this.request.post('/api/v1/tasks', { headers: this.headers(), data: body });
    expect(response.status(), await response.text()).toBe(201);
    const task = (await response.json()) as SeededTask;
    return { id: task.id, title: task.title, version: task.version };
  }

  async get(id: string): Promise<SeededTask> {
    const response = await this.request.get(`/api/v1/tasks/${id}`, { headers: { Authorization: `Bearer ${this.token}` } });
    expect(response.status()).toBe(200);
    return (await response.json()) as SeededTask;
  }

  async status(id: string, status: string, reason?: string): Promise<void> {
    const { version } = await this.get(id);
    const response = await this.request.post(`/api/v1/tasks/${id}/status`, {
      headers: this.headers({ 'If-Match': `"${version}"` }),
      data: reason ? { status, reason } : { status },
    });
    expect(response.status(), await response.text()).toBe(200);
  }

  async edit(id: string, patch: Record<string, unknown>): Promise<void> {
    const { version } = await this.get(id);
    const response = await this.request.patch(`/api/v1/tasks/${id}`, {
      headers: this.headers({ 'If-Match': `"${version}"` }),
      data: patch,
    });
    expect(response.status(), await response.text()).toBe(200);
  }
}

async function apiFor(page: Page): Promise<TaskApi> {
  return new TaskApi(page.request, await accessToken(page));
}

function filterForm(page: Page): Locator {
  return page.getByRole('form', { name: 'Filter tasks' });
}

function searchBox(page: Page): Locator {
  return filterForm(page).getByRole('textbox', { name: 'Search title and description' });
}

function checkbox(page: Page, group: string, name: string): Locator {
  return filterForm(page).getByRole('group', { name: group }).getByRole('checkbox', { name, exact: true });
}

function taskTable(page: Page): Locator {
  return page.getByRole('table');
}

function titleLinks(page: Page): Locator {
  return taskTable(page).getByRole('rowheader').getByRole('link');
}

function liveRegion(page: Page): Locator {
  return page.getByTestId('live-region');
}

async function applyFilters(page: Page): Promise<void> {
  await tabAndPress(page, filterForm(page).getByRole('button', { name: 'Apply filters' }));
}

/** Types into the search box by keyboard, replacing what is there. */
async function search(page: Page, text: string): Promise<void> {
  await tabTo(page, searchBox(page));
  await page.keyboard.press('ControlOrMeta+a');
  await page.keyboard.type(text);
}

async function toggle(page: Page, group: string, name: string): Promise<void> {
  await tabAndPress(page, checkbox(page, group, name), 'Space');
}

async function expectNoHorizontalScroll(page: Page, label: string): Promise<void> {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
  expect(overflow, `${label}: the page scrolls horizontally`).toBeLessThanOrEqual(0);
}

test.describe('US3 – find and prioritize personal work', () => {
  test.describe.configure({ timeout: 300_000 });

  test('search, filter, sort and page through personal lists by keyboard; URLs carry no free text', async ({
    browser,
  }, testInfo) => {
    const prefix = `Prio-${testInfo.project.name}-${Date.now().toString(36)}`;
    const creator = await signedInContext(browser, 'creator');
    const assignee = await signedInContext(browser, 'assignee');
    const c = creator.page;
    const a = assignee.page;
    const api = await apiFor(c);
    const assigneeUuid = await userId(c, DEMO_ACCOUNTS.assignee.email);
    await api.create({ title: `${prefix} probe`, assigneeId: assigneeUuid });
    const urgent = await api.create({
      title: `${prefix} invoices`,
      assigneeId: assigneeUuid,
      priority: 'high',
      dueAt: '2027-03-10T16:00:00Z',
      dueTimeZone: 'America/New_York',
    });
    await api.create({
      title: `${prefix} wiki`,
      assigneeId: assigneeUuid,
      priority: 'normal',
    });
    await api.create({
      title: `${prefix} budget`,
      assigneeId: assigneeUuid,
      priority: 'low',
      description: 'quarterly numbers',
      dueAt: '2027-03-01T16:00:00Z',
      dueTimeZone: 'America/New_York',
    });
    const later = await api.create({
      title: `${prefix} audit`,
      assigneeId: assigneeUuid,
      priority: 'high',
      dueAt: '2027-04-01T16:00:00Z',
      dueTimeZone: 'America/New_York',
    });
    await (await apiFor(a)).status(urgent.id, 'blocked', 'Waiting on finance');

    await test.step('free-text search narrows the assigned list and stays out of the URL', async () => {
      await a.goto('/?view=assigned');
      await search(a, prefix);
      await applyFilters(a);
      await expect(titleLinks(a)).toHaveCount(5);
      expect(a.url()).not.toContain(prefix);
      expect(a.url()).not.toContain(encodeURIComponent(prefix));
      await expectNoAxeViolations(a, { label: 'assigned list – searched' });
    });

    await test.step('filters combine with the search', async () => {
      await toggle(a, 'Priority', 'High');
      await toggle(a, 'Status', 'Blocked');
      await applyFilters(a);
      await expect(titleLinks(a)).toHaveText([urgent.title]);
      expect(new URL(a.url()).searchParams.get('priority')).toBe('high');
      expect(new URL(a.url()).searchParams.get('status')).toBe('blocked');
    });

    await test.step('the deadline sort keeps undated tasks last in both directions', async () => {
      await toggle(a, 'Priority', 'High');
      await toggle(a, 'Status', 'Blocked');
      const sort = filterForm(a).getByRole('combobox', { name: 'Sort by deadline' });
      await tabTo(a, sort);
      // Reached by keyboard; the native option list itself differs per browser, so pick the value directly.
      await sort.selectOption({ label: 'Latest first' });
      await applyFilters(a);
      // Wait for the re-sorted page before reading it (allTextContents does not retry).
      await expect(taskTable(a).getByRole('columnheader', { name: /Deadline/ })).toHaveAttribute('aria-sort', 'descending');
      await expect(titleLinks(a)).toHaveCount(5);
      const titles = await titleLinks(a).allTextContents();
      expect(titles.indexOf(later.title)).toBe(0);
      expect(titles.slice(-2).sort()).toEqual([`${prefix} probe`, `${prefix} wiki`].sort());
    });

    await test.step('Back restores the previous filters; Forward reapplies the sort', async () => {
      await a.goBack();
      await expect(checkbox(a, 'Priority', 'High')).toBeChecked();
      await expect(checkbox(a, 'Status', 'Blocked')).toBeChecked();
      await a.goForward();
      await expect(filterForm(a).getByRole('combobox', { name: 'Sort by deadline' })).toHaveValue('dueDesc');
    });

    await test.step('an invalid or contradictory URL is rejected visibly', async () => {
      await a.goto('/?noDeadline=true&dueFrom=2027-03-01');
      await expect(a.getByRole('heading', { name: 'These list settings are not valid' })).toBeVisible();
      await expect(taskTable(a)).toHaveCount(0);
      await expectNoAxeViolations(a, { label: 'assigned list – invalid URL' });
    });

    await test.step('Load more moves focus to the first new row', async () => {
      const bulk = `${prefix} bulk`;
      for (let i = 0; i < UI_PAGE_SIZE + 2; i += 1) {
        await api.create({ title: `${bulk} ${String(i).padStart(2, '0')}`, assigneeId: assigneeUuid });
      }
      await a.goto('/?view=assigned');
      await search(a, bulk);
      await applyFilters(a);
      await expect(titleLinks(a)).toHaveCount(UI_PAGE_SIZE);
      await tabAndPress(a, a.getByRole('button', { name: 'Load more tasks' }));
      await expect(titleLinks(a)).toHaveCount(UI_PAGE_SIZE + 2);
      await expect(titleLinks(a).nth(UI_PAGE_SIZE)).toBeFocused();
      await expect(a.getByRole('button', { name: 'Load more tasks' })).toHaveCount(0);
    });

    await creator.context.close();
    await assignee.context.close();
  });

  test('lists refresh within 15 seconds without moving focus, announcing, or losing typed input', async ({
    browser,
  }, testInfo) => {
    const prefix = `Fresh-${testInfo.project.name}-${Date.now().toString(36)}`;
    const creator = await signedInContext(browser, 'creator');
    const assignee = await signedInContext(browser, 'assignee');
    const c = creator.page;
    const a = assignee.page;
    const api = await apiFor(c);
    const task = await api.create({ title: `${prefix} draft`, assigneeId: await userId(c, DEMO_ACCOUNTS.assignee.email) });

    await a.goto('/?view=assigned');
    await search(a, prefix);
    await applyFilters(a);
    await expect(titleLinks(a)).toHaveText([task.title]);

    // Typed but not applied: a refresh must neither apply nor discard it.
    await search(a, `${prefix} unsent`);
    const announcedBefore = await liveRegion(a).textContent();

    await api.edit(task.id, { title: `${prefix} final` });
    await expect(titleLinks(a)).toHaveText([`${prefix} final`], { timeout: REFRESH_BOUND_MS });
    await expect(searchBox(a)).toBeFocused();
    await expect(searchBox(a)).toHaveValue(`${prefix} unsent`);
    // The assignment is also a real new notification, which the inbox badge announces (US4,
    // rate-limited); only the list refresh itself must stay silent.
    const withoutInbox = (text: string | null) => (text ?? '').replace(/You have \d+ unread notifications?\.?/g, '').trim();
    expect(withoutInbox(await liveRegion(a).textContent())).toBe(withoutInbox(announcedBefore));
    await expectNoAxeViolations(a, { label: 'assigned list – after background refresh' });

    await test.step('a comment draft survives refreshes of the task page', async () => {
      await a.goto(`/tasks/${task.id}`);
      const composer = a.getByRole('textbox', { name: 'Comment', exact: true });
      await tabTo(a, composer);
      await a.keyboard.type('Half-written thought');
      await api.edit(task.id, { description: 'Changed while the assignee was typing' });
      await expect(a.getByText('Changed while the assignee was typing', { exact: true })).toBeVisible({ timeout: REFRESH_BOUND_MS });
      await expect(composer).toBeFocused();
      await expect(composer).toHaveValue('Half-written thought');
    });

    await creator.context.close();
    await assignee.context.close();
  });

  test('reassignment clears the former assignee’s task content on refresh and focuses the access-denied heading', async ({
    browser,
  }, testInfo) => {
    const prefix = `Revoke-${testInfo.project.name}-${Date.now().toString(36)}`;
    const creator = await signedInContext(browser, 'creator');
    const assignee = await signedInContext(browser, 'assignee');
    const c = creator.page;
    const a = assignee.page;
    const api = await apiFor(c);
    const task = await api.create({
      title: `${prefix} payroll`,
      description: 'Salary bands for 2027',
      assigneeId: await userId(c, DEMO_ACCOUNTS.assignee.email),
    });

    await a.goto(`/tasks/${task.id}`);
    await expect(a.getByRole('heading', { level: 1, name: task.title })).toBeVisible();
    await api.edit(task.id, { assigneeId: await userId(c, DEMO_ACCOUNTS.replacement.email) });

    const denied = a.getByRole('heading', { level: 1, name: 'Task not available' });
    await expect(denied).toBeVisible({ timeout: REFRESH_BOUND_MS });
    await expect(denied).toBeFocused();
    await expect(a.getByText('Salary bands for 2027')).toHaveCount(0);
    await expect(a.getByText(task.title)).toHaveCount(0);
    await expectNoAxeViolations(a, { label: 'task details – access removed' });

    await a.goto('/?view=assigned');
    await search(a, prefix);
    await applyFilters(a);
    await expect(titleLinks(a)).toHaveCount(0);

    await creator.context.close();
    await assignee.context.close();
  });

  test('switching accounts clears search, filters and the previous account’s results', async ({ browser }, testInfo) => {
    const prefix = `Switch-${testInfo.project.name}-${Date.now().toString(36)}`;
    const creator = await signedInContext(browser, 'creator');
    const c = creator.page;
    const api = await apiFor(c);
    await api.create({ title: `${prefix} secret`, assigneeId: await userId(c, DEMO_ACCOUNTS.assignee.email) });

    await c.goto('/?view=created&priority=normal');
    await search(c, prefix);
    await applyFilters(c);
    await expect(titleLinks(c)).toHaveText([`${prefix} secret`]);

    await signOut(c);
    await signIn(c, 'outsider');
    await expect(c.getByRole('heading', { level: 1, name: 'My tasks' })).toBeVisible();
    const url = new URL(c.url());
    expect(url.searchParams.has('priority')).toBe(false);
    expect(url.searchParams.get('view') ?? 'assigned').toBe('assigned');
    await expect(searchBox(c)).toHaveValue('');
    await expect(c.getByText(`${prefix} secret`)).toHaveCount(0);

    // A copied filter URL opened by another account shows only that account's tasks.
    await c.goto('/?view=created&priority=normal');
    await search(c, prefix);
    await applyFilters(c);
    await expect(titleLinks(c)).toHaveCount(0);

    await creator.context.close();
  });

  test('lists reflow at 320 CSS px and 200% zoom without losing controls', async ({ browser }) => {
    const assignee = await signedInContext(browser, 'assignee');
    const a = assignee.page;

    for (const [label, width] of [
      ['320 CSS px', 320],
      ['200% zoom of a 1280 px window', 640],
    ] as const) {
      await a.setViewportSize({ width, height: 900 });
      await a.goto('/?view=assigned');
      await expect(filterForm(a)).toBeVisible();
      await expectNoHorizontalScroll(a, label);
      await tabTo(a, filterForm(a).getByRole('button', { name: 'Apply filters' }));
      await expectNoAxeViolations(a, { label: `assigned list – ${label}` });
    }

    await assignee.context.close();
  });
});

/** A demo user's UUID from the directory search, as the assignee combobox would find it. */
async function userId(page: Page, email: string): Promise<string> {
  const token = await accessToken(page);
  const response = await page.request.get(`/api/v1/users?query=${encodeURIComponent(email)}&limit=5`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  expect(response.status()).toBe(200);
  const body = (await response.json()) as { items: { id: string; email: string }[] };
  const match = body.items.find((u) => u.email === email);
  if (!match) throw new Error(`No directory user ${email}`);
  return match.id;
}
