import {
  ifMatch,
  newIdempotencyKey,
  type ApiClients,
  type Priority,
  type Problem,
  type Task,
  type TaskStatus,
  type TaskApi,
  type UserSummary,
} from '@task-management/api-client';
import { useInfiniteQuery, useQuery, type QueryClient } from '@tanstack/react-query';
import { useMemo, useRef, useState } from 'react';
import { useCurrentUser, type SessionController } from '../../auth/session';

export type TaskView = TaskApi.components['schemas']['TaskView'];
export type HistoryEntry = TaskApi.components['schemas']['HistoryEntry'];
export type DeadlineRequest = TaskApi.components['schemas']['DeadlineRequest'];
export type Comment = TaskApi.components['schemas']['Comment'];
export type Attachment = TaskApi.components['schemas']['Attachment'];

export const PAGE_SIZE = 50;
/** Retained pages per list; Load more stops offering further pages past this bound. */
export const MAX_PAGES = 10;

/**
 * A failed API call. `problem` is the problem+json body when the server sent one; a network
 * failure is not an ApiError (fetch rejects with TypeError instead).
 */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly problem: Problem | null,
  ) {
    super(problem?.detail ?? `Request failed with status ${status}`);
    this.name = 'ApiError';
  }
}

export function problemCode(error: unknown): Problem['code'] | undefined {
  return error instanceof ApiError ? error.problem?.code : undefined;
}

function isProblem(body: unknown): body is Problem {
  return typeof body === 'object' && body !== null && 'code' in body && 'status' in body;
}

/** Returns the success body of an openapi-fetch result or throws an ApiError. */
export function unwrap<T>(result: { data?: T; error?: unknown; response: Response }): T {
  if (result.response.ok && result.error === undefined) {
    return result.data as T;
  }
  throw new ApiError(result.response.status, isProblem(result.error) ? result.error : null);
}

/** Rejects a 2xx body that is not a page, so a malformed response becomes a failed read. */
function page<T extends { items: unknown[] }>(body: T): T {
  if (!Array.isArray((body as { items?: unknown } | null)?.items)) {
    throw new Error('Malformed page response');
  }
  return body;
}

/**
 * Query keys are scoped by the signed-in user's ID, so a late response for a previous account
 * can never fill the next account's cache. The detail key prefixes the task's own lists so
 * targeted invalidation can pick them individually.
 */
export const taskKeys = {
  all: (userId: string) => ['user', userId, 'tasks'] as const,
  lists: (userId: string) => [...taskKeys.all(userId), 'list'] as const,
  list: (userId: string, view: TaskView, filters: ListFilters = DEFAULT_FILTERS, query = '') =>
    [...taskKeys.lists(userId), view, { ...filters, query }] as const,
  detail: (userId: string, taskId: string) => [...taskKeys.all(userId), 'detail', taskId] as const,
  history: (userId: string, taskId: string) => [...taskKeys.detail(userId, taskId), 'history'] as const,
  deadlineRequests: (userId: string, taskId: string) =>
    [...taskKeys.detail(userId, taskId), 'deadline-requests'] as const,
  comments: (userId: string, taskId: string) => [...taskKeys.detail(userId, taskId), 'comments'] as const,
  attachments: (userId: string, taskId: string) => [...taskKeys.detail(userId, taskId), 'attachments'] as const,
};

/**
 * The signed-in user a view was opened for, or null once that account is gone (sign-out,
 * session end or a switch to another account). Views render their queries only while this
 * is non-null, so a page left over from the previous account never recreates cache entries
 * after teardown; the teardown redirect then replaces the page.
 */
export function useViewerId(session: SessionController): string | null {
  const user = useCurrentUser(session);
  const [owner] = useState(() => user?.id ?? null);
  return user !== null && user.id === owner ? user.id : null;
}

/** Retry a failed read once, but not when the server answered with a client error. */
function retryRead(failureCount: number, error: unknown): boolean {
  if (error instanceof ApiError && error.status < 500) return false;
  return failureCount < 1;
}

function nextCursor(lastPage: { nextCursor: string | null }, allPages: unknown[]): string | undefined {
  return allPages.length < MAX_PAGES ? (lastPage.nextCursor ?? undefined) : undefined;
}

export function useTask(api: ApiClients, userId: string, taskId: string) {
  return useQuery({
    queryKey: taskKeys.detail(userId, taskId),
    queryFn: async ({ signal }) =>
      unwrap(await api.tasks.GET('/tasks/{id}', { params: { path: { id: taskId } }, signal })),
    retry: retryRead,
  });
}

/**
 * Validated, non-text list conditions (the page URL's state, see task-list-route.tsx). Empty
 * arrays and undefined values mean "no condition".
 */
export interface ListFilters {
  status: TaskStatus[];
  priority: Priority[];
  assignee?: string;
  dueFrom?: string;
  dueTo?: string;
  noDeadline: boolean;
  sort: ListSort;
}

export type ListSort = 'dueAsc' | 'dueDesc';

export const DEFAULT_FILTERS: ListFilters = { status: [], priority: [], noDeadline: false, sort: 'dueAsc' };

/**
 * One personal list under the given conditions. The conditions and free text are part of the
 * query key, so changing any of them starts again from the first page with no cursor.
 */
export function useTaskList(
  api: ApiClients,
  userId: string,
  view: TaskView,
  filters: ListFilters = DEFAULT_FILTERS,
  query = '',
) {
  return useInfiniteQuery({
    queryKey: taskKeys.list(userId, view, filters, query),
    queryFn: async ({ pageParam, signal }) =>
      page(
        unwrap(
          await api.tasks.GET('/tasks', {
            params: {
              query: {
                view,
                ...(query ? { query } : {}),
                ...(filters.status.length ? { status: filters.status } : {}),
                ...(filters.priority.length ? { priority: filters.priority } : {}),
                ...(filters.assignee ? { assigneeId: filters.assignee } : {}),
                ...(filters.dueFrom ? { dueFrom: filters.dueFrom } : {}),
                ...(filters.dueTo ? { dueTo: filters.dueTo } : {}),
                ...(filters.noDeadline ? { noDeadline: true } : {}),
                ...(filters.sort !== 'dueAsc' ? { sort: filters.sort } : {}),
                limit: PAGE_SIZE,
                ...(pageParam ? { cursor: pageParam } : {}),
              },
            },
            signal,
          }),
        ),
      ),
    initialPageParam: undefined as string | undefined,
    getNextPageParam: nextCursor,
    retry: retryRead,
  });
}

export function useTaskHistory(api: ApiClients, userId: string, taskId: string) {
  return useInfiniteQuery({
    queryKey: taskKeys.history(userId, taskId),
    queryFn: async ({ pageParam, signal }) =>
      page(
        unwrap(
          await api.tasks.GET('/tasks/{id}/history', {
            params: { path: { id: taskId }, query: { limit: PAGE_SIZE, ...(pageParam ? { cursor: pageParam } : {}) } },
            signal,
          }),
        ),
      ),
    initialPageParam: undefined as string | undefined,
    getNextPageParam: nextCursor,
    retry: retryRead,
  });
}

export function useComments(api: ApiClients, userId: string, taskId: string) {
  return useInfiniteQuery({
    queryKey: taskKeys.comments(userId, taskId),
    queryFn: async ({ pageParam, signal }) =>
      page(
        unwrap(
          await api.tasks.GET('/tasks/{id}/comments', {
            params: { path: { id: taskId }, query: { limit: PAGE_SIZE, ...(pageParam ? { cursor: pageParam } : {}) } },
            signal,
          }),
        ),
      ),
    initialPageParam: undefined as string | undefined,
    getNextPageParam: nextCursor,
    retry: retryRead,
  });
}

/** Ready attachments only; TaskHistory reads the same cache entry to name files. */
export function useAttachments(api: ApiClients, userId: string, taskId: string) {
  return useInfiniteQuery({
    queryKey: taskKeys.attachments(userId, taskId),
    queryFn: async ({ pageParam, signal }) =>
      page(
        unwrap(
          await api.tasks.GET('/tasks/{id}/attachments', {
            params: { path: { id: taskId }, query: { limit: PAGE_SIZE, ...(pageParam ? { cursor: pageParam } : {}) } },
            signal,
          }),
        ),
      ),
    initialPageParam: undefined as string | undefined,
    getNextPageParam: nextCursor,
    retry: retryRead,
  });
}

interface Pages<T> {
  pages: { items: T[]; nextCursor: string | null }[];
  pageParams: unknown[];
}

/**
 * Adds an item the server just confirmed to the end of a chronological list, without a
 * refetch. When later pages are not loaded yet, the item belongs after them, so it is left for
 * Load more to bring in rather than shown out of order. An item already present is not repeated.
 */
export function appendConfirmed<T extends { id: string }>(
  queryClient: QueryClient,
  key: readonly unknown[],
  item: T,
): void {
  queryClient.setQueryData<Pages<T>>(key, (old) => {
    if (!old) return { pages: [{ items: [item], nextCursor: null }], pageParams: [undefined] };
    if (old.pages.some((p) => p.items.some((existing) => existing.id === item.id))) return old;
    const last = old.pages[old.pages.length - 1];
    if (!last || last.nextCursor !== null) return old;
    return { ...old, pages: [...old.pages.slice(0, -1), { ...last, items: [...last.items, item] }] };
  });
}

/**
 * Fetches an attachment through the authenticated task API (a fresh access check on every
 * request; there is no storage URL to reuse) and hands it to the browser as a download.
 */
export async function downloadAttachment(api: ApiClients, attachment: Attachment): Promise<void> {
  const blob = unwrap(
    await api.tasks.GET('/tasks/{id}/attachments/{attachmentId}/content', {
      params: { path: { id: attachment.taskId, attachmentId: attachment.id } },
      parseAs: 'blob',
    }),
  ) as Blob;
  const url = URL.createObjectURL(blob);
  try {
    const link = document.createElement('a');
    link.href = url;
    link.download = attachment.name;
    link.rel = 'noopener';
    link.hidden = true;
    document.body.append(link);
    link.click();
    link.remove();
  } finally {
    // Give the browser a moment to start the download before the URL goes away.
    setTimeout(() => URL.revokeObjectURL(url), 30_000);
  }
}

export interface UploadRequest {
  taskId: string;
  file: File;
  idempotencyKey: string;
  signal: AbortSignal;
  onProgress: (loadedBytes: number, totalBytes: number) => void;
}

export type UploadAttachment = (request: UploadRequest) => Promise<Attachment>;

/**
 * The default upload: an authenticated multipart POST through XMLHttpRequest, because fetch
 * cannot report upload progress. Resolves with the created Attachment, rejects with ApiError
 * for an HTTP failure and TypeError for a network failure, and reports a 401 to the session
 * like the generated client does.
 */
export function xhrUpload(session: SessionController, baseUrl = '/api/v1'): UploadAttachment {
  return ({ taskId, file, idempotencyKey, signal, onProgress }) =>
    new Promise<Attachment>((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', `${baseUrl}/tasks/${encodeURIComponent(taskId)}/attachments`);
      xhr.responseType = 'text';
      const token = session.accessToken();
      if (token) xhr.setRequestHeader('Authorization', `Bearer ${token}`);
      xhr.setRequestHeader('Idempotency-Key', idempotencyKey);
      xhr.upload.onprogress = (event) => {
        if (event.lengthComputable) onProgress(event.loaded, event.total);
      };
      xhr.onload = () => {
        let body: unknown = null;
        try {
          body = xhr.responseText ? JSON.parse(xhr.responseText) : null;
        } catch {
          body = null;
        }
        if (xhr.status === 401) session.handleUnauthenticated();
        if (xhr.status >= 200 && xhr.status < 300 && body !== null) {
          resolve(body as Attachment);
        } else {
          reject(new ApiError(xhr.status, isProblem(body) ? body : null));
        }
      };
      xhr.onerror = () => reject(new TypeError('Network request failed'));
      xhr.onabort = () => reject(new DOMException('Upload aborted', 'AbortError'));
      signal.addEventListener('abort', () => xhr.abort(), { once: true });
      const form = new FormData();
      form.append('file', file, file.name);
      xhr.send(form);
    });
}

/** A task has at most one pending request; the first page holds the recent ones. */
export function useDeadlineRequests(api: ApiClients, userId: string, taskId: string) {
  return useQuery({
    queryKey: taskKeys.deadlineRequests(userId, taskId),
    queryFn: async ({ signal }) =>
      page(
        unwrap(
          await api.tasks.GET('/tasks/{id}/deadline-requests', {
            params: { path: { id: taskId }, query: { limit: PAGE_SIZE } },
            signal,
          }),
        ),
      ).items,
    retry: retryRead,
  });
}

/** Directory search for the assignee combobox; the combobox trims and aborts stale queries. */
export async function searchUsers(api: ApiClients, query: string, signal: AbortSignal): Promise<UserSummary[]> {
  return page(unwrap(await api.tasks.GET('/users', { params: { query: { query, limit: 20 } }, signal }))).items;
}

/**
 * Applies a task the server returned after a confirmed mutation, then invalidates only what
 * that change can affect: the user's lists and the task's history and deadline requests.
 */
export function applyTaskUpdate(queryClient: QueryClient, userId: string, task: Task): void {
  queryClient.setQueryData(taskKeys.detail(userId, task.id), task);
  void queryClient.invalidateQueries({ queryKey: taskKeys.lists(userId) });
  void queryClient.invalidateQueries({ queryKey: taskKeys.history(userId, task.id) });
  void queryClient.invalidateQueries({ queryKey: taskKeys.deadlineRequests(userId, task.id) });
}

/** If-Match and Idempotency-Key headers for a mutation of a task at `version`. */
export function mutationHeaders(version: string, idempotencyKey: string) {
  return { 'If-Match': ifMatch(version), 'Idempotency-Key': idempotencyKey };
}

/**
 * One Idempotency-Key per distinct request. Re-sending an identical request (same operation,
 * version and body) reuses its key, so a retry after a network error or 5xx cannot apply a
 * committed mutation twice; any change takes a new key, because the server rejects a reused
 * key with a different body. Call `reset` after a confirmed success.
 */
export function useIdempotencyKeys() {
  const keys = useRef(new Map<string, string>());
  return useMemo(
    () => ({
      keyFor(request: unknown): string {
        const fingerprint = JSON.stringify(request);
        let key = keys.current.get(fingerprint);
        if (!key) {
          key = newIdempotencyKey();
          keys.current.set(fingerprint, key);
        }
        return key;
      },
      reset() {
        keys.current.clear();
      },
    }),
    [],
  );
}
