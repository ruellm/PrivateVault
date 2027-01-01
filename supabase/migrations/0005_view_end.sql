-- Stage 5C1 Milestone E: a viewing that neither side closed.
--
-- A viewed row with no closed_at reads as "viewing now". When both apps stop
-- reporting (owner process killed during the view, recipient report lost)
-- nothing ends it. Third rule applied on read beside missed and failed
-- (D-083): a viewed row whose opened_at is older than the 5 minute view
-- limit and that has no closed_at ends at opened_at plus 5 minutes, which is
-- the longest the view could have lasted. Such a row reads as a 5:00 view.

create or replace function public.requests_settle(uid uuid)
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
  update public.view_requests r
    set closed_at = r.opened_at + interval '5 minutes'
    where r.outcome = 'viewed' and r.closed_at is null and r.opened_at < now() - interval '5 minutes'
      and (r.owner_id = requests_settle.uid or r.requester_id = requests_settle.uid);
$$;

create or replace function public.request_settle_one(request uuid)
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
  update public.view_requests r
    set closed_at = r.opened_at + interval '5 minutes'
    where r.id = request_settle_one.request
      and r.outcome = 'viewed' and r.closed_at is null and r.opened_at < now() - interval '5 minutes';
$$;
