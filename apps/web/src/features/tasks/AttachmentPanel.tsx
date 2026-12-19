import { newIdempotencyKey, type ApiClients, type Task } from '@task-management/api-client';
import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useId, useMemo, useRef, useState, type FormEvent } from 'react';
import { useAnnouncer } from '../../a11y/LiveRegion';
import { useCurrentUser, type SessionController } from '../../auth/session';
import {
  ApiError,
  appendConfirmed,
  downloadAttachment,
  problemCode,
  taskKeys,
  useAttachments,
  xhrUpload,
  type Attachment,
  type UploadAttachment,
} from './api';
import { formatTimestamp } from './time';
import { StaleDataNotice } from './notices';
import { refreshState } from './query-policy';

export const MAX_FILE_BYTES = 10_000_000;
export const ALLOWED_EXTENSIONS = ['.pdf', '.png', '.jpg', '.jpeg', '.txt', '.docx', '.xlsx'] as const;
const FORMATS_TEXT = 'PDF, PNG, JPEG, TXT, DOCX or XLSX';

const REASONS = {
  format: `Only ${FORMATS_TEXT} files can be attached.`,
  tooLarge: 'Files can be at most 10 MB (10,000,000 bytes).',
  empty: 'The file is empty.',
  unsupported: `The file type is not supported or does not match its contents. Attach a ${FORMATS_TEXT} file.`,
  invalid: 'The file content could not be accepted.',
  notFound: 'The task is no longer available to you.',
  conflict: 'This upload was already used for a different file. Choose the file again.',
} as const;

export interface AttachmentPanelProps {
  api: ApiClients;
  session: SessionController;
  userId: string;
  task: Task;
  /** Defaults to an authenticated XMLHttpRequest upload; tests inject a fake. */
  upload?: UploadAttachment;
}

/** Sizes in decimal units, matching the 10 MB (10,000,000-byte) limit stated to users. */
export function formatSize(bytes: number): string {
  if (bytes < 1000) return `${bytes} bytes`;
  if (bytes < 1_000_000) return `${(bytes / 1000).toFixed(1)} KB`;
  return `${(bytes / 1_000_000).toFixed(1)} MB`;
}

/** A reason the browser can already tell the file will be refused, or null. */
function clientRejection(file: File): string | null {
  const name = file.name.toLowerCase();
  if (!ALLOWED_EXTENSIONS.some((ext) => name.endsWith(ext))) return REASONS.format;
  if (file.size > MAX_FILE_BYTES) return REASONS.tooLarge;
  if (file.size === 0) return REASONS.empty;
  return null;
}

type Failure = { reason: string; retryable: false } | { retryable: true };

/** Final rejections carry a reason; transient failures (network, 5xx, busy) offer a retry. */
function classify(error: unknown): Failure {
  if (!(error instanceof ApiError)) return { retryable: true };
  switch (problemCode(error)) {
    case 'PAYLOAD_TOO_LARGE':
      return { reason: REASONS.tooLarge, retryable: false };
    case 'UNSUPPORTED_CONTENT':
      return { reason: REASONS.unsupported, retryable: false };
    case 'NOT_FOUND':
      return { reason: REASONS.notFound, retryable: false };
    case 'IDEMPOTENCY_CONFLICT':
      return { reason: REASONS.conflict, retryable: false };
    case 'VALIDATION_FAILED': {
      const field = error.problem?.fieldErrors?.find((fe) => fe.field === 'file');
      if (field?.code === 'UPLOAD_INCOMPLETE') return { retryable: true };
      return { reason: field?.code === 'EMPTY' ? REASONS.empty : REASONS.invalid, retryable: false };
    }
    default:
      return { retryable: true };
  }
}

type UploadState =
  | { kind: 'idle' }
  | { kind: 'uploading'; file: File; key: string; loaded: number; total: number }
  | { kind: 'rejected'; name: string; reason: string }
  | { kind: 'failed'; file: File; key: string };

/**
 * The task's ready files with authenticated downloads, and, for participants allowed to
 * upload, a labeled native file input with progress, announced outcomes, persistent rejection
 * reasons and a retry that resends the same file under the same Idempotency-Key.
 */
export function AttachmentPanel({ api, session, userId, task, upload }: AttachmentPanelProps) {
  const attachments = useAttachments(api, userId, task.id);
  const viewer = useCurrentUser(session);
  const { announce } = useAnnouncer();
  const headingId = useId();
  const items = attachments.data?.pages.flatMap((page) => page.items) ?? [];
  const [downloading, setDownloading] = useState<string | null>(null);
  const [downloadFailure, setDownloadFailure] = useState<string | null>(null);

  async function download(attachment: Attachment) {
    if (downloading !== null) return;
    setDownloading(attachment.id);
    setDownloadFailure(null);
    try {
      await downloadAttachment(api, attachment);
    } catch (error) {
      const reason =
        problemCode(error) === 'NOT_FOUND' ? ' It is no longer available to you.' : ' Try again.';
      const message = `${attachment.name} could not be downloaded.${reason}`;
      setDownloadFailure(message);
      announce(message);
    } finally {
      setDownloading(null);
    }
  }

  let content;
  if (attachments.isPending) {
    content = <p>Loading attachments…</p>;
  } else if (attachments.isError && items.length === 0) {
    content = (
      <>
        <p>Attachments could not be loaded.</p>
        <button type="button" onClick={() => void attachments.refetch()}>
          Try again
        </button>
      </>
    );
  } else if (items.length === 0) {
    content = <p>No attachments yet.</p>;
  } else {
    content = (
      <>
        <ul className="attachment-list">
          {items.map((attachment) => (
            <li key={attachment.id} className="attachment">
              <p>
                <strong className="attachment-name">{attachment.name}</strong>{' '}
                <span className="attachment-size">({formatSize(attachment.sizeBytes)})</span>
              </p>
              <p className="attachment-meta">
                Added by {attachment.uploader.displayName} on{' '}
                <time dateTime={attachment.createdAt}>{formatTimestamp(attachment.createdAt, viewer?.timeZone)}</time>
              </p>
              {/* The visible "Download" stays in the accessible name; the file name makes it unique. */}
              <button
                type="button"
                aria-label={`Download ${attachment.name}`}
                aria-disabled={downloading === attachment.id || undefined}
                onClick={() => void download(attachment)}
              >
                Download
              </button>
            </li>
          ))}
        </ul>
        {attachments.isFetchNextPageError ? (
          <p className="field-error">More attachments could not be loaded. Try again.</p>
        ) : null}
        {attachments.hasNextPage ? (
          <button
            type="button"
            aria-disabled={attachments.isFetchingNextPage || undefined}
            onClick={() => void attachments.fetchNextPage()}
          >
            Load more attachments
          </button>
        ) : null}
      </>
    );
  }

  return (
    <section className="stack attachment-panel" aria-labelledby={headingId}>
      <h2 id={headingId}>Attachments</h2>
      {refreshState(attachments).stale ? (
        <StaleDataNotice what="Attachments" onReload={() => void attachments.refetch()} />
      ) : null}
      {content}
      {downloadFailure ? <p className="field-error">{downloadFailure}</p> : null}
      {task.permissions.upload ? (
        <UploadForm api={api} session={session} userId={userId} task={task} upload={upload} />
      ) : null}
    </section>
  );
}

function UploadForm({ session, userId, task, upload }: AttachmentPanelProps) {
  const queryClient = useQueryClient();
  const { announce } = useAnnouncer();
  const id = useId();
  const inputId = `${id}-file`;
  const errorId = `${id}-error`;
  const formRef = useRef<HTMLFormElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const submitRef = useRef<HTMLButtonElement>(null);
  const abortRef = useRef<AbortController | null>(null);
  const [state, setState] = useState<UploadState>({ kind: 'idle' });
  const [noFile, setNoFile] = useState(false);
  const send = useMemo(() => upload ?? xhrUpload(session), [upload, session]);

  // Leaving the page abandons an in-flight upload; a retry with the same key can resume it.
  useEffect(() => () => abortRef.current?.abort(), []);

  async function start(file: File, key: string) {
    const controller = new AbortController();
    abortRef.current = controller;
    setState({ kind: 'uploading', file, key, loaded: 0, total: file.size });
    try {
      const created = await send({
        taskId: task.id,
        file,
        idempotencyKey: key,
        signal: controller.signal,
        onProgress: (loaded, total) =>
          setState((current) =>
            current.kind === 'uploading' && current.key === key ? { ...current, loaded, total } : current,
          ),
      });
      if (controller.signal.aborted) return;
      appendConfirmed(queryClient, taskKeys.attachments(userId, task.id), created);
      void queryClient.invalidateQueries({ queryKey: taskKeys.history(userId, task.id) });
      formRef.current?.reset();
      setState({ kind: 'idle' });
      announce(`${created.name} uploaded`);
    } catch (error) {
      if (controller.signal.aborted) return;
      const failure = classify(error);
      if (failure.retryable) {
        setState({ kind: 'failed', file, key });
        announce(`${file.name} was not uploaded. The connection or service failed. Retry the upload.`);
      } else {
        setState({ kind: 'rejected', name: file.name, reason: failure.reason });
        announce(`${file.name} was not uploaded: ${failure.reason}`);
      }
    } finally {
      if (abortRef.current === controller) abortRef.current = null;
    }
  }

  function onSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (state.kind === 'uploading') return;
    const file = inputRef.current?.files?.[0];
    if (!file) {
      setNoFile(true);
      inputRef.current?.focus();
      return;
    }
    setNoFile(false);
    const rejection = clientRejection(file);
    if (rejection) {
      setState({ kind: 'rejected', name: file.name, reason: rejection });
      announce(`${file.name} was not uploaded: ${rejection}`);
      return;
    }
    // A newly chosen file is a new operation with its own key.
    void start(file, newIdempotencyKey());
  }

  function retry() {
    if (state.kind !== 'failed') return;
    // The Retry button disappears while uploading; keep focus in the form.
    submitRef.current?.focus();
    void start(state.file, state.key);
  }

  return (
    <form ref={formRef} className="stack upload-form" noValidate onSubmit={onSubmit}>
      <label htmlFor={inputId}>Choose a file to attach ({FORMATS_TEXT}, up to 10 MB)</label>
      {noFile ? (
        <p id={errorId} className="field-error">
          Choose a file to upload.
        </p>
      ) : null}
      <input
        id={inputId}
        ref={inputRef}
        type="file"
        accept={ALLOWED_EXTENSIONS.join(',')}
        aria-invalid={noFile || undefined}
        aria-describedby={noFile ? errorId : undefined}
        onChange={() => setNoFile(false)}
      />
      <div className="actions">
        <button ref={submitRef} type="submit" className="primary" aria-disabled={state.kind === 'uploading' || undefined}>
          Upload file
        </button>
      </div>
      {state.kind === 'uploading' ? (
        <progress aria-label={`Uploading ${state.file.name}`} value={state.loaded} max={Math.max(state.total, 1)} />
      ) : null}
      {state.kind === 'rejected' ? (
        <p className="field-error">
          {state.name} was not uploaded: {state.reason}
        </p>
      ) : null}
      {state.kind === 'failed' ? (
        <div className="notice">
          <p>{state.file.name} was not uploaded. The connection or service failed.</p>
          <div className="actions">
            <button type="button" onClick={retry}>
              Retry upload
            </button>
          </div>
        </div>
      ) : null}
    </form>
  );
}
