# Phase 5C1 test report

Date: 2027-01-01. Format per `PHASE5C1_BRIEF.md` Section 12. Every result below comes from
a command that was run and a log line that was read; a check that was not run says so.
Measured values are marked with the run tag of their log under `build/p5c1/` (not
committed); everything else is design reasoning. No token, key, FCM token, ICE
credential, SDP body, IP address, PIN or email address appears here; the log lines carry
timings, reason words, candidate types and the first eight hex digits of ids only.

## Status

**Photo sharing with approval works on the two devices on Wi-Fi.** The Xiaomi as owner
and the emulator as recipient went through the whole T3 checklist of design Section 13:
contact request, share, view with the app open, in the background, locked with the screen
off, and swiped away, deny, missed after the real 5 minutes, revoke while waiting and
while viewing, lock right after Allow, the 5 minute limit, block, bad signature, the
record compared with the actions, black screen captures, `leak_scan` on both, and one
share and view with the benchmark build. The roles were then swapped for share, view,
deny, revoke while viewing, lock after Allow, a long view with the MIUI recorder and a
screenshot, and block. Every request made appears in the owner's record with the
outcome that matches what was done. T2 after the last app-code change: 155 tests, two failures read from the log, neither in the app, the two classes 4 of 4 on one rerun (T2 section).
T1 was not rerun in Milestone E: the core did not change after Milestone D (22 of 22
there).

Two faults were found in the swapped run and fixed before the last T2 (D-100): the
recipient viewer reported its close to whichever request session was current, and a
`viewed` row whose two close reports never arrived read as "viewing now" for good. The
watermark got the look the developer settled after the Milestone D sample (design 8.3,
D-080); the date is no longer in it (P5C-12 replaced).

Mobile data stays untested (brief Section 6). The emulator reads its network as
`cellular` in the path words below; it is the host PC's Wi-Fi.

## Environment

| Component | Version or value |
|---|---|
| Core | as Milestone D (C++20, libsodium; record functions of design Section 9); no change in Milestone E |
| Android | app 0.11.0 (code 11); Kotlin, AGP 8.9.3, Gradle 8.11.1, compileSdk 36, minSdk 28, targetSdk 35 as 5B; JDK `D:\tools\jdk-21`; lint 0 errors, 129 warnings (`build-e-fix.log`) |
| Server | Supabase project of 5A; migration `0004_sharing.sql` and, from 2027-01-01 19:5x, `0005_view_end.sql` (run by the developer in the SQL editor); Edge Function `request-view`, "Verify JWT" off; `wake` deleted in Milestone D |
| Relay | the 5B Pion TURN server on the PC, started for the session; `turn-check.py` passed before the first step (credential shape, IPv4 literal, equal to the Wi-Fi address, allocation ok) |
| Owner phone | Xiaomi 2201116SG, MIUI 14, debug 0.11.0 over the vault of 80 synthetic objects, then the benchmark build for the last step, then debug again; Wi-Fi on (it was off at the start of the session and was enabled from adb), mobile data on; the system screen timeout was raised from 10 to 30 minutes for the swapped run and restored at the end |
| Recipient | emulator Pixel_8_API_35, fresh vault, signed in as the test handle, notifications granted, device registered |
| Test users | the T2 users A, B and C of Milestone C in `android/secrets.properties` |

## Architecture changes in Milestone E

1. **Watermark** (`ShareCopy.kt`, design 8.3, D-080): text `@<handle>  <view code>`,
   regular weight, every size relative to the long side of the copy (for 2560 px: 40 px
   text, rows 230 px apart, 110 px between repeats, every second row shifted by half a
   repeat, 30 degrees), white at alpha 56 over a black edge at alpha 48 offset 1 px. The
   placement routine is shared with the test, which reads the code boxes from it.
2. **Viewer bound to its session** (`RequestActivity.kt`, `RecipientViewerActivity.kt`,
   `Sessions.kt`, design Section 10, D-100): the hand-over to the viewer carries the
   session with the copy; `opened`, `closed` and the stop callback go to that session
   only. Before, the viewer used the process-global current session.
3. **Viewing with no end settled by time** (`0005_view_end.sql`, design 5.6, D-100): a
   `viewed` row with no `closed_at` 5 minutes after `opened_at` reads as ended at
   `opened_at` plus 5 minutes.

## Server objects as deployed

Migration `0004_sharing.sql` (tables `contacts`, `shares`, `view_requests`, `devices`
grants, the functions of design Section 5, policies on `realtime.messages`) and the Edge
Function `request-view`, both checked by the Milestone C script (190 of 190,
`c-check-2.out`). Migration `0005_view_end.sql` replaces `requests_settle(uid)` and
`request_settle_one(request)` with the third rule and nothing else; the developer ran it
on 2027-01-01 before the swapped deny step. **Not checked by a script**: the rule needs
a `viewed` row that both apps stop reporting, which no later T3 step produced; the row
it was written for (`9e18716c`, below) was ended by a late report before the migration.

## T1 (Windows)

Not rerun in Milestone E: no core change. Milestone D: 22 of 22 in both configurations
(`t1d-*.log`).

## T2 (emulator)

Full run after the last code change (`t2-only.sh e-final`, `t2-e-final.log`,
`t2-e-final-results.xml`, emulator logcat `t2-e-final-logcat.txt`): **155 tests, 2
failures, 1 skipped** (the skip is `LockBoundKeyTest.lockBoundKeyWorksWhileUnlocked`, the
emulator has no lock-bound key, as in every earlier run), 958 s. Milestone D had 153
tests; `ShareCopyTest` grew from 4 to 6. Every new 5C1 class passed in this run except
the one case below: `ShareServerTest`, `RequestStateTest`, `ShareAccessTest`,
`RateLimitAndBlockTest`, `SignedMessageTest` (with `SessionCertTest`), `ShareCopyTest` 6
of 6, `ShareRecordTest`, `RequestReceiverTest`, `LoopbackViewTest` 1 of 2.

| Failure | Cause read from the log | Class |
|---|---|---|
| `LoopbackViewTest.wrongAnnouncedHashIsAMismatch`, 0.117 s, `assertTrue` at line 115 (`owner.send(copy) >= 0`) | The test waits for the recipient's channel-open callback only; the first test of the class waits for both sides. The logcat shows `recipient channel: open` at 20:29:49.171 and `owner channel: open` at 20:29:49.174, and the send ran between them, so `PeerSession.send` answered -1 because the owner's channel was not yet `OPEN`. A race in the test, won in the Milestone D runs 1 and 3 (0.082 s and 0.138 s), lost here by 3 ms. The code under test is not involved (`PeerSession` did not change in Milestone E). | test fault |
| `VideoCaptureTest.recordPlayStopsAndOrphans`, `CAMERA_ERROR` with 0 frames on the capture-screen recording with audio on | The same goldfish camera refusal as Milestone D runs 3 and 4, 5A and Stage 3E: `Camera3-Stream: finishConfiguration: Unable to configure stream 3 queue: No such device (-19)`, `CameraDeviceClient: endConfigure: Error configuring streams: Broken pipe (-32)`, CXCP `CAMERA_ERROR (3)` at 20:36:45.7 while the audio capture had started (`audio_frames=4`). The five scripted recordings before it in the same test (muted, lock, LOW_STORAGE, ENCODER_ERROR, QUEUE_FULL) all produced frames and segments. | emulator camera |

After the causes were read, the developer said to fix any bug found. The test got the
missing wait for the owner's channel (one line in `LoopbackViewTest.kt`), and the two
classes ran once (`t2-class.sh e-rerun`, `t2-e-rerun-results.xml`): **4 of 4 passed**,
`wrongAnnouncedHashIsAMismatch` 0.185 s, `recordPlayStopsAndOrphans` 123 s with the
camera accepting the stream this time. Every test of the suite has therefore passed in
the final run or in this rerun; no test failed for an app-code reason. The app code did
not change after the full run.

## T3 (Xiaomi owner, emulator recipient)

Tables truncated by the developer at the start, so the contact step began from no row.
Share `7d0aa6a7` for steps 1 to 8, `cb7f7ea4` for 9, `ab6c4c9c` for 10 to 12,
`baef520a` for 13, `d1767063` for the benchmark step. Run tags in the first column.

| Step (tag) | What was done | Log evidence | Record |
|---|---|---|---|
| 1 contact (`E1-*`) | owner typed the handle on the share screen; emulator `inbox`, `contact=accept` | `share: created 7d0aa6a7 contact pending (new request)`, `push sent`; emulator `contact @drulz pending`, then `accepted`, share listed | contact `accepted` |
| 2 view, app open (`E2-*`) | owner tapped Allow | owner `receipt=273 ... duration=2916 ... path=wifi:relay/srflx udp relay-udp outcome=viewed`; emulator `copy verified at 82225 ms, attempts 1`, `viewer: opened 1080x810`, `outcome closed` | `80047a3b viewed, 0:03`; share asked 1 viewed 1 |
| 3 background (`E3-*`) | Home, notification tapped, PIN, Allow | `inbox: notification posted`; owner `outcome=viewed`; emulator `outcome=closed` | `84231a3d viewed, 0:03`; asked 2 viewed 2 |
| 4 locked, screen off, first try (`E4-*`) | power off with the app in front; the developer saw no notification on the lock screen | phone: push at 18:02:40.299, `inbox: notification posted` 9 ms later, channel importance HIGH, visibility public, 0 blocked; nobody answered; the emulator idle-locked at 5 minutes and its waiting screen cancelled | `27f34efa cancelled` (kept as a result, see Findings 1 and 2) |
| 4 retry (`E4b-*`) | same; the developer woke the screen and reached Allow in 43 s | owner `outcome=viewed`; emulator `outcome=closed` | `52fb1186 viewed, 0:03`; asked 4 viewed 3 |
| 5 swiped away (`E5-*`) | app swiped from Recents; notification, one wrong PIN, PIN, Allow | push started the dead process; owner `outcome=viewed` (`receipt=604`) | `b6fb0668 viewed, 0:03`; asked 5 viewed 4 |
| 6 deny (`E6-*`) | owner tapped Deny | `view: wiped 32a511bf (denied)`, `approval: Denied`; emulator `request: failed denied`, `outcome=denied 17303 ms` | `32a511bf denied` |
| 7 missed (`E7*-*`) | owner did nothing for 5 minutes | first try `too_soon` (my sequencing, under a minute after step 6); second try `cancelled` by the emulator idle lock at 302 s (Finding 2); third try with the emulator tapped once a minute: `request: failed missed`, `outcome=missed 303464 ms` | `f0f5dc4e missed` |
| 8 revoke while waiting (`E8*-*`) | owner tapped Revoke share on the approval screen | first try unanswered while the developer was away: `missed`; redo: emulator `request: failed cancelled`, then `view: no share 7d0aa6a7` (share gone from the inbox) | `77327b1e cancelled`; share `revoked` |
| 9 revoke while viewing (`E9-*`) | `revoke=cb7f7ea4` by script 5 s after the viewer opened | owner `outcome=revoked duration=6148`; emulator `viewer: closed (stopped) after 6125 ms`; close 0.8 s after the revoke command | `02117c59 viewed, 0:06`; share `revoked` |
| 10 lock after Allow (`E10-*`) | Allow, then the power button at once | `view: allowed 8cea8837 copy 658460 bytes`, `lock: locking (screen off)`; `sent=15636 opened=15868 duration=2993 outcome=viewed` | `8cea8837 viewed, 0:03` |
| 11 limit (`E11-*`) | Allow; `view_hold_ms=330000` | owner `duration=300421 outcome=limit`; emulator `viewer: closed (stopped) after 300432 ms`; screencaps `E11-viewer-1.png` and `-2.png`: every pixel of the window area black, only the status bar rows 49 to 84 and the navigation handle rows 2364 to 2373 lit | `caa82d37 viewed, 5:01` (the record time includes the 0.6 s between the limit and the close report) |
| 12 block (`E12-*`) | `contact=block:drulz_emu` by script | emulator inbox `contact @drulz declined`, `share: refused not_available`, `view: no share ab6c4c9c` (the revoked share is gone from its list, so the 403 of the table is not reached from the app); no row written | both shares of the pair `revoked` |
| unblock, new share (`E13-unblock-*`) | `contact=unblock`, `share=drulz_emu:<object>` | `accepted`, `share: created baef520a` | |
| 13 bad signature (`E13-badsig-*`) | emulator `view_badsig=baef520a` | phone `inbox: receipt 21386555 ok`, `approval: 21386555 signature failed, not shown`; the first push arrived 32 s late and the repush was dropped as a duplicate; the row was left; the emulator idle lock cancelled it at 302 s | `21386555 cancelled` (the table expects `missed`; Finding 2) |
| 14 record (`E*-record`) | `shares`, `requests=` after each step | 7d0aa6a7: 10 rows, 4 `viewed`, 1 `denied`, 3 `cancelled`, 2 `missed`, repeat count 1 on the `too_soon` pair; cb7f7ea4 1 row; ab6c4c9c 2 rows; baef520a 1 row | counts equal to the actions |
| 15 captures | emulator `screencap` during step 11 (above); the MIUI recorder and screenshot in the swapped run (below) | | |
| 16 `leak_scan` (`E16-*`) | both devices | phone `leak_scan: 0 findings, 98 files scanned`; emulator `0 findings, 15 files scanned`, MediaStore rows owned by the app 0 | |
| benchmark (`B1-*`) | benchmark APK installed over the debug one; owner shared by hand, tapped Allow | `share: created d1767063 contact accepted`; `663887 bytes sent`, `duration=3007 path=wifi:relay/srflx udp relay-udp outcome=viewed`; emulator `copy verified at 45894 ms`, `outcome=closed` | `916e52ff 20:23:48 viewed, 0:03`; share asked 1 viewed 1 (`E17-final-record`) |

Both log fixes of Milestone D hold: the owner's result line carries `receipt=<ms>` in
every run above, and the emulator's scripted line reads `outcome closed` (step 2 and on).

## T3 with the roles swapped (emulator owner, phone recipient)

The contact was already accepted in both directions and was not requested again. Shares
`368afcb8` and `fa2aad1f` from the emulator's one photo. The emulator owner runs with
`approve=allow` or `approve=deny` scripted; the developer works the phone.

| Step (tag) | What was done | Log evidence | Record (emulator `requests=`) |
|---|---|---|---|
| share (`S1-*`) | emulator `share=drulz`; phone `inbox` | `share: created 368afcb8 contact accepted`; phone lists it | |
| view (`S2-*`) | phone `view=368afcb8`, owner scripted Allow | owner `receipt=262 ... duration=2847 path=wifi:srflx/host udp outcome=viewed`; phone `outcome=closed 9843 ms` | `15eacf25 viewed, 0:03`, repeat count 1 (the deny below came within a minute) |
| deny, first build (`S3b-*`) | started while the phone's earlier 2 minute view was still open and the owner app had been force-stopped by the runner | phone: the old viewer closed `left` 19:39:48, the new request 19:39:50, at 19:39:51 `report_closed failed -> not_open` and `closed_before_open`; the owner denied it normally | `3b8ac1b6 denied`; `9e18716c viewed` with no end (Findings 3 and 4, fixed, D-100) |
| deny, fixed build (`S3d-*`) | phone `view=`, owner scripted Deny | phone `request: failed denied`, `outcome=denied 9370 ms` | `0f52ccf8 denied` |
| revoke while viewing (`S4-*`) | owner Revoke share tapped on the emulator during a 2 minute view | owner tap 20:07:34.06, phone `viewer: closed (stopped) after 12920 ms` at 20:07:35.37: 1.3 s; owner `outcome=revoked duration=12976` | `34d0969e viewed, 0:13`; share `revoked` |
| lock after Allow (`S5-*`) | share `fa2aad1f`; scripted Allow, then the emulator locked | owner `sent=4656 opened=4924 duration=9834 outcome=viewed`; phone `closed (hold) after 10001 ms` | `032cedf5 viewed, 0:10` |
| long view, recorder, screenshot (`S6b-*`) | `view_hold_ms=330000`; the developer ran the MIUI screen recorder about 20 s, took a screenshot, then left the viewer at 4:15 | owner `duration=254710 path=wifi:relay/host udp relay-tcp outcome=viewed`; phone `viewer: closed (left) after 254843 ms`; the developer reports the recording black and the screenshot refused | `2b80b336 viewed, 4:15` (the 5 minute limit itself was measured in step 11 above and not repeated) |
| block (`S7-*`) | emulator `contact=block:drulz`; phone `share=drulz_emu`; emulator `contact=unblock` | emulator `blocked`, both shares `revoked`; phone `share: refused not_available`, inbox `contact @drulz_emu declined (asked by me)`; unblock `accepted`, the phone's share `baef520a` listed again | |

## The record compared with the actions

Owner record of the Xiaomi (`E16-phone-leak`, `S7-phone-blocked`): `7d0aa6a7` asked 10
viewed 4 revoked; `cb7f7ea4` asked 1 viewed 1 revoked; `ab6c4c9c` asked 2 viewed 2
revoked; `baef520a` asked 1 viewed 0; `d1767063` asked 1 viewed 1 (`E17-final-record`). Every row's outcome
is the one in the tables above; no row is missing and none is extra. Owner record of the
emulator (`S7-emu-record`): `368afcb8` asked 5 viewed 3 revoked with the five rows of the
swapped table, `fa2aad1f` asked 2 viewed 2 revoked with its two rows.

Row `9e18716c` (the view of the swapped deny step's first try) reads `viewed, 6:45`: it
was left with no end when the phone's close report reached the wrong session, and was
ended at 19:44 by a late report that the logcat buffer no longer held when it was read;
the likeliest source is the phone's old session finishing a delayed `report_closed`.
Recorded as such, not measured.

## Time from Allow to the photo shown

Measured from the owner's `view: allowed` line (Allow tapped, the copy already prepared
at receipt) to the owner's `view: opened at` line (the recipient's `opened` report
received), owner clock.

| Run | Owner | Path (owner side) | Allow to shown |
|---|---|---|---|
| E2 view open | Xiaomi | Wi-Fi relay | 3.5 s |
| E3 background | Xiaomi | Wi-Fi direct (host) | 10.6 s |
| E4b locked | Xiaomi | Wi-Fi direct | 3.5 s |
| E5 swiped away | Xiaomi | Wi-Fi direct | 3.6 s |
| E9 revoke while viewing | Xiaomi | Wi-Fi direct | 9.0 s |
| E10 lock after Allow | Xiaomi | Wi-Fi direct | 3.0 s |
| E11 limit | Xiaomi | Wi-Fi direct | 3.5 s |
| B1 benchmark | Xiaomi | Wi-Fi relay | 3.7 s |
| S2, S4, S5, S6b | emulator | Wi-Fi direct, relay in S6b | 3.3 to 3.6 s |

The two slow runs spent the time between `channel open` and `opened`: in E3 the copy
was sent at 69.8 s and the recipient reported opened at 77.2 s (7.4 s from open to the
hash verified on the emulator's side); in E9 5.5 s. Both were direct-path runs on the
emulator as recipient; the relay runs did not show it. Not investigated further; the
5B measurements saw the same spread on direct paths.

## Copy size and memory

| Copy | Source | Sent size |
|---|---|---|
| landscape 2560 by 1920 (E2) | 3264 by 2448 | 501 020 bytes |
| portrait 1920 by 2560 (E10, E11) | 2448 by 3264 | 658 460 bytes |
| portrait 1920 by 2560 (B1, another photo) | 2448 by 3264 | 663 887 bytes |
| emulator's photo 1080 by 1440 (S2 to S6b) | the emulator camera capture | about 0.5 MB (`S*-emu-owner`) |

Memory on the recipient was not measured in this milestone. The copy lives in the
hand-over object and the viewer's bitmap; `leak_scan` on both devices found no file and
no MediaStore row of the app (step 16), and the copy is wiped on Deny (`view: wiped`).

## Limits (brief Section 6) and what the run added

- Requests, their times and the answer are recorded by the server; opened and closed
  times come from the apps, and a modified app could report them wrongly or refuse to
  close. Migration 0005 bounds an unreported close at 5 minutes after opening (D-100).
- A second phone filming the screen cannot be prevented; the watermark (handle and view
  code in the pixels, no metadata) traces such a copy to the view. MIUI's own recorder
  and screenshot are blocked by the secure window flag (S6b, developer observed).
- Revoking stops future views and closes the open one (0.8 s and 1.3 s measured, steps 9
  and S4, against the 2 s of the brief); it cannot take back a copy filmed earlier.
- Mobile data stays untested until launch preparation.
- A recipient left untouched idle-locks after 5 minutes and cancels its own waiting
  request about 2 s before the server would mark it `missed` (Finding 2).
- A handle of only wide letters can miss the view code in some one-third crops of a
  portrait copy (2535 of 34454 crops measured on the host replica; design 8.3).
- `refused_revoked` is not reachable from the app: a revoked share leaves the recipient's
  list, so the scripted `view=` answers `no share` before any request is sent. The server
  path is covered by T2 `RateLimitAndBlockTest` and the Milestone C script.

## Findings

1. **MIUI lock screen notification, screen off (step 4, first try).** The app posted
   the notification 9 ms after the push on the channel of importance HIGH with public
   visibility, and the system settings allow lock screen notifications, but the
   developer saw nothing on the lock screen. The retry with the same setup worked. The
   per-app MIUI switch "Lock screen notifications" could not be read from adb and the
   developer did not report its state. Kept as an observation; no code change.
2. **Idle lock cancels before `missed` (steps 4, 7, 13).** The emulator's idle lock
   counts from the last touch, the server's `missed` from the request time 1.8 s
   later, so an untouched recipient records `cancelled`. Recorded in design Section 18
   as a developer request (restart the idle timer while a request is pending); step 7
   was measured with the emulator touched once a minute.
3. **Viewer close on the wrong session (swapped deny, first try).** Fixed: the
   hand-over carries the session and the viewer reports to it only (D-100).
4. **Viewing with no end (same run).** Fixed by migration 0005 (D-100); the rule
   itself is not yet exercised by a run (see Server objects).
5. **Watermark crop test with the widest handle** (Part 1): 2535 of 34454 portrait
   crops without a whole code; the developer chose to keep the geometry, test with
   ordinary letters and state the limit (design 8.3).

## Acceptance checklist (brief Section 10)

| # | Criterion | Result |
|---|---|---|
| 1 | Existing T1 and T2 pass; emulator timing cases investigated from the log | T1 22 of 22 at Milestone D, no core change since; T2 155 tests, 2 failures read from the log (a test race, fixed in the test; the goldfish camera refusal), the two classes rerun once 4 of 4 |
| 2 | No photo data leaves the owner's phone without an Allow for that request | every `bytes sent` line follows a `view: allowed` of the same request id; Deny wipes the copy (`view: wiped ... (denied)`, step 6); the bad-signature request was not shown and nothing was prepared for it (step 13); the blocked and revoked cases never reach the owner (steps 8, 12, S7) |
| 3 | Every T3 request in the owner's record with the right count, time and outcome, including after a revoke | The record compared with the actions: 14 rows on the Xiaomi's shares, 7 on the emulator's, each matching; revoked shares keep their rows and `asked` counts (`7d0aa6a7 asked 10 viewed 4 revoked`) |
| 4 | Clients cannot insert, change or delete record rows directly | T2 `ShareAccessTest` (42501 on every direct statement by A, B, C and anon) and the Milestone C script; unchanged by 0005 |
| 5 | A revoke closes an open view within 2 s and blocks later requests | 0.8 s (step 9) and 1.3 s (S4); after a revoke the share is gone from the recipient's list (step 8) and the server answers `refused_revoked` (T2, Milestone C) |
| 6 | The recipient holds the photo in memory only; `leak_scan` finds nothing | emulator `0 findings, 15 files scanned`, MediaStore 0; phone as recipient `0 findings, 98 files scanned` (step 16) |
| 7 | The copy has the watermark in its pixels and no metadata | `ShareCopyTest` 6 of 6: no APP1, no EXIF tag or thumbnail, 3.8 percent of sampled pixels differ by more than 24 levels, the text `@<handle>  <code>`, every one-third crop of three shapes holds a whole code; samples `watermark_sample.jpg`, `watermark_white.jpg`, `watermark_yellow.jpg`; darkest mark pixel on white after JPEG 85 and half scaling 205 of 255 |
| 8 | No key that can serve a photo on disk outside the vault; the debug serving key and `wake` are gone | Milestone D removals (CP-8); `Upgrades.cleanServingKey` removes the 5B key on first start; the session key lives in memory for one request (design 8.4); `RequestReceiverTest` answers `unknown type` to a `wake` push |
| 9 | A blocked or unknown person cannot push except through one contact request | block: `share: refused not_available`, `view: no share` (steps 12, S7), no row; `RateLimitAndBlockTest`; one contact push per pending request (Milestone C review 3) |
| 10 | Threat model Section 15 and the limits of Section 6 written | `docs/THREAT_MODEL.md` Section 15 (T90 to T99, residual risks); the limits in design Section 15 and the Limits section above |
| 11 | Measured facts separated from assumptions | every measured line carries its run tag; the record row `9e18716c`, the MIUI switch and the unexercised 0005 rule are marked as not measured or not run |

## Closing round (2027-01-01, after acceptance)

Migration `0006_view_end_cap.sql` (developer) caps a late `report_closed` at `opened_at`
plus 5 minutes (D-101); the record reads an end the server wrote at the limit without the
owner's report as "5:00 at most, end not reported"; the idle lock holds while the
recipient's waiting screen or viewer is in front (D-102). `RequestStateTest` 7 of 7 with
the new checks (`t2-f-close2`): a close within the limit keeps its own time and
`closed_by_owner`, and rows at the limit read as described. Device check (`F-missed`):
an untouched emulator recipient, phone owner not answering, ended `missed` at 304 s with
the idle timer held for the whole wait and released when the screen closed; Finding 2
above is closed by D-102. The 0006 cap itself is covered by the developer's local and
live tests, not by a run here.

## Devices after Stage 5C1 Milestone E

- Xiaomi: debug 0.11.0 (build of 19:52 with D-100), the vault of 80 synthetic objects
  kept, signed in as the owner handle, notifications granted, Wi-Fi on, mobile data on,
  system screen timeout restored to 10 minutes.
- Emulator: after the final T2 run the runner has reinstalled the debug build with a
  fresh vault; the recipient handle and its device row stay on the server.
- Server: the three sharing tables hold the rows of this report (truncated once at the
  start); migration 0005 deployed.
- PC: relay, emulator and Gradle daemons stopped at the end of the session.

## Files changed

- `android/app/src/main/java/com/privatevault/app/ShareCopy.kt`: the Milestone E
  watermark look, the shared placement routine and the code boxes for the test.
- `android/app/src/androidTest/java/com/privatevault/app/ShareCopyTest.kt`: the text
  check, the 1 percent differ floor, the white and yellow samples, the crop test.
- `android/app/src/androidTest/java/com/privatevault/app/LoopbackViewTest.kt`: the
  mismatch test waits for both channels before sending.
- `android/app/src/main/java/com/privatevault/app/RequestActivity.kt`,
  `RecipientViewerActivity.kt`, `Sessions.kt`: the viewer bound to its session (D-100).
- `supabase/migrations/0005_view_end.sql`: the settle rule for a viewing with no end.
- `docs/PHASE5C1_DESIGN.md`: 3.3, 5.6, 8.3, 10, 13, 15 (T91), 16, 18, the decision
  table (D-080, D-100).
- `docs/DECISIONS.md`: D-080 reworded, D-100.
- `docs/THREAT_MODEL.md`: T91 without the date.
- `docs/PHASE5C1_PROGRESS.md`: Milestone E log and current state.
- `docs/PHASE5C1_TEST_REPORT.md`: this report.
- `docs/ROADMAP.md`: the 5C row.

## Suggested commit message

```
Phase 5C1: Milestone E device tests and test report

T3 checklist run on the Xiaomi and the emulator in both directions;
watermark look settled (handle and view code, no date, D-080); the
recipient viewer reports to its own session and a viewing with no end
is settled by time (D-100, migration 0005); T2 155 tests after the fix,
the loopback test race fixed in the test.
```
