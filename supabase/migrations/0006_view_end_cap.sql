-- Stage 5C1: a late close report cannot make a viewing longer than the
-- 5 minute view limit. An owner's phone that was offline may report the end
-- minutes or hours later; the recorded end is then opened_at plus 5 minutes.
-- Replaces report_closed of 0004 and ends rows recorded longer than that.

create or replace function public.report_closed(request uuid, word text)
returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
  uid uuid := public.sharing_caller();
  r public.view_requests%rowtype;
  ended timestamptz;
begin
  if word is null or word not in ('viewed', 'failed') then
    raise exception 'bad_answer' using errcode = 'P0001';
  end if;
  select v.* into r from public.view_requests v where v.id = report_closed.request for update;
  if not found or uid not in (r.owner_id, r.requester_id) then
    raise exception 'not_member' using errcode = 'P0001';
  end if;
  if r.outcome = 'viewed' then
    ended := least(now(), r.opened_at + interval '5 minutes');
    if uid = r.owner_id and not r.closed_by_owner then
      update public.view_requests v set closed_at = ended, closed_by_owner = true
        where v.id = report_closed.request;
    elsif uid <> r.owner_id then
      update public.view_requests v set closed_at = coalesce(v.closed_at, ended)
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

update public.view_requests r
  set closed_at = r.opened_at + interval '5 minutes'
  where r.outcome = 'viewed' and r.closed_at > r.opened_at + interval '5 minutes';
