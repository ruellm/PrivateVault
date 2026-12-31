# Phase 5C1 progress

Working log for Claude Code sessions. Updated after each milestone. Newest state first.
Brief: `docs/PHASE5C1_BRIEF.md` (supplied by the developer).

## Current state (2026-12-31)

Milestones A, B and C done. The Milestone B checkpoint was approved with nineteen
changes (design Section 3.1); the SQL passed two reviews (Section 3.2) and the function
one (three fixes). `0004_sharing.sql` and `request-view` are live, `wake` is deleted,
test user C exists. The Milestone C check script passed 190 of 190 against the deployed
objects, including the real 5 and 10 minute rules (log item 9). Stopped before
Milestone D; the Milestone A trial hooks stay until then.

Helper scripts and results under `build/p5c1/` (not committed): `t1.sh`, `t2-only.sh`,
`t2-class.sh`, `emu-5c1.sh`, `emu-start-window.sh`, `phone-5c1.sh`, `wake.py` (obsolete:
`wake` is deleted), `c-check.py` with `c-check-1.out` and `c-check-2.out`,
`turn-check.py`, `d-all.sh`, `d-check.sh`, `manifest-check.py`.

## Milestone A log (2026-12-31)

1. `git status` clean on `main` at `d007e74` apart from the untracked brief. No device on
   adb at the start: the emulator was booted with a window (`emu-start-window.sh`, 36 s);
   the Xiaomi was attached by the developer when asked.
2. T1 (`t1.sh a`, logs `t1a-*.log`): configure, build and ctest Debug and Release:
   **21 of 21 both**, 0 warnings in either build log.
3. T2 baseline on the unchanged tree (`t2-only.sh a`, `t2-a.log`, `t2-a-results.xml`):
   **119 tests, 1 failure, 0 errors, 1 skipped**, 772 s. The skip is `LockBoundKeyTest`
   (no secure lock screen on the emulator). The failure is
   `VideoCaptureTest.recordPlayStopsAndOrphans`: `record: done reason=CAMERA_ERROR
   duration_ms=0 frames=0`. Emulator logcat (`t2-a-emu-logcat.txt`, 16:56:54): the
   previous capture session (`CameraGraph-39`) was still finalizing when the test's
   recording bound a new one (`CameraGraph-41`); 14 ms after `GRAPH_STARTING` the
   camera service reported "Camera 10 has become unavailable", the surface query
   failed with "No such device (-19)" and the app logged `ERROR_CAMERA_FATAL_ERROR
   (OPENING)` twice. The goldfish camera case recorded in Stage 3F (a new session
   binding while the previous one closes); no 5C1 code is in the APK that ran (the
   trial code was written after the compile). The class is rerun once after the
   cause was read (item 7).
4. Trial code for the two Milestone A measurements, debug build only
   (`android/app/src/debug/.../ShareTrial.kt`; hooks `PvApp.wakeHook`,
   `PvApp.afterUnlockHook`, two action names routed through `VideoProbes.vaultAction`):
   `share_copy_trial[=<hex>]` makes the watermarked copy of the largest photo and prints
   time and memory per step; a wake that arrives while the vault is locked posts a
   high-importance notification whose tap opens the lock screen, and after the PIN the
   vault screen runs `approval_trial`, which prints the time from the notification to the
   screen. The wake comes from the PC (`wake.py`: test user A signs in, looks the handle
   up, calls `wake` once) so the emulator need not be signed in for the trial.
   Results (items 6a and 6b): the copy of the largest photo took 455 ms with a peak of
   +21.4 MB native heap; the notification on the locked phone led through the PIN to the
   vault screen. Both are written up in `docs/PHASE5C1_DESIGN.md` Sections 2.2 and 2.3.
5. Debug build with the trial code (`build-trial.log`): BUILD SUCCESSFUL, 22 s
   incremental, APK 54 362 504 bytes.
6. Phone steps, Xiaomi on adb as `device`, battery 76 %, notifications granted
   (`phone-5c1.sh state`). Trial APK installed over 0.10.0 with `install-debug`, vault
   kept (80 objects). The vault was opened by the developer on the screen.
   a. `phone-5c1.sh actions share_copy_trial A-copy` (`A-copy-phone.txt`): object
      `cf82644b`, 4 509 546 bytes, 2448x3264. Decrypt 195 ms, decode to 1920x2560
      148 ms, watermark 20 ms, encode q85 79 ms (1 049 254 bytes), **total 455 ms**;
      native heap 22.7 to 44.2 MB (**+21.4 MB**) and back to 23.1 MB after recycle,
      PSS +4.8 MB. No APP1 segment in the copy.
   b. The developer switched the screen off (`Dozing`). `log start A-notify`, then
      `python -I build/p5c1/wake.py drulz`: status 200, sid `9c0c087a`. Push received
      19:35:17.409, notification posted 19:35:17.438. The developer woke the phone,
      tapped the notification, unlocked and entered the PIN: `lock: unlocked in 12650 ms`
      at 19:36:46.959, `approval_trial: screen reached ... 89631 ms after the
      notification` (`A-notify-phone.txt`). One unrelated error line from another app on
      the phone was in the logcat buffer and was removed from the saved copy.
7. `VideoCaptureTest` rerun alone after the cause of item 3 was read (`t2-class.sh
   a-video`, `t2-a-video.log`, `t2-a-video-results.xml`): **2 of 2 pass**, 236 s
   (`recordPlayStopsAndOrphans` 107 s).

## Milestone B log (2026-12-31)

1. `docs/PHASE5C1_DESIGN.md` written: Milestone A results (Section 2), decisions D-074
   to D-089, schema, functions, Edge Function, signaling, both phones, the record, test
   plan, failure handling, threat model deltas, developer setup, checkpoint items
   CP-1 to CP-9, seams.
2. Checkpoint presented and approved by the developer with nineteen changes (all
   feasible; two side effects stated: the Realtime policies go through a helper
   because the tables have no select grant, and `missed` and `expired` leave T2 for the
   Milestone C script and T3 because no function moves time). The design was updated
   first: Sections 3 to 8, 10, 12 to 17 rewritten; new decisions D-090 to D-099;
   Section 3.1 maps each change to its place.

## Milestone C log (2026-12-31)

1. `supabase/migrations/0004_sharing.sql`: drops the `wake` objects and the `pair_*`
   policies; `contacts`, `shares`, `view_requests` with no client grant and RLS on with
   no policy; internal helpers (`sharing_caller`, `requests_settle`,
   `share_end_requests`, `share_revoke_row`, `view_code_new`); seventeen client functions
   (`create_share`, `answer_contact`, `my_contacts`, `my_shares`, `shared_with_me`,
   `my_requests`, `my_pending_requests`, `request_state`, `find_view_code`,
   `revoke_share`, `revoke_all_shares`, `report_receipt`, `answer_request`,
   `cancel_request`, `report_sent`, `report_opened`, `report_closed`); five service-role
   claims (`request_claim`, `repush_claim`, `retry_claim`, `cancel_claim`,
   `shared_claim`); `view_topic_allowed` and the `view_receive` and `view_send`
   policies. Follows D-090: a raise only before any write.
2. `supabase/functions/request-view/index.ts`: the five actions of design Section 6.1
   on the 5B function skeleton (bearer check against Auth, service-role rpc, FCM v1
   with the cached service-account token, `device_drop` on `UNREGISTERED`). `cancel`
   pushes at normal priority; `no_device` answers carry the request id for `request`.
3. `build/p5c1/c-check.py` (not committed): about 130 checks against the deployed
   objects with users A and B (and C when configured): the function's own answers,
   every direct table statement refused, contact states, share creation rules, one
   request through its states with both views of `request_state`, the view topic
   helper, deny, cancel, revoke while pending and after Allow, `refused_revoked` and
   the one-minute rule on it, retries up to three, the outsider, both block
   directions, `revoke_all_shares`, and `missed` and `expired` after the real 5
   minutes (`--quick` skips the wait, `--ten` adds the 10 minute `failed` rule).
   Compiles; **not run**: nothing is deployed. Expected run time about 6 minutes.
4. `build/p5c1/turn-check.py` copied from the 5B script for the device tests.
5. Not done, waiting for the developer: SQL review and deployment (design Section 16
   steps 1 to 3), then the check script run.
6. SQL review 1 (developer, local Postgres): nine findings, all reproduced there and
   fixed here. Contacts: block flags per side (`blocked_a`, `blocked_b`) apart from the
   request state (`none`, `pending`, `accepted`, `declined`); rows never deleted; the
   20 per day count on `requested_at`; one push per pending request
   (`pending_push_at`); a share back accepts a pending request. Requests: `report_sent`
   accepted for any row with a view code; `report_opened` by either side, idempotent;
   the owner's `closed_at` wins (`closed_by_owner`); `requests_settle(uid)` and
   `request_settle_one(request)` instead of a table-wide update; `view_topic_allowed`
   in plpgsql with the pattern test before the cast. Design: D-076, D-083, D-085,
   D-092, D-094, D-095 reworded, Section 3.2 added, Sections 4, 5, 7.1, 8.5, 13, 16
   adjusted. `c-check.py` rewritten: one check per review item (review 1, 2, 3, 7 need
   no contact row between A and B, which the first run after the migration has; a rerun
   needs the three tables truncated, otherwise those checks report as not run; review 7
   also needs user C), the outsider checks widened, about 170 checks in all. Compiles; still
   **not run**: nothing is deployed.
7. SQL review 2: approved; the developer deployed the final `0004_sharing.sql` after
   removing the early version (the three tables are empty). Function review: approved
   with three fixes, made: `view_request` pushes (first and repush) at `ttl` 300 s,
   `view_retry` at 20 s; every answer of `request` after the row is written carries the
   request id (also 410, 502, 503), and a throw on the push path answers 502 `push`;
   `view_retry` carries no share id and the receiver will not require one for it
   (design 6.1, 8.1). Type-checked with `tsc --strict` (TypeScript 5 through `npx`,
   cache on D, a four-line Deno shim): no errors. The function is ready to paste;
   `wake` is to be deleted at the same time.
8. Milestone C check run 1 (`c-check-1.out`, 366 s, users A, B and C, tables empty at
   the start): **138 passed, 37 failed, 1 not run** (the `--ten` wait). All nine review
   items passed where their checks ran (1, 2, 3, 4, 5 second report, 7; 6 cascaded),
   and so did `missed` and `expired` after the real 5 minutes, the one-minute rule on
   `refused_revoked`, the retries, and every outsider check. The failures have three
   causes, none of them a server fault found so far: (a) 32 cascade from the script
   itself: the review 1 check has A block and unblock B, and the block revoked the
   share the rest of the run used as S1 (the server did what D-094 says), so every S1
   step met `revoked` or `refused_revoked`; the review 2 block did the same to the
   shares behind "B sees the active shares again"; (b) 3 are 502 `fcm` with
   `INVALID_ARGUMENT`: test users A and B hold `devices` rows with placeholder tokens
   from the 5B `DevicesTest`, so the pushes reach FCM and are refused; the rows were
   written and the request ids returned as designed; (c) 1 is a wrong expectation:
   `my_shares` lists revoked shares, so it is not empty for C after `revoke_all_shares`.
   Nothing changed yet; the causes are reported to the developer first.
9. Script changes approved by the developer (no function change: FCM answers
   `INVALID_ARGUMENT` for a bad payload too, so the device row is kept and the answer
   is 502): the block and decline checks moved to shares nothing later depends on; the
   user C expectation is "no active share"; the test users' device rows are deleted at
   the start (own-row delete grant) and one check registers a made-up token, sees 502
   `fcm` with the request id and the row still `pending`, and removes it again. Check
   run 2 with `--ten` on truncated tables (`c-check-2.out`): **190 passed, 0 failed,
   0 not run, 963 s**. Covered against the live server: every direct table statement
   refused for A and anon; contact request, `pending_contact`, hidden share and
   `not_accepted` while pending; one push per pending request (review 3); decline kept
   through block and unblock (review 1); accept from declined; share back accepts
   (review 7, with C); the whole request flow with both views of `request_state`,
   repush, receipt, Allow with a view code, the owner's `opened` first (review 5),
   `report_sent` after the requester moved the row (review 4, three rows), the owner's
   `closed_at` winning (review 6), `find_view_code`, `my_requests`; deny; cancel; revoke
   while pending and after Allow; `refused_revoked` with the one-minute rule; retries to
   three and `attempts`; the outsider on every function; `missed` and `expired` after
   the real 5 minutes; both block directions and both flags (review 2); block revoking
   shares; `revoke_all_shares`; `allowed` to `failed` after the real 10 minutes; the
   view topic helper for members, outsiders and malformed topics; `no_device` and the
   502 with the request id. Not covered by the script, left to T2 and T3: Realtime
   joins through the policies (needs a socket), real pushes to a device, the signature
   verification (owner app), concurrent requests on one share (T103).
