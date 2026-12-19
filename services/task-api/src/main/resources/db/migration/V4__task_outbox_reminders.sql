-- Outbox leasing, reminder identities and operational failure records (data-model.md:
-- TaskOutbox, ReminderIdentity; contracts/delivery.md "Durable task events").
-- Applied by the task-api-migrate job as task_owner. task_app receives table privileges through
-- the bootstrap's default privileges; the notification role has no access to the task schema.

-- ------------------------------------------------------------------ TaskOutbox
-- TaskOutbox: `state` "`pending|leased|acknowledged|failed`", with claim token, lease and attempt
-- columns. The state check already exists (V2); this adds the lease, fencing, failure, outcome and
-- reminder columns.

alter table task.task_outbox
    add column claim_token     text
        constraint task_outbox_claim_token_length check (char_length(claim_token) between 22 and 128),
    add column lease_until     timestamptz,
    -- Sanitized failure code only, never free text.
    add column last_error      text
        constraint task_outbox_last_error_format check (last_error ~ '^[a-z][a-z_]{0,63}$'),
    -- Per-recipient outcome recorded by the acknowledgment: {"<uuid>": "delivered|suppressed"}.
    add column outcomes        jsonb not null default '{}'::jsonb
        constraint task_outbox_outcomes_object check (jsonb_typeof(outcomes) = 'object'),
    add column reminder_type   text
        constraint task_outbox_reminder_type_values check (reminder_type in ('due_soon', 'overdue')),
    add column reminder_due_at timestamptz,
    add column acknowledged_at timestamptz,
    add constraint task_outbox_reminder_complete
        check ((reminder_type is null) = (reminder_due_at is null)),
    add constraint task_outbox_leased_has_claim
        check (state <> 'leased' or (claim_token is not null and lease_until is not null)),
    add constraint task_outbox_attempts_bounded check (attempt_count <= 10);

-- Claims scan pending rows by availability (V2 index) and abandoned leases by expiry.
create index task_outbox_leased_idx on task.task_outbox (lease_until, event_id) where state = 'leased';
create index task_outbox_failed_idx on task.task_outbox (event_id) where state = 'failed';

-- ------------------------------------------------------------------ ReminderIdentity
-- ReminderIdentity: "unique `(task_id,recipient_id,reminder_type,due_at)`". Never deleted on
-- reschedule, removal, reassignment or reopening; delivered identities stay deduplicated.

create table task.reminder_identity (
    task_id       bigint not null references task.task (id),
    recipient_id  uuid not null,
    reminder_type text not null
        constraint reminder_identity_type_values check (reminder_type in ('due_soon', 'overdue')),
    due_at        timestamptz not null,
    -- The outbox event currently carrying this reminder; replaced only when a suppressed
    -- reminder is requeued.
    event_id      bigint not null references task.task_outbox (event_id),
    processed_at  timestamptz,
    outcome       text
        constraint reminder_identity_outcome_values check (outcome in ('delivered', 'suppressed')),
    constraint reminder_identity_processed_with_outcome check ((processed_at is null) = (outcome is null)),
    constraint reminder_identity_unique unique (task_id, recipient_id, reminder_type, due_at)
);

create index reminder_identity_event_idx on task.reminder_identity (event_id);

-- Identities are permanent: the runtime role may insert and update but never delete them.
revoke delete, truncate on task.reminder_identity from task_app;

-- Reminder evaluation scans open tasks by deadline.
create index task_open_due_idx on task.task (due_at, id)
    where due_at is not null and status in ('todo', 'in_progress', 'blocked');

-- ------------------------------------------------------------------ Operational failure records
-- Retained, reportable record of every event that exhausted its attempts or expired its last
-- lease. Written by trigger so no code path can move an event to failed without a record.

create table task.delivery_failure (
    id           bigint generated always as identity (no cycle) primary key,
    event_id     bigint not null references task.task_outbox (event_id),
    failure_code text not null
        constraint delivery_failure_code_format check (failure_code ~ '^[a-z][a-z_]{0,63}$'),
    attempts     integer not null,
    recorded_at  timestamptz not null default now()
);

create index delivery_failure_event_idx on task.delivery_failure (event_id);

revoke update, delete, truncate on task.delivery_failure from task_app;

create function task.record_delivery_failure()
    returns trigger
    language plpgsql
    set search_path = ''
as $$
begin
    insert into task.delivery_failure (event_id, failure_code, attempts)
    values (new.event_id, coalesce(new.last_error, 'unknown_failure'), new.attempt_count);
    return new;
end
$$;

create trigger task_outbox_failed
    after update of state on task.task_outbox
    for each row
    when (new.state = 'failed' and old.state is distinct from 'failed')
    execute function task.record_delivery_failure();
