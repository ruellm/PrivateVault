# PrivateVault Stage 5C1 Brief: Photo Sharing with Approval

**Document role:** Implementation brief for Stage 5C1. `PROJECT_HANDOFF.md` holds product intent and project-wide rules; where this brief differs on Stage 5C1 matters, this brief wins. Baseline: Phase 1 to 3 records, Stage 5A and 5B records (`docs/PHASE5B_DESIGN.md`, `docs/PHASE5B_TEST_REPORT.md`), `docs/DECISIONS.md` D-001 to D-073, `docs/THREAT_MODEL.md` Section 14.

**Repository:** `D:\repo\PrivateVault`. SDK `D:\Android\Sdk`, AVDs `D:\Android\avd`, Gradle home `D:\Android\gradle`, vcpkg `D:\tools\vcpkg`, JDK `D:\tools\jdk-21` through `JAVA_HOME`. Everything stays on D:.

**Execution model:** Milestones A to E, one stop at the Milestone B design checkpoint. Decisions continue from D-074.

---

## 1. Plan context

| Stage | Scope |
|---|---|
| 5A | Sign-in, handles, identity keys, profiles (done) |
| 5B | Connecting two phones (done, go on Wi-Fi, mobile data not tested) |
| **5C1** | **Share a photo with one person, the owner approves every view, watermark, request and view log, viewing-now, revoke (this brief)** |
| 5C2 | Free-plan contact rule, premium view controls (expiry, view limits, view once, hold to view), screenshot and recording detection on Android 14 and 15 |
| 5D | Video streaming by segment |
| 5E | External share with a burned-in watermark |
| UI/UX | Commercial redesign, before launch |
| 6 | Launch preparation: hosted relay, mobile-data tests, hardening, release checklist |

## 2. Starting point (verified, do not re-litigate)

- App 0.10.0 at the Stage 5B commit. Signed signaling over a private Realtime channel, one WebRTC data channel, push wake-up, `ServeService` (`dataSync`), `turn-credentials` and `wake` functions, migration `0003`.
- The vault key is derived from the PIN. A locked app cannot decrypt a photo or use the identity key. The account session is readable while locked.
- Local Pion relay in `D:\tools\pv-turn`, started only for tests. The PC's Wi-Fi address can change, so the `TURN_HOST` pre-check runs before device tests.
- Xiaomi 2201116SG (Android 13, MIUI 14, `@drulz`, 80 synthetic objects, debug 0.10.0). Emulator `Pixel_8_API_35` (`@drulz_emu`), signed out with a fresh vault after the last T2 run.
- 5B findings carried into this stage: the lock race in the owner's session (finding 10), a second push when the first is not received (finding 2), and logging the reason word of a refused join (finding 8).

## 3. Decisions

### 3.1 Settled by the developer (2026-12-31)

| ID | Decision |
|---|---|
| P5C-1 | The owner approves every view. Nothing is served without approval. No serving key is stored outside the vault. |
| P5C-2 | App open and unlocked: Allow or Deny appears right away. App locked: a neutral notification, then the PIN, then Allow or Deny. |
| P5C-3 | One approval is one opening. After the photo is closed or the recipient leaves the app, they must ask again. |
| P5C-4 | One view lasts at most 5 minutes, then it closes. |
| P5C-5 | A request waits 5 minutes for the owner, then it is marked missed. |
| P5C-6 | A denied request shows "Not available" to the recipient. |
| P5C-7 | At most one request per minute per share. |
| P5C-8 | If the owner's app locks after Allow, that one view still finishes. |
| P5C-9 | Every request is recorded: who asked, for which share, date and time, and what happened. The owner sees the total count and the full list. The record stays after the share is revoked. |
| P5C-10 | The owner can revoke a share at any time. An open view closes at once. |

### 3.2 Defaults (confirm or change at the checkpoint)

| ID | Decision | Default |
|---|---|---|
| P5C-11 | What is sent | A copy made on the owner's phone in memory: decoded, orientation applied, scaled to at most 2560 px on the long side, watermark drawn into the pixels, encoded as JPEG without metadata. The original file and its location data never leave the vault. |
| P5C-12 | Watermark | Repeated diagonally across the image: recipient handle, date, and a short view code. The view code is unique to one approved view and is stored on its log row, so a leaked copy points to one person and one viewing. |
| P5C-13 | First contact | The first share from a new person arrives as a contact request with the sender's handle and no preview. The recipient accepts, declines, or blocks. Later shares from an accepted contact arrive directly. A blocked person cannot share with or send a push to the person who blocked them, and is not told. |
| P5C-14 | Request record | One table on the server, written only by server functions, with server time (UTC). Clients cannot insert, change, or delete rows directly. The recipient's app signs each request with its identity key; the signature is stored and the owner's app verifies it before showing the request. |
| P5C-15 | Outcomes in the record | `pending`, `allowed`, `denied`, `missed`, `cancelled`, `failed`, `viewed`, `refused_revoked`. Taps refused by the one-minute limit increase a `repeat_count` on the latest row instead of adding rows. |
| P5C-16 | Waiting | The recipient's screen stays on with "Waiting for approval". Leaving that screen cancels the request (`cancelled`) and removes the owner's notification. |
| P5C-17 | Finishing after a lock | On Allow, while unlocked, the app prepares the watermarked copy in memory and creates a session key pair in memory, certified by the identity key for this request id only, valid 10 minutes. The session signs with it. Both are wiped when the session ends. Nothing is written to disk. The debug on-disk serving key of D-068 is removed. |
| P5C-18 | Live view | The data channel stays open during the view. It carries opened, closed, and stop messages, which drive "viewing now". If the channel is lost for 15 s, the recipient's app closes the photo. |
| P5C-19 | Failed delivery | If the photo never opened, the same approval can be used again for 2 minutes without asking the owner again. |
| P5C-20 | Share mapping | The server knows only a random share id, the two users, the kind `photo`, and times. The link from share id to vault object id is kept in a new encrypted record under the vault key (same envelope as `identity.pvo`). Index v1 is unchanged. |
| P5C-21 | Changed key | The other person's public key is stored in that encrypted record at first contact. If the profile later shows a different key, the app stops and asks the user to confirm before sharing or viewing. |
| P5C-22 | `wake` | Replaced by a `request-view` function that needs an active share. `wake` is removed, so a stranger can no longer wake a phone. |

## 4. How it works

**Sharing.** In the photo viewer the owner taps Share, enters an exact handle or picks an existing contact, and confirms. The server creates the share if neither side has blocked the other. The recipient gets a neutral push ("PrivateVault: you have something new").

**Viewing.**
1. The recipient opens "Shared with me" and taps an item. No thumbnail is available before approval. The app signs the request and calls `request-view`.
2. The server checks the share is active and the one-minute limit, writes the record, and pushes to the owner.
3. The owner's phone reports receipt to the server. If there is no receipt after 12 s, the server is asked once to push again for the same request.
4. Unlocked: the approval screen opens over the current screen. Locked: a notification "PrivateVault: someone is asking to view an item"; tapping it opens the PIN screen, then the approval screen.
5. The approval screen shows the requester's handle, the photo, the time of the request, and how many times this person has asked for this photo. Buttons: Allow, Deny, Revoke share.
6. Allow is accepted by the server only while the request is pending and the share is active. The two phones connect as in 5B and the copy is sent.
7. The recipient sees the photo in a secure viewer (`FLAG_SECURE`, overlay windows hidden on Android 12 and later), held in memory only.
8. The view ends when the recipient closes it or leaves the app, after 5 minutes, or when the owner taps Stop or Revoke.

**Revoking.** The owner revokes from the photo, the "Shared by me" list, or the approval screen. The phone refuses that share from that moment, also when offline; the server update is retried until it succeeds. Pending requests end as `cancelled` and an open view closes. Deleting a photo revokes its shares. Erasing the vault revokes all shares. The request record is kept.

**The record.** "Shared by me" shows, per share: recipient, date shared, times asked, times viewed, last request, and "viewing now". Opening it shows every request with local date and time, outcome, how long the view lasted, repeat taps, and the view code. A search by view code finds the matching viewing.

**What the recipient is told.** Before the first request the app says that the owner sees every request and viewing with its date and time.

## 5. Server (migration `0004_sharing.sql`)

| Object | Content |
|---|---|
| `contacts` | the pair, who asked first, state (`pending`, `accepted`, `declined`, `blocked`), who blocked, times |
| `shares` | id, owner, recipient, kind, created, revoked |
| `view_requests` | id, share, requester, requester handle at that time, requested, delivered, answered, opened, closed, outcome, repeat count, view code, request signature. The row survives revoking the share and the recipient deleting their account |
| Functions for clients | create share, answer contact, block, revoke share, report receipt, answer request, cancel request, report opened and closed. Each checks the caller's role and the current state |
| Edge Function `request-view` | checks and records the request, sends the push; also the second push and the new-share push, or a separate function if the design shows that is simpler |
| Realtime policies | narrowed to pairs with an active share |
| Reads | the owner reads the records of own shares; the recipient reads own active shares and the state of the own pending request; nobody else reads anything |

No photo, thumbnail, file name, or vault object id reaches the server.

## 6. Limits to state plainly in the docs

- Requests, their times and the answer are recorded by the server. Opened and closed times come from the recipient's app and a modified app could report them wrongly or refuse to close the photo.
- A second phone filming the screen cannot be prevented. The watermark helps to trace such a copy.
- Revoking stops future views and closes the open one. It cannot take back a copy filmed earlier.
- Mobile data stays untested until launch preparation.

## 7. Failure handling

| Situation | Behaviour | Test |
|---|---|---|
| Owner does not answer in 5 minutes | `missed`; both sides see it | T2 (shortened time in test), T3 once |
| Owner's phone off or unreachable | one more push, then waits, then `missed` | T2 |
| Second request within a minute | refused, repeat count grows | T2 |
| Request on a revoked share | refused, recorded `refused_revoked`, no push | T2 |
| Revoke while pending or viewing | request cancelled; the photo closes | T2, T3 |
| Owner's app locks right after Allow | the view finishes | T2, T3 |
| Idle lock at the moment of a request | the approval waits behind the PIN; no crash and no silent end (5B finding 10) | T2 |
| Request signature or key does not match | not shown for approval; the user is warned | T2 |
| Notifications not permitted | the request appears when the app is next opened; the app explains this at sharing time | T3 |
| Transfer or hash failure | `failed`, retry inside 2 minutes | T2 |

## 8. Milestones

| Milestone | Work | Gate |
|---|---|---|
| A | `git status`; T1; T2 baseline; trial on the Xiaomi: make the watermarked copy from the largest photo in the vault (time and peak memory), and show that a push to a locked phone raises the notification on MIUI and leads through the PIN to a screen | Report, continue |
| B | `docs/PHASE5C1_DESIGN.md`: schema and state changes, function list with checks, message additions, session certificate, encrypted share record, screens with their states, failure handling, test plan, threat model changes | **Stop for approval** |
| C | Migration and functions; the developer deploys; scripted checks | Checks pass |
| D | Android: sharing, contacts, approval, viewer, record, revoke; T2; one full share and view between the two devices | T2 green, one view done |
| E | T3 checklist on both devices, `docs/PHASE5C1_TEST_REPORT.md` | Checklist complete |

Keep `docs/PHASE5C1_PROGRESS.md` current after each milestone.

## 9. Tests (only tests with real value)

**T1:** the 21 existing tests; new ones only if the core changes.

**T2:** the existing suite, plus:
- state changes of a request, including every refused change (answering twice, answering after expiry or revoke, wrong user);
- who can read and write each table, with test users A and B and an outsider;
- one-minute limit and repeat count; block stops shares and pushes;
- session certificate: accepted for its request, refused for another request or after expiry;
- the sent copy: no metadata, size limit, watermark pixels differ from the source;
- encrypted share record round trip, and removal on photo delete and vault erase;
- revoke during a loopback view closes it.

**T3 (Claude Code runs the scripts and says exactly what to tap):** Xiaomi as owner and emulator as recipient, then the roles swapped once. Contact request accepted; share; view with the app open, in the background, locked, and swiped away; deny; missed; revoke while waiting and while viewing; lock right after Allow; 5-minute limit; block; record and counts compared with what was done; screenshot and MIUI screen recording of the viewer are black; `leak_scan` zero on both; benchmark build repeats one full share and view.

## 10. Acceptance criteria

1. Existing T1 and T2 pass. Known emulator timing cases are investigated from the log, not rerun blindly.
2. No photo data leaves the owner's phone without an Allow for that request.
3. Every request made in T3 appears in the owner's record with the right count, time, and outcome, including after a revoke.
4. Clients cannot insert, change, or delete record rows directly.
5. A revoke closes an open view within 2 s while both phones are connected, and blocks all later requests.
6. The recipient's phone holds the photo in memory only; `leak_scan` finds nothing.
7. The copy sent has the watermark in its pixels and no metadata.
8. No key that can serve a photo exists on disk outside the vault. The debug serving key and `wake` are gone.
9. A blocked or unknown person cannot push to the phone except through one contact request.
10. Threat model Section 15 and the limits of Section 6 are written.
11. The report separates measured facts from assumptions.

## 11. Rules

1. **Git:** read-only only (`status`, `diff`, `log`, `show`). Never `init`, `add`, `commit`, `stash`, `reset`, `checkout`, `switch`, `restore`, `branch`, `merge`, `rebase`, `cherry-pick`, `tag`, `clean`, `pull`, `push`, or any history rewrite. Recommend a commit message at the end; do not commit.
2. Start with `git status`. The untracked `docs/PHASE5C1_BRIEF.md` is expected; if anything else is not clean, stop and report.
3. The developer works on Windows. Run phone, emulator, and adb steps yourself; say exactly what to tap or do in a dashboard, then wait for "done". Do not ask the developer to run bash scripts.
4. No system-wide installs and no Supabase CLI. Do not upgrade AGP or Gradle. No new library without approval at the checkpoint.
5. Never type or ask for the PIN of the developer's phone. No vault erase on the Xiaomi. Never delete the regression clips, the 3E clip, or the 3F clip. Use synthetic photos only.
6. No home-grown cryptography. No change to v1 objects, the envelope providers, or index v1.
7. No tokens, keys, FCM tokens, ICE credentials, SDP bodies, IP addresses, PINs, or email addresses in logs, files, reports, or the repository.
8. No claims of "secure", "private", "leak-proof", "encrypted end to end", or audited.
9. No invented results. A check not run is reported as not run.
10. **Code:** no redundant `#include` lines for standard headers already available through the project's own headers. Comments make sense to someone reading the file cold, in plain words, with no coined terms, no contrasts against rejected alternatives, and no reassurance words such as "safe", "correct", "secure", "intended"; longer rationale goes in `docs/`.
11. Screens use the current plain style. No redesign in this stage.
12. No 5C2 or later work (no plan rule, expiry, view limits, video). Leave seams and document them.
13. Long runs: say before starting how long they take. A stop request ends background processes (Gradle daemons, test runs, emulator, relay) before anything else.
14. If a device, account, or dependency is unavailable, continue with the rest and report the exact blocker.
15. Before finishing, run `git status` and `git diff`; no secrets, build output, or large files in the tree.

## 12. Report (`docs/PHASE5C1_TEST_REPORT.md` and final message)

Status; environment; architecture changes; server objects as deployed; T1, T2, T3 tables; the record compared with the actions done; time from Allow to photo shown; copy size and memory; limits; acceptance checklist with evidence; files changed; suggested commit message.
