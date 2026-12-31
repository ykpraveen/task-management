import { newIdempotencyKey, type ApiClients, type Notification } from '@task-management/api-client';
import { useInfiniteQuery, useMutation, useQuery, useQueryClient, type InfiniteData } from '@tanstack/react-query';
import { useRef } from 'react';
import { unwrap } from '../tasks/api';

export type { Notification };
export type NotificationType = Notification['type'];

/** Inbox entries per page; Load more stops offering further pages past MAX_INBOX_PAGES. */
export const INBOX_PAGE_SIZE = 50;
export const MAX_INBOX_PAGES = 10;

/**
 * Fallback polling for the inbox and badge (contracts/delivery.md): HTTP stays the source of
 * truth and keeps polling every 10 seconds whether or not Realtime is connected, so a missed,
 * late or blocked hint delays an update by at most this long.
 */
export const FALLBACK_POLL_MS = 10_000;

/** Generic text per type: entries carry no task text, so none is ever shown. */
export const NOTIFICATION_LABELS: Record<NotificationType, string> = {
  assigned: 'You were assigned a task',
  reassigned: 'A task was reassigned',
  comment_added: 'New comment on a task',
  file_added: 'New file on a task',
  deadline_changed: 'A task’s deadline changed',
  deadline_removed: 'A task’s deadline was removed',
  status_changed: 'A task’s status changed',
  blocked: 'A task was blocked',
  cancelled: 'A task was cancelled',
  reopened: 'A task was reopened',
  deadline_request_submitted: 'A deadline change was requested',
  deadline_request_approved: 'A deadline request was approved',
  deadline_request_declined: 'A deadline request was declined',
  deadline_request_withdrawn: 'A deadline request was withdrawn',
  deadline_request_superseded: 'A deadline request was superseded',
  due_soon: 'A task is due within 24 hours',
  overdue: 'A task is overdue',
};

export function notificationLabel(type: string): string {
  return NOTIFICATION_LABELS[type as NotificationType] ?? 'A task changed';
}

/** Scoped by the signed-in user's ID like taskKeys, so another account's late answer never fills this cache. */
export const notificationKeys = {
  all: (userId: string) => ['user', userId, 'notifications'] as const,
  list: (userId: string) => [...notificationKeys.all(userId), 'list'] as const,
  unreadCount: (userId: string) => [...notificationKeys.all(userId), 'unread-count'] as const,
};

type InboxPage = { items: Notification[]; nextCursor: string | null };

function inboxPage(body: unknown): InboxPage {
  const page = body as Partial<InboxPage> | null;
  if (!page || !Array.isArray(page.items)) throw new Error('Malformed notification page');
  return { items: page.items, nextCursor: typeof page.nextCursor === 'string' ? page.nextCursor : null };
}

export function useUnreadCount(api: ApiClients, userId: string) {
  return useQuery({
    queryKey: notificationKeys.unreadCount(userId),
    queryFn: async ({ signal }) => {
      const body = unwrap(await api.notifications.GET('/notifications/unread-count', { signal }));
      if (typeof body?.count !== 'number' || !Number.isInteger(body.count) || body.count < 0) {
        throw new Error('Malformed unread count');
      }
      return body.count;
    },
    refetchInterval: FALLBACK_POLL_MS,
  });
}

export function useInbox(api: ApiClients, userId: string) {
  return useInfiniteQuery({
    queryKey: notificationKeys.list(userId),
    queryFn: async ({ pageParam, signal }) =>
      inboxPage(
        unwrap(
          await api.notifications.GET('/notifications', {
            params: { query: { limit: INBOX_PAGE_SIZE, ...(pageParam ? { cursor: pageParam } : {}) } },
            signal,
          }),
        ),
      ),
    initialPageParam: null as string | null,
    getNextPageParam: (last, pages) => (pages.length >= MAX_INBOX_PAGES ? undefined : (last.nextCursor ?? undefined)),
    maxPages: MAX_INBOX_PAGES,
    refetchInterval: FALLBACK_POLL_MS,
  });
}

/**
 * Mark read. One Idempotency-Key per entry is kept while the mutation is unresolved and reused
 * if the user tries again after a failure, so a retried request cannot count twice.
 */
export function useMarkRead(api: ApiClients, userId: string) {
  const queryClient = useQueryClient();
  const keys = useRef(new Map<string, string>());
  return useMutation({
    mutationFn: async (id: string) => {
      let key = keys.current.get(id);
      if (!key) {
        key = newIdempotencyKey();
        keys.current.set(id, key);
      }
      return unwrap(
        await api.notifications.POST('/notifications/{id}/read', {
          params: { path: { id }, header: { 'Idempotency-Key': key } },
        }),
      );
    },
    onSuccess: (updated, id) => {
      keys.current.delete(id);
      queryClient.setQueryData<InfiniteData<InboxPage>>(notificationKeys.list(userId), (old) =>
        old
          ? {
              ...old,
              pages: old.pages.map((p) => ({
                ...p,
                items: p.items.map((n) => (n.id === id ? { ...n, readAt: updated?.readAt ?? new Date().toISOString() } : n)),
              })),
            }
          : old,
      );
      void queryClient.invalidateQueries({ queryKey: notificationKeys.unreadCount(userId) });
    },
  });
}
