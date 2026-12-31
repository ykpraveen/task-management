import { expect, test, type APIRequestContext } from '@playwright/test';
import { createClient, type RealtimeChannel, type SupabaseClient } from '@supabase/supabase-js';
import { DEMO_ACCOUNTS, demoPassword, type DemoRole } from '../e2e/support/accounts';
import { STACK_TAG, deactivateAccount, restartService } from '../e2e/support/stack';

/*
 * Supabase Realtime private Broadcast authorization (T084; contracts/delivery.md "Supabase Realtime
 * private Broadcast" and "Contract/security validation matrix"), through the public edge exactly as
 * the browser reaches it: `/realtime/v1/websocket` via the Spring gateway to the pinned Supabase
 * gateway. Uses supabase-js, never a Socket.IO client.
 *
 * - A signed-in, active user may only receive on `user:{own auth UUID}` with `private: true`.
 * - Other users' topics, anonymous joins, inactive accounts, public (non-private) channels,
 *   browser Broadcast sends and Presence are all denied.
 * - Hints carry only `{signalId, occurredAt}`; the inbox is reconciled through authorized HTTP.
 * - Token refresh keeps the channel authorized; a gateway restart is recovered by rejoining.
 *
 * Hints are produced by real task events: the creator assigns a task to the subscriber, and the
 * notification worker publishes `inbox.changed` to the assignee's topic. Tests tagged `@stack`
 * deactivate an account or restart the gateway and run from the host with STACK_CONTROL=1.
 */

const JOIN_TIMEOUT_MS = 10_000;
/** Worker poll (<=1 s) + consumption + publish, with headroom for a loaded CI host. */
const HINT_TIMEOUT_MS = 20_000;
/** How long a denied path is watched for an unexpected message. */
const QUIET_MS = 5_000;

const BASE_URL = process.env.BASE_URL ?? 'http://localhost:8080';
const RUN = `rt-${Date.now().toString(36)}`;

function publishableKey(): string {
  const key = process.env.SUPABASE_PUBLISHABLE_KEY;
  if (!key) throw new Error('SUPABASE_PUBLISHABLE_KEY is not set (the public key only, never a secret key).');
  return key;
}

/**
 * The gateway refuses Realtime upgrades without the application's Origin (cross-site WebSocket
 * hijacking protection). Browsers always send it; this Node client must present it explicitly.
 * Node's WebSocket (undici) accepts headers as a non-standard init option.
 */
const APP_ORIGIN = process.env.APP_ORIGIN ?? 'http://localhost:8080';
class OriginWebSocket extends WebSocket {
  constructor(url: string | URL, protocols?: string | string[]) {
    super(url, { protocols, headers: { Origin: APP_ORIGIN } } as unknown as string[]);
  }
}

function newClient(): SupabaseClient {
  return createClient(BASE_URL, publishableKey(), {
    auth: { persistSession: false, autoRefreshToken: false, detectSessionInUrl: false },
    realtime: { transport: OriginWebSocket as unknown as typeof WebSocket },
  });
}

interface SignedIn {
  client: SupabaseClient;
  userId: string;
  token(): Promise<string>;
}

async function signIn(role: DemoRole): Promise<SignedIn> {
  const client = newClient();
  const { data, error } = await client.auth.signInWithPassword({
    email: DEMO_ACCOUNTS[role].email,
    password: demoPassword(),
  });
  expect(error, `sign-in as ${role}`).toBeNull();
  const userId = data.user!.id;
  // supabase-js hands the access token to Realtime on sign-in and on every refresh.
  return {
    client,
    userId,
    async token() {
      const { data: current } = await client.auth.getSession();
      return current.session!.access_token;
    },
  };
}

type JoinOutcome = 'SUBSCRIBED' | 'CHANNEL_ERROR' | 'TIMED_OUT' | 'CLOSED' | 'NO_ANSWER';

interface Joined {
  channel: RealtimeChannel;
  outcome: JoinOutcome;
  /** Every broadcast received on this channel, any event name. */
  received: { event: string; payload: Record<string, unknown> }[];
  /** Every status the channel reported, in order. */
  statuses: string[];
}

async function join(client: SupabaseClient, topic: string, options: { private: boolean } = { private: true }): Promise<Joined> {
  const received: Joined['received'] = [];
  const statuses: string[] = [];
  const channel = client.channel(topic, { config: { private: options.private, broadcast: { self: false, ack: true } } });
  channel.on('broadcast', { event: '*' }, (message) => {
    received.push({ event: message.event, payload: (message.payload ?? {}) as Record<string, unknown> });
  });
  const outcome = await new Promise<JoinOutcome>((resolveOutcome) => {
    const timer = setTimeout(() => resolveOutcome('NO_ANSWER'), JOIN_TIMEOUT_MS);
    channel.subscribe((status) => {
      statuses.push(status);
      if (status === 'SUBSCRIBED' || status === 'CHANNEL_ERROR' || status === 'TIMED_OUT' || status === 'CLOSED') {
        clearTimeout(timer);
        resolveOutcome(status);
      }
    });
  });
  return { channel, outcome, received, statuses };
}

/** Waits for `status` among the statuses reported after index `from` (default: from now). */
async function waitForStatus(joined: Joined, status: string, timeoutMs: number, from = joined.statuses.length): Promise<void> {
  await expect
    .poll(() => joined.statuses.slice(from).includes(status), { timeout: timeoutMs, intervals: [250] })
    .toBe(true);
}

/** Creates a task from the creator to `assigneeId`; the resulting event produces a hint for them. */
async function assignTaskTo(request: APIRequestContext, creator: SignedIn, assigneeId: string, label: string): Promise<string> {
  const response = await request.post(`${BASE_URL}/api/v1/tasks`, {
    headers: { Authorization: `Bearer ${await creator.token()}`, 'Idempotency-Key': crypto.randomUUID() },
    data: { title: `${RUN} ${label}`, assigneeId },
  });
  expect(response.status(), await response.text()).toBe(201);
  return ((await response.json()) as { id: string }).id;
}

async function hint(joined: Joined, from = 0) {
  await expect
    .poll(() => joined.received.slice(from).filter((m) => m.event === 'inbox.changed').length, {
      timeout: HINT_TIMEOUT_MS,
      intervals: [250],
      message: 'an inbox.changed hint on the subscriber’s own topic',
    })
    .toBeGreaterThan(0);
  return joined.received.slice(from).find((m) => m.event === 'inbox.changed')!;
}

async function inboxTaskIds(request: APIRequestContext, user: SignedIn): Promise<string[]> {
  const response = await request.get(`${BASE_URL}/api/v1/notifications`, {
    headers: { Authorization: `Bearer ${await user.token()}` },
  });
  expect(response.status()).toBe(200);
  const body = (await response.json()) as { items: { taskId: string }[] };
  return body.items.map((item) => item.taskId);
}

async function quietly(ms: number): Promise<void> {
  await new Promise((r) => setTimeout(r, ms));
}

const clients: SupabaseClient[] = [];

function track<T extends { client: SupabaseClient }>(value: T): T {
  clients.push(value.client);
  return value;
}

test.afterEach(async () => {
  await Promise.all(clients.splice(0).map((client) => client.removeAllChannels()));
});

test.describe('Realtime private inbox topics', () => {
  test('an active user receives a generic hint on their own private topic and reconciles over HTTP', async ({ request }) => {
    const creator = track(await signIn('creator'));
    const assignee = track(await signIn('assignee'));
    const own = await join(assignee.client, `user:${assignee.userId}`);
    expect(own.outcome).toBe('SUBSCRIBED');

    const taskId = await assignTaskTo(request, creator, assignee.userId, 'own topic');
    const message = await hint(own);

    expect(Object.keys(message.payload).sort()).toEqual(['occurredAt', 'signalId']);
    expect(message.payload.signalId).toEqual(expect.stringMatching(/^[1-9][0-9]*$/));
    expect(Number.isNaN(Date.parse(String(message.payload.occurredAt)))).toBe(false);
    // signalId is a DeliveryWork ID from its own sequence; on a fresh database it can equal the
    // task ID by coincidence, so compare whole values rather than substrings.
    const { signalId: _signalId, ...rest } = message.payload;
    expect(Object.values(rest)).not.toContain(taskId);
    const raw = JSON.stringify(message);
    expect(raw).not.toContain(RUN);
    expect(raw).not.toContain(creator.userId);

    await expect.poll(() => inboxTaskIds(request, assignee), { timeout: HINT_TIMEOUT_MS }).toContain(taskId);
  });

  test('another user’s topic is denied and leaks nothing', async ({ request }) => {
    const creator = track(await signIn('creator'));
    const assignee = track(await signIn('assignee'));
    const outsider = track(await signIn('outsider'));

    const snoop = await join(outsider.client, `user:${assignee.userId}`);
    expect(snoop.outcome).not.toBe('SUBSCRIBED');

    const own = await join(assignee.client, `user:${assignee.userId}`);
    expect(own.outcome).toBe('SUBSCRIBED');
    await assignTaskTo(request, creator, assignee.userId, 'other topic');
    await hint(own);
    expect(snoop.received).toEqual([]);
  });

  test('an anonymous client cannot join any user topic', async () => {
    const assignee = track(await signIn('assignee'));
    const anonymous = newClient();
    clients.push(anonymous);

    const joined = await join(anonymous, `user:${assignee.userId}`);
    expect(joined.outcome).not.toBe('SUBSCRIBED');
  });

  test('a forged access token cannot join', async () => {
    const assignee = track(await signIn('assignee'));
    const forged = newClient();
    clients.push(forged);
    const [header, , signature] = (await assignee.token()).split('.');
    const claims = Buffer.from(JSON.stringify({ sub: assignee.userId, role: 'authenticated', exp: 4_102_444_800 })).toString(
      'base64url',
    );
    await forged.realtime.setAuth(`${header}.${claims}.${signature}`);

    const joined = await join(forged, `user:${assignee.userId}`);
    expect(joined.outcome).not.toBe('SUBSCRIBED');
  });

  test('public channels are refused by the private-only tenant', async () => {
    const assignee = track(await signIn('assignee'));

    const publicOwn = await join(assignee.client, `user:${assignee.userId}`, { private: false });
    expect(publicOwn.outcome).not.toBe('SUBSCRIBED');
    const publicRoom = await join(assignee.client, `${RUN}-lobby`, { private: false });
    expect(publicRoom.outcome).not.toBe('SUBSCRIBED');
  });

  test('a browser cannot send Broadcast messages, even to its own topic', async ({ request }) => {
    const assignee = track(await signIn('assignee'));
    const sender = await join(assignee.client, `user:${assignee.userId}`);
    expect(sender.outcome).toBe('SUBSCRIBED');
    const secondTab = track(await signIn('assignee'));
    const listener = await join(secondTab.client, `user:${assignee.userId}`);
    expect(listener.outcome).toBe('SUBSCRIBED');

    const result = await sender.channel.send({
      type: 'broadcast',
      event: 'inbox.changed',
      payload: { signalId: '1', occurredAt: new Date().toISOString() },
    });
    expect(result).not.toBe('ok');
    await quietly(QUIET_MS);
    expect(listener.received).toEqual([]);

    // The server-only REST publishing route is not reachable through the public edge.
    const rest = await request.post(`${BASE_URL}/realtime/v1/api/broadcast`, {
      headers: { Authorization: `Bearer ${await assignee.token()}`, apikey: publishableKey() },
      data: { messages: [{ topic: `user:${assignee.userId}`, event: 'inbox.changed', private: true, payload: {} }] },
    });
    expect(rest.status()).toBeGreaterThanOrEqual(400);
    await quietly(1_000);
    expect(listener.received).toEqual([]);
  });

  test('a browser cannot use Presence on its topic', async () => {
    const assignee = track(await signIn('assignee'));
    const tracker = await join(assignee.client, `user:${assignee.userId}`);
    expect(tracker.outcome).toBe('SUBSCRIBED');
    const secondTab = track(await signIn('assignee'));
    const observer = await join(secondTab.client, `user:${assignee.userId}`);
    expect(observer.outcome).toBe('SUBSCRIBED');

    const result = await tracker.channel.track({ online_at: new Date().toISOString() });
    expect(result).not.toBe('ok');
    await quietly(QUIET_MS);
    expect(Object.keys(observer.channel.presenceState())).toEqual([]);
  });

  test('the channel stays authorized across a token refresh', async ({ request }) => {
    const creator = track(await signIn('creator'));
    const assignee = track(await signIn('assignee'));
    const own = await join(assignee.client, `user:${assignee.userId}`);
    expect(own.outcome).toBe('SUBSCRIBED');
    const before = await assignee.token();

    const { error } = await assignee.client.auth.refreshSession();
    expect(error).toBeNull();
    expect(await assignee.token()).not.toBe(before);

    const from = own.received.length;
    const taskId = await assignTaskTo(request, creator, assignee.userId, 'after refresh');
    await hint(own, from);
    expect(own.statuses).not.toContain('CHANNEL_ERROR');
    await expect.poll(() => inboxTaskIds(request, assignee), { timeout: HINT_TIMEOUT_MS }).toContain(taskId);
  });
});

test.describe(`Realtime recovery and deactivation ${STACK_TAG}`, () => {
  test('an inactive account is denied its own topic even with an unexpired token', async () => {
    const replacement = track(await signIn('replacement'));
    const restore = await deactivateAccount(DEMO_ACCOUNTS.replacement.email);
    try {
      const joined = await join(replacement.client, `user:${replacement.userId}`);
      expect(joined.outcome).not.toBe('SUBSCRIBED');
    } finally {
      await restore();
    }
  });

  test('the client rejoins after the gateway restarts and missed hints are reconciled over HTTP', async ({ request }) => {
    test.setTimeout(240_000);
    const creator = track(await signIn('creator'));
    const assignee = track(await signIn('assignee'));
    const own = await join(assignee.client, `user:${assignee.userId}`);
    expect(own.outcome).toBe('SUBSCRIBED');

    // The client may rejoin before `restartService` returns (it waits for the gateway's health
    // check), so look for the loss and the rejoin among everything reported since the restart.
    const beforeRestart = own.statuses.length;
    await restartService('gateway');
    await waitForStatus(own, 'CHANNEL_ERROR', 60_000, beforeRestart);
    await expect
      .poll(() => own.statuses.slice(beforeRestart).lastIndexOf('SUBSCRIBED') > own.statuses.slice(beforeRestart).indexOf('CHANNEL_ERROR'), {
        timeout: 60_000,
        intervals: [250],
        message: 'the channel rejoins after the gateway restart',
      })
      .toBe(true);

    const from = own.received.length;
    const taskId = await assignTaskTo(request, creator, assignee.userId, 'after gateway restart');
    await hint(own, from);
    await expect.poll(() => inboxTaskIds(request, assignee), { timeout: HINT_TIMEOUT_MS }).toContain(taskId);
  });
});
