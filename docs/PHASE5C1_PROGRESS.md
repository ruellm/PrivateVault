# Phase 5C1 progress

Working log for Claude Code sessions. Updated after each milestone. Newest state first.
Brief: `docs/PHASE5C1_BRIEF.md` (supplied by the developer).

## Current state (2027-01-01, Milestone E)

Milestones A to E done. Milestone E ran the T3 checklist of design Section 13 on the
Xiaomi (owner) and the emulator (recipient) and once with the roles swapped, settled the
watermark look (design 8.3, D-080), fixed two faults found in the swapped run (viewer
bound to its session, viewing with no end settled by time; D-100, migration
`0005_view_end.sql`), reran T2 after the fix, and wrote `docs/PHASE5C1_TEST_REPORT.md`.
T1 was not rerun (no core change after Milestone D). Open items from the run are in the
report's Findings and in design Section 18 (developer requests for the UI/UX stage).

Helper scripts and results under `build/p5c1/` (not committed): the Milestone D set plus
`e11-watch.sh`, `s4-revoke.sh`, `s5-lock.sh`, `mark-look.py`, `pv-copy-sample.sh`, the
T3 logs `E0-*` to `E16-*`, `S1-*` to `S7-*`, `B1-*`, the T2 logs `t2-e1`, `t2-e2`,
`t2-e-final`, the samples `watermark_sample.jpg`, `watermark_white.jpg`,
`watermark_yellow.jpg`, and `phone-screen-timeout.orig`.

## Closing round log (2027-01-01, after acceptance)

1. `git status`: only the untracked `supabase/migrations/0006_view_end_cap.sql` from the
   developer (reviewed, tested locally and live; left as it is). It caps `report_closed`
   at `opened_at` plus 5 minutes and ends the rows recorded longer. Recorded as D-101
   (design 3.3, 4.4, 5.6, 13, 16, T95; `DECISIONS.md`; `THREAT_MODEL.md` T95).
2. Record text: `RequestRow` reads `closed_by_owner` (`my_requests` returns the whole
   row; `request_state` has no such column, so the first test run checked it on the
   wrong function and was corrected), `lengthMs()` and `endByLimit()`;
   `ShareDetailActivity.describe` reads "5:00 at most, end not reported" for a `viewed`
   row with `closed_by_owner` false and an end exactly 5 minutes after opening.
3. Idle lock (D-102): `LockController.holdIdle` and `releaseIdle`; `RequestActivity` and
   `RecipientViewerActivity` hold from `onStart` to `onStop`; `touch()` schedules nothing
   while a hold is on; a lock resets the holds. Background and screen-off locks
   unchanged.
4. T2 `RequestStateTest`: the owner-wins test also checks that a close within the limit
   keeps its own time with `closed_by_owner` true and reads "viewed, 0:0x"; a new test
   builds rows at the limit with and without the owner's report and checks the text.
   Build, test APK and lint (`build-f-close.log`): BUILD SUCCESSFUL, 0 errors, 129
   warnings. `RequestStateTest` (`t2-f-close2`): **7 of 7** (the first run, `t2-f-close`,
   failed on the check described above and was corrected).
5. Device check (`F-missed`, both logs): debug build installed on the Xiaomi over its
   vault and on the emulator with a fresh vault (the class run uninstalls it; signed in
   again by taps, key published, device registered). The emulator asked to view the
   benchmark share and was left untouched, the phone dozing with the app not running:
   `lock: idle timer held (waiting)`, `request: fe3dac69 sent at 2656 ms`, no
   `lock: locking (idle)` in the 5 minutes, `request: failed missed`,
   `outcome=missed 304460 ms`, then `lock: idle timer released (waiting)` when the
   screen closed. The phone received the push, posted the notification and, when the
   developer unlocked it during the wait, refused the request with `signature failed,
   not shown`: the emulator's fresh vault has a new identity key that the phone's share
   record has not accepted (design 8.7); the owner was meant not to answer, so the check
   stands. Emulator and Gradle daemons stopped; no relay was needed (no channel opens
   for a missed request). `git status` and `git diff` read; secret scan: nothing.

## Milestone E log (2027-01-01)

1. `git status` clean at `9935b58`. Part 1, watermark: `ShareCopy.kt` rewritten to the
   developer's look (text `@<handle>  <view code>`, no date, regular, sizes relative to
   the long side: 40, 230, 110 px at 2560, half-repeat shift on every second row, 30
   degrees, white alpha 56 over a black edge offset 1 px), with a placement routine the
   test reads code boxes from. `ShareCopyTest`: exact text, differ floor 1 percent
   (3.8 measured), white and light yellow samples, crop test. Readability on white and
   yellow after JPEG 85 and half scaling was read from the sample pixels (`mark-look.py`):
   the code stayed legible at edge alpha 34; the crop test with the widest 20 character
   handle (20 times m) failed on the portrait copy, 2535 of 34454 crops without a whole
   code, confirmed by a host replica with the emulator font (2693): the text is 966 px
   wide and a 640 px crop offers at most 739 px along the text. Reported with two
   options; the developer chose to keep 230 and 110, test with a 20 character handle of
   ordinary letters, state the wide-letter limit, and raise the edge to alpha 48.
   Samples rewritten; darkest mark pixel on white at half size 205 (was 219 at 34).
   `ShareCopyTest` 6 of 6 (`t2-e2`), 0 misses on portrait, landscape and square.
   Design 8.3, 3.3, Section 13, D-080 (design and `DECISIONS.md`), T91 in the design and
   `THREAT_MODEL.md`: no date; P5C-12 of the brief recorded as replaced.
2. Part 2 setup: relay started, `turn-check.py` passed, debug 0.11.0 on both devices
   (the Xiaomi over its vault, the emulator with a fresh vault, signed in, notifications
   granted by `pm grant` after the sign-in left them off, device registered). The
   Xiaomi had Wi-Fi off (requests timed out); enabled from adb, same subnet as the PC.
   The Milestone D share revoked from the phone, then the developer truncated the three
   sharing tables so the contact step started from no row.
3. T3 owner run, steps 1 to 16 and the benchmark build, in the order of Section 13; the
   per-step evidence is the T3 table of the report. Deviations: step 4 first try showed
   no lock screen notification with the screen off (the app posted it; MIUI did not show
   it; retry passed); the emulator idle lock cancels an unanswered request about 2 s
   before `missed` (steps 4, 7 first tries, 13), so step 7 was measured with the
   emulator tapped once a minute; two `too_soon` refusals came from my own sequencing
   under a minute; step 8 first try was unanswered and went `missed`. The scripted
   `view=` on a revoked share answers `no share` before any request, so
   `refused_revoked` is not reachable from the app. The two Milestone D log fixes hold
   (`receipt=<ms>`, `outcome closed`).
4. Swapped run: share, view, deny, revoke while viewing, lock after Allow, long view
   with the MIUI recorder (black) and screenshot (refused), block and unblock. The first
   deny try was started while the phone's previous 2 minute view was open and the owner
   app had been force-stopped by the runner: the phone's viewer close went to the new
   request's session (`report_closed failed -> not_open`, `closed_before_open`), and the
   old view `9e18716c` stayed "viewing now" until a late report ended it at 6:45.
   Reported; the developer said to fix what needs fixing. Fix: `ViewBridge` carries the
   session with the copy, the viewer reports `opened`, `closed` and the stop callback to
   that session only; `0005_view_end.sql` adds the third settle rule. Design 5.6, 10,
   3.3, 16, D-100 (design and `DECISIONS.md`). Build and lint (`build-e-fix.log`):
   BUILD SUCCESSFUL, 0 errors 129 warnings; installed on both devices at 19:52; the
   developer ran 0005 in the SQL editor. The emulator runner's `am start` of a second
   `ScriptActivity` is a no-op while one is in the task, so the owner's revoke was done
   by a uiautomator tap on the Revoke share button (`s4-revoke.sh`).
5. Developer requests recorded in design Section 18: an in-app notifications marker and
   list instead of the approval screen opening by itself (changes the D-087 route for
   the unlocked case), the waiting screen keeping the idle timer alive, the idle lock
   time as a user setting with the 5 minute default, and the 5 minute limit question
   for videos (5D).
6. Benchmark build on the Xiaomi: one share by hand and one view, `viewed`, 3.0 s
   (`B1-*`); debug reinstalled afterwards.
7. Part 3, full T2 after the fix (`t2-e-final`): **155 tests, 2 failures, 1 skipped**, 958 s
   (`t2-e-final-results.xml`, logcat `t2-e-final-logcat.txt`).
   `LoopbackViewTest.wrongAnnouncedHashIsAMismatch` failed at `owner.send` in 0.117 s:
   the test waited for the recipient channel only and the owner channel opened 3 ms
   later (a test race, passed by luck in Milestone D). `VideoCaptureTest.
   recordPlayStopsAndOrphans`: the goldfish camera refused the capture-screen stream
   (`No such device (-19)`, `Broken pipe (-32)`, `CAMERA_ERROR`), as in Milestone D runs
   3 and 4. Reported; the developer said to fix any bug found: the test now waits for
   both channels; the two classes rerun once (`t2-e-rerun`): 4 of 4. No app code changed
   after the full run.
8. Report written; phone screen timeout restored to 10 minutes; relay, emulator and
   Gradle daemons stopped; `git status` and `git diff` read; secret scan of the new and
   changed files: nothing.

## Milestone D log (2027-01-01)

1. `git status` clean at `5801a98`. Archive before the removals (D-099): `D:\pv-phase5b\archive\`
   with `README.md` (names commit `d007e74`), `scripts/` (every `build/p5b/*.sh` and `*.py`),
   `sources/debug/` (`ServingKey.kt`, `DebugVideoProbes.kt`, `ScriptActivity.kt`),
   `sources/main/` (`Sessions.kt`, `Serving.kt`, `MainActivity.kt`, `SignedMessages.kt`,
   `Signaling.kt`), `sources/androidTest/ServerFunctionTest.kt`, `sources/functions/wake-index.ts`.
   Removed (CP-8): `supabase/functions/wake/`, `ServingKey.kt`, `ShareTrial.kt`, the
   `share_copy_trial` and `approval_trial` hooks in `DebugVideoProbes`, the after-unlock
   hook in `LockActivity`, the wake tests in `ServerFunctionTest`, `connect=`,
   `force_relay=1`, `payload_mb=`, `serve_status`, `serve_log_clear`, `serve_key_issue`,
   `serve_key_clear` in `MainActivity` and `ScriptActivity`, `ConnectSession`,
   `ServeSession`, `ServeStatus`, `ServeLog`, `ServingKeys`, `Topics.pair`,
   `nativeIdentityKeypair` and `nativeIdentityAdopt` in the JNI bridge. `Upgrades.cleanServingKey`
   removes the debug serving key files and the Keystore alias `pv_debug_serving` from an
   old install once.
2. Core: `pv_vault_record_store`, `pv_vault_record_load`, `pv_vault_record_remove` in
   `src/vault_core/src/record.cpp` (name `[a-z0-9_]{1,32}`, not `identity`, 1 MiB cap,
   `<name>.pvo.partial` then rename; `PV_ERR_BUFFER_TOO_SMALL` with the length);
   `vault_destroy_files` removes every `*.pvo` and `*.pvo.partial` beside `vault.key`;
   `tests/core/test_record.cpp`. T1 (`t1.sh d`, `t1d-run.out`): configure ok, **Debug
   22 of 22, Release 22 of 22, 0 warnings** in both build logs. JNI: `nativeSessionKeypair`,
   `nativeRecordStore`, `nativeRecordLoad`, `nativeRecordRemove`; `Vault.recordStore`,
   `recordLoad`, `recordRemove`.
3. Sharing: `ShareRecord` (design Section 9, header `PVSHARE1`, JSON, zeroed after each
   write, loaded at unlock and dropped at lock by `PvApp`), `Shares` (lookup with the key
   comparison of 8.7, `create` with the `shared` push, `revoke` record first, `revokeForObject`
   before a delete, `flush` of pending revokes at unlock and vault screen start, `block`,
   `answerContact`, `revokeAllBestEffort`), `ShareActivity` (contacts of the record and a
   handle field, the changed-key question, the notification note once), `SharesActivity`
   ("Shared by me", revoked greyed, find a view code), `ShareDetailActivity` (the record of
   a share with the labels of D-092 and the viewing lengths, Revoke). `AccountService` and
   `SupabaseHttpAccountService` gained the seventeen functions and the five actions of
   `request-view` (`FunctionResult` with status, error word, request id, retry-after);
   a `P0001` refusal maps to `Rejected` with the word as `raisedWord`. Erase: `LockController.preEraseHook`
   calls `revoke_all_shares` before the lock on both erase paths; the sign-in flow calls
   it when the vault has no record (D-093). `ViewerActivity` has Share, and its delete
   revokes first; the scripted `delete_object=` does the same.
4. Inbox, approval, session key, serving: `RequestInbox` (pushes and `my_pending_requests`
   with the `sid`, receipt on a worker, the notification on channel "Requests" when no
   screen can show the request, seen signatures, cancelled ids), `RequestReceiver` (the
   renamed `WakeReceiver`: validates `view_request`, `view_retry`, `request_cancelled`,
   `new_share`), `ApprovalActivity` (handle, photo at screen size, time, count from
   `my_requests`; signature and not-seen check; prepares the scaled bitmap and the
   certified session key on open; Allow, Deny, Revoke share, Stop, the viewing timer;
   polls `request_state` every 5 s; "This share is not on this phone", "A request for
   this photo could not be verified and was not shown"), `SessionKeys` (`pv-cert-2`, 10
   minutes, guarded memory), `ViewSession` (prepare, wipe before Allow, allow with the
   watermark and encoding, serve: join, `ready` every 2 s for 30 s, answer with size and
   hash, send, `report_sent`, `opened` then `report_opened`, the 5 minute timer, `closed`
   or channel loss then `report_closed`, `stop` controls, retry rounds, the result line to
   `ViewLog`), `ServeService` (foreground dataSync, wake lock extended for the view).
   `PvApp` owns the record, the shares and the inbox, routes a request to the approval
   screen when unlocked with a screen in front (`canShowApproval`), posts the neutral
   `new_share` notice otherwise, loads the record after each unlock and revokes everything
   once when a signed-in vault has none.
5. Recipient: `InboxActivity` ("Shared with me": contact requests with Accept, Decline,
   Block; the shares; the contacts with Block or Unblock; refreshed on start and on a
   `new_share` push; records owner keys on first sight), `RequestActivity` ("Waiting for
   approval": key comparison, the notice once, `RequestSession`, cancel on Back, Home or
   lock), `RecipientViewerActivity` (`FLAG_SECURE`, `setHideOverlayWindows`, timer, Close;
   erases the bitmap on close, leaving, lock, 5 minutes, `stop`, channel loss),
   `RequestSession` (signs `pv-req-1`, `request`, joins `view:<id>`, polls every 5 s,
   repush at 12 s, rejoins, offer, hash check, `opened` and `closed`, retries). Manifest:
   seven activities, `RequestReceiver`, version 0.11.0 code 11, and one permission lint
   required for `setHideOverlayWindows`: `HIDE_OVERLAY_WINDOWS` (normal). Build gradle
   passes `TEST_USER_C` and `TEST_PASSWORD_C`. `manifest-check.py` checks the permission
   set, the exported set, the activity list and the two services.
6. Fixture and sample: `tests/fixtures/exif/share_4000x3000.jpg` (synthetic 4000 by 3000,
   Make, Model, Orientation 6, GPS IFD, thumbnail; `tests/tools/make_share_fixture.py`,
   README updated). The watermarked sample is written by `ShareCopyTest` and pulled to
   `build/p5c1/watermark_sample.jpg` (item 8).
7. T2, emulator `Pixel_8_API_35`, about 15 minutes a full run; three full runs and two
   class reruns, each failure read from the log before the next run.
   Run 1 (`t2-only.sh d1`, `t2-d1.log`, `t2-d1-results.xml`): **153 tests, 10 failures,
   1 skipped**, 672 s. Six were leak scans finding the watermark sample that
   `ShareCopyTest` had left in the app files (`LeakScanTest`, `ViewerLeakTest`,
   `VideoProbeTest`, `AudioCaptureTest`, `VideoCaptureTest`, `VideoViewerTest`); the
   test now writes it, copies it out through a shell script pushed to
   `/data/local/tmp` for the run, and deletes it. The other four were test faults:
   `RateLimitAndBlockTest` met 429 before 403 because the one-minute rule runs before
   the revoked check (now a second share with no earlier request);
   `RequestReceiverTest` posted no notification because `POST_NOTIFICATIONS` was not
   granted (granted through `UiAutomation` now); `ShareAccessTest` read the requester
   handle from the requester view, where the design leaves it null (asserted on the
   owner view now); `ShareRecordTest` expected `isLoaded` false after an absent record,
   but an absent record counts as loaded by design (expectation fixed).
   Run 2 (`t2-class.sh d2`, the eleven 5C1 classes): **33 tests, 1 failure**, 635 s:
   `ShareCopyTest` could not write the sample into the test package files (ENOENT);
   moved to the app files as above. `ShareCopyTest` alone afterwards: 4 of 4.
   Run 3 (`t2-only.sh d3`, `t2-d3.log`, `t2-d3-results.xml`, emulator logcat
   `t2-d3-logcat-tail.txt`): **153 tests, 2 failures, 1 skipped** (`LockBoundKeyTest`,
   no secure lock screen), 924 s. All 33 5C1 tests passed. The failures:
   `VideoViewerTest.galleryViewerDeleteAndSweep`, "Cannot run onActivity since Activity
   has been destroyed already": the damaged-segment viewer was closed at 10:14:59.36,
   the delete viewer was created at 10:15:00.26, and the 700 ms background lock of
   D-020 fired in between (`lock: locking (background)` at 10:15:00.05), so the new
   viewer went to `LockActivity`. The same mechanism as the 5B item 7 fix, at a launch
   that fix did not cover; test-side fix only, `ensureUnlocked()` before the two viewer
   launches that follow a scenario close. `VideoCaptureTest.recordPlayStopsAndOrphans`,
   `CAMERA_ERROR` with 0 frames on the capture-screen recording: the goldfish camera
   refused the output stream while the session was configured (`Unable to connect to
   native window for stream 3: No such device (-19)`, then `Broken pipe`), the Stage
   3E case recorded again at 5A and in Milestone A item 3.
   Run 4 (`t2-class.sh d4 VideoCaptureTest,VideoViewerTest`, fresh emulator boot,
   `t2-d4-logcat.txt`): **4 tests, 1 failure**, 436 s. `galleryViewerDeleteAndSweep`
   passed. `recordPlayStopsAndOrphans` failed at the same step, this time "timed out
   waiting for the recording to start": the same camera refusal (`createSurfaceFromGbp:
   Failed to query Surface width: No such device (-19)`) while the audio permission
   dialog paused the capture screen, so the scripted recording ended with
   `CAMERA_ERROR` in 3.6 s and `isRecording` never became true.
   Run 5 (`t2-class.sh d5 VideoCaptureTest`, one deliberate rerun after the cause was
   read twice): **2 of 2 passed**, 249 s. Every test of the suite has passed in run 3,
   run 4 or run 5; no test failed for a code reason after run 1.
8. Watermarked sample pulled from the app files after `ShareCopyTest` alone
   (`adb pull` of the copy in `/data/local/tmp`): `build/p5c1/watermark_sample.jpg`,
   1920 by 2560 from the 4000 by 3000 fixture turned upright, 253 424 bytes, JPEG with
   JFIF only, the tiled diagonal mark `@someone  2026-01-01 20:00  ABCDEF`. Path given to
   the developer. The first copy through `adb shell run-as ... cat` was damaged by the
   Windows shell; `exec-out` or `adb pull` is needed for binary output.

9. Manifest check on the three variants built after the changes (`d-manifest-*.txt`,
   `manifest-check.py`): debug 11 permissions, 20 activities, 8 services, 2 receivers,
   no provider, exported set `FirebaseInstanceIdReceiver`, `LockActivity`,
   `ScriptActivity`; benchmark and release 18 activities, exported set without
   `ScriptActivity`; the two services `ServeService` and `RequestReceiver`; PASS on all
   three. Secret scan of the diff and the new files (JWT shape, addresses, dotted
   numbers, API keys): nothing.
10. Full share by push, Xiaomi owner `@drulz` (debug 0.11.0 over the kept vault,
   mobile data on, Wi-Fi) to emulator recipient `@drulz_emu` (fresh vault,
   Google sign-in by uiautomator taps, key published, device registered, notifications
   granted), local relay running, TURN check passed (credential shape, `TURN_HOST`
   literal equal to the Wi-Fi address, allocation ok). Logs `D-share-phone-phone.txt`,
   `D-emu-accept.txt`, `D-emu-view.txt`. Owner tapped Gallery, a photo, Share, typed
   the handle, Share: `share: created 4c8fcee7 contact pending (new request)`,
   `push sent`. Emulator `inbox`: `contact @drulz pending`; `contact=accept:drulz`:
   `accepted`; `inbox`: the share listed. Emulator `view=4c8fcee7` (hold 3000 ms):
   `request: ba2786cb sent at 1761 ms`. Phone: `push: priority 1 original 1 age -432 ms
   type view_request`, `inbox: receipt ba2786cb ok`, `view: prepared ba2786cb 2560x1920
   from 3264x2448`; the approval screen showed the request and the owner tapped Allow:
   `joined at 16125 ms`, `ready sent at 16760`, `offer at 17071`, ICE connected,
   `channel open at 17879`, `556214 bytes sent at 18020 ms, 0 stalls`, `report_sent ok`,
   `opened at 18358`, `report_opened viewed`, `report_closed closed`, result
   `duration=2830 attempts=1 path=wifi:relay/srflx udp relay-udp rtt=5ms outcome=viewed`.
   Emulator: `owner ready at 19223 ms`, `answer at 20200 ms, copy 556214 bytes`,
   `channel open at 20259`, `copy verified at 20627 ms, attempts 1, path wifi:srflx/relay
   udp rtt=7ms`, `viewer: opened 1080x810`, `report_opened viewed`, `closed (hold) after
   3004 ms`, `report_closed viewed -> closed`, `result req=ba2786cb outcome=closed`.
   Two log faults seen in the run and fixed afterwards, build and lint rerun (item 11):
   the scripted `view=` line printed an empty outcome because the request screen
   finished with the session's outcome before `report_closed` had set it (now "closed"
   when empty); the owner's result line had `receipt=none` because the receipt is
   reported before the session exists (the inbox now keeps the push arrival and receipt
   times, the session starts its clock at the push arrival and takes the receipt time
   from the inbox; design Section 8.5 says so).
11. Debug, test APK and lint after item 10 (`build-d-final.log`): BUILD SUCCESSFUL, lint 0 errors 129 warnings.
   Relay, emulator and Gradle daemons stopped. `git status` and `git diff` read: the
   expected changes only, no secret, token, address or email.

Suggested commit message for Milestone D (not committed, git is read-only here):

```
Phase 5C1: photo sharing on the phones (Milestone D)

Core record functions and erase of every record file; share record,
sharing screens, inbox and approval screen, session key and serving,
recipient screens and viewer, revoke, block and erase; 5B connect code
and serving key removed (archived outside the tree); T1 22 of 22, T2
153 tests green across runs 3 to 5 with two emulator-only failures read
from the logs; one share, approval and view by push between two devices.
```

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
