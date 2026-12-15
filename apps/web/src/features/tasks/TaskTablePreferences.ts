import { useCallback, useMemo, useState } from 'react';
import type { TaskView } from './api';

/**
 * Per-user, per-list column visibility and order (FR-029, SC-015). The only thing this feature
 * writes to browser storage is the record below: allowlisted column IDs, their order and a
 * visibility flag. No task text, user data or tokens are stored.
 */
export const COLUMN_IDS = ['title', 'creator', 'assignee', 'priority', 'status', 'deadline'] as const;
export type ColumnId = (typeof COLUMN_IDS)[number];

export const COLUMN_LABELS: Record<ColumnId, string> = {
  title: 'Title',
  creator: 'Created by',
  assignee: 'Assignee',
  priority: 'Priority',
  status: 'Status',
  deadline: 'Deadline',
};

export interface ColumnPreferences {
  version: 1;
  columns: { id: ColumnId; visible: boolean }[];
}

export const CORRUPT_PREFERENCES_NOTICE =
  'Your saved column layout could not be read, so the default columns are shown.';
export const UNSAVED_PREFERENCES_NOTICE =
  'Column changes cannot be saved in this browser and will be lost when you leave the page.';

/** Scoped to the verified user UUID and the list type, so accounts and lists never share. */
export function storageKey(userId: string, view: TaskView): string {
  return `task-table-columns:v1:${userId}:${view}`;
}

export function defaultPreferences(): ColumnPreferences {
  return { version: 1, columns: COLUMN_IDS.map((id) => ({ id, visible: true })) };
}

function isColumnId(value: unknown): value is ColumnId {
  return typeof value === 'string' && (COLUMN_IDS as readonly string[]).includes(value);
}

/**
 * The stored record when it is exactly valid: version 1, every allowlisted column exactly once
 * with a boolean flag, Title visible and no other fields. Anything else is null.
 */
export function parsePreferences(raw: string): ColumnPreferences | null {
  let value: unknown;
  try {
    value = JSON.parse(raw);
  } catch {
    return null;
  }
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return null;
  const record = value as Record<string, unknown>;
  if (Object.keys(record).sort().join(',') !== 'columns,version' || record.version !== 1) return null;
  if (!Array.isArray(record.columns) || record.columns.length !== COLUMN_IDS.length) return null;
  const columns: ColumnPreferences['columns'] = [];
  const seen = new Set<ColumnId>();
  for (const entry of record.columns as unknown[]) {
    if (typeof entry !== 'object' || entry === null) return null;
    const column = entry as Record<string, unknown>;
    if (Object.keys(column).sort().join(',') !== 'id,visible') return null;
    if (!isColumnId(column.id) || typeof column.visible !== 'boolean' || seen.has(column.id)) return null;
    if (column.id === 'title' && !column.visible) return null;
    seen.add(column.id);
    columns.push({ id: column.id, visible: column.visible });
  }
  return { version: 1, columns };
}

function defaultStorage(): Storage | null {
  try {
    return window.localStorage;
  } catch {
    return null;
  }
}

interface State {
  preferences: ColumnPreferences;
  corrupt: boolean;
  unsaved: boolean;
}

function load(storage: Storage | null, key: string): State {
  if (!storage) return { preferences: defaultPreferences(), corrupt: false, unsaved: true };
  let raw: string | null;
  try {
    raw = storage.getItem(key);
  } catch {
    return { preferences: defaultPreferences(), corrupt: false, unsaved: true };
  }
  if (raw === null) return { preferences: defaultPreferences(), corrupt: false, unsaved: false };
  const parsed = parsePreferences(raw);
  return parsed
    ? { preferences: parsed, corrupt: false, unsaved: false }
    : { preferences: defaultPreferences(), corrupt: true, unsaved: false };
}

export interface ColumnPreferencesController {
  preferences: ColumnPreferences;
  /** Persistent text for the page and the dialog, or null when all is well. */
  notice: string | null;
  setVisible(id: ColumnId, visible: boolean): void;
  /** Moves a column one position earlier (-1) or later (1); a move past either end is ignored. */
  move(id: ColumnId, direction: -1 | 1): void;
  reset(): void;
}

/**
 * Column preferences for one user and list. Changes always apply to the current page; when
 * storage is unavailable or a write fails they are kept in memory and the unsaved notice stays
 * visible. A corrupt or unexpected record is replaced by the defaults and reported.
 */
export function useColumnPreferences(
  userId: string,
  view: TaskView,
  storage: Storage | null = defaultStorage(),
): ColumnPreferencesController {
  const key = storageKey(userId, view);
  const [state, setState] = useState<State & { key: string }>(() => ({ ...load(storage, key), key }));
  // A different user or list reads its own record.
  const current = state.key === key ? state : { ...load(storage, key), key };
  if (current !== state) setState(current);

  const save = useCallback(
    (preferences: ColumnPreferences) => {
      let unsaved = storage === null;
      if (storage) {
        try {
          storage.setItem(key, JSON.stringify(preferences));
        } catch {
          unsaved = true;
        }
      }
      setState((previous) => ({ key, preferences, corrupt: false, unsaved: previous.unsaved || unsaved }));
    },
    [storage, key],
  );

  const { preferences } = current;
  const setVisible = useCallback(
    (id: ColumnId, visible: boolean) => {
      if (id === 'title') return;
      save({ version: 1, columns: preferences.columns.map((c) => (c.id === id ? { ...c, visible } : c)) });
    },
    [preferences, save],
  );

  const move = useCallback(
    (id: ColumnId, direction: -1 | 1) => {
      const columns = [...preferences.columns];
      const from = columns.findIndex((c) => c.id === id);
      const to = from + direction;
      if (from < 0 || to < 0 || to >= columns.length) return;
      [columns[from], columns[to]] = [columns[to]!, columns[from]!];
      save({ version: 1, columns });
    },
    [preferences, save],
  );

  const reset = useCallback(() => {
    if (storage) {
      try {
        storage.removeItem(key);
      } catch {
        // Reading will still fall back to defaults; the unsaved notice covers the failure below.
      }
    }
    setState((previous) => ({ key, preferences: defaultPreferences(), corrupt: false, unsaved: previous.unsaved }));
  }, [storage, key]);

  const notice = current.unsaved ? UNSAVED_PREFERENCES_NOTICE : current.corrupt ? CORRUPT_PREFERENCES_NOTICE : null;
  return useMemo(
    () => ({ preferences, notice, setVisible, move, reset }),
    [preferences, notice, setVisible, move, reset],
  );
}
