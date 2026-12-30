-- Stage 5A: the profiles table, row-level security, and the two lookups by
-- handle. docs/PHASE5A_DESIGN.md Section 6. Paste into the Supabase SQL
-- editor and run once. Everything is in the public schema; nothing here
-- touches auth.users beyond the foreign key.

create table public.profiles (
  user_id              uuid primary key references auth.users (id) on delete cascade,
  handle               text not null unique,
  display_name         text not null default '',
  identity_public_key  text,
  key_updated_at       timestamptz,
  plan                 text not null default 'free',
  created_at           timestamptz not null default now(),
  constraint profiles_handle_format check (handle ~ '^[a-z0-9_]{3,20}$'),
  constraint profiles_handle_reserved check (handle not in ('admin', 'support', 'privatevault', 'official', 'help')),
  constraint profiles_display_name_len check (char_length(display_name) <= 40),
  constraint profiles_key_len check (identity_public_key is null or octet_length(decode(identity_public_key, 'base64')) = 32),
  constraint profiles_plan check (plan in ('free', 'premium'))
);

comment on column public.profiles.plan is 'free or premium; written by the server only';
comment on column public.profiles.identity_public_key is 'Ed25519 public key, 32 bytes, base64';

-- key_updated_at follows the key: set on an insert that carries a key and on
-- every change of the key, whatever the client sent.
create function public.profiles_key_touch()
returns trigger
language plpgsql
security invoker
set search_path = ''
as $$
begin
  if tg_op = 'INSERT' then
    if new.identity_public_key is not null then
      new.key_updated_at := now();
    else
      new.key_updated_at := null;
    end if;
  elsif new.identity_public_key is distinct from old.identity_public_key then
    new.key_updated_at := now();
  else
    new.key_updated_at := old.key_updated_at;
  end if;
  return new;
end
$$;

create trigger profiles_key_touch
  before insert or update on public.profiles
  for each row execute function public.profiles_key_touch();

-- Row-level security: a signed-in user sees and writes their own row only.
-- Other users are reached through the two functions below.
alter table public.profiles enable row level security;

create policy profiles_select_own on public.profiles
  for select to authenticated
  using (user_id = auth.uid());

create policy profiles_insert_own on public.profiles
  for insert to authenticated
  with check (user_id = auth.uid());

create policy profiles_update_own on public.profiles
  for update to authenticated
  using (user_id = auth.uid())
  with check (user_id = auth.uid());

-- No delete policy: a row goes with its auth user (on delete cascade).

-- Column grants. plan and key_updated_at are never writable by a client;
-- the handle is set once at insert and not updatable in Stage 5A.
revoke all on table public.profiles from anon, authenticated;
grant select (user_id, handle, display_name, identity_public_key, key_updated_at, plan, created_at)
  on public.profiles to authenticated;
grant insert (user_id, handle, display_name, identity_public_key)
  on public.profiles to authenticated;
grant update (display_name, identity_public_key)
  on public.profiles to authenticated;

-- What one user may see of another.
create type public.profile_public as (
  user_id              uuid,
  handle               text,
  display_name         text,
  identity_public_key  text,
  key_updated_at       timestamptz
);

-- Exact match on the handle. Returns zero or one row. The caller must be
-- signed in; anon has no execute right. Runs as the owner so it can read
-- rows the caller's own policies hide, and returns only the columns above.
create function public.find_profile(handle text)
returns setof public.profile_public
language sql
security definer
stable
set search_path = ''
as $$
  select p.user_id, p.handle, p.display_name, p.identity_public_key, p.key_updated_at
  from public.profiles p
  where p.handle = find_profile.handle
$$;

-- True when the handle is well formed, not reserved, and not taken.
create function public.handle_available(handle text)
returns boolean
language sql
security definer
stable
set search_path = ''
as $$
  select handle_available.handle ~ '^[a-z0-9_]{3,20}$'
     and handle_available.handle not in ('admin', 'support', 'privatevault', 'official', 'help')
     and not exists (select 1 from public.profiles p where p.handle = handle_available.handle)
$$;

revoke execute on function public.find_profile(text) from public, anon;
revoke execute on function public.handle_available(text) from public, anon;
grant execute on function public.find_profile(text) to authenticated;
grant execute on function public.handle_available(text) to authenticated;
