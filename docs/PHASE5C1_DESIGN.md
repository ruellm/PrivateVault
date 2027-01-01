# Phase 5C1 design: photo sharing with approval

Status: draft for the Milestone B checkpoint (2026-12-31). Decisions D-074 to D-089 are
proposed here and recorded in `docs/DECISIONS.md` once approved. Nothing below is applied
to the server or the product code until the developer approves; Milestone A measurements
are marked "measured" and recorded in `docs/PHASE5C1_PROGRESS.md`. Nothing here changes
the version 1 object format, the item header, envelope providers 1 to 3, index v1, or the
identity record of 5A; the signaling envelope of 5B is extended, not changed.

What 5C1 builds (brief Sections 1 and 4): one user shares a photo with one other user by
handle; every view is approved by the owner on the owner's phone; the owner's phone makes
a watermarked copy in memory and sends it over the 5B data channel to the recipient's
phone, which shows it in a secure viewer and keeps it in memory only; every request and
its outcome is recorded on the server; the owner sees the record and can revoke at any
time; the first share from a stranger arrives as a contact request; blocking stops shares
and pushes.

## 1. Summary

The server (Supabase) gets four objects in migration `0004_sharing.sql`: `contacts`,
`shares`, `view_requests`, and a set of `security definer` functions through which
clients make every change; no table has an insert, update or delete grant for clients,
and the two sides read exactly what Section 5.4 lists. The `wake` function of 5B is
replaced by one Edge Function, `request-view`, which records a view request as the
recipient, checks the share, the contact and the one-minute limit, and sends the owner's
phone a high-priority data push; the same function sends the second push, the new-share
push and the cancel push, by an `action` field. The Realtime policies narrow from "any
pair" to "the two members of one request", on a topic named by the request id.

On the owner's phone a push becomes a request in an in-process inbox. Unlocked and in the
foreground, the approval screen opens at once; otherwise a neutral notification leads
through the PIN to the same screen. The screen shows the requester's handle, the photo,
the time and the count of earlier requests, with Allow, Deny and Revoke share. The app
shows a request only after verifying the recipient's signature over it with the key
recorded at first contact. Allow is sent to the server, which returns a six-character
view code; the app then decodes the photo from the vault, applies the orientation, scales
it to at most 2560 px, draws the recipient handle, the date and the view code diagonally
across it, encodes a JPEG without metadata, and generates a session key pair in memory
certified by the identity key for this request id for 10 minutes. The foreground service
of 5B serves the copy over the data channel, signing the signaling with the session key,
so a lock after Allow does not end the view (P5C-8) and the lock race of 5B
(`docs/PHASE5B_DESIGN.md` Section 14) cannot happen. The recipient verifies the hash,
decodes into memory, shows the photo full screen under `FLAG_SECURE` with overlays
hidden, and closes after 5 minutes, on the owner's stop or revoke, when the channel is
lost for 15 s, or when the user leaves. The data channel carries the bytes and three
control messages, `opened`, `closed`, `stop`.

The link from share id to vault object id, and the public key of every contact, live in
a new encrypted record `shares.pvo` beside `identity.pvo`, written by the core under the
vault key (D-078). The server knows a random share id, the two users, the kind, times,
and the request record; never a photo, a thumbnail, a file name or an object id.

## 2. Milestone A results

### 2.1 Gates (measured 2026-12-31, `docs/PHASE5C1_PROGRESS.md`)

- `git status`: clean apart from the brief.
- T1: 21 of 21 Debug and Release, 0 warnings.
- T2 baseline on the unchanged tree: 119 tests, 1 failure, 1 skipped, 772 s. The failure
  is `VideoCaptureTest.recordPlayStopsAndOrphans` with `CAMERA_ERROR`: the goldfish camera
  refused to open while the previous session was still closing (the Stage 3F case; read
  from the emulator log, `docs/PHASE5C1_PROGRESS.md` item 3). The class was rerun once
  after the cause was read (progress item 7).

### 2.2 Watermarked copy on the Xiaomi (measured, `build/p5c1/A-copy-phone.txt`)

Largest photo in the vault: object `cf82644b` (first 8 hex), 4 509 546 bytes,
2448x3264, header rotation 0, 11 EXIF tags. Debug build, vault open, one run of
`share_copy_trial` on the Xiaomi (MIUI 14):

| Step | Time | Note |
|---|---|---|
| decrypt to memory | 195 ms | 4 508 245 bytes |
| decode with target size | 148 ms | 1920x2560 software bitmap, no turn needed |
| watermark | 20 ms | 318 of 4096 sampled pixels changed |
| encode JPEG quality 85 | 79 ms | 1 049 254 bytes |
| total | 455 ms | |

Memory: native heap 22.7 MB before, 44.2 MB at the peak (+21.4 MB: the 1920x2560
bitmap is 19.7 MB, the rest is the encoder), 23.1 MB after the bitmap was recycled;
PSS 171 MB before, 176 MB at the peak (+4.8 MB); Java heap under 8 MB throughout.
The copy has the segments FFE0 (JFIF), FFE2 (ICC profile), FFDB, FFC0, FFC4, FFDA and
no APP1, so no EXIF block; `ExifInterface` counts 3 attributes derived from the frame
header against 11 in the source. The ICC segment is written by `Bitmap.compress` and
names the color space only.

Conclusion: one full decode at the 2560 limit costs under half a second and about 21 MB
of native heap on this phone, well inside what the owner can afford while the data
channel is up. D-080 (longest side 2560, quality 85, no metadata) stands.

### 2.3 Push to the locked phone (measured, `build/p5c1/A-notify-phone.txt`)

Phone locked, screen off (`mWakefulness=Dozing`), log running. The wake was sent
from the PC with `wake.py` (test user A, `find_profile` of the owner handle, one `wake`
call, sid `9c0c087a`). Timeline from the phone log (`A-notify-phone.raw` timestamps):

| Time | Event |
|---|---|
| 19:35:17.409 | push received (`wake: priority 1 ... age -85 ms`), before the HTTP response reached the PC at 19:35:17.6 |
| 19:35:17.438 | trial hook: `request notification posted` (channel `requests`, high importance, public visibility, tap opens `LockActivity`) |
| 19:35:21 | the 5B serve ran as before and answered `owner_locked` at 3.9 s |
| 19:36:46.959 | `lock: unlocked in 12650 ms` after the PIN on the PrivateVault lock screen |
| 19:36:47.052 | vault screen: `approval_trial: screen reached for sid=9c0c087a 89631 ms after the notification` |

The developer woke the phone, tapped the notification, unlocked the phone and entered
the PIN; nothing different was reported. The 89.6 s between the notification and the
screen are the time to read the instructions and act plus the 12.6 s unlock; no step
in the route is slow. MIUI delivered the data push while dozing and showed the
notification; the tap reached `LockActivity` with no intent extras, and the marker file
let the vault screen pick the request up after the PIN. Conclusion: the inbox route of
Section 8.1 (notification to lock screen to PIN to inbox, no extras on the exported
activity) works on this phone.

## 3. Decisions in this document

| ID | Choice | Section |
|---|---|---|
| D-074 | Schema: `contacts`, `shares`, `view_requests`; every client read and write goes through a `security definer` function; no client grant of any kind on the three tables | 5 |
| D-075 | `request-view` Edge Function replaces `wake`; actions `request`, `repush`, `retry`, `cancel`, `shared`; the database is reached through service-role claim functions only | 6 |
| D-076 | Realtime topic `view:<request id>`; the two policies call `view_topic_allowed(topic)`, a `security definer` plpgsql helper that tests the topic pattern and returns false before any cast, then admits the owner and the requester of a request that is `pending`, `allowed` or `viewed` | 7.1 |
| D-077 | Request signature `pv-req-1` over share id, requester id, sid and ts by the recipient's identity key, stored on the row, verified by the owner's app against the recorded key before the request is shown; a signature seen before is refused | 6.2, 8.2 |
| D-078 | Encrypted share record `shares.pvo` beside `identity.pvo`, written by the core (`pv_vault_record_*`), removed by erase; holds share to object links, contact keys, pending revokes | 9 |
| D-079 | Session key pair in memory, certified by the identity key for one request id, 10 minutes (`pv-cert-2`), issued when the approval screen opens; the debug on-disk serving key of D-068 is removed | 8.4 |
| D-080 | The copy: decode, orientation, at most 2560 px, diagonal watermark (handle and view code, no date), JPEG quality 85 without metadata, in memory only; the scaled bitmap is made when the approval screen opens, the watermark and the encoding after Allow | 8.3 |
| D-081 | The view code is generated by the server at Allow (6 characters, 31-letter alphabet, unique), returned to the owner, drawn into the copy, stored on the row | 5.3, 8.3 |
| D-082 | Data channel framing: binary frames are the copy, text frames are the control messages `opened`, `closed`, `stop`; no second signature inside the DTLS channel | 7.3 |
| D-083 | State changes by time are applied on read, limited to the rows of the caller or to the one request read: a `pending` row older than 5 minutes becomes `missed`, an `allowed` row not opened 10 minutes after Allow becomes `failed`; no scheduler, no function that moves `requested_at` | 5.6 |
| D-084 | Retry window: a failed delivery reuses the approval for 2 minutes after Allow; the owner's copy and session key live until `opened` arrives or 10 minutes pass; a retry refuses a revoked share | 8.5 |
| D-085 | Blocked, declined and unknown look the same to the sharer (`not_available`); the blocked person's contact row reads `declined`; a block is a flag per side, kept apart from the request state, and a contact row is never deleted | 5.2 |
| D-086 | A revoke takes effect on the phone first (record), then on the server, retried until it succeeds; it ends `pending` rows and `allowed` rows not yet opened as `cancelled`; a request on a revoked share is recorded `refused_revoked` without a push | 8.6 |
| D-087 | Approval screen route: unlocked and in the foreground, opened by the visible activity; otherwise a notification to the lock screen, which routes to the inbox after the PIN; every unlock also fetches pending requests, with their `sid`, from the server | 8.1 |
| D-088 | Version 0.11.0; no new library; scripted actions for T3 listed in Section 12 | 11 |
| D-089 | T2 needs a third email test user (the outsider) | 13 |
| D-090 | A server function that changes state returns a status word; it raises only when nothing was written before the refusal (a raise rolls the write back) | 5.3 |
| D-091 | `request_claim` locks the share row; a new request cancels an older `pending` request of the same share; the one-minute limit and `repeat_count` apply to `refused_revoked` rows as to the others | 5.5 |
| D-092 | `sent_at` is reported by the owner's phone when every byte has been sent and is accepted for any row that was allowed once; a row with `sent_at` and no `opened_at` reads "sent, opening not confirmed" whatever the recipient reported; the owner's service also reports `opened` when the message arrives on the channel and `closed` when the channel ends, and the owner's `closed_at` wins over the requester's | 5.3, 8.5 |
| D-093 | `revoke_all_shares()` needs no share record; erase calls it (also from the lock screen), and so does a sign-in with a vault that has no share record | 5.3, 8.6 |
| D-094 | A block by the owner revokes every share to the blocked person and stops an open view; a block by the recipient cancels their pending requests; sharing and requesting need both block flags off | 5.2 |
| D-095 | While a contact request is `pending`, one active share and one push for the whole request, revoked shares counted; at most 20 new contact requests per user per day, counted on `requested_at`, which a block cannot reset; a share back while the other side's request is pending accepts it | 5.2, 5.3, 5.5 |
| D-096 | The approval screen prepares the scaled photo and the session key when it opens and wipes both on Deny, cancel, `missed` or a lock before Allow; after Allow the server call, the watermark and the encoding need no vault | 8.2, 8.3 |
| D-097 | After Allow the owner repeats `ready` every 2 s until the offer arrives or 30 s pass; the recipient rejoins when its socket drops while waiting | 8.5, 10 |
| D-098 | No signed `status denied`: the recipient learns a denial, a cancel or a `missed` by polling `request_state` every 5 s; the cancel push has normal priority | 6, 7.2, 10 |
| D-099 | Before the 5B connect code and scripts are removed, the scripts and the 5B debug sources are copied to `D:\pv-phase5b\archive` for the mobile-data tests before launch | 16 |
| D-100 | The recipient viewer is bound to the session whose copy it shows; a `viewed` row with no end 5 minutes after `opened_at` reads as ended at `opened_at` plus 5 minutes (migration `0005_view_end.sql`) | 5.6, 10 |
| D-101 | A close reported after the 5 minute limit is recorded at `opened_at` plus 5 minutes (migration `0006_view_end_cap.sql`); an end at the limit without the owner's report reads "5:00 at most, end not reported" | 3.3, 4.4, 5.6 |
| D-102 | The idle lock does not fire while the recipient's waiting screen or viewer is in front; it starts again when that screen closes; the background and screen-off locks are unchanged | 3.3, 10 |

### 3.1 Checkpoint changes (2026-12-31)

The developer approved CP-1 to CP-9 with nineteen changes. Where each one landed:

| Change | Landed in |
|---|---|
| 1 no direct select; all reads through functions; `ShareAccessTest` adjusted | D-074, 5.4, 13 |
| 2 Realtime policies call a `security definer` helper | D-076, 7.1 |
| 3 `sid` on the row and in `my_pending_requests`; retry updates it; `sid` in `pv-req-1`; seen signatures refused | D-077, D-087, 5.1, 6.2, 8.1 |
| 4 `sent_at`; "sent, opening not confirmed" | D-092, 5.1, 4.4 |
| 5 the owner's service reports `closed`; `allowed` not opened after 10 minutes becomes `failed` on read | D-092, D-083, 5.6, 8.5 |
| 6 no raise after a write; `answer_request` returns `expired`; every function checked | D-090, 5.3 |
| 7 share row lock; a new request cancels an older pending one; the limit applies to `refused_revoked` | D-091, 5.5 |
| 8 no function moves `requested_at`; `missed` and `expired` once with the real 5 minutes in the Milestone C script; no `missed_s` | D-083, 12, 13, 16 |
| 9 revoke ends unopened `allowed` rows; `retry_claim` and `report_opened` refuse a revoked share | D-086, D-084, 5.3, 5.5 |
| 10 block by the owner revokes and stops; block by the recipient cancels | D-094, 5.2 |
| 11 `revoke_all_shares()`; erase (also from the lock screen) and a sign-in without a record call it | D-093, 5.3, 8.6 |
| 12 pending contact: one share, one push; 20 contact requests per day | D-095, 5.2, 5.3, 5.5 |
| 13 prepare at approval open; wipe on Deny, cancel, missed, lock before Allow | D-096, 8.2, 8.3 |
| 14 `ready` every 2 s for 30 s; the recipient rejoins | D-097, 8.5, 10 |
| 15 no signed `status denied`; polling every 5 s | D-098, 4.2, 7.2, 10 |
| 16 profile lookup and key comparison before `create_share` | 4.1, 8.7 |
| 17 cancel push at normal priority | D-098, 6.1 |
| 18 archive before the CP-8 removals | D-099, 16 |
| 19 one watermarked sample from the fixture photo in Milestone D, path reported | 16 |

The trial hooks of Milestone A stay until Milestone D.

### 3.2 SQL review changes (2026-12-31)

The developer ran the first `0004_sharing.sql` on a local Postgres and reproduced nine
problems. Each fix, and where it landed:

| Review item | Fix | Landed in |
|---|---|---|
| 1 decline bypass: block then unblock deleted the row, so the decliner could be asked again and the 20 per day count reset | block flags apart from the request state; a row is never deleted; the day count uses `requested_at` | D-085, D-095, 5.1, 5.2, 5.3 |
| 2 lost block: with both sides blocking, only one blocker was stored | one flag per side, `blocked_a` and `blocked_b`; block and unblock change only the caller's flag | D-085, 5.1, 5.2 |
| 3 push while pending: share, revoke, share again pushed each time | `contacts.pending_push_at`: one push for the whole pending request, revoked shares counted | D-095, 5.5 |
| 4 `report_sent` refused once the requester had reported, losing `sent_at` | accepted for any row with a `view_code`, whatever its outcome; sets `sent_at` only | D-092, 5.3 |
| 5 the owner's `closed` before the requester's `opened` recorded a real view as `failed` | the owner reports `opened` too, when the message arrives on the channel, always before `closed`; a second `report_opened` returns `viewed` and changes nothing | D-092, 5.3, 8.5 |
| 6 the requester could shorten the recorded viewing time | on a `viewed` row the owner's first `report_closed` sets `closed_at` even when set; the requester's sets it only when empty (`closed_by_owner`) | D-092, 5.1, 5.3 |
| 7 a share back while the other side's request is pending | `create_share` accepts the pending request and returns `accepted` | D-095, 5.3 |
| 8 `requests_settle` touched every user's rows on every read | `requests_settle(uid)` for the caller's rows, `request_settle_one(request)` for one read | D-083, 5.6 |
| 9 `view_topic_allowed` relied on the order of `where` conditions | plpgsql: pattern test, return false, then the cast | D-076, 7.1 |

### 3.3 Milestone E changes (2027-01-01)

The watermark look of Section 8.3 was settled by the developer after the Milestone D
sample: text `@<handle>  <view code>` without the date, regular weight, every size
relative to the long side of the copy, white alpha 56 over a black edge at alpha 48
offset 1 px. This replaces P5C-12 of the brief (handle, date and code): the view code
leads to the date and time in the record. D-080 is reworded.

Two faults found in the T3 swapped run are fixed (D-100): the recipient viewer reported
its close to whichever request session was current, so a close from an earlier viewer
could end a later request before it opened (Section 10); and a `viewed` row whose two
reports never arrived stayed "viewing now" for good, which migration `0005_view_end.sql`
settles by time (Section 5.6).

Closing round (2027-01-01, after acceptance; app version unchanged): migration
`0006_view_end_cap.sql` (developer, reviewed and live) caps a late `report_closed` at
`opened_at` plus 5 minutes (D-101); the record reads an end written at the limit without
the owner's report as "5:00 at most, end not reported" (D-101); the idle lock does not
fire while the recipient's waiting screen or viewer is in front (D-102).

## 4. How it works, end to end

Roles: the **owner** holds the photo; the **recipient** asks to see it. Both are signed-in
installs of 5A with identity keys on their profiles.

### 4.1 Sharing

1. In the photo viewer the owner taps Share. The share screen offers the contacts of the
   record (Section 9) and a handle field. The owner picks or types a handle and confirms.
2. The app calls `find_profile(handle)` first. No row or no key: "Not available". A key
   that differs from the one recorded for this contact in `shares.pvo`: the changed-key
   dialog of Section 8.7 before anything else. Then `create_share(handle)` (Section 5.3).
   The server refuses with `not_available` when either side has blocked the other or the
   recipient declined, with `pending_contact` when the owner's own contact request is
   still `pending` and a share to this person is already active (one share while
   pending, D-095), and with `limit` at 500 active shares or 20 new contact requests in
   a day. Otherwise it makes the contact request (`pending`) when the two have none,
   accepts the other side's request when that one is pending (a share back is an
   acceptance), inserts the share, and returns the share id, the recipient's id, handle
   and key, the contact state and whether the request is new.
3. The app writes the share (id, object id, recipient id, handle, key, created) and the
   contact (id, handle, key, since) into `shares.pvo`.
4. The app calls `request-view` with `action: shared` so the recipient's phone gets the
   neutral push "PrivateVault: you have something new". One push per share
   (`shared_push_at`), and while the contact request is pending one push for the whole
   request (`pending_push_at`), revoked shares counted. No push reaches a person who
   blocked the owner: the share was refused in step 2, and `shared_claim` checks the
   flags again.
5. If notifications are not permitted on the owner's phone, the share screen says so once:
   "Requests will appear when you open the app" (brief Section 7).

### 4.2 Viewing

1. The recipient opens "Shared with me". The list comes from `my_contacts()` (pending
   contact requests from others: handle, Accept, Decline, Block) and `shared_with_me()`
   (active shares from accepted contacts: owner handle, date; no thumbnail). Before the
   first request ever made on this install the app shows the notice: "The owner sees
   every request and viewing, with its date and time."
2. The recipient taps a share. The app draws a `sid` (16 random bytes), signs `pv-req-1`
   (Section 6.2) with its identity key and calls `request-view` with `action: request`.
   The server locks the share row, checks the share is active, the caller the recipient,
   the contact accepted, and the one-minute limit; cancels an older `pending` request of
   the same share; inserts the row as `pending` with the `sid`; and pushes the owner. A
   request within a minute of the latest row answers `too_soon` and raises that row's
   `repeat_count` instead. The app joins Realtime topic `view:<request id>` and shows
   "Waiting for approval" with the screen kept on.
3. The owner's phone reports receipt (`report_receipt`). The recipient polls
   `request_state` every 5 s; without `delivered_at` at 12 s it calls `request-view` with
   `action: repush` once. It keeps polling until the request leaves `pending` or the
   server marks it `missed` at 5 minutes, when the screen says "The owner did not
   answer". If its Realtime socket drops while waiting it rejoins the topic.
4. Owner's phone, unlocked and in the foreground: the approval screen opens over the
   current screen. Locked or in the background: the notification "PrivateVault: someone
   is asking to view an item"; tapping it opens the PIN screen; after the PIN the
   approval screen opens. The notification is removed when the request is answered,
   cancelled or missed. After a process death the request is found again by
   `my_pending_requests()`, which carries the `sid`, so the view can still be served.
5. The approval screen shows the requester's handle, the photo decoded from the vault at
   screen size, the request time (local), and "asked N times before for this photo"
   (from the record). Buttons: Allow, Deny, Revoke share. The request is shown only
   after its signature verifies under the key in `shares.pvo` for this contact and has
   not been seen before on this install; a failing or repeated signature shows "A
   request for this photo could not be verified and was not shown" instead, and the
   request is left to expire (brief Section 7). While the screen is open the app
   prepares what needs the vault: the bitmap scaled to the 2560 limit and the certified
   session key (D-096). Deny, a cancel from the recipient, `missed`, or a lock before
   Allow wipe both.
6. Allow: `answer_request(id, 'allowed')`, accepted by the server only while the row is
   `pending`, not older than 5 minutes, and the share active; it returns the view code.
   The watermark is drawn into the prepared bitmap and the JPEG encoded, with no vault
   access, so a lock at this point does not stop the view. The serving service starts,
   joins `view:<id>`, and sends `ready` every 2 s until the offer arrives or 30 s pass.
   The offer, the answer with size and hash, the candidates and the channel follow as in
   5B. The copy crosses the channel; the owner's service calls `report_sent` when the
   last byte is out. The recipient verifies the hash, decodes, shows the viewer, sends
   `opened` on the channel and calls `report_opened`; the owner's service calls
   `report_opened` as well when the message arrives, so the record reads `viewed` even
   when the owner's `closed` report comes first. The owner's screen turns to "Viewing
   now" with a Stop button and a timer.
7. Deny: `answer_request(id, 'denied')`. Nothing is sent on the topic (D-098). The
   recipient's next poll shows `denied` and the screen says "Not available" (P5C-6).
8. The view ends: the recipient closes it or leaves the app (`closed` on the channel,
   `report_closed(id, 'viewed')`); after 5 minutes (both sides have the timer; the
   recipient closes, the owner's service sends `stop limit` as a backstop); when the
   owner taps Stop or Revoke (`stop stopped` or `stop revoked`; the recipient closes at
   once and reports closed); when the channel is lost for 15 s (the recipient closes and
   reports `closed`). The owner's service calls `report_closed(id, 'viewed')` itself
   when the channel ends, so "viewing now" cannot stay on; its `closed_at` wins over the
   requester's, so the recorded viewing time cannot be shortened by the recipient. It
   wipes the copy and the session key and stops. One approval is one opening (P5C-3): the next look needs a new
   request.

### 4.3 Revoking, blocking, erasing

The owner revokes from the photo viewer, from "Shared by me", or from the approval
screen. The app marks the share revoked in `shares.pvo` first; from that moment the
phone refuses requests for it (no copy is prepared for a request whose share the record
marks revoked, even when the server has not been told yet) and any open view of that
share is stopped. Then `revoke_share(id)` is called and retried at every app start and
unlock until it succeeds (pending revokes are kept in the record). The server sets
`revoked_at`, ends `pending` rows and `allowed` rows that were never opened as
`cancelled`, and refuses later requests with `refused_revoked` rows. Deleting a photo
revokes its shares first (the viewer's delete and the scripted delete both go through
`Shares.revokeForObject`).

A block by the owner (`answer_contact(other, 'block')`) revokes every active share to
that person on the server in the same call and the app stops an open view to them and
marks those shares revoked in the record. A block by the recipient cancels their
`pending` requests on the blocker's shares.

`revoke_all_shares()` revokes every active share of the caller without reading a share
record. Erase calls it before `destroy`, also when erase is started from the lock screen
(the account session lives outside the vault). A sign-in whose vault has no share record
(a fresh vault, or the record lost) calls it too, so no share outlives the record that
named its object.

### 4.4 The record

"Shared by me" is `my_shares()`: per share, recipient handle, date shared, times asked,
times viewed, last request, and "viewing now" (the latest row is `viewed` without
`closed_at`), revoked ones greyed. Opening a share lists `my_requests(share)`: local
date and time, outcome, view duration (`closed_at - opened_at`), repeat taps, view code.
A row with `sent_at` and no `opened_at` reads "sent, opening not confirmed", whatever its
outcome (D-092). A `viewed` row whose end is exactly `opened_at` plus 5 minutes with
`closed_by_owner` false was ended by the server (5.6) and reads "5:00 at most, end not
reported" (D-101); the owner's own close at 5:00 reads "5:00". A field "Find view code" calls `find_view_code(code)`. No client reads
a table directly.

## 5. Server (migration `0004_sharing.sql`, D-074)

### 5.1 Tables

```sql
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
```

Why the recipient and requester ids carry no foreign key: the row must survive the
recipient deleting their account (brief Section 5); the handle snapshot keeps the record
readable afterwards. `shares` rows are never deleted by a client; a revoke sets
`revoked_at`. The owner's rows go with the owner's account (cascade through `shares`).
`owner_id` is repeated on `view_requests` so the owner's reads need no join. `sid` is the
signaling session id of the current attempt: set by `request_claim`, replaced by
`retry_claim`, returned to the owner by `my_pending_requests` and `request_state`, so an
owner whose process died between the push and the approval can still serve (change 3).
`sent_at` is the owner's report that every byte left the phone (D-092). `closed_by_owner`
marks a `closed_at` the owner reported, which the requester cannot move.

### 5.2 Contacts (D-085, D-094, D-095)

`contacts` keys the pair in id order (`user_a < user_b`), as the 5B topic did. A row is
never deleted. It holds two separate things: the **contact request** (`state`,
`requested_by`, `requested_at`) and one **block flag per side** (`blocked_a` for
`user_a`, `blocked_b` for `user_b`).

| State | Meaning | Who can set it |
|---|---|---|
| `none` | no request yet; the row exists for a block flag | a block with no row |
| `pending` | one side shared with the other for the first time; the other has not answered | `create_share` |
| `accepted` | shares from either side arrive directly | the side that did not request, through `answer_contact`, or by sharing back (`create_share`) |
| `declined` | the other side will not receive this person's shares; `create_share` answers `not_available`; the decliner can accept later from the inbox | the side that did not request |

Block and unblock (`answer_contact`) change the caller's own flag only; the state and the
other flag stay as they are. Sharing (`create_share`), requesting (`request_claim`), the
share push (`shared_claim`) and the recipient's list (`shared_with_me`) need both flags
off. What each side sees comes from `my_contacts()`, which returns the rows the caller is
in with the word **as the caller may know it** (`contact_word`): the caller's own block
reads `blocked`, the other side's block reads `declined`, otherwise the state. The sharer
therefore cannot tell declined from blocked, and `create_share` answers both, and an
unknown handle, with the same `not_available`. Because the row and its state survive a
block and an unblock, a declined sharer cannot clear the decline by blocking and
unblocking (review item 1), and two blocks are kept apart (review item 2).

A block does more than refuse (D-094): in the same call the server revokes every active
share from the blocker to the blocked person (with the `pending` and unopened `allowed`
rows of those shares ended as `cancelled`, as `revoke_share` does) and cancels the
blocker's own `pending` requests on the blocked person's shares. The blocker's app stops
an open view to that person (`stop revoked`) and marks the shares revoked in its record.
Shares from the blocked person to the blocker stay on the server but can no longer be
requested and `shared_with_me()` hides them while a flag is set.

While a contact request is `pending` the requester may hold one active share to the
other person (`pending_contact` for a second one) and send one push for the whole
request, revoked shares counted (`pending_push_at`, review item 3). A share back by the
other side while the request is pending accepts it (review item 7). A user may create at
most 20 contact requests in 24 hours (`create_share` answers `limit`); the count is over
rows with `requested_by = caller` and `requested_at` in the last day, and since rows are
never deleted a block cannot reset it.

### 5.3 Functions for clients (`security definer`, `set search_path = ''`, execute for `authenticated` only)

The rule of D-090: a function raises (`errcode P0001`, a one-word message) only when it
has written nothing yet: a role check, a shape check, a state it cannot act on. Once it
has written, it returns a status word. `SupabaseHttpAccountService` surfaces a raise as
the `Rejected` kind with the message text, and the app maps both the raised words and the
returned words to its screens. Raised words: `not_signed_in` (42501), `no_profile`,
`not_owner`, `not_requester`, `not_member`, `bad_answer`, `bad_code`, `not_available`,
`pending_contact`, `limit`, `not_other`, `no_contact`. Readers apply Section 5.6 first.

| Function | Checks (raised words) | Effect and return |
|---|---|---|
| `create_share(handle text)` | caller has a profile with a key (`no_profile`); the handle exists, is not the caller, has a key, no block flag either way, state not `declined` (`not_available`); the caller's own request is `pending` and an active share to this person exists (`pending_contact`); 500 active shares, or 20 contact requests by the caller in 24 hours when a request must be made (`limit`) | the other side's `pending` request becomes `accepted`; with no request the row is made or updated to `pending` by the caller with `requested_at = now()`; inserts the share with both handles; returns one row `(share_id, recipient_id, recipient_handle, recipient_key, key_updated_at, contact_state, contact_new)` |
| `answer_contact(other uuid, answer text)` | `answer` in `accept`, `decline`, `block`, `unblock` (`bad_answer`); `other` is not the caller (`not_other`); for accept, decline and unblock the row exists (`no_contact`); accept and decline only by the side that did not request, from `pending` or `declined` (`not_other`); unblock only when the caller's own flag is set (`not_other`) | accept and decline set the state; block sets the caller's flag (making a `none` row when there is none), revokes the caller's active shares to `other`, cancels the caller's `pending` requests on `other`'s shares; unblock clears the caller's flag; returns the contact word as the caller sees it afterwards (`blocked` after a block; after an unblock the state, or `declined` while the other side blocks) |
| `my_contacts()` | signed in | the caller's rows with a request or a block: `(other_id, other_handle, state, requested_by_me, created_at, updated_at)` with the word of 5.2 |
| `my_shares()` | signed in | the caller's shares, newest first: `(share_id, recipient_id, recipient_handle, created_at, revoked_at, asked, viewed, last_request_at, viewing_now)`; `asked` counts rows other than `refused_revoked`, `viewed` counts rows with `opened_at` |
| `shared_with_me()` | signed in | the active shares whose recipient is the caller and whose contact is `accepted` with no block flag: `(share_id, owner_id, owner_handle, owner_key, key_updated_at, created_at)` |
| `my_requests(share uuid)` | caller owns the share (`not_owner`) | the share's rows, newest first, every column of 5.1 |
| `my_pending_requests()` | signed in | the `pending` rows of the caller's shares, oldest first, every column of 5.1, `sid` included (the inbox fetch after an unlock or a process death) |
| `request_state(request uuid)` | caller is the owner or the requester (`not_member`) | `(outcome, requested_at, delivered_at, answered_at, sent_at, opened_at, closed_at, repeat_count, attempts, push_count, share_id, requester_id, requester_handle, sid, view_code, request_ts, request_sig)`; the last six are null for the requester |
| `find_view_code(code text)` | signed in; the code has the 6-character shape (`bad_code`) | zero or one of the caller's rows with this code: `(request_id, share_id, requester_handle, requested_at, opened_at, closed_at, outcome)` |
| `revoke_share(share uuid)` | caller owns the share (`not_owner`) | sets `revoked_at` when null; ends the share's `pending` rows and its `allowed` rows without `opened_at` as `cancelled` (`answered_at` or `closed_at` set to now); returns the number of rows ended; a second call returns 0 |
| `revoke_all_shares()` | signed in | the same for every active share of the caller; returns the number of shares revoked |
| `report_receipt(request uuid)` | caller is the owner (`not_owner`) | sets `delivered_at` when null on a `pending` row; returns `ok` or `not_pending` |
| `answer_request(request uuid, answer text)` | `answer` in `allowed`, `denied` (`bad_answer`); caller is the owner (`not_owner`) | `pending` and older than 5 minutes: marks the row `missed` and returns `expired`; share revoked: returns `revoked`; not `pending`: returns `not_pending`; otherwise sets `outcome`, `answered_at`, and for `allowed` a unique `view_code`; returns `(status, view_code, requester_id, requester_handle, sid)` with `status` the outcome word or one of the three above |
| `cancel_request(request uuid)` | caller is the requester (`not_requester`) | `pending`: sets `cancelled`, `answered_at`; returns `cancelled` or `not_pending` |
| `report_sent(request uuid)` | caller is the owner (`not_owner`) | row allowed once (`view_code` set), whatever its outcome now: sets `sent_at` when null, nothing else; returns `ok`, or `not_allowed` without a code |
| `report_opened(request uuid)` | caller is the owner or the requester (`not_member`) | row `viewed`: returns `viewed`, no change; share revoked: `revoked`; row `allowed` and `answered_at` older than 10 minutes: marks `failed` with `closed_at` and returns `expired`; row `allowed`: sets `viewed`, `opened_at`, returns `viewed`; otherwise `not_allowed` |
| `report_closed(request uuid, word text)` | `word` in `viewed`, `failed` (`bad_answer`); caller is the owner or the requester (`not_member`) | row `viewed`: the owner's first report sets `closed_at = now()` and `closed_by_owner`, even when the requester set it before; the requester's sets `closed_at` only when null; returns `closed`; row `allowed`: sets `failed`, `closed_at`, returns `failed`; otherwise `not_open`; a repeat with the same word returns the same word |

### 5.4 Who reads what

Nobody reads a table. `revoke all` on `contacts`, `shares` and `view_requests` for
`anon` and `authenticated`, row-level security enabled with no policy, so a direct
select, insert, update or delete fails with 42501 whatever the row. The functions of 5.3
and 5.5 run as the table owner and return the columns named above:

| Reader | Sees | Through |
|---|---|---|
| owner | every column of own shares and their requests, the counts, the view codes, the signatures and `sid` | `my_shares`, `my_requests`, `my_pending_requests`, `request_state`, `find_view_code` |
| recipient | active shares to them from accepted contacts (owner id, handle, key, date); the state and times of own requests, no code, no signature, no `sid` | `shared_with_me`, `request_state` |
| either | the contact rows they are in, state masked | `my_contacts` |
| anyone else, `anon` | nothing: 42501 on the tables, `not_member` or empty results from the functions | |

T2 `ShareAccessTest` tries every direct statement and every cross-user function call.

### 5.5 Functions for the Edge Function (`service_role` only)

| Function | Does |
|---|---|
| `request_claim(share uuid, caller uuid, ts bigint, sig text, sid text)` | `select ... for update` on the share row, so two calls at once serialize (D-091). No share: `no_share`. `caller` is not the recipient: `not_recipient`. Then the one-minute rule against the latest row of the share whatever its outcome: younger than 60 s: `repeat_count + 1` on it, `too_soon`. Share revoked: inserts a `refused_revoked` row, `revoked`. Contact not `accepted`, or a block flag either way: `not_accepted`. Otherwise ends older `pending` rows of the share as `cancelled`, inserts the `pending` row with the requester's current handle, `sid`, `ts`, `sig`; returns `(status, request, owner, token)` with the owner's FCM token |
| `repush_claim(request uuid, caller uuid)` | caller is the requester; row `pending`, `delivered_at` null, `push_count = 1`, younger than 5 minutes; sets `push_count = 2`; returns `(status, owner, share, sid, token)` so the push repeats the first one; statuses `ok`, `not_requester`, `not_pending`, `delivered`, `already` |
| `retry_claim(request uuid, caller uuid, sid text)` | caller is the requester; share not revoked (`revoked`); row `allowed` or `failed` with `answered_at > now() - 2 min` (`expired`) and `attempts < 3` (`attempts`); sets `outcome = 'allowed'`, `attempts + 1`, `sid`, `closed_at = null`; returns `(status, owner_id, token)` |
| `cancel_claim(request uuid, caller uuid)` | as `cancel_request`; returns `(status, owner_id, token)` so the owner's notification can be removed |
| `shared_claim(share uuid, caller uuid)` | caller is the owner; share active (`revoked`); `shared_push_at` null (`already`) and the share younger than 5 minutes (`expired`); the contact `pending` or `accepted` with no block flag (`not_accepted`); while `pending`, `pending_push_at` null (`already`), then set; sets `shared_push_at`; returns `(status, recipient, token)` |

Each reads `devices.fcm_token` as `wake_claim` did; `token` is null when the target has
no device row, and the status is still `ok` so the request row stands. `wake_claim` and
the `wakes` table are dropped with `wake` (P5C-22). `device_drop` stays. The migration
also drops the two `pair_*` Realtime policies and creates `view_topic_allowed` and the
`view_*` policies of Section 7.1.

### 5.6 State by time, applied on read (D-083)

`requests_settle(uid)` (no grants; called by `my_shares`, `my_requests` and
`my_pending_requests` for the caller) does two updates over the rows the caller is in as
owner or requester: `pending` rows with `requested_at < now() - 5 min` become `missed`
with `answered_at = now()`; `allowed` rows with `opened_at` null and
`answered_at < now() - 10 min` become `failed` with `closed_at = now()`.
`request_settle_one(request)` applies the same two rules to one row for `request_state`.
`answer_request` and `report_opened` apply the rules to the row they act on inline
(returning `expired`). No function moves `requested_at` or any other time; the Milestone
C script and T3 wait the real 5 minutes once each.

Third rule, migration `0005_view_end.sql` (Milestone E, D-100): a `viewed` row with no
`closed_at` and `opened_at < now() - 5 min` gets `closed_at = opened_at + 5 min`, the
longest the view could have lasted; it reads as a 5:00 view and "viewing now" ends. Seen
in T3 when the owner's process was killed during a view and the recipient's close report
went to another request (Section 10): without the rule the share read "viewing now" for
good.

Fourth rule, migration `0006_view_end_cap.sql` (closing round, D-101): `report_closed`
on a `viewed` row writes `closed_at = least(now(), opened_at + 5 min)`, so an owner's
phone that was offline and reports the end minutes or hours later cannot record a view
longer than the limit; the migration also ends the rows already recorded longer. The
owner's report still sets `closed_by_owner`, so the record tells an end the owner
reported from one the server wrote at the limit (4.4). A close within the limit is
recorded at its own time as before (T2 `RequestStateTest`).

## 6. Edge Function `request-view` (D-075; `supabase/functions/request-view/index.ts`)

### 6.1 Requests

`POST` with the user bearer (validated against `/auth/v1/user` as in 5B, D-071, "Verify
JWT" off) and JSON `{"action": ..., ...}`:

| Action | Body | Steps | Answers |
|---|---|---|---|
| `request` | `share`, `sid` (32 hex), `ts` (ms), `sig` (base64, 64 bytes) | `request_claim`; push `{type: "view_request", request, share, requester, owner, sid}` to the owner | 200 `{request}`; 404 `no_share`; 403 `revoked` (row written), `not_accepted`, `not_recipient`; 429 `too_soon` with `retry-after`. Once the row is written every answer carries `request`: 404 `no_device`, 410 `stale_device`, 502 `fcm` or `push` (the push threw), 503 `not_configured`; the recipient waits in all of them and the owner finds the row at the next unlock |
| `repush` | `request` | `repush_claim`; the same push again | 200; 409 `not_pending`, `delivered`, `already`; 403 `not_requester`; 404 `no_device` |
| `retry` | `request`, `sid` | `retry_claim`; push `{type: "view_retry", request, requester, owner, sid}` (no share id: the owner's app finds the live session by request id) | 200; 409 `expired`, `attempts`, `not_allowed`; 403 `revoked`, `not_requester`; 404 `no_device` |
| `cancel` | `request` | `cancel_claim`; push `{type: "request_cancelled", request, owner}` at normal priority | 200 `{status}` (`cancelled` or `not_pending`); 403 `not_requester`; the push is skipped without a device and the answer stays 200 |
| `shared` | `share` | `shared_claim`; push `{type: "new_share", recipient}` | 200; 409 `already`, `expired`; 403 `revoked`, `not_owner`; 404 `no_device` |

Pushes are data-only. `view_request` (first push and repush) goes at high priority with
`ttl` 300 s, since the request waits 5 minutes for the owner; the owner's app drops a
duplicate and a request that is no longer `pending`. `view_retry` goes at high priority
with `ttl` 20 s (a late retry is useless). `new_share` goes at high priority with `ttl`
1 hour and `request_cancelled` at normal priority with `ttl` 1 hour (D-098). Anything the
push path throws (network, key import) is answered as 502 `push`. The function never returns or logs a token,
a handle or a signature; logs carry the action and status words. FCM `UNREGISTERED` drops
the device row as in 5B and answers 410 `stale_device`. The 5B 502 detail fields are kept
for the R&D builds with the same Phase 6 note. `GET` answers the key kinds as `wake` did;
a missing bearer is 401; a body that does not parse, an unknown action or a malformed
field is 400 `bad_request`.

What the function does not do: verify the request signature. The owner's app does
(Section 8.2); the function stores it. A signature that fails there came from the
recipient's own account with a modified app, and the owner is told so.

### 6.2 The request signature (D-077)

```
sig = Ed25519(identity key of the recipient's install,
              "pv-req-1\n" + share id + "\n" + requester id + "\n" + sid + "\n" + ts)
```

with `ts` the recipient's wall clock in ms and `sid` the 32-hex session id of this
request. The owner's app accepts a request when the signature verifies under the key
recorded for this contact in `shares.pvo`, `|ts - requested_at| < 5 min`, and the
signature has not been seen before on this install (a set of `(request id, sig)` kept
in memory for the life of the process and the request ids already shown; a row found
again by `my_pending_requests` after a process death is not a repeat, since its id was
never shown). A retry changes the row's `sid` but not its signature: the owner verifies
while the request is `pending`, and a retry concerns an `allowed` row. What the signature
gives: a stolen session token (threat T60) cannot produce a request the owner's app will
show, and a captured request cannot be shown twice. What it does not give: protection
against a compromised identity key.

## 7. Signaling and the data channel

### 7.1 Topic and policies (D-076)

Topic `view:<request id>` (the UUID with hyphens). The policies cannot read
`view_requests` themselves (no grant, change 1), so both call one helper:

```sql
create function public.view_topic_allowed(topic text)
returns boolean language plpgsql security definer stable set search_path = '' as $$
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
    into ok from public.view_requests r where r.id = req_id;
  return coalesce(ok, false);
end $$;

create policy view_receive on realtime.messages for select to authenticated
  using (realtime.messages.extension = 'broadcast' and public.view_topic_allowed(realtime.topic()));
create policy view_send on realtime.messages for insert to authenticated
  with check (realtime.messages.extension = 'broadcast' and public.view_topic_allowed(realtime.topic()));
```

The pattern test returns before the cast runs (plpgsql, not a `where` clause whose
evaluation order SQL does not fix), so a malformed topic gives false, never an error. `authenticated` may execute the helper (the policy runs as the caller); it reveals
one bit about one request id to a caller who already holds that id. Realtime evaluates
the policies at join time for private channels. The recipient joins right after
`request-view` answers (the row is `pending`); the owner joins after Allow (`allowed`).
A third user cannot join; a denied, missed or cancelled request has no channel.
`Topics.pair` and the `pair_*` policies go.

### 7.2 Signed messages

The 5B envelope (`pv-sig-1`, D-063) is unchanged. `sid` is 16 random bytes chosen by the
recipient per attempt and carried in the push and on the row, as in 5B. No new message
type; `status` keeps its 5B reasons (`owner_locked`, `owner_unavailable`, `failed`) and
gains none: a denial, a cancel and a `missed` reach the recipient by polling (D-098). The
owner signs with the session key and attaches `cert` (Section 8.4); the recipient signs
with its identity key (its vault is open while it asks and views). The verifier's
certificate check becomes `pv-cert-2` and requires `cert.req` to equal the request id of
the session. The owner's `ready` is repeated every 2 s until the offer arrives or 30 s
pass (D-097); the recipient treats a repeated `ready` from the same `sid` as one.

### 7.3 Data channel framing (D-082)

The `answer` carries `size` and `sha256` of the copy as in 5B. Binary frames are the copy
in 16 KiB pieces until `size` bytes have arrived; the recipient checks the hash. Text
frames are JSON control messages:

| From | Message | Meaning |
|---|---|---|
| recipient | `{"t":"opened"}` | the photo is on screen; the owner shows "viewing now" |
| recipient | `{"t":"closed"}` | the viewer closed; the owner's service ends |
| owner | `{"t":"stop","reason":"stopped|revoked|limit"}` | the recipient closes at once and reports `closed` |

They are not signed: the channel is DTLS between the two peers whose certificate
fingerprints were inside the signed SDP (5B Section 6). The channel stays open for the
whole view (P5C-18). The recipient closes when no frame or control message and no
WebRTC keep-alive arrive for 15 s (`iceConnectionState` `disconnected` for 15 s or the
channel `closed`).

## 8. The owner's phone

### 8.1 Inbox and routing (D-087)

`RequestInbox` (process singleton in `PvApp`) holds the pending requests the app knows of:
from pushes (`RequestReceiver`, the renamed `WakeReceiver`, validates `type`, `request`,
`requester`, `owner == me`, `sid`, and `share` for `view_request` only, since `view_retry`
carries none and is matched to the live `ViewSession` by request id; a duplicate push for
a request already in the inbox or no longer pending is dropped; needs a session) and from
`my_pending_requests()`, fetched at every unlock and when the inbox screen opens. The
rows carry the `sid`, so a request that arrived while the process was later killed is
served from the fetched row with the same signaling session the recipient is waiting on.

| App state when a push arrives | What happens |
|---|---|
| unlocked, an activity in front | the activity (every activity of the app observes the inbox) starts `ApprovalActivity` for the request |
| locked, or no activity in front | notification "PrivateVault: someone is asking to view an item" on channel "Requests" (high importance, public visibility, no handle, no photo), content intent `LockActivity` |
| signed out, or for another account | dropped, logged by reason word |

After a PIN, `LockActivity` opens `MainActivity`, which opens `ApprovalActivity` when the
inbox has a request. `report_receipt` runs on a worker when the push is validated, in
every state. A `request_cancelled` push removes the notification and the inbox entry and
finishes an open approval screen for that request. The approval screen polls
`request_state` every 5 s while it waits, so a cancel or a `missed` also reaches it
without a push.

The 5B lock race (`ServeSession.run` throwing out of the identity signer): the serving
session never uses the identity key (Section 8.4), the cancel event is checked before
every signed send, and an `IllegalStateException` from any signer ends the session with
the result line `vault_locked` and the unsigned `status owner_locked` (5B Section 14).

### 8.2 Showing a request (D-096)

`ApprovalActivity` needs the vault open (it routes to the lock screen otherwise, as every
screen does). It takes the row from the inbox (or `request_state` by id), finds the share
in `shares.pvo` (object id, requester handle and key), verifies the signature and the
not-seen-before rule (Section 6.2), decodes the photo at screen size through `PhotoLoader`,
counts the share's earlier rows by this requester from `my_requests(share)`, and shows
handle, photo, time, count, Allow, Deny, Revoke share.

While the screen is open it prepares, on the viewer thread, everything that needs the
vault: the bitmap scaled to the 2560 limit (steps 1 and 2 of 8.3) and the certified
session key (8.4). Both are held by the `ViewSession` object created for this request in
state `prepared`. Deny, a cancel or a `missed` seen by the poll, the request leaving
`pending` for any other reason, a lock before Allow, and the screen being destroyed
before Allow erase the bitmap and wipe the key. After Allow the vault is not needed again.

Unknown share in the record (a share made on another install, or the record lost): "This
share is not on this phone" with Revoke only. Signature failure or repeat: the message of
Section 4.2 step 5 with Revoke only. Request no longer `pending` (answered elsewhere,
cancelled, missed): the screen closes with a line.

### 8.3 The copy (D-080, D-081)

Before Allow, while the approval screen is open (vault needed):

1. `Vault.viewerLoad` into guarded memory (the 3B pipeline).
2. `ImageDecoder` with `setTargetSize` so the long side is at most 2560 px, software
   allocator, mutable; the decoder applies the EXIF orientation; the header rotation is
   applied by a `Matrix` copy when there is no EXIF tag (the 3B rule). The guarded buffer
   is freed; the bitmap stays in the `ViewSession`.

After Allow, with the view code from `answer_request` (no vault needed; a lock does not
stop it):

3. Watermark: the text `@<recipient handle>  <view code>` (no date: the code leads to
   the date in the record) drawn in rows across the whole picture, turned 30 degrees,
   regular weight. Every size scales with the long side of the copy; for 2560 px: text
   40 px, rows 230 px apart, 110 px between repeats, every second row shifted by half a
   repeat. White text at alpha 56 over a black copy at alpha 48 offset by 1 px, so it
   reads on light and on dark areas (on a plain white copy after JPEG 85 and scaling to
   half size the code is faint but legible; with the edge at alpha 34 the darkest mark
   pixel was 219 of 255, so the edge was raised to 48). Any crop of one third of the
   width and one third of the height holds one whole code with a 20 character handle
   of ordinary letters (`ShareCopyTest` checks the geometry on a portrait, a landscape
   and a square copy). A handle of only wide letters (20 times m, text 966 px instead of
   598 px) can miss the code in some one-third crops of a portrait copy: 2535 of 34454
   crops measured on the emulator. Changed in Milestone E from the Milestone D look
   (bold, one thirty-sixth of the long side, alpha 110 and 70, offset 2 px, with the
   date). This replaces P5C-12 of the brief: no date in the watermark, since the view
   code leads to the date and time in the record.
4. `Bitmap.compress(JPEG, 85)` into a byte array. The platform encoder writes a JFIF
   stream with no APP1 segment: no EXIF, no maker note, no thumbnail, no GPS. Checked in
   T2 (`ShareCopyTest`: segment markers, `ExifInterface` finds no tag) and measured in
   the trial (Section 2.2).
5. The bitmap is erased and recycled. The copy bytes and the SHA-256 live in the
   `ViewSession` until the session ends.

Memory: the Milestone A trial (Section 2.2) gives the peak; the scaled bitmap (about
20 MB for 1920 by 2560) is held from the approval screen opening to the end of the
encoding. The copy is made once per approved view; nothing is cached. Milestone D also
writes one watermarked sample from the synthetic fixture photo to `build/p5c1/` and
reports its path, so the developer can judge the look (change 19).

### 8.4 The session key and certificate (D-079)

`SessionKeys.issue(requestId)` (vault open, called when the approval screen opens):
`pv_identity_keypair` into guarded memory through a new JNI entry that returns a handle
without crossing Java (the 5B `nativeIdentityKeypair` into Java arrays is removed with the
serving key), then the identity key signs

```
"pv-cert-2\n" + owner id + "\n" + base64(session public key) + "\n" + issued ms + "\n" + expires ms + "\n" + request id
```

with `expires = issued + 10 min`. `cert` on every message of the session carries `owner`,
`pub`, `issued`, `expires`, `req`, `sig`. The verifier (`SignedMessages.certKey`) checks
owner, time window, `req == request id of this session`, the certificate signature under
the owner's recorded key, then the message signature under `pub`. The session key is
wiped (`pv_secure_free`) when the session ends, or when the approval ends without Allow
(8.2). Nothing is written to disk.

Removed: `ServingKeyStore`, `ServingKeyStoreImpl` (`files/debug/serving_key.bin`,
`serving_cert.json`, Keystore alias `pv_debug_serving`), the actions `serve_key_issue`,
`serve_key_clear`, the `pv-cert-1` format. The first start of 0.11.0 deletes the two files
and the alias when present (`Upgrades.cleanServingKey`), so acceptance 8 holds on the
developer's phone without a vault erase.

### 8.5 Serving (`ServeService`, `ViewSession`)

`ServeService` keeps its 5B shape (foreground, `dataSync`, one partial wake lock, 90 s
timeout extended to the view: the lock is re-acquired for 6 minutes when the channel
opens and released when the session ends). `ViewSession` replaces `ServeSession`:

| Step | Behaviour |
|---|---|
| prepared | holds the request id, share id, requester id and key, the `sid`, the scaled bitmap and the session signer (8.2) |
| Allow | watermark, encode, hash (8.3); the service starts; joins `view:<id>`; sends `ready` every 2 s until the offer arrives or 30 s pass (`no_offer`) |
| offer | answers with `size` and `sha256`; candidates as in 5B |
| channel open | sends the bytes; calls `report_sent` after the last one (accepted whatever the recipient has reported since); waits for `opened` (30 s, else `no_open`) |
| `opened` | calls `report_opened` (so a real view never records as `failed` when the owner's `closed` comes first); tells the approval screen "viewing now"; starts the 5 minute timer |
| `closed`, or channel closed, or ICE failed | calls `report_closed(id, 'viewed')` itself, after `report_opened` (D-092); the owner's `closed_at` wins over the requester's; ends `viewed` |
| 5 minutes | sends `stop limit`, reports closed, ends `limit` |
| Stop or Revoke on the owner's screen, revoke or block from anywhere | sends `stop stopped` or `stop revoked`, reports closed, ends |
| vault locked | nothing after Allow: the session does not depend on the vault (P5C-8); before Allow the session is wiped (8.2) |
| failed delivery (channel never opened, hash mismatch reported by the recipient as `status failed`) | the session stays alive with the copy and the key for a retry (D-084): a `view_retry` push for the same request id within 2 minutes of Allow starts a new signaling round on the same `ViewSession` with the new `sid`; after 10 minutes from Allow, or when `opened` arrived once, the session ends and the copy is wiped |

The recipient, on a failed delivery within the window, calls `request-view` with
`action: retry`; outside it, `report_closed(id, 'failed')`. A retry on a revoked share is
refused by the server (`revoked`). If the owner's process died meanwhile the retry push
finds no session and the owner's app answers `status owner_unavailable`; the recipient
reports `failed` and asks again later.

The owner's result line for each view goes to logcat and to `files/debug/view_log.txt` in
the debug build (replacing `serve_log.txt`): request id prefix, sid prefix, the timings
in ms from the push arrival (receipt reported, ready sent, channel open, copy sent,
opened; and the view duration), attempts, path, outcome word. Nothing else. A request
found by fetch rather than push counts from the approval screen opening, with no
receipt time.

### 8.6 Revoke, block, erase (D-086, D-093, D-094)

`Shares.revoke(shareId)`: marks the record (`revoked: true`, `revokePending: true`),
stops the `ViewSession` of that share if any (`stop revoked`), closes an approval screen
for it, then calls `revoke_share` on a worker; on success clears `revokePending`. Pending
revokes are retried by `Shares.flush()` at every unlock and at `MainActivity` start.
`Shares.revokeForObject(objectId)` revokes every share of an object before the object is
deleted.

`Shares.block(userId)`: stops every `ViewSession` to that user and marks the shares to
them revoked in the record, then `answer_contact(user, 'block')`, which revokes them on
the server and cancels the caller's pending requests on that user's shares.

`revoke_all_shares()` is called before `destroy` by both erase paths (the settings erase
with the vault open and the lock screen erase with the vault locked; the account session
is in `SessionStore`, outside the vault) and by the sign-in flow when the unlocked vault
has no `shares.pvo`. It is best effort while online; a failure is logged by word and the
erase or sign-in goes on.

### 8.7 Changed key (P5C-21)

`shares.pvo` keeps the key of every contact from the first share or the first accepted
contact request. Before `create_share` (the `find_profile` call of 4.1 step 2), before a
request is shown (the key recorded for the requester), and before the recipient makes a
request (`owner_key` from `shared_with_me`), the app compares the profile's key with the
recorded one. A difference stops the action with "The key of @handle has changed.
Continue only if you know why (new phone or reinstall)" and Continue or Cancel; Continue
replaces the recorded key. The first contact records without asking (trust on first use,
T64).

## 9. The encrypted share record (D-078)

`shares.pvo` beside `identity.pvo` and `vault.key`: a version 1 object under the VMK
(`object_encrypt`, 4 KiB chunks, as `identity.pvo`), plaintext a 16-byte header (magic
`PVSHARE1`, u16 version 1, u16 zero, u32 zero) and UTF-8 JSON:

```json
{"v": 1,
 "contacts": [{"user": "<uuid>", "handle": "...", "key": "<base64>", "since": 1700000000000}],
 "shares":   [{"id": "<uuid>", "object": "<32 hex>", "to": "<uuid>", "created": 1700000000000,
               "revoked": false, "revokePending": false}],
 "noticeShown": true}
```

Core additions (additive C ABI, `src/vault_core/src/record.cpp`):

```c
// A named encrypted record beside vault.key. store replaces an existing
// record through <name>.partial and a rename; load fails with
// PV_ERR_BUFFER_TOO_SMALL when cap is below the plaintext length and returns
// the length either way; remove deletes the file and its partial.
int pv_vault_record_store(pv_vault* v, const char* name, const uint8_t* data, size_t len);
int pv_vault_record_load(pv_vault* v, const char* name, uint8_t* buf, size_t cap, size_t* len_out);
int pv_vault_record_remove(pv_vault* v, const char* name);
```

`name` is restricted to `[a-z0-9_]{1,32}`; the file is `<name>.pvo`; the record cap is
1 MiB. `pv_vault_destroy_files` removes every `*.pvo` and `*.pvo.partial` beside
`vault.key` (today it names `identity.pvo` and its partial). `identity.cpp` is unchanged.
Kotlin: `ShareRecord` loads the record at unlock into memory, writes it through
`nativeRecordStore` after every change, and drops it at lock; the JSON bytes are zeroed
after each write. T1 gains `record_test` (store, load, replace, too small, remove, wrong
VMK, destroy removes it). The recipient's install uses the same record for its contacts
(owner keys) and the notice flag; its `shares` list stays empty.

Why not the `objects/` directory: the 5A reasoning for `identity.pvo` (the gallery, the
sweep, `verify_all` and delete never see it; the media type list stays 1, 2, 3).

## 10. The recipient's phone

- `InboxActivity` ("Shared with me"): contact requests from `my_contacts()` with
  `state = pending and not requested_by_me` (Accept, Decline, Block), active shares from
  `shared_with_me()` (owner handle, date), refreshed on start and on a `new_share` push.
  The notice of Section 4.2 step 1 once, recorded in the record. Block cancels the
  user's own pending requests on that owner's shares (server side) and closes a waiting
  screen for one of them.
- `RequestActivity` ("Waiting for approval"): `FLAG_KEEP_SCREEN_ON`, `FLAG_SECURE`;
  compares the owner's key (8.7); draws the `sid`, signs and calls `request-view`; joins
  the topic and rejoins when the socket drops (D-097); polls `request_state` every 5 s;
  repush at 12 s without `delivered_at`; `cancel` when the user leaves (Back, Home,
  lock); shows "Not available" on `denied` and `cancelled`, "The owner did not answer" on
  `missed`, "Too soon, try again in N s" on 429, "The owner's phone is not reachable" on
  `no_device`. On `ready`: offer, answer, channel, bytes, hash; then
  `RecipientViewerActivity`.
- `RecipientViewerActivity`: `FLAG_SECURE`, `setHideOverlayWindows(true)` (Android 12
  and later), black background, the photo fit to screen through `PhotoView` (zoom as the
  3B viewer), a small timer, Close. Decodes from the byte array with `ImageDecoder`
  (software, mutable) at screen size; zeroes the byte array after decoding; erases and
  recycles the bitmap on close, stop, lock, 5 minutes, channel loss, or `onStop` (leaving
  the app ends the view, P5C-3). Sends `opened` when the bitmap is on screen and `closed`
  when it goes; calls `report_opened` and `report_closed`. The viewer is bound to the
  session whose copy it shows: the waiting screen hands over the copy together with the
  session (`ViewBridge.Handoff`), and the viewer reports `opened` and `closed` and takes
  the stop callback on that session only (D-100). Before Milestone E it reported to the
  session running at the time, and in T3 the close of an earlier viewer, leaving as a new
  request started, was reported against the new request (`closed_before_open`,
  `report_closed` refused `not_open`) while the earlier view kept no end.
- Idle lock and the two recipient screens (closing round, D-102): `RequestActivity` and
  `RecipientViewerActivity` hold the idle timer (`LockController.holdIdle`) from
  `onStart` to `onStop`, so an untouched recipient is not idle-locked while waiting or
  viewing and the request ends as `missed` on the server, not `cancelled` by the lock.
  The timer starts again, with the full 5 minutes, when the screen closes. Leaving the
  app (background lock after 700 ms) and the screen turning off lock as before. Both
  screens have their own 5 minute limit (the server's `missed`, the viewer's stop).
- The lock controller: the recipient's screens route to the lock screen when the vault
  locks (the vault is needed for the identity key and the record); a lock during a view
  closes the viewer and sends `closed`.

## 11. Manifest, build, version (D-088)

- Version 0.10.0 to 0.11.0 (code 11). No new library; Kotlin, AGP, Gradle unchanged.
- Manifest: `ApprovalActivity`, `ShareActivity`, `SharesActivity` ("Shared by me"),
  `ShareDetailActivity`, `InboxActivity`, `RequestActivity`, `RecipientViewerActivity`,
  none exported. `ServeService` and the receiver stay as declared (the receiver class is
  renamed `RequestReceiver`). One permission added in Milestone D:
  `HIDE_OVERLAY_WINDOWS` (normal, granted at install), which lint requires for
  `setHideOverlayWindows` in the recipient viewer. The exported components stay
  `LockActivity` and `FirebaseInstanceIdReceiver` (debug also `ScriptActivity`);
  `manifest-check.py` is updated for the permission, the activity list and the
  two services.
- `supabase/functions/wake/` is deleted; `supabase/functions/request-view/index.ts`
  added; `supabase/migrations/0004_sharing.sql` added.

## 12. Scripted actions (debug build, for T2 and T3)

| Action | Does |
|---|---|
| `share=<handle>[:<object hex>]` | creates a share of the named object (the newest photo when none is given); prints the share id prefix and the contact state |
| `shares` | prints "Shared by me" (`my_shares`): one line per share with counts |
| `inbox` | prints "Shared with me": contact requests and shares (ids and handles only) |
| `contact=<accept|decline|block|unblock>:<handle>` | answers a contact request, or blocks or unblocks |
| `view=<share id prefix>` | makes a request, waits, views, closes after `view_hold_ms` (default 3000); prints the result line |
| `view_hold_ms=<n>` | before `view=` |
| `view_badsig=<share id prefix>` | as `view=` with a signature made under a wrong key (the owner's screen must refuse it) |
| `revoke=<share id prefix>` | revokes |
| `revoke_all` | `revoke_all_shares()`; prints the count |
| `requests=<share id prefix>` | prints the record of a share (`my_requests`) |
| `view_log` / `view_log_clear` | the owner's result lines |
| `approve=<allow|deny>` | answers the request on the approval screen when it opens (T2 and the emulator-owner runs); the Xiaomi owner taps by hand |
| `pending` | fetches and prints pending requests (count, prefixes, sid prefixes) |

No `missed_s`: the 5 minute wait is real (change 8). `connect=`, `force_relay=1`,
`payload_mb=`, `serve_status`, `serve_log_clear`, `serve_key_issue`, `serve_key_clear`
are removed with `wake` and the serving key; `device_register` and `notify_permission`
stay.

## 13. Test plan (brief Section 9; D-089)

**T1**: the 21 tests plus `record_test` (Section 9).

**T2** (emulator; users A and B, and a third email test user C as the outsider, added to
`secrets.properties` as `TEST_USER_C` and `TEST_PASSWORD_C`; D-089):

| Test | Checks |
|---|---|
| `ShareServerTest` | A shares with B's handle: a `pending` contact and a share; a second share while pending is `pending_contact`; `shared` once, then `already` for a new share after a revoke while pending (review 3); B declines: A's `create_share` answers `not_available`, and still does after A blocks and unblocks (review 1), the row and the state staying; B accepts from declined; a second share arrives without a contact change; both block: each reads `blocked`, after one unblocks that side reads `declined` and the other still `blocked` (review 2); A cannot accept the request A made; C cannot answer; a block by A after a share revokes it (`my_shares` shows `revoked_at`, `shared_with_me` of B no longer lists it); A to C pending, then C shares with A: `accepted` (review 7) |
| `RequestStateTest` | B requests (through the deployed function): `pending`, `sid` on the row for A and null for B; answering twice (`not_pending`); answering after revoke (`revoked` or `not_pending`); `answer_request` by B (`not_owner`); `cancel_request` by A (`not_requester`); `report_opened` on a `pending` row (`not_allowed`); the owner's `report_opened` before the requester's gives `viewed` and the requester's second one changes nothing (review 5); `report_sent` after the requester reported `failed` or opened still sets `sent_at` (review 4); the requester's `report_closed` then the owner's: `closed_at` moves to the owner's time and a later requester report leaves it (review 6); `report_closed` twice; a close within the limit is recorded at its own time with `closed_by_owner` set by the owner's report, and an end at the limit without it reads "5:00 at most, end not reported" (D-101); a second request on the same share cancels the first (`cancelled`); `revoke_share` ends a pending row and an unopened allowed row and returns 2; `revoke_all_shares` returns the count and empties `shared_with_me`. `missed` and `expired` are not in T2 (no function moves time): the Milestone C script and T3 wait the real 5 minutes once |
| `ShareAccessTest` | direct select, insert, update and delete on each table by A, B, C and anon: 42501 on every statement; function reads: C's `shared_with_me`, `my_shares`, `my_pending_requests` are empty and `request_state` and `my_requests` on A's objects raise `not_member` and `not_owner`; B's `request_state` has null `view_code`, `sid`, `request_sig`; A's has them; `view_topic_allowed` is true for A and B on a pending request, false for C, false for a denied request, false for `view:junk` and for a pair topic |
| `RateLimitAndBlockTest` | two requests within a minute: the second answers 429 and `repeat_count` is 1; a request on a revoked share then another within a minute: 403 then 429 with `repeat_count` 1 on the `refused_revoked` row; after a block by B, `request` answers 403 and no row is written; `shared` to a blocked recipient is refused at `create_share`; the 21st contact request in a day answers `limit` (C makes 20 shares to fresh handles is not possible with three users: this check is reasoned from the SQL and marked not run) |
| `SessionCertTest` (in `SignedMessageTest`) | a `pv-cert-2` for request R makes a session-key signature verify for R; the same certificate is refused for request S, after expiry, with a wrong owner, and with a forged signature; the `pv-req-1` text includes the `sid`, and a signature seen before is refused by the inbox |
| `ShareCopyTest` | from a committed synthetic 4000 by 3000 JPEG with EXIF (make, model, GPS, orientation 6, thumbnail) in `tests/fixtures/exif`: the copy decodes, long side 2560, orientation applied (the pixel at a known corner), no APP1 segment, `ExifInterface` finds no tag and no thumbnail, at least 1 percent of sampled pixels differ from the unwatermarked scaled source by more than 24 levels; the text is `@<handle>  <code>`; with a 20 character handle of ordinary letters, every crop of one third of the width and height of a portrait, a landscape and a square copy holds one whole code (the code boxes come from the layout routine; wide letters only can miss on a portrait copy, 8.3); one sample each from the fixture, a white and a light yellow copy are copied out for a look |
| `ShareRecordTest` | store, load, replace, 1 MiB cap, remove; the record is gone after `deleteObject` of the only shared object revokes the share (the share entry marked revoked, `revokePending` set offline) and after erase (`pv_vault_destroy_files`) |
| `LoopbackViewTest` | two `PeerSession`s in one process with the 5C1 framing: `ready` repeated until the offer, the copy arrives, hash verifies, `opened` and `closed` cross; a `stop revoked` from the owner closes the recipient's session within 2 s; a flipped hash byte gives `status failed`; the owner's side reports `sent` and `closed` |
| `RequestReceiverTest` | a `view_request` push for another account, with a bad request id, or without a session is dropped; one for this account while locked posts the notification and fills the inbox with the `sid`; a `prepared` session is wiped when the approval ends with Deny |
| manifest check | as 5B, with the new activities |

**Milestone C script** (`build/p5c1/c-check.py`, Section 16): the server-side rows of
the tables above against the deployed migration and function, with the real 5 minute
wait for `missed` and `expired` once.

**T3** (Claude Code runs the scripts and says exactly what to tap; the Xiaomi as owner,
the emulator as recipient, then the roles swapped once):

| Step | Owner (Xiaomi, by hand where marked) | Recipient (emulator, scripted) | Record expected |
|---|---|---|---|
| contact | `share=drulz_emu` (by hand on the share screen) | `inbox`, `contact=accept:drulz` | contact accepted |
| view, app open | taps Allow | `view=` | `viewed`, duration about 3 s |
| view, app in background | developer presses Home, taps the notification, enters the PIN, Allow | `view=` | `viewed` |
| view, app locked (screen off) | developer presses power, then taps the notification on the lock screen, unlocks, PIN, Allow | `view=` | `viewed` |
| view, app swiped away | developer swipes the app, taps the notification, PIN, Allow | `view=` | `viewed` |
| deny | taps Deny | `view=` shows "Not available" after a poll | `denied` |
| missed | does nothing for 5 minutes (real time, once) | `view=` shows "did not answer" | `missed` |
| revoke while waiting | taps Revoke on the approval screen | `view=` shows "Not available"; share gone from `inbox` | `cancelled` |
| revoke while viewing | `revoke=` from the vault screen during the view | viewer closes within 2 s | `viewed` with `closed_at`; later `view=` gives `refused_revoked` |
| lock right after Allow | taps Allow, then Lock at once | the view finishes | `viewed`, `sent_at` set |
| 5 minute limit | taps Allow | `view_hold_ms=330000,view=` | closes at 5 min, `viewed` 300 s |
| block | `contact=block:drulz_emu` | `share=drulz` answers `not_available`; `view=` on the old share 403 | shares revoked, no row, no push |
| bad signature | sees "could not be verified" | `view_badsig=` | `missed` after 5 minutes (not waited; checked by `pending` then left) |
| record | `requests=` compared with this table | | counts match |
| screenshot, recording | | `screencap` black (pngstat); MIUI recorder on the Xiaomi-as-recipient run: black | |
| `leak_scan` | zero | zero | |
| benchmark build | one full share and view with the benchmark APK on the Xiaomi | | `viewed` |

## 14. Failure handling (brief Section 7)

| Situation | Behaviour | Test |
|---|---|---|
| Owner does not answer in 5 minutes | `missed` on the next read by either side; the recipient's screen says so; the owner's notification is removed when the app next reads the inbox; an Allow after the time returns `expired` and the row is `missed` | Milestone C script (real 5 minutes, once), T3 once |
| Owner's phone off or unreachable | `request` answers 200 or 404 `no_device` (row `pending`), repush at 12 s, then `missed` | T3 (screen off cell) |
| Owner's process killed after the push | the next unlock fetches `my_pending_requests` with the `sid`; the approval screen opens; the recipient is still waiting on that `sid` | T3 (swiped away cell) |
| Second request within a minute | 429 `too_soon`, `repeat_count + 1`, no row, no push | T2, Milestone C script |
| Request on a revoked share | 403 `revoked`, row `refused_revoked`, no push; another within a minute: 429 and `repeat_count` on that row | T2, Milestone C script, T3 |
| Revoke while pending | pending rows `cancelled`; the open approval screen closes; the recipient's poll shows `cancelled` and says "Not available" | T2, T3 |
| Revoke after Allow before `opened` | the `allowed` row is `cancelled`; the session is stopped (`stop revoked`) | T2, Milestone C script |
| Revoke while viewing | `stop revoked` on the channel; the recipient closes within 2 s; `closed_at` set | T2 `LoopbackViewTest`, T3 |
| Owner's app locks right after Allow | the watermark, the encoding and the session key need no vault; the view finishes | T3 |
| Owner's app locks before Allow | the prepared bitmap and key are wiped; the request stays `pending` behind the PIN | T2 `RequestReceiverTest`, T3 |
| Idle lock at the moment of a request | the push fills the inbox and posts the notification; the approval waits behind the PIN; a running serving session is unaffected (session key) | T3 |
| Request signature or key does not match, or was seen before | not shown; "could not be verified"; the request expires as `missed` | T2 `RequestReceiverTest`, T3 `view_badsig=` |
| Notifications not permitted | the push still fills the inbox; the request appears at the next open or unlock; the share screen explains at sharing time | T3 |
| Transfer or hash failure | `status failed` from the recipient; retry within 2 minutes with the same approval; `failed` after the window, 3 attempts, or 10 minutes without `opened` | T2 loopback (flipped hash), Milestone C script (`retry` statuses), T3 not provokable on demand |
| Sent but never opened | `sent_at` set, `opened_at` null; the row reads "sent, opening not confirmed" whatever the recipient reported; `failed` on read after 10 minutes | T2 `RequestStateTest` (the label), Milestone C script optional 10 minute run |
| Owner's process gone before a retry | `status owner_unavailable`; `failed` | T2 (the receiver finds no session) |
| Channel lost during the view | the recipient closes after 15 s and reports `closed`; the owner's service reports `closed` on the channel close | T3 (emulator network toggled once) |
| Realtime socket lost while waiting | the recipient rejoins the topic; the poll continues | T2 (forced reconnect in `LoopbackViewTest`) |
| Realtime join refused | `not_allowed`; the recipient falls back to polling and the view fails as `failed` | T2 (user C on a `view:` topic) |
| Owner's `ready` before the recipient joined | repeated every 2 s for 30 s | T2 loopback |

## 15. Threat model deltas (for `docs/THREAT_MODEL.md` Section 15)

What 5C1 claims, and only this: **a photo leaves the owner's phone only as a watermarked
copy, made in memory after the owner approved one request on that phone, over the 5B
channel to the recipient the owner named; the recipient's phone holds it in memory for at
most 5 minutes; the server holds who shared with whom, who asked when, and what happened,
never the photo; a revoke stops future views and closes the open one.** No claim about
the recipient filming the screen, about the server's or Google's own security, or about
a modified recipient app's reports.

New assets: the scaled bitmap (memory on the owner's phone from the approval screen to
the encoding), the copy (memory on both phones, at most 10 minutes on the owner's, 5 on
the recipient's); the session key and certificate (memory, from the approval screen for
at most 10 minutes); the view code (the row, the copy); the share record `shares.pvo`
(under the VMK); the request record (the server, owner-readable through functions).

| # | Threat | Position |
|---|---|---|
| T90 | The server learns photo content or identity | it stores a random share id, user ids, handles, times, outcomes, codes, `sid` and signatures; no object id, name, thumbnail or pixel reaches it (grep in review: no vault read in the account or signaling layers; T2 `ShareAccessTest` lists the function columns) |
| T91 | The recipient keeps or passes on the photo | a second phone filming the screen is not preventable (brief Section 6); `FLAG_SECURE` and hidden overlays stop screenshots, screen recording and overlay capture on the device itself (T3); the watermark names the recipient and a code that identifies the viewing, and through it the date, in the owner's record |
| T92 | A stolen recipient session token asks for a view, or a captured request is shown again | the owner's app shows only requests whose `pv-req-1` signature (share, requester, `sid`, `ts`) verifies under the recipient's recorded identity key and was not seen before (D-077); the token alone cannot sign |
| T93 | A forged approval or a forged owner | the server accepts Allow from the owner's session only; the recipient connects only after a `ready` signed by a key certified by the owner's identity key for this request id; the signaling policy admits the two members of the request only |
| T94 | Replay of a session key or certificate | the certificate names one request id and expires after 10 minutes; `sid` and counters as in 5B |
| T95 | A modified recipient app lies about `opened` and `closed` or keeps the photo open | not preventable; the record's opened and closed times come from the recipient's reports; the owner's own `sent_at` and `closed` reports bound what the recipient can claim ("sent, opening not confirmed"); the owner's 5 minute `stop` and the revoke `stop` are sent, not enforced (brief Section 6); since migration 0006 a close reported after the limit is recorded at `opened_at` plus 5 minutes and the record marks an end the owner did not report (D-101) |
| T96 | A third user on the channel | the `view:` policies call `view_topic_allowed`, which admits the owner and the requester of a `pending`, `allowed` or `viewed` request and answers false for any other topic (T2) |
| T97 | Unsolicited pushes to a phone | `wake` is gone; a push needs an active share, an accepted contact and the recipient's session, one per minute per share (T2); a blocked or unknown person reaches the phone through one contact request only, with one share and one push while it is pending, and at most 20 contact requests a day (brief acceptance 9) |
| T98 | A changed profile key | compared with the recorded key before sharing (the `find_profile` call), before showing a request and before asking; the user must confirm a change (P5C-21); the first contact trusts the server once (T64 stays) |
| T99 | Learning that one was blocked | the sharer sees `declined` and `not_available` in both cases (D-085) |
| T100 | The owner's phone after the approval screen opens | the scaled bitmap and the session key live in the process from the approval screen on, the copy after Allow, all for at most 10 minutes, also after a lock once Allow was tapped; before Allow a lock wipes them; a compromise of the device in that window exposes that one photo, not the vault |
| T101 | Request record as a tracking surface | the server operator sees who asks whom and when; the same as T65 with more rows; nothing is added about content |
| T102 | A revoke that the server never receives | the phone refuses first; the server rows stay `pending` until `missed`; the recipient sees the share until the server learns; retried at every unlock; erase and a sign-in without a record call `revoke_all_shares` so a lost record cannot leave a share active |
| T103 | Two requests at once on one share | `request_claim` locks the share row; the second waits and meets the one-minute rule (T2 cannot provoke the race; reasoned from the SQL) |
| T104 | Reading the tables around the functions | no grant of any kind for `anon` or `authenticated` on the three tables and row-level security on with no policy; every read is a function with a fixed column list (T2 `ShareAccessTest`, Milestone C script) |

Residual: the limits of brief Section 6; Supabase and Google see metadata and timing;
polling every 5 s while waiting is visible to the server as such; the alphabet of the
view code gives 887 million codes, fine for one owner's record, not a secret;
`view_topic_allowed` tells a caller who holds a request id whether that id is one of
theirs and live.

## 16. Developer setup (Milestone C) and the handover items for Milestone D

| Step | Values |
|---|---|
| 1 Review `supabase/migrations/0004_sharing.sql`, then run it in the SQL editor | none; it drops the `wake` objects and the `pair_*` policies, so deploy step 2 before any device test |
| 2 Create `request-view` from `supabase/functions/request-view/index.ts`, "Verify JWT" off; delete `wake` | the five existing secrets suffice |
| 3 Third test user C (email and password) in Authentication; `TEST_USER_C`, `TEST_PASSWORD_C` in `android/secrets.properties` | the Before User Created hook allows email users created in the dashboard, as A and B were; the Milestone C script reports the C checks as not run without it |
| 4 Milestone C check: `python -I build/p5c1/c-check.py` | about 6 minutes, of which 5 are the real `missed` wait; `--ten` adds a 10 minute wait for the `allowed` to `failed` rule; `--quick` skips both waits and reports them as not run. The contact-request checks need no row between A and B (and A and C): the first run after the migration has none; before a rerun, truncate the three tables in the SQL editor, or the script reports those checks as not run |
| 5 `TURN_HOST` check before device tests | `python -I build/p5c1/turn-check.py` (the 5B script moved) |
| 6 (Milestone E) Run `supabase/migrations/0005_view_end.sql` in the SQL editor | replaces `requests_settle` and `request_settle_one` only (D-100); run on 2027-01-01 before the swapped T3 steps |
| 7 (closing round) `supabase/migrations/0006_view_end_cap.sql` | written, reviewed, tested locally and deployed by the developer (D-101); replaces `report_closed` and ends the rows recorded longer than 5 minutes |

Before the CP-8 removals in Milestone D (D-099, change 18): copy `build/p5b/*.sh`,
`build/p5b/*.py` and the 5B debug sources (`ServingKey.kt`, the `connect=` and `serve_*`
branches of `DebugVideoProbes.kt`, `Sessions.kt` as of `d007e74`) to
`D:\pv-phase5b\archive` with a short README naming the commit. They are needed for the
mobile-data tests before launch. Milestone D also writes one watermarked sample from the
synthetic fixture photo (change 19) and reports its path.

## 17. Checkpoint items

Approved by the developer on 2026-12-31 with the nineteen changes of Section 3.1.

| ID | Item | Decision |
|---|---|---|
| CP-1 | Defaults P5C-11 to P5C-22 as refined here: the copy (8.3), the watermark (8.3), first contact and blocking (5.2, D-085), the request record and signature (5.1, 6.2), the outcomes, waiting and cancel (4.2, 5.3), the session key (8.4), the live view framing (7.3), the retry window as "until `opened` or 10 minutes" (D-084), the share record (9), changed key (8.7), `wake` replaced by `request-view` with actions (6) | approved with changes 3 to 7, 9 to 17 |
| CP-2 | `missed` applied on read instead of a scheduler (D-083) | approved; no function moves time (change 8) |
| CP-3 | Topic per request `view:<id>` instead of the 5B pair topic (D-076) | approved; policies through a helper (change 2) |
| CP-4 | Core additions `pv_vault_record_*` and `destroy_files` removing every `*.pvo` beside `vault.key` (9) | approved |
| CP-5 | The recipient polls `request_state` while waiting and the approval screen polls while it waits (no Realtime database subscription) | approved; both every 5 s (change 15); Phase 6 item |
| CP-6 | A third email test user for T2 (D-089) | approved; the developer creates it before Milestone D |
| CP-7 | `shares.recipient_id` and `view_requests.requester_id` without foreign keys, handles snapshotted (5.1) | approved |
| CP-8 | Removal of the debug serving key, `wake`, `connect=` and the 5B cells scripts from the active set (8.4, 12) | approved; archive first (change 18) |
| CP-9 | Version 0.11.0 | approved |

Milestone C ends with a second stop: the SQL, the function and the check script are
written and the developer reviews the SQL before deploying anything.

## 18. Seams for 5C2 and later

- `shares.kind` is `photo`; 5D adds `video` and streams segments on the same channel
  with its own framing after the `answer`.
- `profiles.plan` is unread by 5C1; the free-plan contact rule of 5C2 goes into
  `create_share` (a count per owner) and the inbox.
- `view_requests` can take `expires_at` and `max_views` columns on `shares` for the
  premium controls; `answer_request` is where they are checked.
- The recipient viewer is where screenshot and recording detection (Android 14 and 15
  callbacks) plug in; the `opened` message can carry a detection flag to the owner.
- `request-view` actions are a switch; 5E adds none (external share is offline).
- Developer requests from the Milestone E device tests (2027-01-01), for the UI/UX
  stage, not built here: (1) a notifications entry point in the app instead of a screen
  that opens by itself: a marker with the count of what is waiting, a list of the pending
  requests, new shares and contact requests (the unlock already fetches
  `my_pending_requests`, `shared_with_me` and `my_contacts`), and the approval screen
  opened from the list one request at a time; today several pending requests are shown
  one after another with no list and no count; this changes the route of D-087 for the
  unlocked case. (2) Seen in step 7 of T3: a recipient who
  waits untouched is idle-locked after 5 minutes, and the waiting screen cancels the
  request about 2 s before the server marks it `missed`, so an untouched phone records
  `cancelled`; done in the closing round: the two screens hold the idle timer while in
  front (D-102).
- Developer request (2027-01-01): the idle lock time (5 minutes, `LockController.idleTimeoutMs`)
  becomes a user setting with that default; a settings item for the UI/UX stage.
- The 5 minute view limit is P5C-4 and is fixed in 5C1. A view length chosen at share
  time belongs with the 5C2 view controls (expiry, view limits, view once, hold to view).
  Video (5D) is streamed by segment and a fixed 5 minutes cannot hold for it: the cap
  there comes from the clip's length, or the recipient asks again when it runs out; to
  be decided in the 5D design (developer question of 2027-01-01).
