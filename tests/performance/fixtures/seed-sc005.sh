#!/bin/sh
# SC-005 load fixture: 50 synthetic employees, each with exactly 1,000 accessible tasks
# (500 created, 500 assigned; nobody is assigned their own task), mixed statuses, priorities,
# assignees and deadlines, one in five tasks undated.
#
#   docker compose --profile tools run --rm seed-performance
#
# Deterministic: user IDs, names, titles, dates and every attribute derive from the row number,
# so two runs produce identical data. Non-sensitive: names, emails (reserved .invalid domain)
# and texts are synthetic. The users are projected into the identity directory through the
# normal auth.users trigger but have no password, so nobody can sign in as them; load runs
# mint test tokens separately.
#
# Idempotent: the whole fixture is one transaction; a database that already holds it is left
# unchanged, and a partial fixture (which a single transaction cannot leave) is reported.
set -eu

: "${PGHOST:?}" "${PGPORT:?}" "${PGDATABASE:?}" "${PGUSER:?}" "${PGPASSWORD:?}"

USERS=50
TASKS_PER_CREATOR=500

echo "seed-performance: seeding ${USERS} users x $((TASKS_PER_CREATOR * 2)) accessible tasks"
psql -X -q -v ON_ERROR_STOP=1 -v users="${USERS}" -v per_creator="${TASKS_PER_CREATOR}" <<'SQL'
begin;

-- Serialize concurrent runs.
select pg_advisory_xact_lock(hashtext('seed-sc005')) is null as unused \gset

create temporary table perf_user on commit drop as
select i,
       md5('sc005-user-' || i)::uuid as id,
       format('perf.user%s@sc005.invalid', lpad(i::text, 2, '0')) as email,
       format('Perf User %s', lpad(i::text, 2, '0')) as display_name,
       (array['Europe/Berlin', 'America/New_York', 'Asia/Tokyo', 'UTC', 'Australia/Sydney'])[1 + i % 5] as time_zone
from generate_series(0, :users - 1) i;

select count(*) as existing, count(*) > 0 as has_existing
from task.task t join perf_user u on t.creator_id = u.id \gset
\if :has_existing
  select :existing = :users * :per_creator as complete \gset
  \if :complete
    \echo seed-performance: fixture already present, nothing to do
    rollback;
    \quit
  \else
    \warn 'seed-performance: a partial fixture exists. Delete the tasks of the sc005.invalid users, then rerun'
    rollback;
    \quit 3
  \endif
\endif

insert into auth.users (id, email, email_confirmed_at, raw_user_meta_data)
select id, email, timestamptz '2026-01-01 00:00:00Z',
       jsonb_build_object('display_name', display_name, 'time_zone', time_zone)
from perf_user
on conflict (id) do nothing;

-- Task n belongs to creator n / per_creator; its assignee cycles through the 49 other users,
-- so every user is assigned exactly per_creator tasks.
insert into task.task (creator_id, assignee_id, title, description, priority, status, due_at, due_time_zone,
                       blocked_reason, cancellation_reason, created_at, updated_at, completed_at)
select c.id,
       a.id,
       format('%s %s %s', (array['Prepare', 'Review', 'Update', 'Draft', 'Check', 'Plan', 'Schedule', 'Summarize'])[1 + n % 8],
              (array['budget', 'travel', 'onboarding', 'inventory', 'report', 'roadmap', 'invoice', 'newsletter',
                     'workshop', 'audit', 'contract', 'release'])[1 + (n / 8) % 12],
              'item ' || n),
       case when n % 3 = 0 then ''
            else format('Synthetic SC-005 task %s for %s. Reference code PX-%s.', n,
                        (array['finance', 'operations', 'marketing', 'engineering', 'sales'])[1 + n % 5], n * 7919 % 100000)
       end,
       (array['low', 'normal', 'normal', 'high'])[1 + (n * 7) % 4],
       s.status,
       d.due_at,
       case when d.due_at is null then null else c.time_zone end,
       case when s.status = 'blocked' then 'Waiting for synthetic input' end,
       case when s.status = 'cancelled' then 'No longer needed (synthetic)' end,
       t.created_at,
       t.created_at,
       case when s.status = 'done' then t.created_at + interval '2 days' end
from generate_series(0, :users * :per_creator - 1) n
cross join lateral (select n / :per_creator as creator_index, n % :per_creator as k) p
join perf_user c on c.i = p.creator_index
join perf_user a on a.i = (p.creator_index + 1 + p.k % (:users - 1)) % :users
cross join lateral (select (array['todo', 'todo', 'todo', 'in_progress', 'in_progress', 'blocked', 'done', 'done', 'cancelled',
                                  'todo'])[1 + (n * 13) % 10] as status) s
cross join lateral (select timestamptz '2026-01-01 08:00:00Z' - make_interval(mins => n) as created_at) t
cross join lateral (select case when n % 5 = 0 then null
                                else timestamptz '2026-01-01 00:00:00Z'
                                     + make_interval(days => (n * 37) % 365 - 120, hours => 9 + n % 9)
                           end as due_at) d;

commit;
analyze task.task;
SQL

psql -X -q -At -v ON_ERROR_STOP=1 <<'SQL'
select 'seed-performance: ' || count(distinct u.user_id) || ' users, min ' || min(c) || ' / max ' || max(c)
       || ' accessible tasks per user'
from identity.directory u
cross join lateral (select count(*) c from task.task t where t.creator_id = u.user_id or t.assignee_id = u.user_id) x
where u.email like '%@sc005.invalid';
SQL
