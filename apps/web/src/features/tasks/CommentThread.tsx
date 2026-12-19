import type { ApiClients, Task } from '@task-management/api-client';
import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useId, useRef, useState, type FormEvent } from 'react';
import { useAnnouncer } from '../../a11y/LiveRegion';
import { useCurrentUser, type SessionController } from '../../auth/session';
import {
  ApiError,
  appendConfirmed,
  problemCode,
  taskKeys,
  unwrap,
  useComments,
  useIdempotencyKeys,
  type Comment,
} from './api';
import { formatTimestamp } from './time';
import { StaleDataNotice, failureMessage } from './notices';
import { refreshState } from './query-policy';

/** Characters (code points), as the server counts them. */
export const COMMENT_MAX = 10_000;

const NOT_POSTED = 'Comment not posted.';

export interface CommentThreadProps {
  api: ApiClients;
  session: SessionController;
  userId: string;
  task: Task;
}

function length(text: string): number {
  return [...text].length;
}

/** Client-side check mirroring the server's rules; the server remains authoritative. */
function validate(text: string): string | null {
  const trimmed = text.trim();
  if (trimmed === '') return 'Enter a comment.';
  if (length(trimmed) > COMMENT_MAX) return 'A comment can be at most 10,000 characters.';
  return null;
}

/**
 * The task's append-only discussion: an ordered list (oldest first) showing each comment's
 * author, time and plain text, and, for participants allowed to comment, a labeled composer.
 * Focus stays in the composer after every outcome; outcomes are announced politely.
 */
export function CommentThread({ api, session, userId, task }: CommentThreadProps) {
  const comments = useComments(api, userId, task.id);
  const viewer = useCurrentUser(session);
  const headingId = useId();
  const listRef = useRef<HTMLOListElement>(null);
  const items = comments.data?.pages.flatMap((page) => page.items) ?? [];
  const [focusItem, setFocusItem] = useState<number | null>(null);

  useEffect(() => {
    if (focusItem === null || items.length <= focusItem) return;
    listRef.current?.querySelectorAll<HTMLLIElement>(':scope > li')[focusItem]?.focus();
    setFocusItem(null);
  }, [focusItem, items.length]);

  async function loadMore() {
    if (comments.isFetchingNextPage) return;
    const shown = items.length;
    const result = await comments.fetchNextPage();
    if (!result.isError) setFocusItem(shown);
  }

  let content;
  if (comments.isPending) {
    content = <p>Loading comments…</p>;
  } else if (comments.isError && items.length === 0) {
    content = (
      <>
        <p>Comments could not be loaded.</p>
        <button type="button" onClick={() => void comments.refetch()}>
          Try again
        </button>
      </>
    );
  } else if (items.length === 0) {
    content = <p>No comments yet.</p>;
  } else {
    content = (
      <>
        <ol className="comment-list" ref={listRef}>
          {items.map((comment) => (
            <CommentItem key={comment.id} comment={comment} viewerZone={viewer?.timeZone} />
          ))}
        </ol>
        {comments.isFetchNextPageError ? (
          <p className="field-error">More comments could not be loaded. Try again.</p>
        ) : null}
        {comments.hasNextPage ? (
          <button type="button" aria-disabled={comments.isFetchingNextPage || undefined} onClick={() => void loadMore()}>
            Load more comments
          </button>
        ) : null}
      </>
    );
  }

  return (
    <section className="stack comment-thread" aria-labelledby={headingId}>
      <h2 id={headingId}>Comments</h2>
      {refreshState(comments).stale ? (
        <StaleDataNotice what="Comments" onReload={() => void comments.refetch()} />
      ) : null}
      {content}
      {task.permissions.comment ? <CommentComposer api={api} userId={userId} task={task} /> : null}
    </section>
  );
}

/** Entries are focus targets for Load more only (tabIndex -1), never tab stops. */
function CommentItem({ comment, viewerZone }: { comment: Comment; viewerZone: string | null | undefined }) {
  return (
    <li className="comment" tabIndex={-1}>
      <p className="comment-meta">
        <strong>{comment.author.displayName}</strong>{' '}
        <span className="comment-time">
          on <time dateTime={comment.createdAt}>{formatTimestamp(comment.createdAt, viewerZone)}</time>
        </span>
      </p>
      {/* Plain text: React escapes it, and line breaks are kept by CSS. */}
      <p className="comment-text">{comment.text}</p>
    </li>
  );
}

function CommentComposer({ api, userId, task }: { api: ApiClients; userId: string; task: Task }) {
  const queryClient = useQueryClient();
  const { announce } = useAnnouncer();
  const keys = useIdempotencyKeys();
  const id = useId();
  const textareaId = `${id}-text`;
  const hintId = `${id}-hint`;
  const errorId = `${id}-error`;
  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const pendingRef = useRef(false);
  const [text, setText] = useState('');
  const [fieldError, setFieldError] = useState<string | null>(null);
  const [failure, setFailure] = useState<string | null>(null);
  const [pending, setPending] = useState(false);

  async function onSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    // Every outcome leaves focus in the composer, including when the button was clicked.
    textareaRef.current?.focus();
    if (pendingRef.current) return;
    const invalid = validate(text);
    setFieldError(invalid);
    setFailure(null);
    if (invalid) return;

    const body = { text: text.trim() };
    const key = keys.keyFor({ taskId: task.id, body });
    pendingRef.current = true;
    setPending(true);
    try {
      const created = unwrap(
        await api.tasks.POST('/tasks/{id}/comments', {
          params: { path: { id: task.id }, header: { 'Idempotency-Key': key } },
          body,
        }),
      );
      keys.reset();
      appendConfirmed(queryClient, taskKeys.comments(userId, task.id), created);
      void queryClient.invalidateQueries({ queryKey: taskKeys.history(userId, task.id) });
      setText('');
      announce('Comment posted');
    } catch (error) {
      const serverField =
        problemCode(error) === 'VALIDATION_FAILED' && error instanceof ApiError
          ? error.problem?.fieldErrors?.find((fe) => fe.field === 'text')
          : undefined;
      if (serverField) {
        setFieldError(
          serverField.code === 'TOO_LONG'
            ? 'A comment can be at most 10,000 characters.'
            : serverField.code === 'REQUIRED'
              ? 'Enter a comment.'
              : 'Enter a comment without control characters.',
        );
        announce(`${NOT_POSTED} Check the comment and try again.`);
      } else {
        const message = failureMessage(error, NOT_POSTED);
        setFailure(message);
        announce(message);
      }
    } finally {
      pendingRef.current = false;
      setPending(false);
      textareaRef.current?.focus();
    }
  }

  const describedBy = [hintId, fieldError ? errorId : undefined].filter(Boolean).join(' ');

  return (
    <form className="stack comment-composer" noValidate onSubmit={(event) => void onSubmit(event)}>
      <label htmlFor={textareaId}>Comment</label>
      <p id={hintId} className="field-hint">
        Up to 10,000 characters. Comments cannot be edited or deleted.
      </p>
      {fieldError ? (
        <p id={errorId} className="field-error">
          {fieldError}
        </p>
      ) : null}
      <textarea
        id={textareaId}
        ref={textareaRef}
        rows={4}
        value={text}
        onChange={(event) => setText(event.target.value)}
        aria-invalid={fieldError ? true : undefined}
        aria-describedby={describedBy}
      />
      {failure ? <p className="field-error">{failure}</p> : null}
      <div className="actions">
        <button type="submit" className="primary" aria-disabled={pending || undefined}>
          Post comment
        </button>
      </div>
    </form>
  );
}
