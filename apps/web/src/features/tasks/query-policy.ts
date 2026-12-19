import { QueryCache, QueryClient, type Query, type QueryKey } from '@tanstack/react-query';
import { useEffect, useRef } from 'react';
import { ApiError } from './api';

/**
 * Query policy for task data (FR-026, research.md "Integration rule",
 * contracts/ui-accessibility.md rows "Background refresh", "Conflict or stale-data notice" and
 * "Access denied after revocation").
 *
 * - Active queries poll every 10 seconds, which keeps visible data within the 15-second bound,
 *   and refetch at once when the tab regains focus or the network reconnects. Polling pauses
 *   in a hidden tab; the focus refetch catches up on return.
 * - The cache lives in memory only: no persister, no offline mutation queue. Paged lists hold
 *   at most MAX_PAGES pages (api.ts), and unused entries are dropped after GC_TIME_MS.
 * - Background refreshes are silent: nothing here announces or moves focus, and a failed
 *   refresh keeps the last data on screen (with a stale-data notice) instead of replacing it,
 *   so unsaved form and comment input is never unmounted by a poll.
 * - A 404 or 403 means the task is no longer available to this account. Its cached content is
 *   cleared (clearTaskContent) and focus goes to the access-denied heading
 *   (useAccessDeniedFocus). Access is never decided from anything cached here.
 * - Mutations are never retried automatically, so an ambiguous mutation is not replayed
 *   behind the user's back.
 */

export const ACTIVE_POLL_MS = 10_000;
/** How long an unobserved entry stays in memory before it is garbage-collected. */
export const GC_TIME_MS = 5 * 60_000;

/** The server's answer for a task this account cannot see: 404 for outsiders, 403 for actions. */
export function isAccessDenied(error: unknown): boolean {
  return error instanceof ApiError && (error.status === 404 || error.status === 403);
}

/** Retry a failed read once, but not when the server answered with a client error. */
export function retryRead(failureCount: number, error: unknown): boolean {
  if (error instanceof ApiError && error.status < 500) return false;
  return failureCount < 1;
}

/**
 * Task-scoped keys look like ['user', userId, 'tasks', 'detail', taskId, ...]
 * (taskKeys in api.ts). Returns the user and task they belong to, or null for other keys.
 */
export function taskScope(key: QueryKey): { userId: string; taskId: string } | null {
  const [user, userId, tasks, detail, taskId] = key;
  return user === 'user' && tasks === 'tasks' && detail === 'detail' && typeof userId === 'string' && typeof taskId === 'string'
    ? { userId, taskId }
    : null;
}

function detailKey(userId: string, taskId: string): QueryKey {
  return ['user', userId, 'tasks', 'detail', taskId];
}

/**
 * A task section (comments, history, attachments, deadline requests) that is denied tells us
 * access is gone before the next detail poll would; refetch the detail now so the page switches
 * to the access-denied view instead of showing one failed section among stale ones.
 */
function onQueryError(queryClient: QueryClient, error: unknown, query: Query<unknown, unknown, unknown, QueryKey>) {
  if (!isAccessDenied(error)) return;
  const scope = taskScope(query.queryKey);
  if (!scope || query.queryKey.length <= 5) return;
  void queryClient.invalidateQueries({ queryKey: detailKey(scope.userId, scope.taskId), exact: true });
}

export function createQueryClient(): QueryClient {
  const queryClient: QueryClient = new QueryClient({
    queryCache: new QueryCache({ onError: (error, query) => onQueryError(queryClient, error, query) }),
    defaultOptions: {
      queries: {
        refetchInterval: ACTIVE_POLL_MS,
        refetchIntervalInBackground: false,
        refetchOnWindowFocus: 'always',
        refetchOnReconnect: 'always',
        gcTime: GC_TIME_MS,
        retry: retryRead,
      },
      mutations: {
        retry: 0,
      },
    },
  });
  return queryClient;
}

interface Pages {
  pages: { items: { id: string }[]; nextCursor: string | null }[];
  pageParams: unknown[];
}

/**
 * Forgets everything cached about a task the account lost access to: its sections are removed,
 * its rows are taken out of every cached list, and the detail entry keeps only its error.
 * The detail entry stays (without data) because the access-denied view observes it; removing
 * it would make that view refetch in a loop.
 */
export function clearTaskContent(queryClient: QueryClient, userId: string, taskId: string): void {
  const detail = detailKey(userId, taskId);
  queryClient.removeQueries({
    queryKey: detail,
    predicate: (query) => query.queryKey.length > detail.length,
  });
  queryClient
    .getQueryCache()
    .find({ queryKey: detail, exact: true })
    ?.setState({ data: undefined, dataUpdatedAt: 0 });
  queryClient.setQueriesData<Pages>({ queryKey: ['user', userId, 'tasks', 'list'] }, (old) =>
    old && Array.isArray(old.pages)
      ? { ...old, pages: old.pages.map((p) => ({ ...p, items: p.items.filter((item) => item.id !== taskId) })) }
      : old,
  );
}

/**
 * For the access-denied view: on mount, clear the task's cached content and move focus to the
 * view's heading (which must have tabIndex={-1}). Runs once per task.
 */
export function useAccessDeniedFocus<T extends HTMLElement>(
  queryClient: QueryClient,
  userId: string,
  taskId: string,
) {
  const heading = useRef<T>(null);
  useEffect(() => {
    clearTaskContent(queryClient, userId, taskId);
    heading.current?.focus();
  }, [queryClient, userId, taskId]);
  return heading;
}

/**
 * The display state of a query under this policy. `stale` means earlier data is still shown but
 * the latest refresh failed for a reason other than access (a failed Load more is reported by
 * the list itself, not as stale data); the view keeps the data and shows StaleDataNotice.
 */
export function refreshState(query: { isError: boolean; isRefetchError: boolean; error: unknown }): {
  denied: boolean;
  stale: boolean;
} {
  const denied = query.isError && isAccessDenied(query.error);
  return { denied, stale: query.isRefetchError && !denied };
}
