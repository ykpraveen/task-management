-- Operator replay audit (contracts/delivery.md "explicit safe replay path"; contracts/http-api.md
-- "Operational surfaces": record actor/time and refuse unsafe ambiguous replays).
-- Each row records one requeue of failed (or unknown Realtime-hint) delivery work. Unknown email
-- is never replayed, so it never appears here. Sanitized codes only; no task text.

create table notification.delivery_replay (
    id             bigint generated always as identity (no cycle) primary key,
    work_id        bigint not null references notification.delivery_work (id),
    previous_state text not null
        constraint delivery_replay_previous_state_values check (previous_state in ('failed', 'unknown')),
    previous_error text
        constraint delivery_replay_previous_error_format check (previous_error ~ '^[a-z][a-z_]{0,63}$'),
    replayed_by    text not null
        constraint delivery_replay_replayed_by_length check (char_length(replayed_by) between 1 and 200),
    replayed_at    timestamptz not null
);

create index delivery_replay_work_idx on notification.delivery_replay (work_id, replayed_at);

-- An audit trail: the runtime role appends only.
revoke update, delete on notification.delivery_replay from notification_app;
