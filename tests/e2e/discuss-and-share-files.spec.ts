import { expect, test, type Browser, type BrowserContext, type Locator, type Page, type Request } from '@playwright/test';
import { expectNoAxeViolations } from './support/a11y';
import { DEMO_ACCOUNTS, signedInContext, type DemoRole } from './support/accounts';
import { navigateByKeyboard, replaceFocusedText, tabAndPress, tabTo } from './support/keyboard';

/*
 * US2 checkpoint (quickstart scenarios 1, 4 and 5; spec User Story 2, FR-027, SC-013): participants
 * discuss a task and share private files, using only the keyboard and with axe on every state.
 *
 * Assumed UI contract (T063/T064; see CommentThread.test.tsx and AttachmentPanel.test.tsx):
 * - Task details contain a region "Comments" (h2) with an ordered list of comments (author, time,
 *   plain text), a textarea "Comment" described by "Up to 10,000 characters" and a button
 *   "Post comment". Success clears the textarea, keeps focus in it and announces "Comment posted".
 *   Whitespace-only text sets aria-invalid, sends nothing and keeps focus.
 * - A region "Attachments" (h2) lists ready files with name, size, uploader and a button
 *   "Download <name>". A labeled native file input (label names PDF, PNG, JPEG, TXT, DOCX, XLSX
 *   and 10 MB) and a button "Upload file". Success announces "<name> uploaded". Rejections show a
 *   persistent "<name> was not uploaded: <reason>"; network/5xx failures offer "Retry upload",
 *   which resends the same file with the same Idempotency-Key.
 * - History (h2 "History") lists comment and attachment additions with actor and time.
 *
 * HTTP contract (TaskContentIntegrationTest): GET /api/v1/tasks/{id}/attachments lists ready files;
 * GET /api/v1/tasks/{id}/attachments/{attachmentId}/content streams them after a per-request
 * access check (200, 206 for one Range), and answers 404 to anyone who is not a current participant.
 */

const MAX_BYTES = 10_000_000;

function uniqueTitle(label: string, projectName: string): string {
  return `${label} ${projectName} ${Date.now().toString(36)}`;
}

interface Session {
  context: BrowserContext;
  page: Page;
}

async function openSessions(browser: Browser, roles: DemoRole[]): Promise<Partial<Record<DemoRole, Session>>> {
  const sessions: Partial<Record<DemoRole, Session>> = {};
  for (const role of roles) {
    const session = await signedInContext(browser, role);
    await expect(session.page.getByRole('heading', { level: 1 })).toBeFocused();
    sessions[role] = session;
  }
  return sessions;
}

function heading1(page: Page, name: string): Locator {
  return page.getByRole('heading', { level: 1, name, exact: true });
}

function liveRegion(page: Page): Locator {
  return page.getByTestId('live-region');
}

function button(page: Page | Locator, name: string | RegExp): Locator {
  return page.getByRole('button', { name, exact: typeof name === 'string' });
}

function editTaskControl(page: Page): Locator {
  return page.getByRole('link', { name: 'Edit task' }).or(page.getByRole('button', { name: 'Edit task' }));
}

function commentsRegion(page: Page): Locator {
  return page.getByRole('region', { name: 'Comments' });
}

function commentList(page: Page): Locator {
  return commentsRegion(page).locator('ol').first();
}

function composer(page: Page): Locator {
  return page.getByRole('textbox', { name: 'Comment', exact: true });
}

function attachmentsRegion(page: Page): Locator {
  return page.getByRole('region', { name: 'Attachments' });
}

function fileInput(page: Page): Locator {
  return attachmentsRegion(page).getByLabel(/PDF/);
}

function historyList(page: Page): Locator {
  return page.getByRole('heading', { name: 'History', exact: true }).locator('xpath=..').getByRole('list').first();
}

/** A rejection message kept in the Attachments panel, not the (transient) live region. */
function persistentMessage(page: Page, text: RegExp): Locator {
  return attachmentsRegion(page).getByText(text).first();
}

function taskIdFromUrl(page: Page): string {
  const match = /\/tasks\/(\d+)(?:[?#].*)?$/.exec(page.url());
  if (!match?.[1]) throw new Error(`Not on a task details URL: ${page.url()}`);
  return match[1];
}

async function chooseAssignee(page: Page, role: DemoRole, query: string): Promise<void> {
  const account = DEMO_ACCOUNTS[role];
  const combobox = page.getByRole('combobox', { name: 'Assignee (required)' });
  await tabTo(page, combobox);
  await replaceFocusedText(page, query);
  const option = page.getByRole('option', { name: new RegExp(`${account.displayName}.*${account.email.replaceAll('.', '\\.')}`) });
  await expect(option).toBeVisible();
  for (let presses = 0; presses < 10; presses += 1) {
    await page.keyboard.press('ArrowDown');
    if ((await option.getAttribute('aria-selected')) === 'true') break;
  }
  await expect(option).toHaveAttribute('aria-selected', 'true');
  await page.keyboard.press('Enter');
  await expect(combobox).toHaveValue(account.displayName);
}

async function createTask(page: Page, title: string, assignee: DemoRole): Promise<string> {
  await navigateByKeyboard(page, 'New task');
  await tabTo(page, page.getByLabel('Title (required)'));
  await page.keyboard.type(title);
  await chooseAssignee(page, assignee, DEMO_ACCOUNTS[assignee].email);
  await tabAndPress(page, button(page, 'Create task'));
  await expect(heading1(page, title)).toBeFocused();
  return taskIdFromUrl(page);
}

async function openTask(page: Page, taskId: string, title: string): Promise<void> {
  await page.goto(`/tasks/${taskId}`);
  await expect(heading1(page, title)).toBeVisible();
}

/** Posts a comment by keyboard and waits for the announced outcome. */
async function postComment(page: Page, text: string): Promise<void> {
  await tabTo(page, composer(page));
  await page.keyboard.type(text);
  await tabAndPress(page, button(commentsRegion(page), 'Post comment'));
  await expect(liveRegion(page)).toHaveText('Comment posted');
  await expect(commentList(page)).toContainText(text);
  await expect(composer(page)).toHaveValue('');
}

interface UploadFile {
  name: string;
  mimeType: string;
  buffer: Buffer;
}

/**
 * Reaches the labeled native file input by Tab, sets its files (the OS file dialog cannot be driven
 * from a test, exactly as native date inputs are filled), then presses "Upload file" by keyboard.
 */
async function chooseAndUpload(page: Page, file: UploadFile): Promise<void> {
  const input = fileInput(page);
  await tabTo(page, input);
  await input.setInputFiles(file);
  await tabAndPress(page, button(attachmentsRegion(page), 'Upload file'));
}

async function uploadSuccessfully(page: Page, file: UploadFile): Promise<void> {
  await chooseAndUpload(page, file);
  await expect(liveRegion(page)).toHaveText(`${file.name} uploaded`);
  await expect(button(attachmentsRegion(page), `Download ${file.name}`)).toBeVisible();
}

/** The signed-in tab's Supabase access token, read from its tab-scoped session storage. */
async function accessToken(page: Page): Promise<string> {
  const token = await page.evaluate(() => {
    for (let i = 0; i < window.sessionStorage.length; i += 1) {
      const key = window.sessionStorage.key(i);
      if (key && /^sb-.*-auth-token$/.test(key)) {
        const value = window.sessionStorage.getItem(key);
        return value ? ((JSON.parse(value) as { access_token?: string }).access_token ?? null) : null;
      }
    }
    return null;
  });
  if (!token) throw new Error('No Supabase session in sessionStorage');
  return token;
}

async function apiGet(page: Page, path: string, headers: Record<string, string> = {}) {
  return page.request.get(path, { headers: { Authorization: `Bearer ${await accessToken(page)}`, ...headers } });
}

async function attachmentIdByName(page: Page, taskId: string, name: string): Promise<string> {
  const response = await apiGet(page, `/api/v1/tasks/${taskId}/attachments`);
  expect(response.status()).toBe(200);
  const body = (await response.json()) as { items: { id: string; name: string }[] };
  const item = body.items.find((attachment) => attachment.name === name);
  if (!item) throw new Error(`No attachment named ${name}`);
  return item.id;
}

// ------------------------------------------------------------------ generated files

function pdf(): Buffer {
  return Buffer.from(
    '%PDF-1.7\n1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n2 0 obj\n<< /Type /Pages /Kids [] /Count 0 >>\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n',
    'latin1',
  );
}

const CRC_TABLE = Array.from({ length: 256 }, (_, n) => {
  let c = n;
  for (let k = 0; k < 8; k += 1) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
  return c >>> 0;
});

function crc32(bytes: Uint8Array): number {
  let crc = 0xffffffff;
  for (const byte of bytes) crc = (CRC_TABLE[(crc ^ byte) & 0xff] ?? 0) ^ (crc >>> 8);
  return (crc ^ 0xffffffff) >>> 0;
}

function png(): Buffer {
  const chunk = (type: string, data: Buffer): Buffer => {
    const typed = Buffer.concat([Buffer.from(type, 'latin1'), data]);
    const length = Buffer.alloc(4);
    length.writeUInt32BE(data.length);
    const crc = Buffer.alloc(4);
    crc.writeUInt32BE(crc32(typed));
    return Buffer.concat([length, typed, crc]);
  };
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(1, 0);
  ihdr.writeUInt32BE(1, 4);
  ihdr.writeUInt8(8, 8);
  ihdr.writeUInt8(6, 9);
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk('IHDR', ihdr),
    chunk('IEND', Buffer.alloc(0)),
  ]);
}

/** A minimal stored (uncompressed) ZIP archive. */
function zip(entries: Record<string, string>): Buffer {
  const locals: Buffer[] = [];
  const centrals: Buffer[] = [];
  let offset = 0;
  for (const [name, content] of Object.entries(entries)) {
    const nameBytes = Buffer.from(name, 'utf8');
    const data = Buffer.from(content, 'utf8');
    const crc = crc32(data);
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(data.length, 18);
    local.writeUInt32LE(data.length, 22);
    local.writeUInt16LE(nameBytes.length, 26);
    const central = Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt32LE(crc, 16);
    central.writeUInt32LE(data.length, 20);
    central.writeUInt32LE(data.length, 24);
    central.writeUInt16LE(nameBytes.length, 28);
    central.writeUInt32LE(offset, 42);
    locals.push(local, nameBytes, data);
    centrals.push(central, nameBytes);
    offset += local.length + nameBytes.length + data.length;
  }
  const directory = Buffer.concat(centrals);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(Object.keys(entries).length, 8);
  end.writeUInt16LE(Object.keys(entries).length, 10);
  end.writeUInt32LE(directory.length, 12);
  end.writeUInt32LE(offset, 16);
  return Buffer.concat([...locals, directory, end]);
}

function docx(): Buffer {
  return zip({
    '[Content_Types].xml':
      '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">' +
      '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>' +
      '<Default Extension="xml" ContentType="application/xml"/>' +
      '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>',
    '_rels/.rels':
      '<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">' +
      '<Relationship Id="rId1" Target="word/document.xml" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"/></Relationships>',
    'word/document.xml':
      '<?xml version="1.0" encoding="UTF-8"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">' +
      '<w:body><w:p><w:r><w:t>Supplier brief</w:t></w:r></w:p></w:body></w:document>',
  });
}

function xlsx(): Buffer {
  return zip({
    '[Content_Types].xml':
      '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">' +
      '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>' +
      '<Default Extension="xml" ContentType="application/xml"/>' +
      '<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>' +
      '<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>',
    '_rels/.rels':
      '<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">' +
      '<Relationship Id="rId1" Target="xl/workbook.xml" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"/></Relationships>',
    'xl/workbook.xml':
      '<?xml version="1.0" encoding="UTF-8"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" ' +
      'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets></workbook>',
    'xl/_rels/workbook.xml.rels':
      '<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">' +
      '<Relationship Id="rId1" Target="worksheets/sheet1.xml" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet"/></Relationships>',
    'xl/worksheets/sheet1.xml':
      '<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">' +
      '<sheetData><row r="1"><c r="A1" t="n"><v>42</v></c></row></sheetData></worksheet>',
  });
}

const DOCX_TYPE = 'application/vnd.openxmlformats-officedocument.wordprocessingml.document';
const XLSX_TYPE = 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet';

// ------------------------------------------------------------------ tests

test.describe('US2 – discuss work and share files', () => {
  test.describe.configure({ timeout: 300_000 });

  test('participants comment and share files; rejections are explained; a copied link stops working after reassignment', async ({
    browser,
  }, testInfo) => {
    const title = uniqueTitle('Supplier contract review', testInfo.project.name);
    const { creator, assignee, replacement, outsider } = await openSessions(browser, [
      'creator',
      'assignee',
      'replacement',
      'outsider',
    ]);
    if (!creator || !assignee || !replacement || !outsider) throw new Error('Missing demo session');
    const c = creator.page;
    const a = assignee.page;
    const r = replacement.page;
    let taskId = '';
    const report: UploadFile = { name: 'contract-report.pdf', mimeType: 'application/pdf', buffer: pdf() };

    await test.step('creator creates a task for the assignee', async () => {
      taskId = await createTask(c, title, 'assignee');
      await expect(commentsRegion(c).getByText('No comments yet.')).toBeVisible();
      await expect(attachmentsRegion(c).getByText('No attachments yet.')).toBeVisible();
      await expectNoAxeViolations(c, { label: 'task details – no comments or files' });
    });

    await test.step('a whitespace-only comment is rejected without sending and keeps focus', async () => {
      await expect(composer(c)).toHaveAccessibleDescription(/Up to 10,000 characters/);
      await tabTo(c, composer(c));
      await c.keyboard.type('   ');
      await tabAndPress(c, button(commentsRegion(c), 'Post comment'));
      await expect(composer(c)).toHaveAttribute('aria-invalid', 'true');
      await expect(composer(c)).toBeFocused();
      await expect(commentsRegion(c).getByText('No comments yet.')).toBeVisible();
      await expectNoAxeViolations(c, { label: 'comment composer – invalid' });
      await replaceFocusedText(c, '');
    });

    await test.step('both participants comment by keyboard; the thread is ordered oldest first', async () => {
      await postComment(c, 'Please check clause 4 <b>before</b> Friday.');
      await expect(composer(c)).toBeFocused();

      await openTask(a, taskId, title);
      await expect(commentList(a)).toContainText('Please check clause 4 <b>before</b> Friday.');
      await expect(commentList(a).locator('b')).toHaveCount(0);
      await postComment(a, 'Clause 4 looks fine; draft notes attached below.');
      await expectNoAxeViolations(a, { label: 'comments – after posting' });

      await c.reload();
      const items = commentList(c).locator(':scope > li');
      await expect(items).toHaveCount(2);
      await expect(items.nth(0)).toContainText(DEMO_ACCOUNTS.creator.displayName);
      await expect(items.nth(0)).toContainText('Please check clause 4');
      await expect(items.nth(1)).toContainText(DEMO_ACCOUNTS.assignee.displayName);
      await expect(items.nth(0).locator('time')).toHaveAttribute('datetime', /.+/);
      expect(await commentList(c).evaluate((element) => element.tagName)).toBe('OL');
    });

    await test.step('the file input names the allowed formats and size', async () => {
      const input = fileInput(a);
      await expect(input).toHaveAttribute('type', 'file');
      for (const format of ['PDF', 'PNG', 'JPEG', 'TXT', 'DOCX', 'XLSX', '10 MB']) {
        await expect(attachmentsRegion(a).locator('label').filter({ hasText: 'PDF' })).toContainText(format);
      }
      await expectNoAxeViolations(a, { label: 'attachments – empty' });
    });

    await test.step('the assignee uploads every supported format', async () => {
      const files: UploadFile[] = [
        report,
        { name: 'signature.png', mimeType: 'image/png', buffer: png() },
        { name: 'notes.txt', mimeType: 'text/plain', buffer: Buffer.from('Clause 4: ok\nClause 7: check – ✓\n', 'utf8') },
        { name: 'brief.docx', mimeType: DOCX_TYPE, buffer: docx() },
        { name: 'prices.xlsx', mimeType: XLSX_TYPE, buffer: xlsx() },
      ];
      for (const file of files) {
        await uploadSuccessfully(a, file);
      }
      await expect(attachmentsRegion(a)).toContainText(DEMO_ACCOUNTS.assignee.displayName);
      await expectNoAxeViolations(a, { label: 'attachments – after uploads' });
    });

    await test.step('unsupported and oversized files are rejected in the browser with a persistent reason', async () => {
      const posts: Request[] = [];
      const listener = (request: Request) => {
        if (request.method() === 'POST' && /\/attachments$/.test(new URL(request.url()).pathname)) posts.push(request);
      };
      a.on('request', listener);

      await chooseAndUpload(a, { name: 'setup.exe', mimeType: 'application/octet-stream', buffer: Buffer.from('MZ') });
      await expect(liveRegion(a)).toContainText('setup.exe was not uploaded');
      await expect(persistentMessage(a, /setup\.exe was not uploaded: .+/)).toBeVisible();
      await expect(persistentMessage(a, /setup\.exe was not uploaded: .+/)).toContainText(/PDF, PNG, JPEG, TXT, DOCX (or|and) XLSX/);
      await expectNoAxeViolations(a, { label: 'attachments – unsupported format rejected' });

      const oversized = Buffer.alloc(MAX_BYTES + 1, 'a');
      await chooseAndUpload(a, { name: 'scan.txt', mimeType: 'text/plain', buffer: oversized });
      await expect(liveRegion(a)).toContainText('scan.txt was not uploaded');
      await expect(persistentMessage(a, /scan\.txt was not uploaded: .*10 MB/)).toBeVisible();
      await expectNoAxeViolations(a, { label: 'attachments – oversized file rejected' });

      a.off('request', listener);
      expect(posts, 'browser-rejected files are never sent').toHaveLength(0);
    });

    await test.step('a disguised file is rejected by the server and nothing is listed', async () => {
      await chooseAndUpload(a, { name: 'disguised.pdf', mimeType: 'application/pdf', buffer: png() });
      await expect(liveRegion(a)).toContainText('disguised.pdf was not uploaded');
      await expect(persistentMessage(a, /disguised\.pdf was not uploaded/)).toContainText(/not supported|does not match/i);
      await expect(button(attachmentsRegion(a), 'Retry upload')).toHaveCount(0);
      await expect(button(attachmentsRegion(a), 'Download disguised.pdf')).toHaveCount(0);
      await expectNoAxeViolations(a, { label: 'attachments – server rejection' });
    });

    await test.step('an interrupted upload is retried with the same Idempotency-Key and stored once', async () => {
      const keys: (string | null)[] = [];
      const uploads = /\/api\/v1\/tasks\/\d+\/attachments$/;
      const recordKey = (request: import('@playwright/test').Request) => {
        if (request.method() === 'POST' && uploads.test(request.url())) keys.push(request.headers()['idempotency-key'] ?? null);
      };
      a.on('request', recordKey);
      // Fail only the first upload, then stop intercepting: the retry goes to the server untouched
      // (WebKit's interception cannot replay a streamed file body).
      const glob = '**/api/v1/tasks/*/attachments';
      let failed = false;
      await a.route(glob, async (route) => {
        if (route.request().method() !== 'POST' || failed) return route.fallback();
        failed = true;
        await route.abort('failed');
        await a.unroute(glob);
      });

      const retried: UploadFile = { name: 'retry-notes.txt', mimeType: 'text/plain', buffer: Buffer.from('Retry me\n', 'utf8') };
      await chooseAndUpload(a, retried);
      await expect(liveRegion(a)).toContainText('retry-notes.txt was not uploaded');
      const retry = button(attachmentsRegion(a), 'Retry upload');
      await expect(retry).toBeVisible();
      await expectNoAxeViolations(a, { label: 'attachments – retry offered' });

      await tabAndPress(a, retry);
      await expect(liveRegion(a)).toHaveText('retry-notes.txt uploaded');
      a.off('request', recordKey);

      expect(keys).toHaveLength(2);
      expect(keys[0]).toMatch(/^[0-9a-f-]{36}$/i);
      expect(keys[1]).toBe(keys[0]);
      await expect(persistentMessage(a, /retry-notes\.txt was not uploaded/)).toHaveCount(0);
      await a.reload();
      await expect(button(attachmentsRegion(a), 'Download retry-notes.txt')).toHaveCount(1);
    });

    await test.step('the creator downloads through the authenticated API', async () => {
      await c.reload();
      const download = button(attachmentsRegion(c), `Download ${report.name}`);
      const contentRequest = c.waitForRequest((request) => /\/api\/v1\/tasks\/\d+\/attachments\/\d+\/content$/.test(request.url()));
      const saved = c.waitForEvent('download');
      await tabAndPress(c, download);
      const request = await contentRequest;
      expect(await request.headerValue('Authorization')).toMatch(/^Bearer /);
      expect((await request.response())?.status()).toBe(200);
      // Let the browser finish saving; Firefox and WebKit refuse a reload while a download starts.
      expect(await (await saved).failure()).toBeNull();
    });

    await test.step('history shows the comment and file additions', async () => {
      await c.reload();
      const history = historyList(c);
      await expect(history).toContainText(DEMO_ACCOUNTS.assignee.displayName);
      await expect(history).toContainText(/comment/i);
      await expect(history).toContainText(report.name);
      await expectNoAxeViolations(c, { label: 'task details – history with comments and files' });
    });

    let contentUrl = '';
    await test.step('the assignee copies the content URL; it works for plain and range requests', async () => {
      const attachmentId = await attachmentIdByName(a, taskId, report.name);
      contentUrl = `/api/v1/tasks/${taskId}/attachments/${attachmentId}/content`;
      const full = await apiGet(a, contentUrl);
      expect(full.status()).toBe(200);
      expect(full.headers()['cache-control']).toContain('no-store');
      expect(full.headers()['x-content-type-options']).toBe('nosniff');
      expect(full.headers()['content-disposition']).toMatch(/^attachment/);
      expect(Buffer.from(await full.body()).equals(report.buffer)).toBe(true);

      const partial = await apiGet(a, contentUrl, { Range: 'bytes=0-9' });
      expect(partial.status()).toBe(206);
      expect(partial.headers()['content-range']).toBe(`bytes 0-9/${report.buffer.length}`);
    });

    await test.step('the outsider cannot reach the task or the copied URL', async () => {
      await outsider.page.goto(`/tasks/${taskId}`);
      await expect(heading1(outsider.page, 'Task not available')).toBeVisible();
      await expect(outsider.page.getByText(title)).toHaveCount(0);
      await expectNoAxeViolations(outsider.page, { label: 'task not available – outsider' });
      expect((await apiGet(outsider.page, contentUrl)).status()).toBe(404);
      expect((await apiGet(outsider.page, contentUrl, { Range: 'bytes=0-9' })).status()).toBe(404);
    });

    await test.step('creator reassigns to the replacement', async () => {
      await tabAndPress(c, editTaskControl(c));
      await chooseAssignee(c, 'replacement', DEMO_ACCOUNTS.replacement.email);
      await tabAndPress(c, button(c, 'Save changes'));
      await expect(liveRegion(c)).toHaveText('Task saved');
    });

    await test.step("the former assignee's copied URL fails for plain and range requests", async () => {
      const attempts: Record<string, string>[] = [{}, { Range: 'bytes=0-9' }, { Range: 'bytes=-6' }, { Range: 'bytes=5000-6000' }];
      for (const headers of attempts) {
        const response = await apiGet(a, contentUrl, headers);
        expect(response.status(), JSON.stringify(headers)).toBe(404);
        expect(response.headers()['content-range']).toBeUndefined();
      }
      expect((await apiGet(a, `/api/v1/tasks/${taskId}/attachments`)).status()).toBe(404);

      await a.reload();
      await expect(heading1(a, 'Task not available')).toBeVisible();
      await expect(a.getByText('Clause 4 looks fine')).toHaveCount(0);
      await expect(a.getByRole('button', { name: `Download ${report.name}` })).toHaveCount(0);
      await expectNoAxeViolations(a, { label: 'task not available – former assignee' });
    });

    await test.step('the replacement sees earlier comments and files and can download them', async () => {
      await openTask(r, taskId, title);
      await expect(commentList(r)).toContainText('Please check clause 4');
      await expect(commentList(r)).toContainText('Clause 4 looks fine');
      await expect(button(attachmentsRegion(r), `Download ${report.name}`)).toBeVisible();
      await expect(attachmentsRegion(r)).toContainText(DEMO_ACCOUNTS.assignee.displayName);
      await expectNoAxeViolations(r, { label: 'task details – replacement sees historical content' });

      const partial = await apiGet(r, contentUrl, { Range: 'bytes=0-9' });
      expect(partial.status()).toBe(206);
      expect(Buffer.from(await partial.body()).equals(report.buffer.subarray(0, 10))).toBe(true);

      await postComment(r, 'Picking this up from here.');
      await expectNoAxeViolations(r, { label: 'comments – replacement posted' });
    });

    for (const session of [creator, assignee, replacement, outsider]) await session.context.close();
  });
});
