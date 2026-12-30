-- Stage 5B: devices, the wake rate limit, the lookup by id, and the Realtime
-- policies for the pair channels. docs/PHASE5B_DESIGN.md Sections 5.3 and 8.
-- Paste into the Supabase SQL editor and run once. Everything is in the
-- public schema except the two policies on realtime.messages; the table
-- itself is not altered.

-- One FCM registration token per user. Clients never insert or update here:
-- register_device below does, as the signed-in user. The token column has no
-- client grant; only wake_claim reads it, for the wake function.
create table public.devices (
  user_id     uuid primary key references auth.users (id) on delete cascade,
  fcm_token   text not null,
  updated_at  timestamptz not null default now(),
  constraint devices_token_len check (length(fcm_token) between 20 and 4096)
);

comment on column public.devices.fcm_token is 'FCM registration token; read by wake_claim only';

alter table public.devices enable row level security;

create policy devices_select_own on public.devices
  for select to authenticated
  using (user_id = auth.uid());

create policy devices_delete_own on public.devices
  for delete to authenticated
  using (user_id = auth.uid());

-- No insert or update policy on purpose.
revoke all on table public.devices from anon, authenticated;
grant select (user_id, updated_at) on public.devices to authenticated;
grant delete on public.devices to authenticated;

-- Stores the caller's token. A token that another user's row still holds
-- (the device changed accounts) is taken away from that row first.
create function public.register_device(token text)
returns void
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := auth.uid();
begin
  if uid is null then
    raise exception 'not signed in' using errcode = '42501';
  end if;
  if token is null or length(token) < 20 or length(token) > 4096 then
    raise exception 'bad token' using errcode = '22023';
  end if;
  delete from public.devices d
    where d.fcm_token = register_device.token and d.user_id <> uid;
  insert into public.devices (user_id, fcm_token, updated_at)
    values (uid, register_device.token, now())
    on conflict (user_id) do update
      set fcm_token = excluded.fcm_token, updated_at = now();
end
$$;

revoke execute on function public.register_device(text) from public, anon;
grant execute on function public.register_device(text) to authenticated;

-- The wake rate limit: one wake per caller and target every 10 seconds.
create table public.wakes (
  caller_id  uuid not null,
  target_id  uuid not null,
  sent_at    timestamptz not null default now(),
  primary key (caller_id, target_id)
);

alter table public.wakes enable row level security;
revoke all on table public.wakes from anon, authenticated;

-- Called by the wake function with the secret key, never by a client. Records
-- the wake first, so a send that fails afterwards still counts, and returns
-- the target's token in the same call. allowed = false: within 10 seconds of
-- the last wake for this pair. token null: the target has no device.
create function public.wake_claim(caller uuid, target uuid)
returns table (allowed boolean, token text)
language plpgsql
security definer
set search_path = ''
as $$
begin
  insert into public.wakes (caller_id, target_id, sent_at)
    values (caller, target, now())
    on conflict (caller_id, target_id) do update
      set sent_at = now()
      where public.wakes.sent_at < now() - interval '10 seconds';
  if not found then
    return query select false, null::text;
    return;
  end if;
  return query select true, (select d.fcm_token from public.devices d where d.user_id = target);
end
$$;

-- Removes a device row whose token FCM reported as unregistered. Same caller
-- as wake_claim. The token is matched so a row re-registered in the meantime
-- with a new token stays.
create function public.device_drop(target uuid, token text)
returns integer
language plpgsql
security definer
set search_path = ''
as $$
declare
  n integer;
begin
  delete from public.devices d
    where d.user_id = target and d.fcm_token = device_drop.token;
  get diagnostics n = row_count;
  return n;
end
$$;

revoke execute on function public.wake_claim(uuid, uuid) from public, anon, authenticated;
revoke execute on function public.device_drop(uuid, text) from public, anon, authenticated;
grant execute on function public.wake_claim(uuid, uuid) to service_role;
grant execute on function public.device_drop(uuid, text) to service_role;

-- The owner learns the viewer's id from the wake message and needs the
-- viewer's public key to verify the signaling. Same columns as find_profile.
create function public.profile_by_id(user_id uuid)
returns setof public.profile_public
language sql
security definer
stable
set search_path = ''
as $$
  select p.user_id, p.handle, p.display_name, p.identity_public_key, p.key_updated_at
  from public.profiles p
  where p.user_id = profile_by_id.user_id
$$;

revoke execute on function public.profile_by_id(uuid) from public, anon;
grant execute on function public.profile_by_id(uuid) to authenticated;

-- Realtime: a private channel pair:<smaller id>:<larger id> may be joined,
-- read and written by those two users only, and only for broadcast.
-- realtime.topic() gives the topic without the realtime: prefix.
create policy pair_receive on realtime.messages
  for select to authenticated
  using (
    realtime.messages.extension = 'broadcast'
    and split_part(realtime.topic(), ':', 1) = 'pair'
    and (select auth.uid()::text) in (split_part(realtime.topic(), ':', 2), split_part(realtime.topic(), ':', 3))
  );

create policy pair_send on realtime.messages
  for insert to authenticated
  with check (
    realtime.messages.extension = 'broadcast'
    and split_part(realtime.topic(), ':', 1) = 'pair'
    and (select auth.uid()::text) in (split_part(realtime.topic(), ':', 2), split_part(realtime.topic(), ':', 3))
  );
