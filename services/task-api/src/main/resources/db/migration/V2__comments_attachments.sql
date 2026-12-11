-- Comments, attachments and the task outbox (data-model.md: Comment, Attachment, TaskOutbox).
-- Applied by the task-api-migrate job as task_owner. task_app receives table privileges through
-- the bootstrap's default privileges; this migration only narrows them.

-- ------------------------------------------------------------------ Comment

create table task.comment (
    id         bigint generated always as identity (no cycle) primary key,
    task_id    bigint not null references task.task (id),
    author_id  uuid not null,
    -- `text` "trimmed nonempty, <=10,000 characters", append-only
    text       text not null
        constraint comment_text_trimmed_1_10000
        check (char_length(text) between 1 and 10000 and text !~ '^\s' and text !~ '\s$'),
    created_at timestamptz not null default now()
);

-- Chronological thread order with a stable tie break.
create index comment_task_order_idx on task.comment (task_id, created_at, id);

-- Append-only for every role; the runtime role is additionally denied the privileges.
create function task.comment_immutable()
    returns trigger
    language plpgsql
    set search_path = ''
as $$
begin
    raise exception 'comments are append-only' using errcode = 'P0001';
end
$$;

create trigger comment_immutable
    before update or delete on task.comment
    for each row execute function task.comment_immutable();

revoke update, delete, truncate on task.comment from task_app;

-- ------------------------------------------------------------------ Attachment

create table task.attachment (
    id                  bigint generated always as identity (no cycle) primary key,
    task_id             bigint not null references task.task (id),
    uploader_id         uuid not null,
    -- Sanitized display name; never used to build the storage key.
    original_filename   text not null
        constraint attachment_filename_1_255 check (char_length(original_filename) between 1 and 255),
    content_type        text
        constraint attachment_content_type_length check (char_length(content_type) between 1 and 200),
    -- `size_bytes` "1..10,000,000"
    size_bytes          bigint
        constraint attachment_size_1_10000000 check (size_bytes between 1 and 10000000),
    -- an opaque `object_key`
    object_key          text not null
        constraint attachment_object_key_length check (char_length(object_key) between 1 and 512),
    checksum            text
        constraint attachment_checksum_sha256 check (checksum ~ '^sha256:[0-9a-f]{64}$'),
    -- `state` "`staging|ready|failed`"
    state               text not null default 'staging'
        constraint attachment_state_values check (state in ('staging', 'ready', 'failed')),
    created_at          timestamptz not null default now(),
    finalized_at        timestamptz,
    -- a unique `upload_operation_id`
    upload_operation_id uuid not null
        constraint attachment_upload_operation_id_key unique,

    -- Ready rows carry complete, validated metadata.
    constraint attachment_ready_metadata check (
        state <> 'ready'
        or (content_type is not null and size_bytes is not null and checksum is not null and finalized_at is not null))
);

-- Ready-only visibility: listings read the partial index in (created_at, id) order.
create index attachment_task_ready_order_idx on task.attachment (task_id, created_at, id) where state = 'ready';
create index attachment_task_order_idx on task.attachment (task_id, created_at, id);
-- The cleanup job scans abandoned stages oldest first.
create index attachment_staging_idx on task.attachment (created_at, id) where state = 'staging';

-- A ready attachment is immutable, and no row moves to another task or operation.
create function task.attachment_guard_update()
    returns trigger
    language plpgsql
    set search_path = ''
as $$
begin
    if old.state = 'ready' then
        raise exception 'ready attachments are immutable' using errcode = 'P0001';
    end if;
    if new.task_id is distinct from old.task_id
            or new.uploader_id is distinct from old.uploader_id
            or new.upload_operation_id is distinct from old.upload_operation_id then
        raise exception 'attachment ownership is immutable' using errcode = 'P0001';
    end if;
    return new;
end
$$;

create trigger attachment_guard_update
    before update on task.attachment
    for each row execute function task.attachment_guard_update();

revoke delete, truncate on task.attachment from task_app;

-- ------------------------------------------------------------------ ActivityEvent references

alter table task.activity_event drop constraint activity_event_type_values;
alter table task.activity_event add constraint activity_event_type_values check (type in (
    'task_created', 'task_edited', 'task_reassigned', 'status_changed', 'task_reopened',
    'task_cancelled', 'deadline_request_submitted', 'deadline_request_approved',
    'deadline_request_declined', 'deadline_request_withdrawn', 'deadline_request_superseded',
    'comment_added', 'attachment_added'));

alter table task.activity_event
    add constraint activity_event_comment_fk foreign key (comment_id) references task.comment (id),
    add constraint activity_event_attachment_fk foreign key (attachment_id) references task.attachment (id),
    add constraint activity_event_comment_reference check ((type = 'comment_added') = (comment_id is not null)),
    add constraint activity_event_attachment_reference check ((type = 'attachment_added') = (attachment_id is not null));

create index activity_event_comment_idx on task.activity_event (comment_id) where comment_id is not null;
create index activity_event_attachment_idx on task.activity_event (attachment_id) where attachment_id is not null;

-- ------------------------------------------------------------------ TaskOutbox

-- Minimal hand-off for the notification worker; T087 adds leasing and reminder identity.
-- Rows reference the task and actor only: no comment text, filename or storage key.
create table task.task_outbox (
    event_id       bigint generated always as identity (no cycle) primary key,
    task_id        bigint not null references task.task (id),
    event_type     text not null
        constraint task_outbox_event_type_format check (event_type ~ '^[a-z][a-z_]{0,63}$'),
    schema_version integer not null default 1
        constraint task_outbox_schema_version_positive check (schema_version > 0),
    actor_id       uuid,
    -- Minimal recipient candidates; current access is rechecked at delivery.
    recipient_ids  uuid[] not null default '{}'
        constraint task_outbox_recipients_bounded check (cardinality(recipient_ids) <= 16),
    created_at     timestamptz not null default now(),
    available_at   timestamptz not null default now(),
    state          text not null default 'pending'
        constraint task_outbox_state_values check (state in ('pending', 'leased', 'acknowledged', 'failed')),
    attempt_count  integer not null default 0
        constraint task_outbox_attempt_count_non_negative check (attempt_count >= 0)
);

create index task_outbox_pending_idx on task.task_outbox (available_at, event_id) where state = 'pending';
create index task_outbox_task_idx on task.task_outbox (task_id);
