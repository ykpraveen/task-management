import { expect, test, type APIRequestContext, type Browser, type Page } from '@playwright/test';
import { expectNoAxeViolations } from './support/a11y';
import { DEMO_ACCOUNTS, signedInContext } from './support/accounts';
import { tabAndPress } from './support/keyboard';
import { STACK_TAG, crashService, startService, stopService } from './support/stack';

/*
 * US4 recovery (T086; spec User Story 4, SC-004; contracts/delivery.md "Contract/security
 * validation matrix"; quickstart scenario 3): crash and restart the notification worker, take
 * Realtime down, and verify through the real UI and HTTP API that
 * - task actions keep succeeding while notifications are down,
 * - every inbox entry produced during the outage arrives within five minutes of recovery, once,
 * - reminders made obsolete while the worker was down are never delivered,
 * - the inbox keeps working by 10-second fallback polling while Realtime is down,
 * with axe (WCAG 2.1 A/AA) on the inbox in every state.
 *
 * Assumed inbox UI (see NotificationInbox.test.tsx): the "Main" nav link "Notifications, N unread"
 * (or "no unread") opens `/notifications` (h1 "Notifications"), a list whose items link to
 * `/tasks/{id}` and say "Unread"/"Read" as text, with "Mark read: …" buttons.
 *
 * Every test stops or kills Compose services, so the file is `@stack`: it runs from the host with
 * `npm run test:e2e:recovery` (STACK_CONTROL=1, one worker so browsers never overlap outages).
 */

const RECOVERY_BOUND_MS = 5 * 60_000;
const FALLBACK_POLL_BOUND_MS = 15_000;
const REMINDER_EVALUATION_MS = 30_000;
const RUN = `recovery-${Date.now().toString(36)}`;

interface InboxEntry {
  id: string;
  type: string;
  taskId: string;
  readAt: string | null;
}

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

class Api {
  constructor(
    private readonly request: APIRequestContext,
    private readonly page: Page,
  ) {}

  private async headers(extra: Record<string, string> = {}) {
    return { Authorization: `Bearer ${await accessToken(this.page)}`, ...extra };
  }

  async userId(email: string): Promise<string> {
    const response = await this.request.get('/api/v1/users', { headers: await this.headers(), params: { query: email } });
    expect(response.status()).toBe(200);
    const { items } = (await response.json()) as { items: { id: string; email: string }[] };
    return items.find((u) => u.email === email)!.id;
  }

  async createTask(body: Record<string, unknown>): Promise<string> {
    const response = await this.request.post('/api/v1/tasks', {
      headers: await this.headers({ 'Idempotency-Key': crypto.randomUUID() }),
      data: body,
    });
    expect(response.status(), await response.text()).toBe(201);
    return ((await response.json()) as { id: string }).id;
  }

  async setStatus(taskId: string, status: string): Promise<void> {
    const current = await this.request.get(`/api/v1/tasks/${taskId}`, { headers: await this.headers() });
    expect(current.status()).toBe(200);
    const { version } = (await current.json()) as { version: string };
    const response = await this.request.post(`/api/v1/tasks/${taskId}/status`, {
      headers: await this.headers({ 'Idempotency-Key': crypto.randomUUID(), 'If-Match': `"${version}"` }),
      data: { status },
    });
    expect(response.status(), await response.text()).toBe(200);
  }

  /** The caller's whole inbox through the public API, following cursors. */
  async inbox(): Promise<InboxEntry[]> {
    const entries: InboxEntry[] = [];
    let cursor: string | null = null;
    do {
      const response = await this.request.get('/api/v1/notifications', {
        headers: await this.headers(),
        params: { limit: '100', ...(cursor ? { cursor } : {}) },
      });
      expect(response.status()).toBe(200);
      const page = (await response.json()) as { items: InboxEntry[]; nextCursor: string | null };
      entries.push(...page.items);
      cursor = page.nextCursor;
    } while (cursor);
    return entries;
  }

  async entriesFor(taskIds: string[]): Promise<InboxEntry[]> {
    const wanted = new Set(taskIds);
    return (await this.inbox()).filter((entry) => wanted.has(entry.taskId));
  }
}

async function participants(browser: Browser) {
  const creator = await signedInContext(browser, 'creator');
  const assignee = await signedInContext(browser, 'assignee', '/notifications');
  const creatorApi = new Api(creator.context.request, creator.page);
  const assigneeApi = new Api(assignee.context.request, assignee.page);
  const assigneeId = await creatorApi.userId(DEMO_ACCOUNTS.assignee.email);
  await expect(assignee.page.getByRole('heading', { level: 1, name: 'Notifications' })).toBeVisible();
  return { creator, assignee, creatorApi, assigneeApi, assigneeId };
}

function badge(page: Page) {
  return page.getByRole('navigation', { name: 'Main' }).getByRole('link', { name: /^Notifications, / });
}

async function unreadCount(page: Page): Promise<number> {
  const name = (await badge(page).getAttribute('aria-label')) ?? (await badge(page).innerText());
  const match = /Notifications, (no|\d+) unread/.exec(name.replace(/\s+/g, ' '));
  if (!match) throw new Error(`Unexpected badge name: ${name}`);
  return match[1] === 'no' ? 0 : Number(match[1]);
}

function taskLink(page: Page, taskId: string) {
  return page.getByRole('main').getByRole('listitem').filter({ has: page.locator(`a[href="/tasks/${taskId}"]`) });
}

test.describe(`Notification recovery ${STACK_TAG}`, () => {
  test.describe.configure({ mode: 'serial' });

  test.afterEach(async () => {
    // Whatever happened, leave the stack running for the next test.
    await startService('notifications');
    await startService('realtime');
  });

  test('recovers every inbox entry from a worker crash within five minutes, exactly once', async ({ browser }) => {
    test.setTimeout(RECOVERY_BOUND_MS + 3 * 60_000);
    const { creatorApi, assignee, assigneeApi, assigneeId } = await participants(browser);
    const before = await unreadCount(assignee.page);

    // One event committed just before the crash, so the worker may die mid-lease or mid-consume.
    const raced = await creatorApi.createTask({ title: `${RUN} raced`, assigneeId });
    await crashService('notifications');

    // Task actions keep working while notifications are down.
    const duringOutage: string[] = [];
    for (const label of ['first', 'second', 'third']) {
      duringOutage.push(await creatorApi.createTask({ title: `${RUN} ${label}`, assigneeId }));
    }
    const taskIds = [raced, ...duringOutage];

    // The inbox fails visibly rather than pretending to be empty.
    await assignee.page.reload();
    await expect(assignee.page.getByText('Notifications could not be loaded.')).toBeVisible();
    await expectNoAxeViolations(assignee.page, { label: 'inbox – notifications unavailable' });

    const restartedAt = Date.now();
    await startService('notifications');

    await expect
      .poll(async () => (await assigneeApi.entriesFor(taskIds)).length, {
        timeout: RECOVERY_BOUND_MS,
        intervals: [2_000],
        message: 'all four assignment entries within five minutes of recovery',
      })
      .toBe(taskIds.length);
    expect(Date.now() - restartedAt).toBeLessThan(RECOVERY_BOUND_MS);

    // Let a further worker cycle (and any redelivery of the crashed lease) run, then check for duplicates.
    await assignee.page.waitForTimeout(10_000);
    const entries = await assigneeApi.entriesFor(taskIds);
    for (const taskId of taskIds) {
      expect(entries.filter((e) => e.taskId === taskId), `entries for task ${taskId}`).toHaveLength(1);
    }

    await assignee.page.reload();
    await expect(assignee.page.getByRole('heading', { level: 1, name: 'Notifications' })).toBeVisible();
    for (const taskId of taskIds) {
      await expect(taskLink(assignee.page, taskId)).toHaveCount(1);
      await expect(taskLink(assignee.page, taskId).getByText('Unread', { exact: true })).toBeVisible();
    }
    await expect.poll(() => unreadCount(assignee.page)).toBe(before + taskIds.length);
    await expectNoAxeViolations(assignee.page, { label: 'inbox – after recovery' });
  });

  test('never delivers reminders that became obsolete while the worker was down', async ({ browser }) => {
    test.setTimeout(RECOVERY_BOUND_MS + 6 * 60_000);
    const { creatorApi, assignee, assigneeApi, assigneeId } = await participants(browser);

    await stopService('notifications');
    // Both deadlines are under 24 hours away, so due-soon is applicable at once; once the deadline
    // passes, overdue replaces it. One task is completed before the worker returns.
    const dueAt = new Date(Date.now() + 45_000).toISOString();
    const completed = await creatorApi.createTask({ title: `${RUN} completed`, assigneeId, dueAt, dueTimeZone: 'Europe/Berlin' });
    const stillOpen = await creatorApi.createTask({ title: `${RUN} still open`, assigneeId, dueAt, dueTimeZone: 'Europe/Berlin' });

    // Wait past the deadline plus one reminder evaluation, so both reminders are queued.
    await assignee.page.waitForTimeout(45_000 + REMINDER_EVALUATION_MS + 5_000);
    await assigneeApi.setStatus(completed, 'done');

    await startService('notifications');
    await expect
      .poll(async () => (await assigneeApi.entriesFor([stillOpen])).some((e) => e.type === 'overdue'), {
        timeout: RECOVERY_BOUND_MS,
        intervals: [2_000],
        message: 'the still-open task’s overdue reminder within five minutes of recovery',
      })
      .toBe(true);
    await assignee.page.waitForTimeout(10_000);

    const openEntries = await assigneeApi.entriesFor([stillOpen]);
    expect(openEntries.filter((e) => e.type === 'overdue')).toHaveLength(1);
    expect(openEntries.filter((e) => e.type === 'due_soon'), 'expired due-soon is suppressed in favor of overdue').toHaveLength(0);

    const completedEntries = await assigneeApi.entriesFor([completed]);
    expect(completedEntries.filter((e) => e.type === 'overdue' || e.type === 'due_soon')).toHaveLength(0);
    expect(completedEntries.filter((e) => e.type === 'assigned')).toHaveLength(1);

    await assignee.page.reload();
    await expect(taskLink(assignee.page, stillOpen).getByRole('link', { name: /^A task is overdue/ })).toBeVisible();
    await expectNoAxeViolations(assignee.page, { label: 'inbox – reminders after recovery' });
  });

  test('keeps the inbox working by HTTP polling while Realtime is down', async ({ browser }) => {
    test.setTimeout(4 * 60_000);
    const { creatorApi, assignee, assigneeId } = await participants(browser);

    await stopService('realtime');
    const before = await unreadCount(assignee.page);

    const taskId = await creatorApi.createTask({ title: `${RUN} realtime outage`, assigneeId });

    // No reload: the open inbox picks the entry up by fallback polling.
    await expect(taskLink(assignee.page, taskId)).toHaveCount(1, { timeout: FALLBACK_POLL_BOUND_MS + 10_000 });
    await expect.poll(() => unreadCount(assignee.page), { timeout: FALLBACK_POLL_BOUND_MS }).toBe(before + 1);
    await expectNoAxeViolations(assignee.page, { label: 'inbox – Realtime unavailable' });

    // Marking read still works, by keyboard, and focus lands on the entry's link.
    const item = taskLink(assignee.page, taskId);
    await tabAndPress(assignee.page, item.getByRole('button', { name: /^Mark read: / }));
    await expect(item.getByText('Read', { exact: true })).toBeVisible();
    await expect(item.getByRole('link')).toBeFocused();
    await expect.poll(() => unreadCount(assignee.page), { timeout: FALLBACK_POLL_BOUND_MS }).toBe(before);

    // After Realtime returns, a new event still reaches the open inbox without a reload.
    await startService('realtime');
    const afterOutage = await creatorApi.createTask({ title: `${RUN} realtime back`, assigneeId });
    await expect(taskLink(assignee.page, afterOutage)).toHaveCount(1, { timeout: FALLBACK_POLL_BOUND_MS + 10_000 });
    await expectNoAxeViolations(assignee.page, { label: 'inbox – Realtime restored' });
  });
});
