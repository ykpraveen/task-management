import type { ApiClients, Priority, Task, TaskStatus } from '@task-management/api-client';
import { Link } from '@tanstack/react-router';
import { flexRender, getCoreRowModel, useReactTable, type ColumnDef } from '@tanstack/react-table';
import { useEffect, useId, useMemo, useRef, useState, type FormEvent } from 'react';
import { Combobox, type ComboboxOption } from '../../a11y/Combobox';
import { OverdueText, PRIORITY_LABELS, STATUS_LABELS, StatusText } from '../../a11y/StatusText';
import { searchUsers, useTaskList, type ListFilters, type ListSort, type TaskView } from './api';
import { ColumnPreferencesDialog } from './ColumnPreferencesDialog';
import { StaleDataNotice } from './notices';
import { refreshState } from './query-policy';
import { userOption } from './TaskForm';
import { COLUMN_LABELS, useColumnPreferences } from './TaskTablePreferences';
import { formatDeadline } from './time';

const VIEW_TEXT: Record<TaskView, { heading: string; caption: string; empty: string }> = {
  assigned: { heading: 'Assigned to me', caption: 'Tasks assigned to me', empty: 'No tasks are assigned to you.' },
  created: { heading: 'Created by me', caption: 'Tasks I created', empty: 'You have not created any tasks.' },
};

const NO_MATCHES = 'No tasks match these filters and search.';
const LOAD_FAILED = 'Your tasks could not be loaded.';

const STATUSES = Object.keys(STATUS_LABELS) as TaskStatus[];
const PRIORITIES = Object.keys(PRIORITY_LABELS) as Priority[];

const COLUMNS: ColumnDef<Task>[] = [
  {
    id: 'title',
    header: COLUMN_LABELS.title,
    cell: ({ row }) => (
      <Link to="/tasks/$taskId" params={{ taskId: row.original.id }}>
        {row.original.title}
      </Link>
    ),
  },
  { id: 'creator', header: COLUMN_LABELS.creator, cell: ({ row }) => row.original.creator.displayName },
  { id: 'assignee', header: COLUMN_LABELS.assignee, cell: ({ row }) => row.original.assignee.displayName },
  { id: 'priority', header: COLUMN_LABELS.priority, cell: ({ row }) => PRIORITY_LABELS[row.original.priority] },
  { id: 'status', header: COLUMN_LABELS.status, cell: ({ row }) => <StatusText status={row.original.status} /> },
  {
    id: 'deadline',
    header: COLUMN_LABELS.deadline,
    cell: ({ row }) => {
      const task = row.original;
      return (
        <>
          {task.dueAt && task.dueTimeZone ? formatDeadline(task.dueAt, task.dueTimeZone) : 'No deadline'}
          {task.isOverdue ? ' ' : null}
          <OverdueText overdue={task.isOverdue} />
        </>
      );
    },
  },
];

export interface TaskTableProps {
  api: ApiClients;
  userId: string;
  view: TaskView;
  /** Validated settings from the page URL. */
  filters: ListFilters;
  /** Applied free text (memory only). */
  query: string;
  onApply: (filters: ListFilters, query: string) => void;
}

/**
 * One personal list with server-side filtering, sorting and keyset pagination
 * (contracts/ui-accessibility.md "Task lists"): a labeled filter form with Apply, a captioned
 * table with aria-sort on the sorted column, and Load more, which moves focus to the first new
 * row. Empty, no-match and failed states are distinct text. While keyboard focus is inside the
 * table, a background refresh updates rows in place but does not reorder them.
 */
export function TaskTable({ api, userId, view, filters, query, onApply }: TaskTableProps) {
  const list = useTaskList(api, userId, view, filters, query);
  const preferences = useColumnPreferences(userId, view);
  const [dialogOpen, setDialogOpen] = useState(false);
  const headingId = useId();
  const bodyRef = useRef<HTMLTableSectionElement>(null);
  const text = VIEW_TEXT[view];

  const fetched = useMemo(() => list.data?.pages.flatMap((page) => page.items) ?? [], [list.data]);
  const rows = useStableOrder(fetched, bodyRef);

  // Index of the first row of a requested page; focused once that row has rendered.
  const [focusRow, setFocusRow] = useState<number | null>(null);
  useEffect(() => {
    if (focusRow === null || rows.length <= focusRow) return;
    bodyRef.current?.querySelectorAll<HTMLElement>('tr')[focusRow]?.querySelector<HTMLAnchorElement>('a')?.focus();
    setFocusRow(null);
  }, [focusRow, rows.length]);

  async function loadMore() {
    if (list.isFetchingNextPage) return;
    const shown = rows.length;
    const result = await list.fetchNextPage();
    if (!result.isError) setFocusRow(shown);
  }

  const columnOrder = preferences.preferences.columns.map((c) => c.id);
  const columnVisibility = Object.fromEntries(preferences.preferences.columns.map((c) => [c.id, c.visible]));
  const table = useReactTable({
    data: rows,
    columns: COLUMNS,
    getCoreRowModel: getCoreRowModel(),
    getRowId: (task) => task.id,
    // The server filters, sorts and pages; the table only lays out what it returned.
    manualFiltering: true,
    manualSorting: true,
    manualPagination: true,
    enableSorting: false,
    state: {
      columnOrder,
      columnVisibility,
      sorting: [{ id: 'deadline', desc: filters.sort === 'dueDesc' }],
    },
  });

  const filtered =
    query !== '' ||
    filters.status.length > 0 ||
    filters.priority.length > 0 ||
    filters.assignee !== undefined ||
    filters.dueFrom !== undefined ||
    filters.dueTo !== undefined ||
    filters.noDeadline;

  let content;
  if (list.isPending) {
    content = <p>Loading tasks…</p>;
  } else if (list.isError && rows.length === 0) {
    content = (
      <>
        <p>{LOAD_FAILED}</p>
        <button type="button" onClick={() => void list.refetch()}>
          Try again
        </button>
      </>
    );
  } else if (rows.length === 0) {
    content = <p>{filtered ? NO_MATCHES : text.empty}</p>;
  } else {
    content = (
      <>
        <div className="table-scroll">
          <table className="task-table">
            <caption className="visually-hidden">{text.caption}</caption>
            <thead>
              {table.getHeaderGroups().map((group) => (
                <tr key={group.id}>
                  {group.headers.map((header) => (
                    <th
                      key={header.id}
                      scope="col"
                      aria-sort={
                        header.column.id === 'deadline'
                          ? filters.sort === 'dueDesc'
                            ? 'descending'
                            : 'ascending'
                          : undefined
                      }
                    >
                      {flexRender(header.column.columnDef.header, header.getContext())}
                    </th>
                  ))}
                </tr>
              ))}
            </thead>
            <tbody ref={bodyRef}>
              {table.getRowModel().rows.map((row) => (
                <tr key={row.id}>
                  {row.getVisibleCells().map((cell) =>
                    cell.column.id === 'title' ? (
                      <th key={cell.id} scope="row">
                        {flexRender(cell.column.columnDef.cell, cell.getContext())}
                      </th>
                    ) : (
                      <td key={cell.id}>{flexRender(cell.column.columnDef.cell, cell.getContext())}</td>
                    ),
                  )}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        {list.isFetchNextPageError ? <p className="field-error">More tasks could not be loaded. Try again.</p> : null}
        {list.hasNextPage ? (
          <button type="button" aria-disabled={list.isFetchingNextPage || undefined} onClick={() => void loadMore()}>
            Load more tasks
          </button>
        ) : null}
      </>
    );
  }

  return (
    <section className="stack task-list" aria-labelledby={headingId}>
      <h2 id={headingId}>{text.heading}</h2>
      <FilterForm
        api={api}
        view={view}
        filters={filters}
        query={query}
        tasks={fetched}
        onApply={onApply}
      />
      <div className="actions">
        <button type="button" onClick={() => setDialogOpen(true)}>
          Customize columns
        </button>
      </div>
      {preferences.notice ? <p className="notice">{preferences.notice}</p> : null}
      {refreshState(list).stale && rows.length > 0 ? (
        <StaleDataNotice what="The task list" onReload={() => void list.refetch()} />
      ) : null}
      {content}
      <ColumnPreferencesDialog open={dialogOpen} onClose={() => setDialogOpen(false)} controller={preferences} />
    </section>
  );
}

/**
 * The rows to show. While focus is inside the table body, rows already shown keep their order
 * (with refreshed content) and newly fetched rows are added after them, so a background refresh
 * never moves the row under the keyboard; the server order returns once focus leaves.
 */
function useStableOrder(fetched: Task[], bodyRef: React.RefObject<HTMLTableSectionElement | null>): Task[] {
  const [holding, setHolding] = useState(false);
  const shown = useRef<string[]>([]);

  useEffect(() => {
    const body = bodyRef.current;
    if (!body) return;
    const onFocusIn = () => setHolding(true);
    const onFocusOut = (event: FocusEvent) => {
      if (!(event.relatedTarget instanceof Node && body.contains(event.relatedTarget))) setHolding(false);
    };
    body.addEventListener('focusin', onFocusIn);
    body.addEventListener('focusout', onFocusOut);
    return () => {
      body.removeEventListener('focusin', onFocusIn);
      body.removeEventListener('focusout', onFocusOut);
    };
  });

  const rows = useMemo(() => {
    if (!holding) return fetched;
    const byId = new Map(fetched.map((task) => [task.id, task]));
    const kept = shown.current.flatMap((id) => {
      const task = byId.get(id);
      return task ? [task] : [];
    });
    const keptIds = new Set(kept.map((task) => task.id));
    return [...kept, ...fetched.filter((task) => !keptIds.has(task.id))];
  }, [fetched, holding]);

  useEffect(() => {
    shown.current = rows.map((task) => task.id);
  }, [rows]);
  return rows;
}

interface Draft {
  key: string;
  text: string;
  status: TaskStatus[];
  priority: Priority[];
  assignee: ComboboxOption | null;
  dueFrom: string;
  dueTo: string;
  noDeadline: boolean;
  sort: ListSort;
}

function draftFrom(filters: ListFilters, query: string, tasks: Task[]): Draft {
  const person = filters.assignee ? tasks.find((task) => task.assignee.id === filters.assignee)?.assignee : undefined;
  return {
    key: JSON.stringify(filters),
    text: query,
    status: filters.status,
    priority: filters.priority,
    assignee: filters.assignee
      ? person
        ? userOption(person)
        : { id: filters.assignee, label: 'Selected person' }
      : null,
    dueFrom: filters.dueFrom ?? '',
    dueTo: filters.dueTo ?? '',
    noDeadline: filters.noDeadline,
    sort: filters.sort,
  };
}

function toggle<T>(values: T[], value: T, on: boolean, order: readonly T[]): T[] {
  const next = on ? [...values, value] : values.filter((v) => v !== value);
  return order.filter((v) => next.includes(v));
}

/**
 * The "Filter tasks" form. It shows the settings of the current URL (including after Back or
 * Forward) and changes nothing until Apply; typed search text survives background refreshes and
 * URL changes.
 */
function FilterForm({
  api,
  view,
  filters,
  query,
  tasks,
  onApply,
}: {
  api: ApiClients;
  view: TaskView;
  filters: ListFilters;
  query: string;
  tasks: Task[];
  onApply: (filters: ListFilters, query: string) => void;
}) {
  const formId = useId();
  const [draft, setDraft] = useState<Draft>(() => draftFrom(filters, query, tasks));
  const [error, setError] = useState<string | null>(null);
  const noDeadlineRef = useRef<HTMLInputElement>(null);
  const dueToRef = useRef<HTMLInputElement>(null);

  // The URL changed (Apply, Back, Forward, a link): show its settings, keep the typed text.
  const key = JSON.stringify(filters);
  let current = draft;
  if (draft.key !== key) {
    current = { ...draftFrom(filters, query, tasks), text: draft.text };
    setDraft(current);
    if (error) setError(null);
  }

  function update(patch: Partial<Draft>) {
    setDraft((previous) => ({ ...previous, ...patch }));
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    if (current.noDeadline && (current.dueFrom || current.dueTo)) {
      setError('Clear "Due from" and "Due to" to show only tasks without a deadline.');
      noDeadlineRef.current?.focus();
      return;
    }
    if (current.dueFrom && current.dueTo && current.dueFrom > current.dueTo) {
      setError('"Due to" must be on or after "Due from".');
      dueToRef.current?.focus();
      return;
    }
    setError(null);
    onApply(
      {
        status: current.status,
        priority: current.priority,
        noDeadline: current.noDeadline,
        sort: current.sort,
        ...(view === 'created' && current.assignee ? { assignee: current.assignee.id } : {}),
        ...(current.dueFrom ? { dueFrom: current.dueFrom } : {}),
        ...(current.dueTo ? { dueTo: current.dueTo } : {}),
      },
      current.text.trim(),
    );
  }

  const errorId = `${formId}-error`;
  return (
    <form className="stack filter-form" aria-label="Filter tasks" onSubmit={submit} noValidate>
      {error ? (
        <p id={errorId} className="field-error">
          {error}
        </p>
      ) : null}
      <div className="field">
        <label htmlFor={`${formId}-text`}>Search title and description</label>
        <input
          id={`${formId}-text`}
          type="text"
          maxLength={200}
          value={current.text}
          onChange={(event) => update({ text: event.target.value })}
        />
      </div>
      <fieldset>
        <legend>Status</legend>
        {STATUSES.map((status) => (
          <label key={status} className="check">
            <input
              type="checkbox"
              checked={current.status.includes(status)}
              onChange={(event) => update({ status: toggle(current.status, status, event.target.checked, STATUSES) })}
            />{' '}
            {STATUS_LABELS[status]}
          </label>
        ))}
      </fieldset>
      <fieldset>
        <legend>Priority</legend>
        {PRIORITIES.map((priority) => (
          <label key={priority} className="check">
            <input
              type="checkbox"
              checked={current.priority.includes(priority)}
              onChange={(event) =>
                update({ priority: toggle(current.priority, priority, event.target.checked, PRIORITIES) })
              }
            />{' '}
            {PRIORITY_LABELS[priority]}
          </label>
        ))}
      </fieldset>
      {view === 'created' ? (
        <div className="field">
          <Combobox
            key={filters.assignee ?? 'none'}
            label="Assignee"
            selected={current.assignee}
            onSelect={(option) => update({ assignee: option })}
            search={async (text, signal) => (await searchUsers(api, text, signal)).map(userOption)}
          />
        </div>
      ) : null}
      <div className="field">
        <label htmlFor={`${formId}-from`}>Due from</label>
        <input
          id={`${formId}-from`}
          type="date"
          value={current.dueFrom}
          onChange={(event) => update({ dueFrom: event.target.value })}
        />
      </div>
      <div className="field">
        <label htmlFor={`${formId}-to`}>Due to</label>
        <input
          ref={dueToRef}
          id={`${formId}-to`}
          type="date"
          value={current.dueTo}
          aria-describedby={error?.startsWith('"Due to"') ? errorId : undefined}
          onChange={(event) => update({ dueTo: event.target.value })}
        />
      </div>
      <label className="check">
        <input
          ref={noDeadlineRef}
          type="checkbox"
          checked={current.noDeadline}
          aria-describedby={error?.startsWith('Clear') ? errorId : undefined}
          onChange={(event) => update({ noDeadline: event.target.checked })}
        />{' '}
        Only tasks without a deadline
      </label>
      <div className="field">
        <label htmlFor={`${formId}-sort`}>Sort by deadline</label>
        <select
          id={`${formId}-sort`}
          value={current.sort}
          onChange={(event) => update({ sort: event.target.value as ListSort })}
        >
          <option value="dueAsc">Earliest first</option>
          <option value="dueDesc">Latest first</option>
        </select>
      </div>
      <div className="actions">
        <button type="submit">Apply filters</button>
      </div>
    </form>
  );
}

