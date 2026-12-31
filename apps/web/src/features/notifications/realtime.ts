import type { RealtimeChannel, SupabaseClient } from '@supabase/supabase-js';
import type { QueryClient } from '@tanstack/react-query';
import type { SessionChange, SessionController } from '../../auth/session';
import { notificationKeys } from './api';

/**
 * Inbox hints over Supabase Realtime (T098; contracts/delivery.md, "Supabase Realtime private
 * Broadcast").
 *
 * - One private, receive-only channel per signed-in user: logical topic `user:{auth UUID}` with
 *   `{ config: { private: true } }`. The SDK adds the protocol's `realtime:` prefix; this code
 *   never sends, tracks Presence or joins any other topic.
 * - The user's own access token is handed to Realtime (`realtime.setAuth`) before joining and
 *   again on every refresh. Without one there is no channel: the SDK would otherwise join with
 *   the public API key, and there is no fallback to anonymous or public channels.
 * - A hint carries only `signalId`/`occurredAt` and only invalidates this user's inbox and
 *   unread-count queries; data always comes from authorized HTTP. Duplicate or out-of-order
 *   hints are harmless, and malformed ones are ignored.
 * - On every SUBSCRIBED (first join and each reconnect) and every token refresh the inbox is
 *   reloaded. The channel is opened before the app first renders, and SUBSCRIBED reloads
 *   again, which closes the gap between the first fetch and the subscription.
 * - Sign-out, account switch and session end remove the channel (registered with the session
 *   teardown, which also removes every channel). Fallback polling every FALLBACK_POLL_MS (api.ts)
 *   keeps running regardless, so an unavailable connection only delays updates.
 * - Nothing here logs tokens, topics or protocol frames.
 */

export const INBOX_EVENT = 'inbox.changed';

export type InboxRealtimeState = 'off' | 'connecting' | 'connected' | 'unavailable';

/** The parts of the Supabase client this module uses; tests substitute a fake. */
export interface RealtimeTransport {
  channel: SupabaseClient['channel'];
  removeChannel: SupabaseClient['removeChannel'];
  realtime: { setAuth(token?: string | null): Promise<void> };
}

export function inboxTopic(userId: string): string {
  return `user:${userId}`;
}

const SIGNAL_ID = /^[1-9][0-9]{0,18}$/;

/** `{ signalId: decimal string, occurredAt: timestamp }`, nothing else needed. The ID stays a string. */
export function isInboxSignal(payload: unknown): payload is { signalId: string; occurredAt: string } {
  if (typeof payload !== 'object' || payload === null) return false;
  const { signalId, occurredAt } = payload as Record<string, unknown>;
  return (
    typeof signalId === 'string' &&
    SIGNAL_ID.test(signalId) &&
    typeof occurredAt === 'string' &&
    !Number.isNaN(Date.parse(occurredAt))
  );
}

interface Membership {
  userId: string;
  token: string;
  channel: RealtimeChannel | null;
}

export interface InboxRealtimeOptions {
  transport: RealtimeTransport;
  session: Pick<SessionController, 'currentUser' | 'accessToken' | 'onSessionChange' | 'onAccountTeardown'>;
  queryClient: QueryClient;
  onStateChange?: (state: InboxRealtimeState) => void;
}

/** Follows the session for the app's lifetime. Returns a function that stops and removes the channel. */
export function startInboxRealtime({ transport, session, queryClient, onStateChange }: InboxRealtimeOptions): () => void {
  let current: Membership | null = null;
  let state: InboxRealtimeState = 'off';
  let disposed = false;

  const setState = (next: InboxRealtimeState) => {
    if (next === state) return;
    state = next;
    onStateChange?.(next);
  };

  const reload = (userId: string) => {
    void queryClient.invalidateQueries({ queryKey: notificationKeys.all(userId) });
  };

  const leave = () => {
    const membership = current;
    current = null;
    if (membership?.channel) {
      void transport.removeChannel(membership.channel).catch(() => undefined);
    }
    setState('off');
  };

  const join = (userId: string, token: string) => {
    const membership: Membership = { userId, token, channel: null };
    current = membership;
    setState('connecting');
    transport.realtime
      .setAuth(token)
      .then(() => {
        if (disposed || current !== membership) return;
        const channel = transport.channel(inboxTopic(userId), { config: { private: true } });
        membership.channel = channel;
        channel.on('broadcast', { event: INBOX_EVENT }, (message: { payload?: unknown }) => {
          if (current !== membership || !isInboxSignal(message.payload)) return;
          reload(userId);
        });
        channel.subscribe((status) => {
          if (current !== membership) return;
          if (status === 'SUBSCRIBED') {
            setState('connected');
            reload(userId);
          } else {
            // CHANNEL_ERROR (including a denied join), TIMED_OUT or CLOSED: the SDK rejoins on
            // its own schedule; polling covers the gap.
            setState('unavailable');
          }
        });
      })
      .catch(() => {
        if (current === membership) setState('unavailable');
      });
  };

  const follow = ({ userId, accessToken }: SessionChange) => {
    if (disposed) return;
    if (!userId || !accessToken) {
      leave();
      return;
    }
    if (current?.userId !== userId) {
      leave();
      join(userId, accessToken);
      return;
    }
    if (current.token !== accessToken) {
      current.token = accessToken;
      // Pushes the new JWT to the joined channel; Realtime rechecks authorization with it.
      void transport.realtime.setAuth(accessToken).catch(() => undefined);
      reload(userId);
    }
  };

  const stopFollowing = session.onSessionChange(follow);
  const stopTeardown = session.onAccountTeardown(leave);
  follow({ userId: session.currentUser()?.id ?? null, accessToken: session.accessToken() });

  return () => {
    disposed = true;
    stopFollowing();
    stopTeardown();
    leave();
  };
}
