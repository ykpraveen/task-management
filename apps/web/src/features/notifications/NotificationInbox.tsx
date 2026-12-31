import type { ApiClients } from '@task-management/api-client';
import { matchQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { useEffect, useRef, useState } from 'react';
import { useAnnouncer } from '../../a11y/LiveRegion';
import { UnreadText } from '../../a11y/StatusText';
import { useCurrentUser, type SessionController } from '../../auth/session';
import { formatTimestamp } from '../tasks/time';
import { notificationKeys, notificationLabel, useInbox, useMarkRead, useUnreadCount, type Notification } from './api';

/**
 * Notification badge and inbox (T099; contracts/ui-accessibility.md rows "Notifications" and
 * "New notifications arriving").
 *
 * - The badge is a link whose accessible name carries the count as text ("Notifications, 2
 *   unread" / "no unread"); the visible number is decoration, never the only signal.
 * - A higher count after the first one is announced through the shared LiveRegion as a
 *   rate-limited `notification-count` message; the first count and lower counts are not.
 * - The inbox is a list of links with read/unread as text and a Mark read button named after
 *   its own entry. Background refreshes never move focus or announce.
 * - Entries contain no task text; a failed read shows no entries at all rather than stale
 *   ones, because the server filters entries by current task access.
 */

export const MARK_READ_FAILED_MESSAGE = 'Could not mark the notification as read.';

export function unreadAnnouncement(count: number): string {
  return count === 1 ? 'You have 1 unread notification' : `You have ${count} unread notifications`;
}

export function NotificationBadge({ api, userId }: { api: ApiClients; userId: string }) {
  const count = useUnreadCount(api, userId);
  const queryClient = useQueryClient();
  const { announce } = useAnnouncer();

  useEffect(() => {
    // Follow the cache rather than renders, so the announcement is queued the moment a
    // refresh lands, independent of when React gets to re-render the badge.
    const key = notificationKeys.unreadCount(userId);
    const cache = queryClient.getQueryCache();
    let previous = cache.find<number>({ queryKey: key, exact: true })?.state.data ?? null;
    return cache.subscribe((event) => {
      if (event.type !== 'updated' || event.action.type !== 'success') return;
      if (!matchQuery({ queryKey: key, exact: true }, event.query)) return;
      const next = event.query.state.data as number | undefined;
      if (typeof next !== 'number') return;
      const before = previous;
      previous = next;
      if (before !== null && next > before) {
        announce(unreadAnnouncement(next), 'notification-count');
      }
    });
  }, [queryClient, userId, announce]);

  const n = count.data;
  return (
    <Link to="/notifications" activeProps={{ 'aria-current': 'page' }} className="notification-link">
      Notifications
      {n !== undefined ? (
        <>
          {n > 0 ? (
            <span className="notification-badge" aria-hidden="true">
              {n}
            </span>
          ) : null}
          <span className="visually-hidden">{n > 0 ? `, ${n} unread` : ', no unread'}</span>
        </>
      ) : null}
    </Link>
  );
}

function itemText(notification: Notification, zone: string | null | undefined): { label: string; time: string } {
  return { label: notificationLabel(notification.type), time: formatTimestamp(notification.createdAt, zone) };
}

function InboxItem({
  notification,
  zone,
  onMarkRead,
}: {
  notification: Notification;
  zone: string | null | undefined;
  onMarkRead: (id: string) => Promise<void>;
}) {
  const { announce } = useAnnouncer();
  const link = useRef<HTMLAnchorElement>(null);
  const [pending, setPending] = useState(false);
  const [failed, setFailed] = useState(false);
  const [justMarked, setJustMarked] = useState(false);
  const unread = notification.readAt === null;
  const { label, time } = itemText(notification, zone);
  const name = `${label}, ${time}`;

  useEffect(() => {
    // The button is gone once the entry is read; put focus where the user can continue.
    if (justMarked && !unread) {
      link.current?.focus();
      setJustMarked(false);
    }
  }, [justMarked, unread]);

  const markRead = async () => {
    if (pending) return;
    setPending(true);
    setFailed(false);
    try {
      await onMarkRead(notification.id);
      setJustMarked(true);
      announce('Notification marked as read');
    } catch {
      setFailed(true);
      announce(MARK_READ_FAILED_MESSAGE);
    } finally {
      setPending(false);
    }
  };

  return (
    <li className={unread ? 'notification unread' : 'notification'}>
      <Link ref={link} to="/tasks/$taskId" params={{ taskId: notification.taskId }}>
        {label}, <time dateTime={notification.createdAt}>{time}</time>
      </Link>{' '}
      <UnreadText unread={unread} />
      {unread ? (
        <>
          {' '}
          <button
            type="button"
            aria-label={`Mark read: ${name}`}
            aria-disabled={pending || undefined}
            onClick={() => void markRead()}
          >
            Mark read
          </button>
        </>
      ) : null}
      {failed && unread ? <p className="error-text">{MARK_READ_FAILED_MESSAGE}</p> : null}
    </li>
  );
}

export function NotificationInbox({ api, session }: { api: ApiClients; session: SessionController }) {
  const user = useCurrentUser(session);
  const userId = user?.id ?? '';
  const inbox = useInbox(api, userId);
  const markRead = useMarkRead(api, userId);

  let body;
  if (inbox.isError && !inbox.isFetchNextPageError) {
    body = <p>Notifications could not be loaded.</p>;
  } else if (inbox.isPending) {
    body = <p>Loading notifications…</p>;
  } else {
    const items = inbox.data.pages.flatMap((p) => p.items);
    body =
      items.length === 0 ? (
        <p>You have no notifications.</p>
      ) : (
        <>
          <ul className="notification-list">
            {items.map((n) => (
              <InboxItem
                key={n.id}
                notification={n}
                zone={user?.timeZone}
                onMarkRead={async (id) => {
                  await markRead.mutateAsync(id);
                }}
              />
            ))}
          </ul>
          {inbox.hasNextPage ? (
            <button type="button" aria-disabled={inbox.isFetchingNextPage || undefined} onClick={() => {
              if (!inbox.isFetchingNextPage) void inbox.fetchNextPage();
            }}>
              Load more notifications
            </button>
          ) : null}
          {inbox.isFetchNextPageError ? <p className="error-text">More notifications could not be loaded.</p> : null}
        </>
      );
  }

  return (
    <>
      <h1>Notifications</h1>
      {body}
    </>
  );
}
