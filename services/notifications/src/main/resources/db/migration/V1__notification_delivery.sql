-- Notification-owned delivery schema (data-model.md "Notification-owned schema";
-- contracts/delivery.md "Durable task events" and "Email").
-- Applied by the notifications-migrate job as notification_owner. notification_app receives DML
-- through the bootstrap's default privileges; this migration only narrows them. No task text is
-- stored anywhere in this schema.

-- ------------------------------------------------------------------ ConsumedEvent
-- ConsumedEvent: "unique source `event_id`" with a payload hash. Retains the per-recipient
-- delivered/suppressed outcomes so a redelivered event replays the same acknowledgment.

create table notification.consumed_event (
    event_id     bigint primary key
        constraint consumed_event_id_positive check (event_id > 0),
    -- Lowercase hex SHA-256 of the canonical envelope.
    payload_hash text not null
        constraint consumed_event_hash_format check (payload_hash ~ '^[0-9a-f]{64}$'),
    -- {"<recipient uuid>": "delivered|suppressed"} for every original recipient.
    outcomes     jsonb not null
        constraint consumed_event_outcomes_object check (jsonb_typeof(outcomes) = 'object'),
    processed_at timestamptz not null default now()
);

-- Consumed events are an audit of what was acknowledged: never rewritten by the runtime role.
revoke update on notification.consumed_event from notification_app;

-- ------------------------------------------------------------------ Notification
-- Notification: "Unique `(source_event_id,recipient_id)`". Generic type and IDs only.

create table notification.notification (
    id              bigint generated always as identity (no cycle) primary key,
    source_event_id bigint not null references notification.consumed_event (event_id),
    recipient_id    uuid not null,
    task_id         bigint not null
        constraint notification_task_id_positive check (task_id > 0),
    type            text not null
        constraint notification_type_format check (type ~ '^[a-z][a-z_]{0,63}$'),
    created_at      timestamptz not null default now(),
    read_at         timestamptz,
    constraint notification_event_recipient_unique unique (source_event_id, recipient_id)
);

-- Inbox pages (newest first) and unread counts per recipient.
create index notification_inbox_idx on notification.notification (recipient_id, created_at desc, id desc);
create index notification_unread_idx on notification.notification (recipient_id, id) where read_at is null;

-- Only read state may change after insert.
create function notification.notification_read_only_changes()
    returns trigger
    language plpgsql
    set search_path = ''
as $$
begin
    if new.id <> old.id or new.source_event_id <> old.source_event_id or new.recipient_id <> old.recipient_id
            or new.task_id <> old.task_id or new.type <> old.type or new.created_at <> old.created_at then
        raise exception 'only read_at may change on a notification' using errcode = 'P0001';
    end if;
    if old.read_at is not null and new.read_at is distinct from old.read_at then
        raise exception 'the first read time is kept' using errcode = 'P0001';
    end if;
    return new;
end
$$;

create trigger notification_read_only_changes
    before update on notification.notification
    for each row execute function notification.notification_read_only_changes();

-- ------------------------------------------------------------------ DeliveryWork
-- DeliveryWork: `channel` "`realtime_hint|email`"; `state`
-- "`pending|leased|sent|failed|suppressed|unknown`"; "Unique `(notification_id,channel)`".
-- Its ID doubles as the Broadcast signalId, so it is stable across retries.

create table notification.delivery_work (
    id                    bigint generated always as identity (no cycle) primary key,
    notification_id       bigint not null references notification.notification (id),
    channel               text not null
        constraint delivery_work_channel_values check (channel in ('realtime_hint', 'email')),
    event_idempotency_key text not null
        constraint delivery_work_key_length check (char_length(event_idempotency_key) between 1 and 200),
    state                 text not null default 'pending'
        constraint delivery_work_state_values
        check (state in ('pending', 'leased', 'sent', 'failed', 'suppressed', 'unknown')),
    available_at          timestamptz not null default now(),
    lease_until           timestamptz,
    claim_token           text,
    attempt_count         integer not null default 0
        constraint delivery_work_attempts_bounded check (attempt_count between 0 and 10),
    -- Sanitized failure code only, never free text or provider responses.
    last_error            text
        constraint delivery_work_last_error_format check (last_error ~ '^[a-z][a-z_]{0,63}$'),
    provider_receipt      text
        constraint delivery_work_receipt_length check (char_length(provider_receipt) <= 200),
    policy_epoch          bigint not null
        constraint delivery_work_policy_epoch_non_negative check (policy_epoch >= 0),
    created_at            timestamptz not null default now(),
    sent_at               timestamptz,
    constraint delivery_work_notification_channel_unique unique (notification_id, channel),
    constraint delivery_work_leased_has_claim
        check (state <> 'leased' or (claim_token is not null and lease_until is not null)),
    constraint delivery_work_sent_has_time check ((state = 'sent') = (sent_at is not null))
);

create index delivery_work_pending_idx on notification.delivery_work (available_at, id) where state = 'pending';
create index delivery_work_leased_idx on notification.delivery_work (lease_until, id) where state = 'leased';
create index delivery_work_attention_idx on notification.delivery_work (state, id) where state in ('failed', 'unknown');

-- ------------------------------------------------------------------ DeliveryPolicy
-- DeliveryPolicy: email disabled by default, with a monotonic `epoch` and policy-history
-- intervals, so catch-up decides by the source event's time.

create table notification.delivery_policy (
    channel    text primary key
        constraint delivery_policy_channel_values check (channel in ('email')),
    enabled    boolean not null default false,
    epoch      bigint not null default 1
        constraint delivery_policy_epoch_positive check (epoch > 0),
    updated_at timestamptz not null default now(),
    -- Operator identity for the last change; null for the migration's default row.
    updated_by text
        constraint delivery_policy_updated_by_length check (char_length(updated_by) <= 200)
);

create table notification.delivery_policy_history (
    channel    text not null references notification.delivery_policy (channel),
    epoch      bigint not null,
    enabled    boolean not null,
    valid_from timestamptz not null,
    -- Null while this epoch is current.
    valid_to   timestamptz,
    changed_by text
        constraint delivery_policy_history_changed_by_length check (char_length(changed_by) <= 200),
    primary key (channel, epoch),
    constraint delivery_policy_history_interval check (valid_to is null or valid_to >= valid_from)
);

create unique index delivery_policy_history_current_idx
    on notification.delivery_policy_history (channel) where valid_to is null;

-- Epochs only move forward.
create function notification.delivery_policy_monotonic()
    returns trigger
    language plpgsql
    set search_path = ''
as $$
begin
    if new.epoch < old.epoch or (new.enabled is distinct from old.enabled and new.epoch <= old.epoch) then
        raise exception 'a policy change must advance the epoch' using errcode = 'P0001';
    end if;
    return new;
end
$$;

create trigger delivery_policy_monotonic
    before update on notification.delivery_policy
    for each row execute function notification.delivery_policy_monotonic();

-- Policy rows are fixed; history is append-and-close only.
revoke insert, delete on notification.delivery_policy from notification_app;
revoke delete on notification.delivery_policy_history from notification_app;

insert into notification.delivery_policy (channel, enabled, epoch, updated_at)
values ('email', false, 1, now());

insert into notification.delivery_policy_history (channel, epoch, enabled, valid_from)
values ('email', 1, false, now());
