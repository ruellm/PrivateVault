# PrivateVault Stage 5B Brief: Connecting Two Phones

**Document role:** Implementation brief for Stage 5B. `PROJECT_HANDOFF.md` holds product intent and project-wide rules; where this brief differs on Stage 5B matters, this brief wins. Baseline: Phase 1 to 3 records, Stage 5A records (`docs/PHASE5A_DESIGN.md`, `docs/PHASE5A_TEST_REPORT.md`), `docs/DECISIONS.md` D-001 to D-059, `docs/THREAT_MODEL.md` Section 13, `docs/ROADMAP.md`.

**Repository:** `D:\repo\PrivateVault`. SDK `D:\Android\Sdk`, AVDs `D:\Android\avd`, Gradle home `D:\Android\gradle`, vcpkg `D:\tools\vcpkg` (cache `D:\tools\vcpkg-cache`), JDK `D:\tools\jdk-21` through `JAVA_HOME`. Everything stays on D:.

**Execution model:** Milestones A to E, one stop at the Milestone B design checkpoint. Decisions continue from D-060.

---

## 1. Plan context

| Stage | Scope |
|---|---|
| 5A | Google sign-in, handles, device identity keys, profiles, plan column (done) |
| **5B** | **Two phones find and reach each other: signaling over Supabase Realtime, WebRTC data channel direct first with Cloudflare TURN as fallback, push wake-up of the owner's phone, measured reachability on the Xiaomi. Go or no-go for streaming from the owner's phone (this brief)** |
| 5C | Photo sharing: share records, inbox, the owner's phone serves the photo, recipient viewer with watermark, view log, viewing-now, unshare, expiry, the free-plan contact rule, premium view controls |
| 5D | Video streaming by segment |
| 5E | External share with a burned-in watermark |
| 6 | Hardening, release checklist |

5B moves no media. It carries test bytes only. Its purpose is to measure whether the owner's phone can be woken and reached reliably enough for the Phase 5 model (media streamed from the owner's phone, owner online).

## 2. Starting point (verified, do not re-litigate)

- App 0.9.0 at the Stage 5A commit. `AccountService` over platform `HttpsURLConnection` (no client library), session file under a Keystore key, identity key (Ed25519) in `identity.pvo` under the VMK, loaded only while the vault is unlocked, wiped at lock.
- Supabase project (free plan): `profiles` with own-row policies, `find_profile` and `handle_available` as security definer functions, Before User Created hook (Google only), two email test users for T2.
- Manifests: `CAMERA`, `RECORD_AUDIO`, `INTERNET`; `LockActivity` the only export.
- Kotlin 2.4.21, AGP 8.9.3, Gradle 8.11.1.
- Devices: Xiaomi 2201116SG (Android 13, MIUI 14), signed in as `@drulz`, benchmark 0.9.0 installed, 80 vault objects; emulator `Pixel_8_API_35` with `@drulz_emu`.

## 3. Decisions

### 3.1 Settled by the developer

| ID | Decision |
|---|---|
| P5B-1 | Media is streamed from the owner's phone; the owner must be online (Phase 5 model). |
| P5B-2 | Cloudflare Realtime TURN for R&D (free tier); own coturn server later, at product time. The relay address and credentials come from a server function, so the switch is configuration. |
| P5B-3 | Supabase free plan for R&D. |
| P5B-4 | The emulator is the second test device. In 5B the Xiaomi plays the owner (woken and served) and the emulator the viewer (requester). |

### 3.2 Defaults (confirm or change at the checkpoint)

| ID | Decision | Default |
|---|---|---|
| P5B-5 | WebRTC library | `io.getstream:stream-webrtc-android`, newest stable (1.3.10 seen in 2026-09; check). Data channel only, no audio or video tracks, no camera or microphone use by WebRTC. Measure the APK cost per ABI. |
| P5B-6 | Signaling transport | Supabase Realtime Broadcast on a **private** channel, over a WebSocket. The platform has no WebSocket client: use OkHttp (newest stable 4.x or 5.x) for the WebSocket only, behind `AccountService`'s sibling interface `SignalingService`. Our own small client for the Realtime (Phoenix) protocol: join with the access token, heartbeat, broadcast send and receive, leave. "Allow public access" off in the project's Realtime settings. |
| P5B-7 | Channel authorization | Topic `pair:<smaller user id>:<larger user id>`. RLS on `realtime.messages`: select and insert for `authenticated` only when `auth.uid()` is one of the two ids in `realtime.topic()`, and only for the broadcast extension. In 5C this narrows to pairs with a share between them. |
| P5B-8 | Signed signaling | Every signaling message (offer, answer, ICE candidate, bye) carries both user ids, a random session id, a counter, and a timestamp, and is signed with the sender's identity key (`pv_identity_sign`). The receiver verifies with the public key from `find_profile`, rejects stale (over 60 s), replayed (counter not increasing), or wrongly addressed messages. This binds the DTLS fingerprint in the SDP to the identity key, so the signaling server cannot sit in the middle. Signing needs the vault unlocked on the sender's side: see 3.3. |
| P5B-9 | TURN credentials | Supabase Edge Function `turn-credentials`: requires a valid user JWT, calls Cloudflare's generate-ice-servers endpoint with the TURN key held as a function secret, TTL 3600 s, returns `iceServers` with the port 53 URLs removed. The TURN key never reaches the app. STUN `stun.cloudflare.com:3478`. |
| P5B-10 | Push | Firebase Cloud Messaging, HTTP v1. Table `devices` (`user_id`, `fcm_token`, `updated_at`; own-row policies, no read of other rows). Edge Function `wake`: requires a valid user JWT, looks up the target's token with the service role, sends a **high-priority data-only** message (`type: wake`, caller user id, session id, no content), rate-limited to one per caller and target per 10 s. Firebase service account credentials are function secrets only. In 5C `wake` also requires a share between the two. |
| P5B-11 | Firebase in the app | `firebase-messaging` only (no analytics, no other Firebase product). Initialize with `FirebaseOptions` from `BuildConfig` values in `secrets.properties` (project id, application id, API key, sender id), without the google-services Gradle plugin and without a committed `google-services.json`. Record every manifest entry it adds; its FCM receiver is exported by design (guarded by the Google signature permission): this is the second allowed export and is recorded as such. |
| P5B-12 | Waking the owner | On the wake message the app starts a foreground service that connects to signaling, answers, opens the data channel, serves the test bytes, and stops after the session or 60 s idle. Which foreground service type to declare is a Milestone A research item (candidates, with their limits on Android 13 to 15: `dataSync`, `remoteMessaging`, `shortService`); the exemption used is the high-priority FCM one. The notification shown is neutral ("PrivateVault is connecting"); no names or content. `POST_NOTIFICATIONS` is requested in 5B only if the service notification needs it to be shown; record the behavior with the permission denied. |
| P5B-13 | Test payload | The owner serves 5 MB of random bytes generated at session start; the viewer checks a SHA-256 sent in the signed answer. No vault data in 5B. |
| P5B-14 | Server code delivery | SQL migrations under `supabase/migrations/`, Edge Function sources under `supabase/functions/<name>/index.ts`. The developer pastes SQL into the SQL editor and creates and deploys functions in the dashboard's function editor, and sets function secrets in the dashboard. No Supabase CLI install. |

### 3.3 Open question for 5C, recorded here (no work in 5B)

The vault master key is derived from the PIN. When the owner's app is locked, it cannot decrypt a photo, and it cannot sign signaling messages (the identity key is under the VMK). Serving a view while the owner is not in the app therefore needs one of: (a) the owner unlocks to approve each view (a notification, then the PIN); (b) a per-share serving key wrapped by a Keystore key that needs no PIN, created at share time while unlocked, so only shared items can be served while locked; (c) another scheme. 5B measures the transport assuming the owner's side can sign: for the measurements, the owner's identity key may be loaded while the test runs (debug build only, recorded). The design document lists what each option means for the 5C design; the developer decides before 5C.

## 4. Developer setup (Claude Code tells the developer when, and supplies values it can)

1. **Cloudflare:** create an account if needed; Realtime, TURN, create a TURN key. Keep the key ID and API token for step 4. Nothing goes into the app.
2. **Firebase:** console.firebase.google.com, add a project linked to the existing Google Cloud project `PrivateVault`; add an Android app with package `com.privatevault.app`. Copy the project id, application id, API key, and sender id into `android/secrets.properties` (names given by Claude Code). Project settings, Service accounts, generate a new private key (JSON); keep it local, outside the repository.
3. **Supabase Realtime:** Realtime settings, turn "Allow public access" off.
4. **Supabase function secrets:** set the Cloudflare TURN key ID and token, and the Firebase project id, client email, and private key from the JSON (names given by Claude Code). Delete the JSON file afterwards or store it in a password manager.
5. **Schema and functions:** paste the migrations, create and deploy the two functions from the committed sources, when Claude Code says.
6. **MIUI settings** (only when Claude Code asks, during T3, and restored afterwards): autostart and battery saver for PrivateVault.

## 5. Architecture

- **Android:** `SignalingService` (interface) with the Realtime implementation over OkHttp WebSocket; `PeerSession` (WebRTC peer connection, one data channel, ICE servers from `turn-credentials`, signed messages through `IdentityKeys`); `WakeReceiver` (FCM service) and `ServeService` (foreground service); `DeviceRegistry` (FCM token to `devices`, refreshed on token change and sign-in, removed on sign-out). No network code outside the account and connection layers; vault, capture, and viewer code unchanged.
- **Server:** migration `0003_signaling.sql` (`devices`, `realtime.messages` policies), functions `turn-credentials` and `wake`.
- **Debug actions** (debug build `ScriptActivity`): `connect=<handle>` (viewer side: find profile, wake, join, offer, receive the payload, report timings), `force_relay=1` (ICE transport policy relay only), `serve_status`.

## 6. Measurements (the point of 5B)

Owner: Xiaomi. Viewer: emulator. Each cell 20 attempts unless stated; record success count, median and worst of: wake sent to service started, service started to channel open, channel open to payload verified, and whether the path was direct or relayed (from the selected ICE candidate pair).

| Owner state | Network | Notes |
|---|---|---|
| App in foreground, unlocked | Same Wi-Fi | baseline |
| App in background (Home) | Same Wi-Fi | |
| Screen off, 10 min | Same Wi-Fi | |
| Doze forced (`dumpsys deviceidle force-idle`) | Same Wi-Fi | |
| Swiped from recents | Same Wi-Fi | MIUI may force-stop: expected to fail with defaults |
| Swiped from recents, MIUI autostart on | Same Wi-Fi | developer changes the setting when asked, restores it after |
| Background | Xiaomi on mobile data, emulator on the PC's network | real NAT traversal |
| Background, relay forced | Mobile data | TURN path |

Also: APK size per ABI and in total, manifest changes, battery cost of an idle signed-in phone over one hour (FCM keeps no connection of ours; confirm the app holds no WebSocket while idle).

## 7. Go or no-go criteria (proposed; confirm at the checkpoint)

| Verdict | Criterion |
|---|---|
| Go | Background, screen-off, and Doze cells each succeed at least 18 of 20, median wake-to-payload under 10 s; mobile-data cells succeed at least 18 of 20 with TURN as fallback |
| Go with conditions | The above holds only with MIUI autostart on; the app must then guide owners to the setting (5C onboarding) |
| No-go | Background or Doze below 15 of 20 with autostart on; then the Phase 5 model is revisited with the developer (for example, the owner approves each view in the app) |

## 8. Failure handling

| Situation | Behaviour | Test |
|---|---|---|
| Owner does not answer within 20 s | Viewer reports "owner unreachable", leaves the channel | T2 (no owner), T3 |
| Signature fails, stale, replayed, wrong addressee | Message dropped, session ended, reason logged without content | T2 (forged message) |
| TURN credentials unavailable | Direct only; reported | T2 (function down) |
| Realtime join refused (not one of the pair) | Viewer reports "not allowed" | T2 with a third user (test user B) |
| Wake rate limit | Second wake within 10 s refused with 429 | T2 |
| Lock on either side during a session | Session ends; the owner's service stops | T2, T3 |
| Vault locked on the owner side | 5B debug measurement rule (3.3); otherwise "owner locked" | T3 recorded |

## 9. Milestones

| Milestone | Work | Gate |
|---|---|---|
| A | `git status` clean check; T1 and T2 green; library versions (WebRTC, OkHttp, Firebase Messaging); foreground service type research on Android 13 to 15 with the FCM exemption; developer setup steps 1 to 4; a trial: emulator to Xiaomi data channel on the same Wi-Fi with unsigned signaling, payload verified, timings; APK cost measured | Report, continue |
| B | `docs/PHASE5B_DESIGN.md`: signaling protocol and message format with signatures, channel policy, TURN function, devices table and wake function, FCM init without the plugin, foreground service choice, manifest changes, the 3.3 options for 5C, measurement plan, go/no-go criteria, failure handling, test plan, threat model deltas | **Stop for approval** |
| C | Server: migration, two functions (developer deploys); core unchanged unless signing needs a helper | Functions answer as designed (scripted calls) |
| D | Android: signaling, peer session, wake, serve, device registry, debug actions; T2 | T2 green |
| E | T3 measurements of Section 6 on the Xiaomi and the emulator; verdict; `docs/PHASE5B_TEST_REPORT.md` | Checklist complete |

Keep `docs/PHASE5B_PROGRESS.md` current after each milestone.

## 10. Tests (only tests with real value)

**T1 (Windows):** the 21 existing tests; new only if the core changes.

**T2 (emulator):** the 92 existing tests (the two 3F emulator-timing cases are known; investigate if they fail again, do not rerun blindly). New: signed message accept and reject (forged signature, wrong addressee, stale, replayed); Realtime join refused for a user not in the pair; `turn-credentials` refuses without a JWT and returns ICE servers with one; `wake` refuses without a JWT and rate-limits; the device token row is own-row only; loopback data channel transfer on the emulator verifies the payload hash. Manifest check updated for the new entries.

**T3 (Xiaomi and emulator; Claude Code runs the scripts and tells the developer what to tap):** install the debug build on the Xiaomi (developer's tap), vault kept; the Section 6 cells; restore MIUI settings; `leak_scan` zero on both; install the benchmark build and repeat the background cell once.

## 11. Acceptance criteria

1. Phase 1 to 5A T1 and T2 suites pass (known emulator cases investigated, not rerun).
2. Signaling runs on a private Realtime channel that only the two users can join; every message is signed and verified against the identity key.
3. The TURN key and Firebase credentials exist only as Supabase function secrets.
4. The Xiaomi is woken by a high-priority FCM data message and serves the test payload through a foreground service.
5. Every Section 6 cell measured, or reported as not run with the reason.
6. A go, go-with-conditions, or no-go verdict against Section 7, with the evidence.
7. Manifest changes listed; the FCM receiver recorded as the second allowed export.
8. Threat model Section 14: signaling server, relay, push service, what each can see.
9. The 3.3 options written up for the 5C decision.
10. Report separates measured facts from assumptions.

## 12. Rules

1. **Git:** read-only only (`status`, `diff`, `log`, `show`). Never `init`, `add`, `commit`, `stash`, `reset`, `checkout`, `switch`, `restore`, `branch`, `merge`, `rebase`, `cherry-pick`, `tag`, `clean`, `pull`, `push`, or any history rewrite. Recommend a commit message at the end; do not commit.
2. Start with `git status`; if not clean, stop and report.
3. The developer works on Windows. Run phone, emulator, and adb steps yourself; tell the developer exactly what to tap or what to do in the Supabase, Cloudflare, and Firebase dashboards, then wait for "done". Do not ask the developer to run bash scripts.
4. No system-wide installs; no Supabase CLI install. Do not upgrade AGP or Gradle. Use `D:\tools\jdk-21`.
5. Phone settings: only the MIUI autostart and battery settings for PrivateVault, only when asked during T3, restored afterwards; changes made by the developer's tap. Phone installs need the developer's tap. No vault erase. Never delete the regression clips, the 3E clip, or the 3F clip.
6. No home-grown cryptography. WebRTC's DTLS and libsodium signatures only. No change to v1 objects, the envelope providers, or index v1.
7. No tokens, keys, FCM tokens, ICE credentials, SDP bodies, IP addresses, PINs, or email addresses in logs, files, reports, or the repository. Log status codes, timings, and candidate types (host, srflx, relay) only.
8. No claims of "secure", "private", "leak-proof", "encrypted end to end", or audited.
9. No invented results. A cell not run is reported as not run.
10. **Code:**
    - No redundant `#include` lines for standard headers already available through the project's own headers.
    - Comments make sense to someone reading the file cold, in plain words. No coined terms, no contrasts against rejected alternatives, no reassurance words such as "safe", "correct", "secure", "intended". Longer rationale goes in `docs/`.
    - Tests only where they add real value; no long tests of trivial code.
11. No 5C or later work (no shares, no vault data over the channel). Leave seams and document them.
12. Long runs (T2, measurement series): say before starting how long they take, and stop between series when the developer asks; a stop request ends background processes (Gradle daemons, test runs, emulator) before anything else.
13. If a device, account, or dependency is unavailable, continue with the rest and report the exact blocker.
14. Before finishing, run `git status` and `git diff`; no secrets, build output, or large files in the tree.

## 13. Report (`docs/PHASE5B_TEST_REPORT.md` and final message)

Status; environment (library versions, foreground service type, Firebase setup without the plugin); architecture changes; signaling message format; server objects as deployed; exact commands; T1, T2, T3 tables; the Section 6 measurement table with direct and relayed paths; the verdict against Section 7; APK size per ABI; manifest changes; battery observation; the 3.3 options for 5C; known limits; acceptance checklist with evidence; files changed; suggested commit message.
