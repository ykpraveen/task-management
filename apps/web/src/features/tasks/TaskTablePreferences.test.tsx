/*
 * Assumed contract for column preferences (T076: TaskTablePreferences.ts and
 * ColumnPreferencesDialog.tsx; FR-029, SC-015, contracts/ui-accessibility.md "Column preferences").
 *
 * TaskTablePreferences.ts
 *   COLUMN_IDS = ['title', 'creator', 'assignee', 'priority', 'status', 'deadline'] (default order)
 *   COLUMN_LABELS: title "Title", creator "Created by", assignee "Assignee", priority "Priority",
 *     status "Status", deadline "Deadline"
 *   type ColumnPreferences = { version: 1; columns: { id: ColumnId; visible: boolean }[] }
 *   storageKey(userId, view) = `task-table-columns:v1:${userId}:${view}`
 *   useColumnPreferences(userId, view, storage?: Storage | null) -> {
 *     preferences, notice: string | null, setVisible(id, visible), move(id, -1 | 1), reset() }
 *     `storage` defaults to window.localStorage, or null when reading it throws.
 * - Only the record above is stored: allowlisted IDs, order and visibility. Every column appears
 *   exactly once and Title is visible; any other stored value (bad JSON, unknown or missing IDs,
 *   duplicates, hidden Title, another version) is replaced by the defaults with the notice
 *   "Your saved column layout could not be read, so the default columns are shown."
 * - When storage is unavailable or a write throws, changes still apply for this page view and
 *   the notice "Column changes cannot be saved in this browser and will be lost when you
 *   leave the page." is shown as persistent text.
 *
 * ColumnPreferencesDialog({ open, onClose, controller }) — an accessible modal dialog
 * "Customize columns" (a11y/Dialog) listing columns in their current order. Each column has a
 * checkbox "Show <label>" and buttons "Move <label> earlier" / "Move <label> later" (disabled
 * at the ends). Title's checkbox is checked, disabled and described by "Title is always shown so
 * every row keeps its link to the task." Moving keeps focus on the pressed button at the
 * column's new position and politely announces "<label> moved to position <n> of 6".
 * "Reset to default columns" restores the defaults; "Done" closes the dialog. The notice, when
 * present, is shown inside the dialog as text.
 */
import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useState } from 'react';
import { describe, expect, it } from 'vitest';
import { axe } from 'vitest-axe';
import { LiveRegionProvider } from '../../a11y/LiveRegion';
import { ASSIGNEE, CREATOR } from '../../test/fakeAuth';
import { liveRegion } from '../../test/taskApi';
import type { TaskView } from './api';
import { ColumnPreferencesDialog } from './ColumnPreferencesDialog';
import { COLUMN_IDS, storageKey, useColumnPreferences } from './TaskTablePreferences';

const CORRUPT_NOTICE = 'Your saved column layout could not be read, so the default columns are shown.';
const UNSAVED_NOTICE =
  'Column changes cannot be saved in this browser and will be lost when you leave the page.';

/** A Map-backed Storage; `failWrites` makes setItem throw like a full or blocked store. */
class MemoryStorage implements Storage {
  readonly values = new Map<string, string>();
  failWrites = false;
  get length() {
    return this.values.size;
  }
  clear() {
    this.values.clear();
  }
  getItem(key: string) {
    return this.values.get(key) ?? null;
  }
  key(index: number) {
    return [...this.values.keys()][index] ?? null;
  }
  removeItem(key: string) {
    this.values.delete(key);
  }
  setItem(key: string, value: string) {
    if (this.failWrites) throw new DOMException('QuotaExceededError', 'QuotaExceededError');
    this.values.set(key, value);
  }
}

/** Renders the dialog behind a "Customize columns" button and the visible columns as text. */
function Harness({ userId, view, storage }: { userId: string; view: TaskView; storage: Storage | null }) {
  const controller = useColumnPreferences(userId, view, storage);
  const [open, setOpen] = useState(false);
  return (
    <>
      <button type="button" onClick={() => setOpen(true)}>
        Customize columns
      </button>
      <p data-testid="visible-columns">
        {controller.preferences.columns
          .filter((c) => c.visible)
          .map((c) => c.id)
          .join(',')}
      </p>
      {controller.notice ? <p data-testid="page-notice">{controller.notice}</p> : null}
      <ColumnPreferencesDialog open={open} onClose={() => setOpen(false)} controller={controller} />
    </>
  );
}

function renderHarness(props: { userId?: string; view?: TaskView; storage?: Storage | null } = {}) {
  const storage = props.storage === undefined ? new MemoryStorage() : props.storage;
  const result = render(
    <LiveRegionProvider>
      <Harness userId={props.userId ?? CREATOR.id} view={props.view ?? 'assigned'} storage={storage} />
    </LiveRegionProvider>,
  );
  return { ...result, storage, user: userEvent.setup() };
}

async function openDialog(user: ReturnType<typeof userEvent.setup>): Promise<HTMLElement> {
  await user.click(screen.getByRole('button', { name: 'Customize columns' }));
  return screen.findByRole('dialog', { name: 'Customize columns' });
}

function visibleColumns(): string[] {
  return (screen.getByTestId('visible-columns').textContent ?? '').split(',').filter(Boolean);
}

function dialogOrder(dialog: HTMLElement): string[] {
  return within(dialog)
    .getAllByRole('checkbox')
    .map((box) => (box as HTMLInputElement).labels?.[0]?.textContent ?? box.getAttribute('aria-label') ?? '')
    .map((label) => label.trim().replace(/^Show /, ''));
}

function stored(storage: MemoryStorage, userId: string, view: TaskView): unknown {
  const raw = storage.getItem(storageKey(userId, view));
  return raw === null ? null : JSON.parse(raw);
}

describe('Column preferences', () => {
  it('lists every column with a labeled checkbox and move buttons, and passes axe', async () => {
    const { user, container } = renderHarness();
    const dialog = await openDialog(user);

    expect(dialogOrder(dialog)).toEqual(['Title', 'Created by', 'Assignee', 'Priority', 'Status', 'Deadline']);
    for (const label of ['Created by', 'Assignee', 'Priority', 'Status', 'Deadline']) {
      expect(within(dialog).getByRole('checkbox', { name: `Show ${label}` })).toBeChecked();
      expect(within(dialog).getByRole('button', { name: `Move ${label} earlier` })).toBeInTheDocument();
      expect(within(dialog).getByRole('button', { name: `Move ${label} later` })).toBeInTheDocument();
    }
    expect(within(dialog).getByRole('button', { name: 'Move Title earlier' })).toBeDisabled();
    expect(within(dialog).getByRole('button', { name: 'Move Deadline later' })).toBeDisabled();
    expect(within(dialog).getByRole('button', { name: 'Reset to default columns' })).toBeInTheDocument();
    expect(await axe(container)).toHaveNoViolations();
  });

  it("keeps Title visible: its checkbox is disabled and explains why", async () => {
    const { user } = renderHarness();
    const dialog = await openDialog(user);
    const title = within(dialog).getByRole('checkbox', { name: 'Show Title' });
    expect(title).toBeChecked();
    expect(title).toBeDisabled();
    expect(title).toHaveAccessibleDescription('Title is always shown so every row keeps its link to the task.');
  });

  it('hides a column and saves only allowlisted IDs, order and visibility, by keyboard', async () => {
    const { user, storage } = renderHarness();
    await openDialog(user);

    const priority = screen.getByRole('checkbox', { name: 'Show Priority' });
    priority.focus();
    await user.keyboard(' ');

    expect(priority).not.toBeChecked();
    expect(visibleColumns()).toEqual(['title', 'creator', 'assignee', 'status', 'deadline']);
    const record = stored(storage as MemoryStorage, CREATOR.id, 'assigned') as {
      version: number;
      columns: { id: string; visible: boolean }[];
    };
    expect(record.version).toBe(1);
    expect(record.columns.map((c) => c.id)).toEqual([...COLUMN_IDS]);
    expect(record.columns.find((c) => c.id === 'priority')?.visible).toBe(false);
    // Nothing but the preference record: no task text, tokens or extra fields.
    expect(Object.keys(record).sort()).toEqual(['columns', 'version']);
    for (const column of record.columns) expect(Object.keys(column).sort()).toEqual(['id', 'visible']);
    expect((storage as MemoryStorage).length).toBe(1);
  });

  it('moves a column with the keyboard, keeps focus on the pressed button and announces the position', async () => {
    const { user, storage } = renderHarness();
    const dialog = await openDialog(user);

    within(dialog).getByRole('button', { name: 'Move Priority later' }).focus();
    await user.keyboard('{Enter}');

    expect(dialogOrder(dialog)).toEqual(['Title', 'Created by', 'Assignee', 'Status', 'Priority', 'Deadline']);
    expect(within(dialog).getByRole('button', { name: 'Move Priority later' })).toHaveFocus();
    await waitFor(() => expect(liveRegion()).toHaveTextContent('Priority moved to position 5 of 6'));

    await user.keyboard('{Enter}');
    expect(dialogOrder(dialog).at(-1)).toBe('Priority');
    // At the end the button is disabled; focus moves to its enabled sibling rather than being lost.
    await waitFor(() => expect(within(dialog).getByRole('button', { name: 'Move Priority earlier' })).toHaveFocus());

    const record = stored(storage as MemoryStorage, CREATOR.id, 'assigned') as { columns: { id: string }[] };
    expect(record.columns.map((c) => c.id)).toEqual(['title', 'creator', 'assignee', 'status', 'deadline', 'priority']);
  });

  it('resets to the default columns', async () => {
    const { user, storage } = renderHarness();
    const dialog = await openDialog(user);
    await user.click(within(dialog).getByRole('checkbox', { name: 'Show Status' }));
    await user.click(within(dialog).getByRole('button', { name: 'Move Deadline earlier' }));

    await user.click(within(dialog).getByRole('button', { name: 'Reset to default columns' }));

    expect(dialogOrder(dialog)).toEqual(['Title', 'Created by', 'Assignee', 'Priority', 'Status', 'Deadline']);
    expect(visibleColumns()).toEqual([...COLUMN_IDS]);
    // Either the record is removed or it holds exactly the defaults.
    const record = stored(storage as MemoryStorage, CREATOR.id, 'assigned') as { columns: unknown } | null;
    if (record !== null) {
      expect(record.columns).toEqual(COLUMN_IDS.map((id) => ({ id, visible: true })));
    }
  });

  it('restores saved preferences for the same user and list after a reload', async () => {
    const storage = new MemoryStorage();
    const first = renderHarness({ storage });
    await openDialog(first.user);
    await first.user.click(screen.getByRole('checkbox', { name: 'Show Assignee' }));
    first.unmount();

    renderHarness({ storage });
    expect(visibleColumns()).toEqual(['title', 'creator', 'priority', 'status', 'deadline']);
    expect(screen.queryByTestId('page-notice')).not.toBeInTheDocument();
  });

  it('isolates users, list types and browsers', async () => {
    const storage = new MemoryStorage();
    const creator = renderHarness({ storage, userId: CREATOR.id, view: 'assigned' });
    await openDialog(creator.user);
    await creator.user.click(screen.getByRole('checkbox', { name: 'Show Deadline' }));
    creator.unmount();

    const otherUser = renderHarness({ storage, userId: ASSIGNEE.id, view: 'assigned' });
    expect(visibleColumns()).toEqual([...COLUMN_IDS]);
    otherUser.unmount();

    const otherList = renderHarness({ storage, userId: CREATOR.id, view: 'created' });
    expect(visibleColumns()).toEqual([...COLUMN_IDS]);
    otherList.unmount();

    renderHarness({ storage: new MemoryStorage(), userId: CREATOR.id, view: 'assigned' });
    expect(visibleColumns()).toEqual([...COLUMN_IDS]);
  });

  it.each([
    ['malformed JSON', '{not json'],
    ['an unknown column', JSON.stringify({ version: 1, columns: [...COLUMN_IDS, 'salary'].map((id) => ({ id, visible: true })) })],
    ['a missing column', JSON.stringify({ version: 1, columns: COLUMN_IDS.slice(1).map((id) => ({ id, visible: true })) })],
    [
      'a duplicated column',
      JSON.stringify({ version: 1, columns: [...COLUMN_IDS, 'status'].map((id) => ({ id, visible: true })) }),
    ],
    ['a hidden Title', JSON.stringify({ version: 1, columns: COLUMN_IDS.map((id) => ({ id, visible: id !== 'title' })) })],
    ['another version', JSON.stringify({ version: 2, columns: COLUMN_IDS.map((id) => ({ id, visible: true })) })],
  ])('replaces %s with the defaults and says so', async (_case, raw) => {
    const storage = new MemoryStorage();
    storage.setItem(storageKey(CREATOR.id, 'assigned'), raw);

    const { user } = renderHarness({ storage });

    expect(visibleColumns()).toEqual([...COLUMN_IDS]);
    expect(screen.getByTestId('page-notice')).toHaveTextContent(CORRUPT_NOTICE);
    const dialog = await openDialog(user);
    expect(within(dialog).getByText(CORRUPT_NOTICE)).toBeVisible();
  });

  it('keeps working for the session with a persistent notice when writes fail', async () => {
    const storage = new MemoryStorage();
    storage.failWrites = true;
    const { user, container } = renderHarness({ storage });
    const dialog = await openDialog(user);

    await user.click(within(dialog).getByRole('checkbox', { name: 'Show Status' }));

    expect(visibleColumns()).toEqual(['title', 'creator', 'assignee', 'priority', 'deadline']);
    expect(within(dialog).getByText(UNSAVED_NOTICE)).toBeVisible();
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    expect(screen.getByTestId('page-notice')).toHaveTextContent(UNSAVED_NOTICE);
    expect(await axe(container)).toHaveNoViolations();
  });

  it('says changes cannot be saved when storage is unavailable', async () => {
    const { user } = renderHarness({ storage: null });
    expect(screen.getByTestId('page-notice')).toHaveTextContent(UNSAVED_NOTICE);
    const dialog = await openDialog(user);
    await user.click(within(dialog).getByRole('checkbox', { name: 'Show Created by' }));
    expect(visibleColumns()).not.toContain('creator');
  });

  it('closes with Done or Escape and returns focus to the opening button', async () => {
    const { user } = renderHarness();
    await openDialog(user);
    await user.click(screen.getByRole('button', { name: 'Done' }));
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Customize columns' })).toHaveFocus();

    await openDialog(user);
    await act(async () => {
      await user.keyboard('{Escape}');
    });
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Customize columns' })).toHaveFocus();
  });
});
