-- Supabase Realtime private inbox authorization (contracts/delivery.md "Supabase Realtime private
-- Broadcast"; research.md "Supabase Realtime private Broadcast replaces Socket.IO").
-- Applied by db-bootstrap (Flyway as supabase_admin, history identity.bootstrap_schema_history),
-- which starts only after Realtime is healthy, so realtime.messages and _realtime.tenants exist.
--
-- Browsers may only RECEIVE Broadcast messages on their own private topic `user:{auth UUID}` while
-- their account is active. There are deliberately no INSERT (client send) or Presence policies:
-- hints are published server-side only, through the internal gateway with a server credential.

-- ------------------------------------------------------------------ audit existing policies
-- Any pre-existing policy on realtime.messages could widen access (policies are OR-ed).
-- Refuse to continue rather than silently keep or drop it: an operator must review it.
do $$
declare
    unexpected text;
begin
    select string_agg(policyname, ', ' order by policyname) into unexpected
    from pg_policies
    where schemaname = 'realtime' and tablename = 'messages';
    if unexpected is not null then
        raise exception 'realtime.messages already has policies (%); review and remove them before this migration', unexpected;
    end if;
end
$$;

-- ------------------------------------------------------------------ table privileges
-- RLS decides row visibility; privileges bound the verbs. Realtime authorizes a join by running
-- the policies as the `authenticated` role, so only SELECT is granted, and nothing to `anon`.
alter table realtime.messages enable row level security;
revoke all on realtime.messages from anon;
revoke insert, update, delete, truncate on realtime.messages from authenticated;
grant select on realtime.messages to authenticated;

-- ------------------------------------------------------------------ receive-only policy
-- Binds the exact own-user topic (no manual `realtime:` prefix), the Broadcast extension only, and
-- the active-account check. Both the channel being authorized (realtime.topic()) and the row's own
-- topic must be the caller's: comparing only the channel would let a session configured for its own
-- topic read other users' stored rows. identity.current_user_is_active() is the fixed-subject helper from the
-- identity migrations: it evaluates auth.uid() itself, takes no user ID argument and returns only a
-- boolean, so the policy cannot be pointed at another account. A null auth.uid() (anonymous) makes
-- the topic comparison null, which denies.
create policy inbox_receive_own_topic
    on realtime.messages
    as permissive
    for select
    to authenticated
    using (
        realtime.messages.extension = 'broadcast'
        and (select realtime.topic()) = 'user:' || (select auth.uid())::text
        and realtime.messages.topic = (select realtime.topic())
        and (select identity.current_user_is_active())
    );

comment on policy inbox_receive_own_topic on realtime.messages is
    'Receive-only private inbox hints: own user:{auth UUID} topic, Broadcast only, active accounts only. '
    'No INSERT/Presence policies by design (contracts/delivery.md).';

-- ------------------------------------------------------------------ private-only tenant
-- Public (non-private) channels must be refused. The pinned Realtime image (v2.143.3) re-seeds the
-- self-hosted tenant on every boot (SEED_SELF_HOST deletes and re-inserts it with the column
-- default private_only = false), so a one-time UPDATE would be lost on the next restart. A trigger
-- on the tenants table enforces the flag on every insert and update instead; Realtime's tenant
-- cache expires within 30 seconds (TENANT_CACHE_EXPIRATION_IN_MS default), after which joins
-- see it.
do $$
begin
    if not exists (
        select 1 from information_schema.columns
        where table_schema = '_realtime' and table_name = 'tenants' and column_name = 'private_only'
    ) then
        raise exception '_realtime.tenants.private_only is missing: the pinned Realtime image is not the expected baseline';
    end if;
end
$$;

create function _realtime.enforce_private_only()
    returns trigger
    language plpgsql
    set search_path = ''
as $$
begin
    new.private_only := true;
    return new;
end
$$;

revoke all on function _realtime.enforce_private_only() from public;

create trigger enforce_private_only
    before insert or update on _realtime.tenants
    for each row execute function _realtime.enforce_private_only();

-- The tenant seeded before this migration ran.
update _realtime.tenants set private_only = true where private_only is distinct from true;
