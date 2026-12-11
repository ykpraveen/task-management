/*
 * Assumed contract for AttachmentPanel (T064). Rendered inside QueryClientProvider and
 * LiveRegionProvider but outside the router.
 *
 *   <AttachmentPanel api={ApiClients} session={SessionController} userId={string} task={Task}
 *                    upload?={UploadAttachment} />
 *
 *   type UploadAttachment = (request: {
 *     taskId: string; file: File; idempotencyKey: string; signal: AbortSignal;
 *     onProgress: (loadedBytes: number, totalBytes: number) => void;
 *   }) => Promise<Attachment>;
 *
 *   `upload` defaults to an authenticated XMLHttpRequest multipart POST to
 *   /tasks/{id}/attachments (fetch cannot report upload progress). It resolves with the
 *   created Attachment, rejects with ApiError for a problem response and with TypeError for a
 *   network failure. Tests inject a fake.
 *
 * - A region named by its h2 "Attachments". Ready attachments load from
 *   GET /tasks/{id}/attachments; each item shows the file name, size and uploader as text and
 *   a button "Download <name>". None shows "No attachments yet."
 * - With `task.permissions.upload`: a native `input type="file"` with a visible label whose
 *   text names PDF, PNG, JPEG, TXT, DOCX and XLSX and "10 MB", an `accept` attribute listing
 *   those extensions, and a button "Upload file". Without the permission neither appears.
 * - Choosing a file and pressing "Upload file" first checks the extension and the
 *   10,000,000-byte limit in the browser; a rejected file is never sent.
 * - While uploading, a `progress` element named "Uploading <name>" reports loaded/total.
 * - Success adds the attachment to the list and announces "<name> uploaded".
 * - A rejection (client check, 413 PAYLOAD_TOO_LARGE, 415 UNSUPPORTED_CONTENT) shows a
 *   persistent message "<name> was not uploaded: <reason>" in the panel and announces it. The
 *   message stays until the next upload attempt.
 * - A network failure or 5xx shows "<name> was not uploaded" with a "Retry upload" button that
 *   resends the same file with the same Idempotency-Key.
 * - "Download <name>" fetches GET /tasks/{id}/attachments/{attachmentId}/content through the
 *   authenticated API client (never a stored or storage URL) and saves the blob.
 */
import type { TaskApi } from '@task-management/api-client';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { axe } from 'vitest-axe';
import { CREATOR } from '../../test/fakeAuth';
import {
  ASSIGNEE_PERMISSIONS,
  CREATOR_SUMMARY,
  OUTSIDE_LIVE_REGION,
  TASK_ID,
  UUID,
  createTaskTestApp,
  json,
  liveRegion,
  makeTask,
  problem,
  type FakeTaskApi,
} from '../../test/taskApi';
import { ApiError } from './api';
import { AttachmentPanel } from './AttachmentPanel';

type Attachment = TaskApi.components['schemas']['Attachment'];
type Task = ReturnType<typeof makeTask>;
type UploadRequest = {
  taskId: string;
  file: File;
  idempotencyKey: string;
  signal: AbortSignal;
  onProgress: (loadedBytes: number, totalBytes: number) => void;
};

const ATTACHMENTS = `/tasks/${TASK_ID}/attachments`;
const ATTACHMENT_ID = '9007199254740997';
const MAX_BYTES = 10_000_000;

function attachment(overrides: Partial<Attachment> = {}): Attachment {
  return {
    id: ATTACHMENT_ID,
    taskId: TASK_ID,
    name: 'report.pdf',
    contentType: 'application/pdf',
    sizeBytes: 2048,
    uploader: CREATOR_SUMMARY,
    createdAt: '2026-11-01T09:00:00Z',
    ...overrides,
  };
}

function file(name: string, type: string, size?: number): File {
  const f = new File(['%PDF-1.7 test'], name, { type });
  if (size !== undefined) Object.defineProperty(f, 'size', { value: size });
  return f;
}

/** A fake upload whose outcome each test settles, recording every request it receives. */
function fakeUpload() {
  const requests: UploadRequest[] = [];
  const pending: { resolve: (a: Attachment) => void; reject: (e: unknown) => void }[] = [];
  const upload = vi.fn(
    (request: UploadRequest) =>
      new Promise<Attachment>((resolve, reject) => {
        requests.push(request);
        pending.push({ resolve, reject });
      }),
  );
  return {
    upload,
    requests,
    resolve: (a: Attachment) => pending.shift()?.resolve(a),
    reject: (e: unknown) => pending.shift()?.reject(e),
  };
}

function problemError(status: number, code: 'PAYLOAD_TOO_LARGE' | 'UNSUPPORTED_CONTENT' | 'DEPENDENCY_UNAVAILABLE') {
  return new ApiError(status, {
    type: `https://tasks.example/problems/${code.toLowerCase()}`,
    title: code,
    status,
    code,
    detail: `Request failed with ${code}`,
    requestId: 'req-test',
  });
}

async function renderPanel(
  options: { task?: Task; setup?: (server: FakeTaskApi) => void; upload?: ReturnType<typeof fakeUpload> } = {},
) {
  const app = await createTaskTestApp(CREATOR);
  options.setup?.(app.server);
  const fake = options.upload ?? fakeUpload();
  const view = app.render(
    <AttachmentPanel
      api={app.api}
      session={app.session}
      userId={CREATOR.id}
      task={options.task ?? makeTask()}
      upload={fake.upload}
    />,
  );
  await within(region()).findByText(/No attachments yet\.|Download/);
  return { ...app, view, fake };
}

function region(): HTMLElement {
  return screen.getByRole('region', { name: 'Attachments' });
}

function fileInput(): HTMLInputElement {
  return screen.getByLabelText(/PDF/) as HTMLInputElement;
}

async function choose(user: ReturnType<typeof userEvent.setup>, f: File) {
  await user.upload(fileInput(), f);
  await user.click(screen.getByRole('button', { name: 'Upload file' }));
}

describe('AttachmentPanel', () => {
  let user: ReturnType<typeof userEvent.setup>;

  beforeEach(() => {
    // Rejection tests pick files the accept attribute would hide from the native dialog.
    user = userEvent.setup({ applyAccept: false });
  });

  const restore: (() => void)[] = [];
  afterEach(() => {
    restore.splice(0).forEach((undo) => undo());
  });

  it('labels the native file input with the allowed formats and size', async () => {
    const { view } = await renderPanel();
    const input = fileInput();
    expect(input.tagName).toBe('INPUT');
    expect(input).toHaveAttribute('type', 'file');
    const label = input.labels?.[0];
    expect(label).toBeVisible();
    for (const format of ['PDF', 'PNG', 'JPEG', 'TXT', 'DOCX', 'XLSX', '10 MB']) {
      expect(label).toHaveTextContent(format);
    }
    for (const ext of ['.pdf', '.png', '.jpg', '.jpeg', '.txt', '.docx', '.xlsx']) {
      expect(input.getAttribute('accept')).toContain(ext);
    }
    expect(await axe(view.container)).toHaveNoViolations();
  });

  it('offers no upload control without the upload permission', async () => {
    await renderPanel({ task: makeTask({ permissions: { ...ASSIGNEE_PERMISSIONS, upload: false } }) });
    expect(within(region()).queryByLabelText(/PDF/)).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Upload file' })).not.toBeInTheDocument();
  });

  it('lists ready attachments with name, size and uploader as text and a named download button', async () => {
    const { view } = await renderPanel({
      setup: (server) => server.on(`GET ${ATTACHMENTS}`, () => json({ items: [attachment()], nextCursor: null })),
    });
    expect(within(region()).getByText(/report\.pdf/)).toBeInTheDocument();
    expect(region()).toHaveTextContent('Casey Creator');
    expect(region()).toHaveTextContent(/2(\.0)? KB/);
    expect(screen.getByRole('button', { name: 'Download report.pdf' })).toBeInTheDocument();
    expect(await axe(view.container)).toHaveNoViolations();
  });

  it('shows an accessibly named progress bar, then adds the file and announces success', async () => {
    const { fake, view } = await renderPanel();
    await choose(user, file('report.pdf', 'application/pdf'));

    await waitFor(() => expect(fake.requests).toHaveLength(1));
    const [request] = fake.requests;
    expect(request?.taskId).toBe(TASK_ID);
    expect(request?.file.name).toBe('report.pdf');
    expect(request?.idempotencyKey).toMatch(UUID);

    request?.onProgress(512, 2048);
    const progress = await screen.findByRole('progressbar', { name: 'Uploading report.pdf' });
    expect(progress.tagName).toBe('PROGRESS');
    await waitFor(() => expect(progress).toHaveAttribute('value', '512'));
    expect(progress).toHaveAttribute('max', '2048');
    expect(await axe(view.container)).toHaveNoViolations();

    fake.resolve(attachment());
    await waitFor(() => expect(liveRegion()).toHaveTextContent('report.pdf uploaded'));
    expect(screen.getByRole('button', { name: 'Download report.pdf' })).toBeInTheDocument();
    expect(screen.queryByRole('progressbar')).not.toBeInTheDocument();
  });

  it('rejects an unsupported format in the browser with a persistent announced reason', async () => {
    const { fake, view } = await renderPanel();
    await choose(user, file('setup.exe', 'application/octet-stream'));

    await waitFor(() => expect(liveRegion()).toHaveTextContent(/setup\.exe was not uploaded/));
    const message = screen.getByText(/setup\.exe was not uploaded: .+/, OUTSIDE_LIVE_REGION);
    expect(message).toHaveTextContent(/PDF, PNG, JPEG, TXT, DOCX (or|and) XLSX/);
    expect(fake.upload).not.toHaveBeenCalled();
    expect(await axe(view.container)).toHaveNoViolations();
  });

  it('rejects a file over 10,000,000 bytes in the browser without sending it', async () => {
    const { fake } = await renderPanel();
    await choose(user, file('scan.pdf', 'application/pdf', MAX_BYTES + 1));

    await waitFor(() => expect(liveRegion()).toHaveTextContent(/scan\.pdf was not uploaded/));
    expect(screen.getByText(/scan\.pdf was not uploaded: .*10 MB/, OUTSIDE_LIVE_REGION)).toBeInTheDocument();
    expect(fake.upload).not.toHaveBeenCalled();
  });

  it('accepts a file of exactly 10,000,000 bytes', async () => {
    const { fake } = await renderPanel();
    await choose(user, file('scan.pdf', 'application/pdf', MAX_BYTES));
    await waitFor(() => expect(fake.upload).toHaveBeenCalledTimes(1));
  });

  it.each([
    [415, 'UNSUPPORTED_CONTENT' as const, /not supported|does not match/i],
    [413, 'PAYLOAD_TOO_LARGE' as const, /10 MB/],
  ])('announces and keeps a server %i rejection visible', async (status, code, reason) => {
    const { fake, view } = await renderPanel();
    await choose(user, file('fake.png', 'image/png'));
    await waitFor(() => expect(fake.requests).toHaveLength(1));
    fake.reject(problemError(status, code));

    await waitFor(() => expect(liveRegion()).toHaveTextContent(/fake\.png was not uploaded/));
    const message = screen.getByText(/fake\.png was not uploaded/, OUTSIDE_LIVE_REGION);
    expect(message).toHaveTextContent(reason);
    // A rejection is final: no retry is offered for the same content.
    expect(screen.queryByRole('button', { name: 'Retry upload' })).not.toBeInTheDocument();
    expect(await axe(view.container)).toHaveNoViolations();

    // Still visible after the live region moves on.
    await user.tab();
    expect(screen.getByText(/fake\.png was not uploaded/, OUTSIDE_LIVE_REGION)).toBeInTheDocument();
  });

  it('offers a retry after a network failure that reuses the Idempotency-Key', async () => {
    const { fake } = await renderPanel();
    await choose(user, file('notes.txt', 'text/plain'));
    await waitFor(() => expect(fake.requests).toHaveLength(1));
    fake.reject(new TypeError('Failed to fetch'));

    await waitFor(() => expect(liveRegion()).toHaveTextContent(/notes\.txt was not uploaded/));
    await user.click(screen.getByRole('button', { name: 'Retry upload' }));

    await waitFor(() => expect(fake.requests).toHaveLength(2));
    const [first, second] = fake.requests;
    expect(second?.file).toBe(first?.file);
    expect(second?.idempotencyKey).toBe(first?.idempotencyKey);

    fake.resolve(attachment({ name: 'notes.txt', contentType: 'text/plain' }));
    await waitFor(() => expect(liveRegion()).toHaveTextContent('notes.txt uploaded'));
    expect(screen.queryByText(/notes\.txt was not uploaded/, OUTSIDE_LIVE_REGION)).not.toBeInTheDocument();
  });

  it('also offers a retry after a 503', async () => {
    const { fake } = await renderPanel();
    await choose(user, file('notes.txt', 'text/plain'));
    await waitFor(() => expect(fake.requests).toHaveLength(1));
    fake.reject(problemError(503, 'DEPENDENCY_UNAVAILABLE'));
    expect(await screen.findByRole('button', { name: 'Retry upload' })).toBeInTheDocument();
  });

  it('downloads through the authenticated task API, not a storage URL', async () => {
    // jsdom has no object URLs; define them for this test only.
    const createObjectURL = vi.fn(() => 'blob:download');
    Object.defineProperty(URL, 'createObjectURL', { value: createObjectURL, configurable: true });
    Object.defineProperty(URL, 'revokeObjectURL', { value: vi.fn(), configurable: true });
    restore.push(() => {
      delete (URL as { createObjectURL?: unknown }).createObjectURL;
      delete (URL as { revokeObjectURL?: unknown }).revokeObjectURL;
    });
    const { server } = await renderPanel({
      setup: (server) => {
        server.on(`GET ${ATTACHMENTS}`, () => json({ items: [attachment()], nextCursor: null }));
        server.on(
          `GET ${ATTACHMENTS}/${ATTACHMENT_ID}/content`,
          () => new Response('%PDF-1.7', { status: 200, headers: { 'Content-Type': 'application/pdf' } }),
        );
      },
    });

    await user.click(screen.getByRole('button', { name: 'Download report.pdf' }));

    await waitFor(() => expect(server.calls(`GET ${ATTACHMENTS}/${ATTACHMENT_ID}/content`)).toHaveLength(1));
    const [request] = server.calls(`GET ${ATTACHMENTS}/${ATTACHMENT_ID}/content`);
    expect(request?.headers.get('Authorization')).toMatch(/^Bearer /);
    await waitFor(() => expect(createObjectURL).toHaveBeenCalled());
  });

  it('announces a failed download, e.g. after access was revoked', async () => {
    await renderPanel({
      setup: (server) => {
        server.on(`GET ${ATTACHMENTS}`, () => json({ items: [attachment()], nextCursor: null }));
        server.on(`GET ${ATTACHMENTS}/${ATTACHMENT_ID}/content`, () => problem(404, 'NOT_FOUND'));
      },
    });
    await user.click(screen.getByRole('button', { name: 'Download report.pdf' }));
    await waitFor(() => expect(liveRegion()).toHaveTextContent(/report\.pdf could not be downloaded/));
  });
});
