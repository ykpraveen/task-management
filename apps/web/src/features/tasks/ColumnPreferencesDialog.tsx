import { useEffect, useId, useRef, useState } from 'react';
import { Dialog } from '../../a11y/Dialog';
import { useAnnouncer } from '../../a11y/LiveRegion';
import { COLUMN_LABELS, type ColumnId, type ColumnPreferencesController } from './TaskTablePreferences';

export interface ColumnPreferencesDialogProps {
  open: boolean;
  onClose: () => void;
  controller: ColumnPreferencesController;
}

const TITLE_REASON = 'Title is always shown so every row keeps its link to the task.';

/**
 * "Customize columns" (contracts/ui-accessibility.md, Column preferences): a modal dialog with a
 * visibility checkbox and Move earlier/Move later buttons per column, in the current order. A
 * move keeps focus on the pressed button at the column's new position (or its enabled sibling
 * at either end) and announces the new position politely.
 */
export function ColumnPreferencesDialog({ open, onClose, controller }: ColumnPreferencesDialogProps) {
  const { preferences, notice, setVisible, move, reset } = controller;
  const { announce } = useAnnouncer();
  const listRef = useRef<HTMLOListElement>(null);
  const reasonId = useId();
  const [pendingFocus, setPendingFocus] = useState<{ id: ColumnId; direction: -1 | 1 } | null>(null);
  const count = preferences.columns.length;

  useEffect(() => {
    if (!pendingFocus || !listRef.current) return;
    const button = (direction: -1 | 1) =>
      listRef.current?.querySelector<HTMLButtonElement>(
        `button[data-column="${pendingFocus.id}"][data-direction="${direction}"]`,
      );
    const pressed = button(pendingFocus.direction);
    const target = pressed && !pressed.disabled ? pressed : button(pendingFocus.direction === 1 ? -1 : 1);
    target?.focus();
    setPendingFocus(null);
  }, [pendingFocus, preferences]);

  function onMove(id: ColumnId, direction: -1 | 1) {
    const index = preferences.columns.findIndex((c) => c.id === id);
    const to = index + direction;
    if (to < 0 || to >= count) return;
    move(id, direction);
    setPendingFocus({ id, direction });
    announce(`${COLUMN_LABELS[id]} moved to position ${to + 1} of ${count}`);
  }

  return (
    <Dialog open={open} title="Customize columns" onClose={onClose}>
      {notice ? <p className="notice">{notice}</p> : null}
      <p id={reasonId} className="hint">
        {TITLE_REASON}
      </p>
      <ol ref={listRef} className="column-preferences">
        {preferences.columns.map((column, index) => {
          const label = COLUMN_LABELS[column.id];
          const isTitle = column.id === 'title';
          return (
            <li key={column.id} className="column-preference">
              <label>
                <input
                  type="checkbox"
                  checked={column.visible}
                  disabled={isTitle}
                  aria-describedby={isTitle ? reasonId : undefined}
                  onChange={(event) => setVisible(column.id, event.target.checked)}
                />{' '}
                Show {label}
              </label>
              <span className="column-preference-moves">
                <button
                  type="button"
                  data-column={column.id}
                  data-direction={-1}
                  disabled={index === 0}
                  onClick={() => onMove(column.id, -1)}
                >
                  Move {label} earlier
                </button>
                <button
                  type="button"
                  data-column={column.id}
                  data-direction={1}
                  disabled={index === count - 1}
                  onClick={() => onMove(column.id, 1)}
                >
                  Move {label} later
                </button>
              </span>
            </li>
          );
        })}
      </ol>
      <div className="actions">
        <button type="button" onClick={reset}>
          Reset to default columns
        </button>
        <button type="button" onClick={onClose}>
          Done
        </button>
      </div>
    </Dialog>
  );
}
