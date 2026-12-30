-- Stage 5A, Milestone E (D-058 amended). "Allow new users to sign up" is a
-- project-wide switch in Supabase Auth: with it off, a Google ID token for an
-- unknown Google account is refused with signup_disabled. It is turned on, and
-- this Before User Created hook keeps every sign-up but Google out (email and
-- password sign-up with the publishable key included). Existing users, the two
-- email test users among them, are not affected: the hook runs for new users
-- only. Register it in the dashboard: Authentication, Hooks, Before User
-- Created, Postgres function, schema public, function pv_before_user_created.

create or replace function public.pv_before_user_created(event jsonb)
returns jsonb
language plpgsql
set search_path = ''
as $$
declare
  provider text;
begin
  provider := event->'user'->'app_metadata'->>'provider';
  if provider is distinct from 'google' then
    return jsonb_build_object(
      'error', jsonb_build_object(
        'message', 'Sign up with Google only.',
        'http_code', 403
      )
    );
  end if;
  return '{}'::jsonb;
end;
$$;

grant usage on schema public to supabase_auth_admin;
grant execute on function public.pv_before_user_created(jsonb) to supabase_auth_admin;
revoke execute on function public.pv_before_user_created(jsonb) from authenticated, anon, public;
