import type { ApiClients, Priority, TaskStatus } from '@task-management/api-client';
import { Link, redirect, type ParsedLocation } from '@tanstack/react-router';
import { useId, useState } from 'react';
import { PRIORITY_LABELS, STATUS_LABELS } from '../../a11y/StatusText';
import type { SessionController } from '../../auth/session';
import { useViewerId, type ListFilters, type ListSort, type TaskView } from './api';
import { TaskTable } from './TaskTable';

/**
 * URL state of the home task list (FR-009, FR-030, contracts/http-api.md "Router page URLs").
 *
 * The page URL holds only validated, non-text settings in a readable form:
 *   view=assigned|created (default assigned), status=todo,blocked, priority=high,
 *   assignee=<user UUID>, dueFrom/dueTo=YYYY-MM-DD, noDeadline=true, sort=dueAsc|dueDesc
 *   (default dueAsc).
 * Free text and page cursors live only in memory: an opened URL that carries `query`, `search`,
 * `cursor` or any other unknown parameter is replaced by one without it before anything is
 * requested. An invalid or contradictory value is shown as a list of problems and no list is
 * requested. A copied URL grants nothing: the API still scopes every list to the caller.
 */
export interface HomeSearch {
  view?: string;
  status?: string;
  priority?: string;
  assignee?: string;
  dueFrom?: string;
  dueTo?: string;
  noDeadline?: string | boolean;
  sort?: string;
}

const URL_KEYS = ['view', 'status', 'priority', 'assignee', 'dueFrom', 'dueTo', 'noDeadline', 'sort'] as const;

export const STATUS_VALUES = Object.keys(STATUS_LABELS) as TaskStatus[];
export const PRIORITY_VALUES = Object.keys(PRIORITY_LABELS) as Priority[];

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const ISO_DATE = /^(\d{4})-(\d{2})-(\d{2})$/;

/** Router `validateSearch`: keeps the allowlisted keys as text and drops everything else. */
export function validateHomeSearch(raw: Record<string, unknown>): HomeSearch {
  const search: HomeSearch = {};
  for (const key of URL_KEYS) {
    const value = raw[key];
    // The default search parser turns `true` and digits into JSON values; keep them as text so
    // validation below sees exactly what the URL said.
    if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') {
      search[key] = String(value);
    } else if (value !== undefined) {
      search[key] = JSON.stringify(value);
    }
  }
  return search;
}

/**
 * Router `beforeLoad` of the home route. Drops non-URL state (below) and records which account
 * the page was loaded for: the page is keyed by it, so after an account switch and the teardown
 * navigation the next account starts with no search text, cursors, pages or form state, while a
 * search-only navigation (Apply, Back, Forward) keeps the same page.
 */
export function homeBeforeLoad(context: {
  location: ParsedLocation;
  context: { session: SessionController };
}): { viewerId: string | null } {
  dropNonUrlState(context);
  return { viewerId: context.context.session.currentUser()?.id ?? null };
}

/**
 * Drops an opened URL with free text, a cursor or any unknown parameter is
 * replaced (not pushed) by the same URL without them, so they are never sent or kept in history.
 */
export function dropNonUrlState({ location }: { location: ParsedLocation }): void {
  const raw = location.search as Record<string, unknown>;
  const extra = Object.keys(raw).filter((key) => !(URL_KEYS as readonly string[]).includes(key));
  if (extra.length > 0) {
    throw redirect({ to: '/', search: validateHomeSearch(raw), replace: true });
  }
}

export type ParsedListSearch =
  | { ok: true; view: TaskView; filters: ListFilters }
  | { ok: false; problems: string[] };

function realDate(text: string): boolean {
  const match = ISO_DATE.exec(text);
  if (!match) return false;
  const [year, month, day] = [Number(match[1]), Number(match[2]), Number(match[3])];
  const date = new Date(Date.UTC(year, month - 1, day));
  return date.getUTCFullYear() === year && date.getUTCMonth() === month - 1 && date.getUTCDate() === day;
}

function list<T extends string>(text: string | undefined, allowed: readonly T[]): T[] | null {
  if (text === undefined || text === '') return [];
  const values = text.split(',');
  if (!values.every((value): value is T => (allowed as readonly string[]).includes(value))) return null;
  return allowed.filter((value) => values.includes(value));
}

/** Strict validation of the URL settings, with one human-readable problem per invalid setting. */
export function parseListSearch(search: HomeSearch): ParsedListSearch {
  const problems: string[] = [];

  let view: TaskView = 'assigned';
  if (search.view !== undefined) {
    if (search.view === 'assigned' || search.view === 'created') view = search.view;
    else problems.push('The list must be "Assigned to me" or "Created by me".');
  }

  const status = list(search.status, STATUS_VALUES);
  if (status === null) problems.push(`The status filter can only contain ${STATUS_VALUES.map((s) => STATUS_LABELS[s]).join(', ')}.`);

  const priority = list(search.priority, PRIORITY_VALUES);
  if (priority === null) problems.push('The priority filter can only contain Low, Normal or High.');

  const assignee = search.assignee;
  if (assignee !== undefined && !UUID.test(assignee)) problems.push('The assignee filter does not name a person.');

  const { dueFrom, dueTo } = search;
  if (dueFrom !== undefined && !realDate(dueFrom)) problems.push('"Due from" must be a real date written as YYYY-MM-DD.');
  if (dueTo !== undefined && !realDate(dueTo)) problems.push('"Due to" must be a real date written as YYYY-MM-DD.');

  let noDeadline = false;
  if (search.noDeadline !== undefined) {
    if (search.noDeadline === 'true') noDeadline = true;
    else problems.push('"Only tasks without a deadline" can only be turned on with noDeadline=true.');
  }
  if (noDeadline && (dueFrom !== undefined || dueTo !== undefined)) {
    problems.push('"Only tasks without a deadline" cannot be combined with "Due from" or "Due to".');
  }
  if (dueFrom && dueTo && realDate(dueFrom) && realDate(dueTo) && dueFrom > dueTo) {
    problems.push('"Due from" must be on or before "Due to".');
  }

  let sort: ListSort = 'dueAsc';
  if (search.sort !== undefined) {
    if (search.sort === 'dueAsc' || search.sort === 'dueDesc') sort = search.sort;
    else problems.push('The sort order must be earliest or latest deadline first.');
  }

  if (problems.length > 0 || status === null || priority === null) return { ok: false, problems };
  return {
    ok: true,
    view,
    filters: {
      status,
      priority,
      noDeadline,
      sort,
      ...(assignee ? { assignee: assignee.toLowerCase() } : {}),
      ...(dueFrom ? { dueFrom } : {}),
      ...(dueTo ? { dueTo } : {}),
    },
  };
}

/** The readable URL form of valid settings; defaults are left out. */
export function toHomeSearch(view: TaskView, filters: ListFilters): HomeSearch {
  return {
    ...(view !== 'assigned' ? { view } : {}),
    ...(filters.status.length ? { status: filters.status.join(',') } : {}),
    ...(filters.priority.length ? { priority: filters.priority.join(',') } : {}),
    ...(filters.assignee ? { assignee: filters.assignee } : {}),
    ...(filters.dueFrom ? { dueFrom: filters.dueFrom } : {}),
    ...(filters.dueTo ? { dueTo: filters.dueTo } : {}),
    ...(filters.noDeadline ? { noDeadline: true } : {}),
    ...(filters.sort !== 'dueAsc' ? { sort: filters.sort } : {}),
  };
}

const VIEW_LINKS: { view: TaskView; label: string }[] = [
  { view: 'assigned', label: 'Assigned to me' },
  { view: 'created', label: 'Created by me' },
];

export interface TaskListPageProps {
  api: ApiClients;
  session: SessionController;
  search: HomeSearch;
  /** Pushes a history entry with the new settings. */
  navigate: (search: HomeSearch) => void;
}

/** The home page: list switcher, then either the settings problems or the filtered table. */
export function TaskListPage({ api, session, search, navigate }: TaskListPageProps) {
  // Null once the account this page was opened for is gone: nothing is requested for another
  // account until the route remounts the page for it (see homeBeforeLoad).
  const userId = useViewerId(session);
  const parsed = parseListSearch(search);
  const activeView = parsed.ok ? parsed.view : null;
  return (
    <>
      <h1>My tasks</h1>
      <p>
        <Link to="/tasks/new">New task</Link>
      </p>
      <nav aria-label="Task lists">
        <ul className="list-switcher">
          {VIEW_LINKS.map(({ view, label }) => (
            <li key={view}>
              <Link
                to="/"
                search={view === 'assigned' ? {} : { view }}
                aria-current={activeView === view ? 'page' : undefined}
              >
                {label}
              </Link>
            </li>
          ))}
        </ul>
      </nav>
      {!parsed.ok ? (
        <InvalidSettings problems={parsed.problems} />
      ) : userId ? (
        <ViewerList api={api} userId={userId} view={parsed.view} filters={parsed.filters} navigate={navigate} />
      ) : null}
    </>
  );
}

/** Canonical identity of a set of URL settings, for comparing a pending Apply with the URL. */
function settingsKey(view: TaskView, filters: ListFilters): string {
  return JSON.stringify([
    view,
    filters.status,
    filters.priority,
    filters.assignee ?? null,
    filters.dueFrom ?? null,
    filters.dueTo ?? null,
    filters.noDeadline,
    filters.sort,
  ]);
}

function ViewerList({
  api,
  userId,
  view,
  filters,
  navigate,
}: {
  api: ApiClients;
  userId: string;
  view: TaskView;
  filters: ListFilters;
  navigate: (search: HomeSearch) => void;
}) {
  // Applied free text: memory only, never in the URL, history or storage. A new text applied
  // together with new settings takes effect when the URL has them, so one Apply sends one
  // first-page request rather than one for the text and another for the settings.
  const [applied, setApplied] = useState<{ query: string; previous: string; awaiting: string | null }>({
    query: '',
    previous: '',
    awaiting: null,
  });
  const key = settingsKey(view, filters);
  let current = applied;
  if (applied.awaiting !== null && applied.awaiting === key) {
    current = { ...applied, awaiting: null };
    setApplied(current);
  }
  const query = current.awaiting === null ? current.query : current.previous;
  return (
    <TaskTable
      api={api}
      userId={userId}
      view={view}
      filters={filters}
      query={query}
      onApply={(next, text) => {
        const target = settingsKey(view, next);
        setApplied({ query: text, previous: query, awaiting: target === key ? null : target });
        if (target !== key) navigate(toHomeSearch(view, next));
      }}
    />
  );
}

function InvalidSettings({ problems }: { problems: string[] }) {
  const headingId = useId();
  return (
    <section className="stack invalid-settings" aria-labelledby={headingId}>
      <h2 id={headingId}>These list settings are not valid</h2>
      <ul>
        {problems.map((problem) => (
          <li key={problem}>{problem}</li>
        ))}
      </ul>
      <p>
        <Link to="/" search={{}}>
          Show all tasks
        </Link>
      </p>
    </section>
  );
}

