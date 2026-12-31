/*
 * T098: the private, receive-only inbox channel follows the session; hints only invalidate the
 * signed-in user's own inbox queries; no channel without a user token.
 */
import type { AuthChangeEvent, Session } from '@supabase/supabase-js';
import { QueryClient } from '@tanstack/react-query';
import { describe, expect, it, vi } from 'vitest';
import { SessionController } from '../../auth/session';
import { ASSIGNEE, CREATOR, createFakeAuth } from '../../test/fakeAuth';
import { notificationKeys } from './api';
import { INBOX_EVENT, isInboxSignal, startInboxRealtime, type RealtimeTransport } from './realtime';

type Status = 'SUBSCRIBED' | 'CHANNEL_ERROR' | 'TIMED_OUT' | 'CLOSED';

interface FakeChannel {
  topic: string;
  options: unknown;
  handlers: { type: string; filter: unknown; callback: (message: { payload?: unknown }) => void }[];
  status?: (status: Status) => void;
  send: ReturnType<typeof vi.fn>;
  track: ReturnType<typeof vi.fn>;
  removed: boolean;
}

function fakeTransport() {
  const channels: FakeChannel[] = [];
  const log: string[] = [];
  const transport = {
    realtime: {
      setAuth: vi.fn(async (token?: string | null) => {
        log.push(`setAuth:${token ?? '<none>'}`);
      }),
    },
    channel: vi.fn((topic: string, options: unknown) => {
      log.push(`channel:${topic}`);
      const channel: FakeChannel = { topic, options, handlers: [], send: vi.fn(), track: vi.fn(), removed: false };
      const api = {
        on(type: string, filter: unknown, callback: FakeChannel['handlers'][number]['callback']) {
          channel.handlers.push({ type, filter, callback });
          return api;
        },
        subscribe(callback: (status: Status) => void) {
          channel.status = callback;
          return api;
        },
        send: channel.send,
        track: channel.track,
        __fake: channel,
      };
      channels.push(channel);
      return api;
    }),
    removeChannel: vi.fn(async (api: { __fake: FakeChannel }) => {
      api.__fake.removed = true;
      log.push(`remove:${api.__fake.topic}`);
      return 'ok';
    }),
  };
  return { transport: transport as unknown as RealtimeTransport, channels, log, spies: transport };
}

const flush = () => new Promise((resolve) => setTimeout(resolve, 0));

async function setup(signedInAs: typeof CREATOR | null = ASSIGNEE) {
  const fake = createFakeAuth(undefined, signedInAs);
  const queryClient = new QueryClient();
  const session = new SessionController(fake.client, queryClient);
  await session.init();
  const realtime = fakeTransport();
  const invalidate = vi.spyOn(queryClient, 'invalidateQueries');
  const states: string[] = [];
  const stop = startInboxRealtime({
    transport: realtime.transport,
    session,
    queryClient,
    onStateChange: (s) => states.push(s),
  });
  await flush();
  /** Emits an Auth event the way supabase-js does, e.g. a token refresh. */
  const emitAuth = (event: AuthChangeEvent, next: Session | null) => {
    for (const [callback] of fake.auth.onAuthStateChange.mock.calls) callback(event, next);
  };
  return { fake, queryClient, session, invalidate, states, stop, emitAuth, ...realtime };
}

function broadcast(channel: FakeChannel, payload: unknown) {
  for (const handler of channel.handlers) handler.callback({ payload });
}

describe('inbox Realtime client', () => {
  it('joins only the user’s own private topic, after handing Realtime the user token', async () => {
    const { channels, log, spies } = await setup();

    expect(channels).toHaveLength(1);
    expect(channels[0]!.topic).toBe(`user:${ASSIGNEE.id}`);
    expect(channels[0]!.options).toEqual({ config: { private: true } });
    expect(log.slice(0, 2)).toEqual([`setAuth:token-${ASSIGNEE.id}`, `channel:user:${ASSIGNEE.id}`]);
    expect(channels[0]!.handlers).toEqual([{ type: 'broadcast', filter: { event: INBOX_EVENT }, callback: expect.any(Function) }]);
    expect(spies.channel).toHaveBeenCalledTimes(1);
  });

  it('never opens a channel without a signed-in user', async () => {
    const { channels, spies } = await setup(null);
    expect(channels).toHaveLength(0);
    expect(spies.realtime.setAuth).not.toHaveBeenCalled();
  });

  it('never sends Broadcast or Presence', async () => {
    const { channels } = await setup();
    channels[0]!.status!('SUBSCRIBED');
    broadcast(channels[0]!, { signalId: '9007199254740993', occurredAt: '2026-12-31T10:00:00Z' });
    expect(channels[0]!.send).not.toHaveBeenCalled();
    expect(channels[0]!.track).not.toHaveBeenCalled();
  });

  it('reloads the inbox over HTTP on SUBSCRIBED and on every reconnect', async () => {
    const { channels, invalidate, states } = await setup();
    channels[0]!.status!('SUBSCRIBED');
    channels[0]!.status!('CHANNEL_ERROR');
    channels[0]!.status!('SUBSCRIBED');

    expect(invalidate).toHaveBeenCalledTimes(2);
    expect(invalidate).toHaveBeenCalledWith({ queryKey: notificationKeys.all(ASSIGNEE.id) });
    expect(states).toEqual(['connecting', 'connected', 'unavailable', 'connected']);
  });

  it('invalidates only this user’s inbox queries for a valid hint, and ignores malformed ones', async () => {
    const { channels, invalidate } = await setup();
    channels[0]!.status!('SUBSCRIBED');
    invalidate.mockClear();

    broadcast(channels[0]!, { signalId: '9007199254740993', occurredAt: '2026-12-31T10:00:00Z' });
    expect(invalidate).toHaveBeenCalledTimes(1);
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ['user', ASSIGNEE.id, 'notifications'] });

    for (const bad of [null, {}, { signalId: 9007199254740993, occurredAt: '2026-12-31T10:00:00Z' }, { signalId: '01', occurredAt: 'x' }]) {
      broadcast(channels[0]!, bad);
    }
    expect(invalidate).toHaveBeenCalledTimes(1);
  });

  it('keeps signal IDs above the safe-integer limit as exact strings', () => {
    expect(isInboxSignal({ signalId: '9007199254740993', occurredAt: '2026-12-31T10:00:00Z' })).toBe(true);
    expect(isInboxSignal({ signalId: '9223372036854775807', occurredAt: '2026-12-31T10:00:00Z' })).toBe(true);
    expect(isInboxSignal({ signalId: '-1', occurredAt: '2026-12-31T10:00:00Z' })).toBe(false);
  });

  it('passes a refreshed token to the joined channel and reloads, without rejoining', async () => {
    const { channels, spies, invalidate, emitAuth, fake } = await setup();
    const { data } = await fake.auth.getSession();
    invalidate.mockClear();

    emitAuth('TOKEN_REFRESHED', { ...data.session!, access_token: 'refreshed-token' });

    expect(spies.realtime.setAuth).toHaveBeenLastCalledWith('refreshed-token');
    expect(channels).toHaveLength(1);
    expect(invalidate).toHaveBeenCalledWith({ queryKey: notificationKeys.all(ASSIGNEE.id) });
  });

  it('removes the channel on sign-out', async () => {
    const { channels, session, spies } = await setup();
    await session.signOut();
    await flush();

    expect(channels[0]!.removed).toBe(true);
    expect(spies.channel).toHaveBeenCalledTimes(1);
  });

  it('switches channels on an account switch and ignores hints from the old one', async () => {
    const { channels, session, invalidate } = await setup();
    await session.signIn(CREATOR.email, CREATOR.password);
    await flush();

    expect(channels).toHaveLength(2);
    expect(channels[0]!.removed).toBe(true);
    expect(channels[1]!.topic).toBe(`user:${CREATOR.id}`);
    invalidate.mockClear();
    broadcast(channels[0]!, { signalId: '7', occurredAt: '2026-12-31T10:00:00Z' });
    channels[0]!.status?.('SUBSCRIBED');
    expect(invalidate).not.toHaveBeenCalled();
  });

  it('stops following the session when disposed', async () => {
    const { channels, stop, session, spies } = await setup();
    stop();
    await flush();
    expect(channels[0]!.removed).toBe(true);
    await session.signIn(CREATOR.email, CREATOR.password);
    await flush();
    expect(spies.channel).toHaveBeenCalledTimes(1);
  });
});
