-- Stage 5C1: contacts, shares and view requests; the functions clients call;
-- the claim functions for the request-view Edge Function; the Realtime
-- policies for view:<request id> topics. docs/PHASE5C1_DESIGN.md Sections 5
-- and 7.1. Paste into the Supabase SQL editor and run once. Drops the wake
-- objects and the pair policies of Stage 5B, so deploy request-view and
-- delete wake right after.
--
-- Rules used throughout (design D-074, D-090):
-- * No client grant of any kind on the three tables. Every read and write is
--   a security definer function with a fixed column list.
-- * A function raises (errcode P0001, one word) only before it has written
--   anything. Once it has written, it returns a status word.

-- 5B objects that go.
drop policy if exists pair_receive on realtime.messages;
drop policy if exists pair_send on realtime.messages;
drop function if exists public.wake_claim(uuid, uuid);
drop table if exists public.wakes;

-- ---------------------------------------------------------------------------
-- Tables
-- ---------------------------------------------------------------------------

-- One row per pair of users, keyed in id order. The row is never deleted.
-- state is the contact request: none (a row made by a block alone), pending,
-- accepted or declined; requested_by and requested_at say who made the
-- request and when (the 20 per day count uses requested_at). Each side has
-- its own block flag, blocked_a for user_a and blocked_b for user_b; a block
-- changes only the flag of the one who blocks. pending_push_at records the
-- one push allowed while the request is pending.
create table public.contacts (
  user_a           uuid not null references auth.users (id) on delete cascade,
  user_b           uuid not null references auth.users (id) on delete cascade,
  state            text not null default 'none' check (state in ('none', 'pending', 'accepted', 'declined')),
  requested_by     uuid,
  requested_at     timestamptz,
  blocked_a        boolean not null default false,
  blocked_b        boolean not null default false,
  pending_push_at  timestamptz,
  created_at       timestamptz not null default now(),
  updated_at       timestamptz not null default now(),
  primary key (user_a, user_b),
  check (user_a < user_b),
  check ((state = 'none') = (requested_by is null)),
  check ((requested_by is null) = (requested_at is null)),
  check (requested_by is null or requested_by in (user_a, user_b))
);
create index contacts_requested on public.contacts (requested_by, requested_at);

-- A share names the two users and the kind. The vault object behind it is
-- known to the owner's phone only. recipient_id has no foreign key so the
-- row survives the recipient deleting their account; the handles are
-- snapshots for the same reason.
create table public.shares (
  id                uuid primary key default gen_random_uuid(),
  owner_id          uuid not null references auth.users (id) on delete cascade,
  recipient_id      uuid not null,
  recipient_handle  text not null,
  owner_handle      text not null,
  kind              text not null check (kind = 'photo'),
  created_at        timestamptz not null default now(),
  revoked_at        timestamptz,
  shared_push_at    timestamptz
);
create index shares_owner on public.shares (owner_id, created_at desc);
create index shares_recipient on public.shares (recipient_id) where revoked_at is null;

-- One row per request to view. sid is the signaling session id of the
-- current attempt (a retry replaces it). request_sig is the recipient's
-- signature over share, requester, sid and ts; the owner's app verifies it,
-- the server stores it. sent_at is the owner's report that every byte left.
create table public.view_requests (
  id                uuid primary key default gen_random_uuid(),
  share_id          uuid not null references public.shares (id) on delete cascade,
  owner_id          uuid not null,
  requester_id      uuid not null,
  requester_handle  text not null,
  requested_at      timestamptz not null default now(),
  delivered_at      timestamptz,
  answered_at       timestamptz,
  sent_at           timestamptz,
  opened_at         timestamptz,
  closed_at         timestamptz,
  closed_by_owner   boolean not null default false,
  outcome           text not null default 'pending' check (outcome in
                      ('pending', 'allowed', 'denied', 'missed', 'cancelled', 'failed', 'viewed', 'refused_revoked')),
  repeat_count      integer not null default 0,
  attempts          smallint not null default 0,
  push_count        smallint not null default 1,
  view_code         text unique,
  sid               text not null check (sid ~ '^[0-9a-f]{32}$'),
  request_ts        bigint not null,
  request_sig       text not null check (octet_length(decode(request_sig, 'base64')) = 64),
  constraint view_code_shape check (view_code is null or view_code ~ '^[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{6}$')
);
create index view_requests_share on public.view_requests (share_id, requested_at desc);
create index view_requests_requester on public.view_requests (requester_id, requested_at desc);
create index view_requests_owner_pending on public.view_requests (owner_id) where outcome = 'pending';
create index view_requests_requester_pending on public.view_requests (requester_id) where outcome = 'pending';
create index view_requests_owner_allowed on public.view_requests (owner_id) where outcome = 'allowed' and opened_at is null;
create index view_requests_requester_allowed on public.view_requests (requester_id) where outcome = 'allowed' and opened_at is null;

comment on column public.view_requests.sid is 'signaling session id of the current attempt, 32 hex';
comment on column public.view_requests.request_sig is 'Ed25519 by the requester over pv-req-1 share requester sid ts; verified by the owner app';

-- Row-level security on, no policy, no grant: a direct statement by a client
-- fails whatever the row.
alter table public.contacts enable row level security;
alter table public.shares enable row level security;
alter table public.view_requests enable row level security;
revoke all on table public.contacts from anon, authenticated;
revoke all on table public.shares from anon, authenticated;
revoke all on table public.view_requests from anon, authenticated;

-- ---------------------------------------------------------------------------
-- Internal helpers (no client execute)
-- ---------------------------------------------------------------------------

-- The signed-in caller, or 42501.
create function public.sharing_caller()
returns uuid
language plpgsql
stable
set search_path = ''
as $$
declare
  uid uuid := auth.uid();
begin
  if uid is null then
    raise exception 'not_signed_in' using errcode = '42501';
  end if;
  return uid;
end
$$;

-- State changes by time, applied on read (D-083): a pending row older than
-- 5 minutes is missed; an allowed row not opened 10 minutes after Allow has
-- failed. Nothing here moves a time. Limited to the rows one user is in.
create function public.requests_settle(uid uuid)
returns void
language sql
security definer
set search_path = ''
as $$
  update public.view_requests r
    set outcome = 'missed', answered_at = now()
    where r.outcome = 'pending' and r.requested_at < now() - interval '5 minutes'
      and (r.owner_id = requests_settle.uid or r.requester_id = requests_settle.uid);
  update public.view_requests r
    set outcome = 'failed', closed_at = now()
    where r.outcome = 'allowed' and r.opened_at is null and r.answered_at < now() - interval '10 minutes'
      and (r.owner_id = requests_settle.uid or r.requester_id = requests_settle.uid);
$$;

-- The same two rules for one request.
create function public.request_settle_one(request uuid)
returns void
language sql
security definer
set search_path = ''
as $$
  update public.view_requests r
    set outcome = 'missed', answered_at = now()
    where r.id = request_settle_one.request
      and r.outcome = 'pending' and r.requested_at < now() - interval '5 minutes';
  update public.view_requests r
    set outcome = 'failed', closed_at = now()
    where r.id = request_settle_one.request
      and r.outcome = 'allowed' and r.opened_at is null and r.answered_at < now() - interval '10 minutes';
$$;

-- What one side may know of a contact row: its own block reads blocked, the
-- other side's block reads declined, otherwise the state of the request.
create function public.contact_word(c public.contacts, uid uuid)
returns text
language sql
immutable
set search_path = ''
as $$
  select case
    when (c.user_a = uid and c.blocked_a) or (c.user_b = uid and c.blocked_b) then 'blocked'
    when c.blocked_a or c.blocked_b then 'declined'
    else c.state
  end
$$;

-- True when shares between the two may flow: accepted and no block either way.
create function public.contact_open(x uuid, y uuid)
returns boolean
language sql
stable
set search_path = ''
as $$
  select exists (
    select 1 from public.contacts c
    where c.user_a = least(x, y) and c.user_b = greatest(x, y)
      and c.state = 'accepted' and not c.blocked_a and not c.blocked_b)
$$;

-- Ends the live requests of a share: pending rows, and allowed rows that
-- were never opened. Returns how many rows it ended.
create function public.share_end_requests(share uuid)
returns integer
language plpgsql
security definer
set search_path = ''
as $$
declare
  n integer;
begin
  update public.view_requests r
    set outcome = 'cancelled',
        answered_at = case when r.outcome = 'pending' then now() else r.answered_at end,
        closed_at = case when r.outcome = 'allowed' then now() else r.closed_at end
    where r.share_id = share_end_requests.share
      and (r.outcome = 'pending' or (r.outcome = 'allowed' and r.opened_at is null));
  get diagnostics n = row_count;
  return n;
end
$$;

-- Revokes one share and ends its live requests. A share already revoked is
-- left as it is; its live requests were ended at the time.
create function public.share_revoke_row(share uuid)
returns integer
language plpgsql
security definer
set search_path = ''
as $$
begin
  update public.shares s set revoked_at = now()
    where s.id = share_revoke_row.share and s.revoked_at is null;
  if not found then
    return 0;
  end if;
  return public.share_end_requests(share_revoke_row.share);
end
$$;

-- Six characters from a 31-letter alphabet. The code marks one viewing in
-- the owner's record; it is not a secret.
create function public.view_code_new()
returns text
language sql
volatile
set search_path = ''
as $$
  select string_agg(substr('ABCDEFGHJKMNPQRSTUVWXYZ23456789', 1 + floor(random() * 31)::int, 1), '')
  from generate_series(1, 6)
$$;

revoke execute on function public.sharing_caller() from public, anon, authenticated;
revoke execute on function public.requests_settle(uuid) from public, anon, authenticated;
revoke execute on function public.request_settle_one(uuid) from public, anon, authenticated;
revoke execute on function public.contact_word(public.contacts, uuid) from public, anon, authenticated;
revoke execute on function public.contact_open(uuid, uuid) from public, anon, authenticated;
revoke execute on function public.share_end_requests(uuid) from public, anon, authenticated;
revoke execute on function public.share_revoke_row(uuid) from public, anon, authenticated;
revoke execute on function public.view_code_new() from public, anon, authenticated;

-- ---------------------------------------------------------------------------
-- Functions for clients (authenticated)
-- ---------------------------------------------------------------------------

-- Shares with the user behind the handle. Makes the contact request when the
-- two have none; a share back while the other side's request is pending
-- accepts it. Refusals, all before any write: no_profile, not_available
-- (unknown handle, no key, self, declined, a block either way),
-- pending_contact (one share while the own request is pending), limit (500
-- active shares, or 20 contact requests in a day, counted on requested_at).
create function public.create_share(handle text)
returns table (
  share_id          uuid,
  recipient_id      uuid,
  recipient_handle  text,
  recipient_key     text,
  key_updated_at    timestamptz,
  contact_state     text,
  contact_new       boolean
)
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  me public.profiles%rowtype;
  them public.profiles%rowtype;
  c public.contacts%rowtype;
  a uuid;
  b uuid;
  has_request boolean;
  is_new boolean := false;
  new_share uuid;
begin
  select p.* into me from public.profiles p where p.user_id = uid;
  if not found or me.identity_public_key is null then
    raise exception 'no_profile' using errcode = 'P0001';
  end if;
  select p.* into them from public.profiles p where p.handle = create_share.handle;
  if not found or them.user_id = uid or them.identity_public_key is null then
    raise exception 'not_available' using errcode = 'P0001';
  end if;
  a := least(uid, them.user_id);
  b := greatest(uid, them.user_id);
  select k.* into c from public.contacts k where k.user_a = a and k.user_b = b for update;
  if not found then
    c.state := 'none';
    c.blocked_a := false;
    c.blocked_b := false;
  end if;
  has_request := c.state <> 'none';
  if c.blocked_a or c.blocked_b or c.state = 'declined' then
    raise exception 'not_available' using errcode = 'P0001';
  end if;
  if c.state = 'pending' and c.requested_by = uid and exists (
      select 1 from public.shares s
      where s.owner_id = uid and s.recipient_id = them.user_id and s.revoked_at is null) then
    raise exception 'pending_contact' using errcode = 'P0001';
  end if;
  if (select count(*) from public.shares s where s.owner_id = uid and s.revoked_at is null) >= 500 then
    raise exception 'limit' using errcode = 'P0001';
  end if;
  if not has_request and (select count(*) from public.contacts k
      where k.requested_by = uid and k.requested_at > now() - interval '1 day') >= 20 then
    raise exception 'limit' using errcode = 'P0001';
  end if;
  -- Writes start here.
  if c.state = 'pending' and c.requested_by <> uid then
    update public.contacts k set state = 'accepted', updated_at = now()
      where k.user_a = a and k.user_b = b
      returning * into c;
  elsif not has_request then
    insert into public.contacts (user_a, user_b, state, requested_by, requested_at)
      values (a, b, 'pending', uid, now())
      on conflict (user_a, user_b) do update
        set state = 'pending', requested_by = uid, requested_at = now(), updated_at = now()
      returning * into c;
    is_new := true;
  end if;
  insert into public.shares (owner_id, recipient_id, recipient_handle, owner_handle, kind)
    values (uid, them.user_id, them.handle, me.handle, 'photo')
    returning id into new_share;
  return query select new_share, them.user_id, them.handle, them.identity_public_key,
                      them.key_updated_at, c.state, is_new;
end
$$;

-- Accept, decline, block or unblock the other user. Accept and decline are
-- for the side that did not request, from pending or declined. Block and
-- unblock set and clear the caller's own flag only; the state of the request
-- and the other side's flag stay, and the row is never deleted. A block also
-- revokes the caller's shares to the other user and cancels the caller's
-- pending requests on theirs. Returns the contact as the caller may know it
-- (contact_word): blocked after a block; after an unblock the state, or
-- declined when the other side still blocks.
create function public.answer_contact(other uuid, answer text)
returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  a uuid := least(uid, other);
  b uuid := greatest(uid, other);
  c public.contacts%rowtype;
  has_contact boolean;
  new_state text;
begin
  if answer not in ('accept', 'decline', 'block', 'unblock') then
    raise exception 'bad_answer' using errcode = 'P0001';
  end if;
  if other is null or other = uid then
    raise exception 'not_other' using errcode = 'P0001';
  end if;
  select k.* into c from public.contacts k where k.user_a = a and k.user_b = b for update;
  has_contact := found;
  if answer = 'block' then
    if has_contact then
      update public.contacts k
        set blocked_a = k.blocked_a or (uid = a),
            blocked_b = k.blocked_b or (uid = b),
            updated_at = now()
        where k.user_a = a and k.user_b = b;
    else
      insert into public.contacts (user_a, user_b, state, blocked_a, blocked_b)
        values (a, b, 'none', uid = a, uid = b);
    end if;
    perform public.share_revoke_row(s.id) from public.shares s
      where s.owner_id = uid and s.recipient_id = other and s.revoked_at is null;
    update public.view_requests r
      set outcome = 'cancelled', answered_at = now()
      where r.requester_id = uid and r.owner_id = other and r.outcome = 'pending';
    return 'blocked';
  end if;
  if not has_contact then
    raise exception 'no_contact' using errcode = 'P0001';
  end if;
  if answer = 'unblock' then
    if not ((uid = a and c.blocked_a) or (uid = b and c.blocked_b)) then
      raise exception 'not_other' using errcode = 'P0001';
    end if;
    update public.contacts k
      set blocked_a = k.blocked_a and (uid <> a),
          blocked_b = k.blocked_b and (uid <> b),
          updated_at = now()
      where k.user_a = a and k.user_b = b
      returning * into c;
    return public.contact_word(c, uid);
  end if;
  if c.requested_by is null or c.requested_by = uid or c.state not in ('pending', 'declined') then
    raise exception 'not_other' using errcode = 'P0001';
  end if;
  new_state := case answer when 'accept' then 'accepted' else 'declined' end;
  update public.contacts k set state = new_state, updated_at = now()
    where k.user_a = a and k.user_b = b
    returning * into c;
  return public.contact_word(c, uid);
end
$$;

-- The caller's contact rows as the caller may know them (contact_word): the
-- own block reads blocked, the other side's block reads declined. Rows with
-- no request and no block left are not listed.
create function public.my_contacts()
returns table (
  other_id         uuid,
  other_handle     text,
  state            text,
  requested_by_me  boolean,
  created_at       timestamptz,
  updated_at       timestamptz
)
language sql
security definer
set search_path = ''
as $$
  select case when c.user_a = public.sharing_caller() then c.user_b else c.user_a end,
         coalesce(p.handle, ''),
         public.contact_word(c, public.sharing_caller()),
         c.requested_by = public.sharing_caller(),
         c.created_at,
         c.updated_at
  from public.contacts c
  left join public.profiles p
    on p.user_id = case when c.user_a = public.sharing_caller() then c.user_b else c.user_a end
  where public.sharing_caller() in (c.user_a, c.user_b)
    and (c.state <> 'none' or c.blocked_a or c.blocked_b)
  order by c.updated_at desc
$$;

-- "Shared by me": the caller's shares with their counts. asked leaves out
-- refused_revoked rows; viewed counts rows that were opened.
create function public.my_shares()
returns table (
  share_id          uuid,
  recipient_id      uuid,
  recipient_handle  text,
  created_at        timestamptz,
  revoked_at        timestamptz,
  asked             integer,
  viewed            integer,
  last_request_at   timestamptz,
  viewing_now       boolean
)
language sql
security definer
set search_path = ''
as $$
  select public.requests_settle(public.sharing_caller());
  select s.id, s.recipient_id, s.recipient_handle, s.created_at, s.revoked_at,
         (select count(*) from public.view_requests r where r.share_id = s.id and r.outcome <> 'refused_revoked')::integer,
         (select count(*) from public.view_requests r where r.share_id = s.id and r.opened_at is not null)::integer,
         (select max(r.requested_at) from public.view_requests r where r.share_id = s.id),
         exists (select 1 from public.view_requests r where r.share_id = s.id and r.outcome = 'viewed' and r.closed_at is null)
  from public.shares s
  where s.owner_id = public.sharing_caller()
  order by s.created_at desc
$$;

-- "Shared with me": active shares to the caller from accepted contacts, with
-- the owner's current key for the certificate check.
create function public.shared_with_me()
returns table (
  share_id        uuid,
  owner_id        uuid,
  owner_handle    text,
  owner_key       text,
  key_updated_at  timestamptz,
  created_at      timestamptz
)
language sql
security definer
set search_path = ''
as $$
  select s.id, s.owner_id, s.owner_handle, p.identity_public_key, p.key_updated_at, s.created_at
  from public.shares s
  join public.profiles p on p.user_id = s.owner_id
  where s.recipient_id = public.sharing_caller() and s.revoked_at is null
    and public.contact_open(s.owner_id, public.sharing_caller())
  order by s.created_at desc
$$;

-- The record of one share, newest first. Owner only.
create function public.my_requests(share uuid)
returns setof public.view_requests
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
begin
  if not exists (select 1 from public.shares s where s.id = my_requests.share and s.owner_id = uid) then
    raise exception 'not_owner' using errcode = 'P0001';
  end if;
  perform public.requests_settle(uid);
  return query select r.* from public.view_requests r
    where r.share_id = my_requests.share
    order by r.requested_at desc;
end
$$;

-- The pending requests on the caller's shares, oldest first, with their sid.
-- The inbox fetch after an unlock or a process death.
create function public.my_pending_requests()
returns setof public.view_requests
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
begin
  perform public.requests_settle(uid);
  return query select r.* from public.view_requests r
    where r.owner_id = uid and r.outcome = 'pending'
    order by r.requested_at;
end
$$;

-- One request as its owner or its requester sees it. The requester gets no
-- requester fields, sid, code or signature.
create function public.request_state(request uuid)
returns table (
  outcome           text,
  requested_at      timestamptz,
  delivered_at      timestamptz,
  answered_at       timestamptz,
  sent_at           timestamptz,
  opened_at         timestamptz,
  closed_at         timestamptz,
  repeat_count      integer,
  attempts          smallint,
  push_count        smallint,
  share_id          uuid,
  requester_id      uuid,
  requester_handle  text,
  sid               text,
  view_code         text,
  request_ts        bigint,
  request_sig       text
)
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  r public.view_requests%rowtype;
begin
  perform public.request_settle_one(request_state.request);
  select v.* into r from public.view_requests v where v.id = request_state.request;
  if not found or uid not in (r.owner_id, r.requester_id) then
    raise exception 'not_member' using errcode = 'P0001';
  end if;
  if uid = r.owner_id then
    return query select r.outcome, r.requested_at, r.delivered_at, r.answered_at, r.sent_at,
                        r.opened_at, r.closed_at, r.repeat_count, r.attempts, r.push_count,
                        r.share_id, r.requester_id, r.requester_handle, r.sid, r.view_code,
                        r.request_ts, r.request_sig;
  else
    return query select r.outcome, r.requested_at, r.delivered_at, r.answered_at, r.sent_at,
                        r.opened_at, r.closed_at, r.repeat_count, r.attempts, r.push_count,
                        r.share_id, null::uuid, null::text, null::text, null::text,
                        null::bigint, null::text;
  end if;
end
$$;

-- The caller's viewing with this code, if any.
create function public.find_view_code(code text)
returns table (
  request_id        uuid,
  share_id          uuid,
  requester_handle  text,
  requested_at      timestamptz,
  opened_at         timestamptz,
  closed_at         timestamptz,
  outcome           text
)
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
begin
  if code is null or code !~ '^[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{6}$' then
    raise exception 'bad_code' using errcode = 'P0001';
  end if;
  return query select r.id, r.share_id, r.requester_handle, r.requested_at, r.opened_at, r.closed_at, r.outcome
    from public.view_requests r
    where r.owner_id = uid and r.view_code = find_view_code.code;
end
$$;

-- Revokes one share of the caller. Returns the number of live requests it
-- ended; a second call returns 0.
create function public.revoke_share(share uuid)
returns integer
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
begin
  if not exists (select 1 from public.shares s where s.id = revoke_share.share and s.owner_id = uid) then
    raise exception 'not_owner' using errcode = 'P0001';
  end if;
  return public.share_revoke_row(revoke_share.share);
end
$$;

-- Revokes every active share of the caller. Needs no share record: erase
-- and a sign-in without a record call it. Returns the number of shares.
create function public.revoke_all_shares()
returns integer
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  n integer := 0;
  s record;
begin
  for s in select x.id from public.shares x where x.owner_id = uid and x.revoked_at is null loop
    perform public.share_revoke_row(s.id);
    n := n + 1;
  end loop;
  return n;
end
$$;

-- The owner's phone has the push. ok, or not_pending.
create function public.report_receipt(request uuid)
returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  r public.view_requests%rowtype;
begin
  select v.* into r from public.view_requests v where v.id = report_receipt.request for update;
  if not found or r.owner_id <> uid then
    raise exception 'not_owner' using errcode = 'P0001';
  end if;
  if r.outcome <> 'pending' then
    return 'not_pending';
  end if;
  update public.view_requests v set delivered_at = coalesce(v.delivered_at, now())
    where v.id = report_receipt.request;
  return 'ok';
end
$$;

-- Allow or deny. Status words: allowed (with the view code), denied, expired
-- (the row is marked missed), revoked, not_pending.
create function public.answer_request(request uuid, answer text)
returns table (
  status            text,
  view_code         text,
  requester_id      uuid,
  requester_handle  text,
  sid               text
)
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  r public.view_requests%rowtype;
  revoked timestamptz;
  code text;
begin
  if answer not in ('allowed', 'denied') then
    raise exception 'bad_answer' using errcode = 'P0001';
  end if;
  select v.* into r from public.view_requests v where v.id = answer_request.request for update;
  if not found or r.owner_id <> uid then
    raise exception 'not_owner' using errcode = 'P0001';
  end if;
  if r.outcome = 'pending' and r.requested_at < now() - interval '5 minutes' then
    update public.view_requests v set outcome = 'missed', answered_at = now()
      where v.id = answer_request.request;
    return query select 'expired'::text, null::text, r.requester_id, r.requester_handle, r.sid;
    return;
  end if;
  if r.outcome <> 'pending' then
    return query select 'not_pending'::text, null::text, r.requester_id, r.requester_handle, r.sid;
    return;
  end if;
  select s.revoked_at into revoked from public.shares s where s.id = r.share_id;
  if revoked is not null then
    return query select 'revoked'::text, null::text, r.requester_id, r.requester_handle, r.sid;
    return;
  end if;
  if answer = 'allowed' then
    loop
      code := public.view_code_new();
      exit when not exists (select 1 from public.view_requests v where v.view_code = code);
    end loop;
  end if;
  update public.view_requests v
    set outcome = answer, answered_at = now(), view_code = code
    where v.id = answer_request.request;
  return query select answer, code, r.requester_id, r.requester_handle, r.sid;
end
$$;

-- The requester leaves the waiting screen. cancelled, or not_pending.
create function public.cancel_request(request uuid)
returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  r public.view_requests%rowtype;
begin
  select v.* into r from public.view_requests v where v.id = cancel_request.request for update;
  if not found or r.requester_id <> uid then
    raise exception 'not_requester' using errcode = 'P0001';
  end if;
  if r.outcome <> 'pending' then
    return 'not_pending';
  end if;
  update public.view_requests v set outcome = 'cancelled', answered_at = now()
    where v.id = cancel_request.request;
  return 'cancelled';
end
$$;

-- The owner's phone sent every byte. Accepted for any row that was allowed
-- once (it has a view code), whatever its outcome is now, since the
-- requester's reports may have moved it on. Sets sent_at only. ok, or
-- not_allowed.
create function public.report_sent(request uuid)
returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  r public.view_requests%rowtype;
begin
  select v.* into r from public.view_requests v where v.id = report_sent.request for update;
  if not found or r.owner_id <> uid then
    raise exception 'not_owner' using errcode = 'P0001';
  end if;
  if r.view_code is null then
    return 'not_allowed';
  end if;
  update public.view_requests v set sent_at = coalesce(v.sent_at, now())
    where v.id = report_sent.request;
  return 'ok';
end
$$;

-- The photo is on the recipient's screen. Either side reports it: the
-- recipient when the viewer shows it, the owner when the opened message
-- arrives on the channel. viewed (a second report changes nothing); or
-- revoked, expired (the row is marked failed), not_allowed.
create function public.report_opened(request uuid)
returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  r public.view_requests%rowtype;
  revoked timestamptz;
begin
  select v.* into r from public.view_requests v where v.id = report_opened.request for update;
  if not found or uid not in (r.owner_id, r.requester_id) then
    raise exception 'not_member' using errcode = 'P0001';
  end if;
  if r.outcome = 'viewed' then
    return 'viewed';
  end if;
  select s.revoked_at into revoked from public.shares s where s.id = r.share_id;
  if revoked is not null then
    return 'revoked';
  end if;
  if r.outcome = 'allowed' and r.answered_at < now() - interval '10 minutes' then
    update public.view_requests v set outcome = 'failed', closed_at = now()
      where v.id = report_opened.request;
    return 'expired';
  end if;
  if r.outcome <> 'allowed' then
    return 'not_allowed';
  end if;
  update public.view_requests v set outcome = 'viewed', opened_at = now()
    where v.id = report_opened.request;
  return 'viewed';
end
$$;

-- The view ended (viewed) or the delivery failed (failed). Either side may
-- report. On a viewed row the owner's first report sets closed_at even when
-- the requester set it before; the requester's report sets it only when it
-- is still empty. Returns closed, failed, or not_open; a repeat gives the
-- same word.
create function public.report_closed(request uuid, word text)
returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  r public.view_requests%rowtype;
begin
  if word not in ('viewed', 'failed') then
    raise exception 'bad_answer' using errcode = 'P0001';
  end if;
  select v.* into r from public.view_requests v where v.id = report_closed.request for update;
  if not found or uid not in (r.owner_id, r.requester_id) then
    raise exception 'not_member' using errcode = 'P0001';
  end if;
  if r.outcome = 'viewed' then
    if uid = r.owner_id and not r.closed_by_owner then
      update public.view_requests v set closed_at = now(), closed_by_owner = true
        where v.id = report_closed.request;
    elsif uid <> r.owner_id then
      update public.view_requests v set closed_at = coalesce(v.closed_at, now())
        where v.id = report_closed.request;
    end if;
    return 'closed';
  end if;
  if r.outcome = 'allowed' then
    update public.view_requests v set outcome = 'failed', closed_at = now()
      where v.id = report_closed.request;
    return 'failed';
  end if;
  if r.outcome = 'failed' then
    return 'failed';
  end if;
  return 'not_open';
end
$$;

revoke execute on function public.create_share(text) from public, anon;
revoke execute on function public.answer_contact(uuid, text) from public, anon;
revoke execute on function public.my_contacts() from public, anon;
revoke execute on function public.my_shares() from public, anon;
revoke execute on function public.shared_with_me() from public, anon;
revoke execute on function public.my_requests(uuid) from public, anon;
revoke execute on function public.my_pending_requests() from public, anon;
revoke execute on function public.request_state(uuid) from public, anon;
revoke execute on function public.find_view_code(text) from public, anon;
revoke execute on function public.revoke_share(uuid) from public, anon;
revoke execute on function public.revoke_all_shares() from public, anon;
revoke execute on function public.report_receipt(uuid) from public, anon;
revoke execute on function public.answer_request(uuid, text) from public, anon;
revoke execute on function public.cancel_request(uuid) from public, anon;
revoke execute on function public.report_sent(uuid) from public, anon;
revoke execute on function public.report_opened(uuid) from public, anon;
revoke execute on function public.report_closed(uuid, text) from public, anon;
grant execute on function public.create_share(text) to authenticated;
grant execute on function public.answer_contact(uuid, text) to authenticated;
grant execute on function public.my_contacts() to authenticated;
grant execute on function public.my_shares() to authenticated;
grant execute on function public.shared_with_me() to authenticated;
grant execute on function public.my_requests(uuid) to authenticated;
grant execute on function public.my_pending_requests() to authenticated;
grant execute on function public.request_state(uuid) to authenticated;
grant execute on function public.find_view_code(text) to authenticated;
grant execute on function public.revoke_share(uuid) to authenticated;
grant execute on function public.revoke_all_shares() to authenticated;
grant execute on function public.report_receipt(uuid) to authenticated;
grant execute on function public.answer_request(uuid, text) to authenticated;
grant execute on function public.cancel_request(uuid) to authenticated;
grant execute on function public.report_sent(uuid) to authenticated;
grant execute on function public.report_opened(uuid) to authenticated;
grant execute on function public.report_closed(uuid, text) to authenticated;

-- ---------------------------------------------------------------------------
-- Functions for the request-view Edge Function (service_role)
-- ---------------------------------------------------------------------------

-- Records a request to view. Locks the share row so two calls at once run
-- one after the other. Status words: ok, no_share, not_recipient, too_soon
-- (the latest row of the share is younger than 60 s and its repeat_count
-- grew), revoked (a refused_revoked row was written), not_accepted. A new
-- request ends an older pending one of the same share. token is the owner's
-- FCM token, null without a device row.
create function public.request_claim(share uuid, caller uuid, ts bigint, sig text, sid text)
returns table (status text, request uuid, owner uuid, token text)
language plpgsql
security definer
set search_path = ''
as $$
declare
  s public.shares%rowtype;
  last public.view_requests%rowtype;
  handle text;
  new_id uuid;
begin
  select x.* into s from public.shares x where x.id = request_claim.share for update;
  if not found then
    return query select 'no_share'::text, null::uuid, null::uuid, null::text;
    return;
  end if;
  if s.recipient_id <> caller then
    return query select 'not_recipient'::text, null::uuid, s.owner_id, null::text;
    return;
  end if;
  select r.* into last from public.view_requests r
    where r.share_id = request_claim.share order by r.requested_at desc limit 1;
  if found and last.requested_at > now() - interval '60 seconds' then
    update public.view_requests r set repeat_count = r.repeat_count + 1 where r.id = last.id;
    return query select 'too_soon'::text, last.id, s.owner_id, null::text;
    return;
  end if;
  select coalesce(p.handle, s.recipient_handle) into handle
    from public.profiles p where p.user_id = caller;
  if handle is null then
    handle := s.recipient_handle;
  end if;
  if s.revoked_at is not null then
    insert into public.view_requests (share_id, owner_id, requester_id, requester_handle, outcome,
                                      answered_at, sid, request_ts, request_sig)
      values (request_claim.share, s.owner_id, caller, handle, 'refused_revoked',
              now(), request_claim.sid, request_claim.ts, request_claim.sig)
      returning id into new_id;
    return query select 'revoked'::text, new_id, s.owner_id, null::text;
    return;
  end if;
  if not public.contact_open(s.owner_id, caller) then
    return query select 'not_accepted'::text, null::uuid, s.owner_id, null::text;
    return;
  end if;
  update public.view_requests r set outcome = 'cancelled', answered_at = now()
    where r.share_id = request_claim.share and r.outcome = 'pending';
  insert into public.view_requests (share_id, owner_id, requester_id, requester_handle,
                                    sid, request_ts, request_sig)
    values (request_claim.share, s.owner_id, caller, handle,
            request_claim.sid, request_claim.ts, request_claim.sig)
    returning id into new_id;
  return query select 'ok'::text, new_id, s.owner_id,
                      (select d.fcm_token from public.devices d where d.user_id = s.owner_id);
end
$$;

-- The second push for a request the owner has not acknowledged. Returns the
-- share and sid too, so the push repeats the first one. ok, not_requester,
-- not_pending, delivered, already.
create function public.repush_claim(request uuid, caller uuid)
returns table (status text, owner uuid, share uuid, sid text, token text)
language plpgsql
security definer
set search_path = ''
as $$
declare
  r public.view_requests%rowtype;
begin
  select v.* into r from public.view_requests v where v.id = repush_claim.request for update;
  if not found or r.requester_id <> caller then
    return query select 'not_requester'::text, null::uuid, null::uuid, null::text, null::text;
    return;
  end if;
  if r.outcome <> 'pending' or r.requested_at < now() - interval '5 minutes' then
    return query select 'not_pending'::text, r.owner_id, r.share_id, r.sid, null::text;
    return;
  end if;
  if r.delivered_at is not null then
    return query select 'delivered'::text, r.owner_id, r.share_id, r.sid, null::text;
    return;
  end if;
  if r.push_count >= 2 then
    return query select 'already'::text, r.owner_id, r.share_id, r.sid, null::text;
    return;
  end if;
  update public.view_requests v set push_count = 2 where v.id = repush_claim.request;
  return query select 'ok'::text, r.owner_id, r.share_id, r.sid,
                      (select d.fcm_token from public.devices d where d.user_id = r.owner_id);
end
$$;

-- A new delivery attempt on the same approval, within 2 minutes of Allow and
-- at most three times. The sid of the new attempt replaces the old one. ok,
-- not_requester, revoked, not_allowed, expired, attempts.
create function public.retry_claim(request uuid, caller uuid, sid text)
returns table (status text, owner uuid, token text)
language plpgsql
security definer
set search_path = ''
as $$
declare
  r public.view_requests%rowtype;
  revoked timestamptz;
begin
  select v.* into r from public.view_requests v where v.id = retry_claim.request for update;
  if not found or r.requester_id <> caller then
    return query select 'not_requester'::text, null::uuid, null::text;
    return;
  end if;
  select s.revoked_at into revoked from public.shares s where s.id = r.share_id;
  if revoked is not null then
    return query select 'revoked'::text, r.owner_id, null::text;
    return;
  end if;
  if r.outcome not in ('allowed', 'failed') or r.opened_at is not null then
    return query select 'not_allowed'::text, r.owner_id, null::text;
    return;
  end if;
  if r.answered_at < now() - interval '2 minutes' then
    return query select 'expired'::text, r.owner_id, null::text;
    return;
  end if;
  if r.attempts >= 3 then
    return query select 'attempts'::text, r.owner_id, null::text;
    return;
  end if;
  update public.view_requests v
    set outcome = 'allowed', attempts = v.attempts + 1, sid = retry_claim.sid, closed_at = null
    where v.id = retry_claim.request;
  return query select 'ok'::text, r.owner_id,
                      (select d.fcm_token from public.devices d where d.user_id = r.owner_id);
end
$$;

-- cancel_request for the function, with the owner's token so the owner's
-- notification can be removed. cancelled, not_pending, not_requester.
create function public.cancel_claim(request uuid, caller uuid)
returns table (status text, owner uuid, token text)
language plpgsql
security definer
set search_path = ''
as $$
declare
  r public.view_requests%rowtype;
begin
  select v.* into r from public.view_requests v where v.id = cancel_claim.request for update;
  if not found or r.requester_id <> caller then
    return query select 'not_requester'::text, null::uuid, null::text;
    return;
  end if;
  if r.outcome <> 'pending' then
    return query select 'not_pending'::text, r.owner_id, null::text;
    return;
  end if;
  update public.view_requests v set outcome = 'cancelled', answered_at = now()
    where v.id = cancel_claim.request;
  return query select 'cancelled'::text, r.owner_id,
                      (select d.fcm_token from public.devices d where d.user_id = r.owner_id);
end
$$;

-- The one push for a new share, within 5 minutes of its creation. While the
-- contact request is pending, one push for the whole request, counting
-- revoked shares (contacts.pending_push_at). ok, not_owner, revoked,
-- not_accepted (a block either way), already, expired.
create function public.shared_claim(share uuid, caller uuid)
returns table (status text, recipient uuid, token text)
language plpgsql
security definer
set search_path = ''
as $$
declare
  s public.shares%rowtype;
  c public.contacts%rowtype;
begin
  select x.* into s from public.shares x where x.id = shared_claim.share;
  if not found or s.owner_id <> caller then
    return query select 'not_owner'::text, null::uuid, null::text;
    return;
  end if;
  -- Lock order contact then share, the same as a block takes them.
  select k.* into c from public.contacts k
    where k.user_a = least(s.owner_id, s.recipient_id) and k.user_b = greatest(s.owner_id, s.recipient_id)
    for update;
  if not found or c.blocked_a or c.blocked_b or c.state not in ('pending', 'accepted') then
    return query select 'not_accepted'::text, s.recipient_id, null::text;
    return;
  end if;
  select x.* into s from public.shares x where x.id = shared_claim.share for update;
  if s.revoked_at is not null then
    return query select 'revoked'::text, s.recipient_id, null::text;
    return;
  end if;
  if s.shared_push_at is not null then
    return query select 'already'::text, s.recipient_id, null::text;
    return;
  end if;
  if s.created_at < now() - interval '5 minutes' then
    return query select 'expired'::text, s.recipient_id, null::text;
    return;
  end if;
  if c.state = 'pending' then
    if c.pending_push_at is not null then
      return query select 'already'::text, s.recipient_id, null::text;
      return;
    end if;
    update public.contacts k set pending_push_at = now()
      where k.user_a = c.user_a and k.user_b = c.user_b;
  end if;
  update public.shares x set shared_push_at = now() where x.id = shared_claim.share;
  return query select 'ok'::text, s.recipient_id,
                      (select d.fcm_token from public.devices d where d.user_id = s.recipient_id);
end
$$;

revoke execute on function public.request_claim(uuid, uuid, bigint, text, text) from public, anon, authenticated;
revoke execute on function public.repush_claim(uuid, uuid) from public, anon, authenticated;
revoke execute on function public.retry_claim(uuid, uuid, text) from public, anon, authenticated;
revoke execute on function public.cancel_claim(uuid, uuid) from public, anon, authenticated;
revoke execute on function public.shared_claim(uuid, uuid) from public, anon, authenticated;
grant execute on function public.request_claim(uuid, uuid, bigint, text, text) to service_role;
grant execute on function public.repush_claim(uuid, uuid) to service_role;
grant execute on function public.retry_claim(uuid, uuid, text) to service_role;
grant execute on function public.cancel_claim(uuid, uuid) to service_role;
grant execute on function public.shared_claim(uuid, uuid) to service_role;

-- ---------------------------------------------------------------------------
-- Realtime: view:<request id> topics
-- ---------------------------------------------------------------------------

-- True when the caller is the owner or the requester of the request named in
-- the topic and the request is live. The pattern is checked and the function
-- returns before any cast, so a malformed topic gives false, not an error.
-- The policies below call it because clients have no select on
-- view_requests.
create function public.view_topic_allowed(topic text)
returns boolean
language plpgsql
security definer
stable
set search_path = ''
as $$
declare
  uid uuid := auth.uid();
  req_id uuid;
  ok boolean;
begin
  if uid is null or topic is null
     or topic !~ '^view:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' then
    return false;
  end if;
  req_id := substr(topic, 6)::uuid;
  select uid in (r.owner_id, r.requester_id) and r.outcome in ('pending', 'allowed', 'viewed')
    into ok
    from public.view_requests r where r.id = req_id;
  return coalesce(ok, false);
end
$$;

revoke execute on function public.view_topic_allowed(text) from public, anon;
grant execute on function public.view_topic_allowed(text) to authenticated;

create policy view_receive on realtime.messages
  for select to authenticated
  using (
    realtime.messages.extension = 'broadcast'
    and public.view_topic_allowed(realtime.topic())
  );

create policy view_send on realtime.messages
  for insert to authenticated
  with check (
    realtime.messages.extension = 'broadcast'
    and public.view_topic_allowed(realtime.topic())
  );
