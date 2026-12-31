# Phase 5B progress

Working log for Claude Code sessions. Updated after each milestone. Newest state first.
Brief: `docs/PHASE5B_BRIEF.md` (supplied by the developer).

## Current state (2026-12-31, evening)

Milestone E is measured and reported (`docs/PHASE5B_TEST_REPORT.md`). First group
(2026-12-30): foreground, background, process killed, forced Doze, **80 of 80**. Second
group (2026-12-31, log below): swiped from recents with MIUI defaults **5 of 5**, with
Autostart on 2 of 3 (stopped by the developer), notification permission denied **5 of
5**, screen off and unplugged for up to 2.5 hours **19 of 20** (the miss was a refused
Realtime join on the viewer, no wake sent), idle hour "(nothing executed)" and 0
sockets, benchmark build background **20 of 20 `owner_locked`** and foreground
unlocked **19 of 20** (the miss is the lock race, design Section 14, a 5C fix). Leak
scans 0 findings on both devices, serving key cleared, T2 119 tests with 1 timing
failure in the audio permission test (investigated, class rerun 3 of 3), lint 0
errors. Verdict: go on Wi-Fi, mobile data not tested, not a full go. Deferred to launch
preparation (developer, 2026-12-31): both mobile-data cells, the 5 MB samples, the
hosted relay. One code change: every Realtime join runs inside
`AccountManager.withSession` (D-073, `Sessions.kt`). Devices: phone debug 0.10.0 with
the vault kept, serving key absent, MIUI Autostart off, notifications granted, mobile
data off; emulator reinstalled by T2 with a fresh vault, signed out. Relay, emulator and
Gradle daemons stopped. Helper scripts and results under `build/p5b/` (not committed):
`cells.sh`, `e-summary.py`, `e-turn-check.py`, `notif-denied.sh`, `idle.sh`,
`t2-only.sh`, `E-*` files.

Milestone D done (2026-12-30, log below): the Stage 5B Android code is in (signaling
client, signed messages, peer session, wake receiver, serving service, device
registry, debug serving key, scripted actions), the trial code is removed, Realtime
public access is off, all three variants build, lint 0 errors, the manifest check
passes, T2 is green (117 passed, 1 skipped, two new tests corrected and rerun as a
pair, item 6), and the two-device check connected the emulator viewer to the Xiaomi
owner by push on both paths (item 9). One server-side correction on the way: FCM
reserves the data key `from`, so the wake data uses `viewer` and `owner` (item 8;
`wake` redeployed by the developer). Not started: the Section 6 cells (Milestone E).
The relay is the developer's coturn server once its ports open (2027-01-04); until
then the local Pion TURN server on the PC (`D:\tools\pv-turn`, Milestone C item 4),
run only while tests need it; stopped now, as are the emulator and the Gradle daemons.
Helper scripts (not committed, `build/p5b/`): `t1.sh <tag>`, `d-all.sh <tag> [skip]`
(now also runs `manifest-check.py`), `t2-only.sh <tag>`, `t2-class.sh <tag> <classes>`,
`emu-start-window.sh`, `emu-5b.sh`, `d-check.sh phone <actions> | phonelog | run <emu
actions> <log>`. Logs under `build/p5b/`. Every Gradle call sets
`JAVA_HOME=D:/tools/jdk-21`.

## Milestone A log (2026-12-30)

1. `git status`: clean apart from the untracked `docs/PHASE5B_BRIEF.md`. Branch `main`
   at `d1216f6` (Phase 5A committed). Xiaomi attached and authorized (Play services
   26.49.34, battery 83 %, Wi-Fi on); emulator booted with a window in 50 s.
2. T1 on the unchanged tree (`t1.sh a`, logs `t1a-*.log`): Debug **21/21** (73.1 s),
   Release **21/21** (24.2 s), 0 build warnings.

   ```
   cmake --preset windows-x64-tests
   cmake --build --preset windows-x64-tests-debug;   ctest --preset windows-x64-tests-debug
   cmake --build --preset windows-x64-tests-release; ctest --preset windows-x64-tests-release
   ```

3. Library versions (Maven metadata read 2026-12-30):

   | Library | Newest stable | Note |
   |---|---|---|
   | `io.getstream:stream-webrtc-android` | 1.3.10 (2025-09-11; nothing newer, `1.3.11-SNAPSHOT` only) | Apache 2.0 over BSD libwebrtc; POM depends on `kotlin-stdlib` 1.9.25 and `androidx.annotation` 1.9.1 only; minSdk 21; ABIs arm64-v8a, armeabi-v7a, x86, x86_64; the libwebrtc milestone is not named for 1.3.10 (m125 was the last named, at 1.3.5) |
   | `com.squareup.okhttp3:okhttp` | 5.5.1 (2026-10-22); **5.4.0 used** (2026-06-08) | WebSocket client for Realtime only. The `okhttp-android` variant of 5.5.0 and 5.5.1 declares `minCompileSdk=37` (AAR metadata read from the artifacts) and the trial build failed on `checkDebugAarMetadata` against compileSdk 36; 5.4.0 declares 36, 5.3.2 and older 1. AGP 8.9.3 recommends compileSdk 36 at most and is not upgraded (brief rule 4). 5.4.0 depends on `okio` 3.17.0 and `kotlin-stdlib` 2.1.21 |
   | `com.google.firebase:firebase-messaging` | 26.0.3 (2026-12-09; BoM 35.3.0) | FCM only, no analytics |

4. Foreground service research (developer.android.com, read 2026-12-30): Android 14+
   requires a type per foreground service; `dataSync` needs
   `FOREGROUND_SERVICE_DATA_SYNC` (no runtime prerequisite; apps targeting Android 15
   may not start it from `BOOT_COMPLETED`; the 6 hours per 24 h cap applies to
   `dataSync` for apps targeting Android 15); `remoteMessaging` needs
   `FOREGROUND_SERVICE_REMOTE_MESSAGING` and is described as "transfer text messages
   from one device to another"; `shortService` needs no type permission, runs about
   3 minutes from `startForeground`, cannot be sticky or start other foreground
   services. Background start exemptions include "the app receives a high priority
   message using Firebase Cloud Messaging"; the page says that when the message was
   downgraded, a start throws `ForegroundServiceStartNotAllowedException`, and advises
   checking `RemoteMessage.getPriority` first. On Android 13+ with `POST_NOTIFICATIONS`
   denied the service runs and its notification is shown in the task manager only.
   FCM docs: priority is lowered when messages do not produce user-facing
   notifications (7 days of behaviour per app instance); compare `getPriority()` with
   `getOriginalPriority()` per message; `onMessageReceived` gets "several seconds",
   slightly more for high priority.
5. Realtime protocol (supabase.com docs, read 2026-12-30): WebSocket
   `wss://<ref>.supabase.co/realtime/v1/websocket?apikey=<key>&vsn=1.0.0`; `phx_join`
   on topic `realtime:<name>` with `payload.config` (`broadcast.ack`, `broadcast.self`,
   `presence.enabled`, `private`) and `payload.access_token`; heartbeat on topic
   `phoenix` at least every 25 s; broadcast send as event `broadcast` with
   `payload.type = "broadcast"`, `payload.event`, `payload.payload`; `access_token`
   event for refresh (tokens with the `sb_` prefix ignored); `phx_leave`. Authorization:
   RLS policies on `realtime.messages` with `realtime.topic()` and `extension =
   'broadcast'`; private channels need `private: true` at join and "Allow public
   access" off in Realtime Settings; do not `alter table realtime.messages` in a
   migration (42501).
6. Cloudflare TURN (developers.cloudflare.com, read 2026-12-30): `POST
   https://rtc.live.cloudflare.com/v1/turn/keys/<key id>/credentials/generate-ice-servers`
   with `Authorization: Bearer <token>` and `{"ttl": <60..172800>}` answers 201 with
   `iceServers`: a STUN entry (`stun.cloudflare.com:3478` and `:443`) and a TURN entry
   with `username`, `credential` and URLs on 3478 udp and tcp, 5349 tls, 443 udp and
   tls, 80 tcp (no port 53 variant listed any more). TURN is billed per GB unless used
   with the Realtime SFU; no free allowance is stated on the pages read. Superseded on
   2026-12-30 (Milestone C item 3): the relay is the developer's coturn server.

7. T2 on the unchanged tree (`d-all.sh a`, `build-a.log`, `t2-a.log`, `t2-a-results.xml`,
   emulator log `t2-a-logcat.txt`): build of all variants, lint 0 errors 85 warnings;
   **92 tests, 1 failure, 1 skipped** (`LockBoundKeyTest`), 756 s. The failure,
   `VideoViewerTest.galleryViewerDeleteAndSweep` ("Cannot run onActivity since Activity
   has been destroyed already", 57.9 s), investigated from the log and not rerun: the
   gallery scenario closed through `EmptyActivity`, which took 1 019 ms to display, so
   more than 700 ms passed with no app activity started before `VideoActivity` was
   launched (13:33:33.618); the background lock of D-020 fired at 13:33:33.915
   (`lock: locking (background)`), the viewer finished itself, `LockActivity` was
   displayed at 13:33:34.511, and the next `onActivity` found a destroyed activity. The
   same mechanism as the October flake; emulator timing; no 5A or 5B code involved.
8. Trial build (`d-all.sh trial skip`, `build-trial.log`): the three libraries added
   (OkHttp at 5.4.0 after the 5.5.1 metadata failure of item 3), the merge rules
   removing `ACCESS_NETWORK_STATE` and `WAKE_LOCK` dropped, `ConnectTrial.kt` and the
   two scripted actions in the debug source set. Lint 0 errors, 85 warnings. APK bytes:
   debug 60 344 496 (5A 25 460 440, +34 884 056), benchmark 47 319 079 (19 374 501,
   +27 944 578), release 47 306 791 (19 366 309, +27 940 482). The native library is
   stored uncompressed: arm64-v8a 11 541 096, x86_64 12 819 952, so one ABI alone would
   be about 34.5 MB (arm64) or 35.8 MB (x86_64) for the release build. Classes defined:
   release and benchmark 17 996 (5A 15 337, +2 659: `org.webrtc` 496, `okhttp3` 371,
   `okio` 124, `com.google.firebase` 449, `com.google.android.datatransport` 317,
   Play services 2 040 to 2 113), debug 18 201. Merged release manifest
   (`trial-manifest-release.txt`): permissions `CAMERA`, `RECORD_AUDIO`, `INTERNET`,
   `ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS`, `WAKE_LOCK`,
   `com.google.android.c2dm.permission.RECEIVE` plus the AGP one; 11 activities as in
   5A; services `MetadataHolderService`, `CredentialProviderMetadataHolder`,
   `FirebaseMessagingService`, `ComponentDiscoveryService`, `TransportBackendDiscovery`,
   `JobInfoSchedulerService` (permission `BIND_JOB_SERVICE`), none exported; receivers
   `FirebaseInstanceIdReceiver` (**exported**, permission
   `com.google.android.c2dm.permission.SEND`, action `c2dm.intent.RECEIVE`) and
   `AlarmManagerSchedulerBroadcastReceiver` (not exported); provider
   `FirebaseInitProvider` (not exported). Resolved raises on the release classpath:
   `play-services-base` 18.5.0 to 18.9.0, `-basement` 18.5.0 to 18.10.0, `-tasks` 18.2.0
   to 18.4.1, `okio` 3.4.0 to 3.17.0, `firebase-components` 19.0.0 to 20.0.0;
   `okhttp-android` 5.4.0 comes with `okhttp` 5.4.0 (`deps-trial-release.txt`).
9. Trial runs (`trial.sh`, logs `trial-t*-phone.txt`, `trial-t*-emu.txt`), public
   Realtime channel with the publishable key, unsigned messages, STUN only, both devices
   on the home network (the phone on Wi-Fi, the emulator behind the PC on the same Wi-Fi),
   phone debug build installed over the benchmark 0.9.0 without a prompt, vault kept:

   | Run | Roles | Join to offer sent (viewer) | Answer | Channel open | 5 MB verified | Path (viewer view) | RTT | Notes |
   |---|---|---|---|---|---|---|---|---|
   | t1 | phone serves, emulator receives | 2.2 s join, offer at 2.5 s | 2.8 s | 4.3 s | 57.4 s (52.8 s transfer, 0.8 Mbit/s) | prflx/srflx udp | not read | hash ok; 4 881 sender stalls |
   | t2 | same | 2.0 s, 2.2 s | 2.6 s | 3.5 s | 82.8 s (78.8 s transfer) | prflx/srflx udp | 406 ms | hash ok; the phone Realtime socket failed mid-transfer (`SocketException`) after the phone screen went off behind the lock screen |
   | t3 | same, 64 KiB chunks | joined | none | none | timed out | none | | the phone Realtime socket failed before the offer arrived (screen off); no result |
   | t4 | emulator serves, phone receives | 1.0 s, 1.3 s | 1.5 s | 2.4 s | 29.5 s (26.8 s transfer, 1.6 Mbit/s) | srflx/prflx udp | 127 ms (phone), 164 ms (emulator) | hash ok |
   | t5 | phone serves, emulator receives | 2.2 s, 2.5 s | 2.7 s | 4.4 s | 27.2 s (22.5 s transfer, 1.9 Mbit/s) | prflx/srflx udp | 85 ms | hash ok; stats after completion list the selected pair only |

   Every selected pair was server-reflexive on one side and peer-reflexive on the
   other, never host to host, although the PC reaches the phone on the LAN in 5 ms
   (ping; the phone cannot ping the PC). Round trips of 80 to 400 ms and 0.8 to
   1.9 Mbit/s; t2 and t3 also show that the phone drops the WebSocket when the screen
   turns off with the app behind the lock screen. Item 10 says which link carried it.
10. Trial runs t6 to t9 (same setup; the trial now dumps every candidate pair with the
    local network type when ICE reaches connected or failed, and logs the network type
    of the selected pair; `pairs at ...` lines in the logs). The phone has mobile data
    on beside Wi-Fi (`dumpsys connectivity`: WIFI default, MOBILE[LTE] connected).

   | Run | Result |
   |---|---|
   | t6 | ICE failed on both sides within seconds of the answer; no candidate pair in the stats of either side; the phone gathered two srflx candidates (t5 had three) |
   | t7 | as t6; the phone Realtime socket also failed (`SocketException`) during the 120 s wait |
   | t8 | as t6, with the pair dump at failed: `pairs=[]` on both sides |
   | t9 | connected; phone at connected: `pairs=[cellular:srflx/prflx:succeeded* wifi:host/host:in-progress cellular:host/srflx:in-progress ...]`, emulator: `[wifi:prflx/srflx:succeeded* wifi:host/srflx:in-progress wifi:host/host:in-progress ...]`; channel open 4.5 s, 5 MB verified 29.5 s (24.5 s transfer), rtt 74 ms (emulator) and 129 ms (phone); at the end only the selected pair remains |

   Reading: the pair that carries the data is the phone's **cellular** server-reflexive
   candidate to the emulator seen from the home router's public address. The Wi-Fi
   host-to-host pairs never succeed (the emulator's host address is private to the
   emulator process; the emulator's checks to the phone's Wi-Fi address produce no
   peer-reflexive pair on the phone) and the hairpin pairs (host to the other side's
   srflx behind the same router) fail. When the phone gathers no cellular candidate
   (t6 to t8), ICE has nothing and fails. Consequences in `docs/PHASE5B_DESIGN.md`
   Sections 2.3 and 13 and item CP-11. The earlier hairpin reading of item 9 was wrong;
   the candidate types alone could not tell the two apart.
11. Code state at the end of Milestone A: `android/app/build.gradle.kts` (three
    libraries), `android/app/src/main/AndroidManifest.xml` (two removal rules dropped),
    debug-only `ConnectTrial.kt` and two scripted actions in `ScriptActivity.kt`. The
    trial code compiles (`build-trial8.log`) and is marked for removal in Milestone D.
    `git diff` shows no secrets; the Supabase URL and publishable key come from
    `secrets.properties` through `BuildConfig` as in 5A.

## Milestone B log (2026-12-30)

1. `docs/PHASE5B_DESIGN.md` written: Sections 1 to 19, decisions D-060 to D-070,
   checkpoint items CP-1 to CP-11, answers to the three checkpoint questions in
   Sections 11 (signing when locked, separate wake, service, sign, channel and payload
   results), 13 (benchmark repeat: background cell up to `sign=owner_locked`, plus the
   foreground cell in full) and 10 (FCM priority logging, the downgraded case and the
   inline fallback). Nothing applied to the server. Setup steps 1, 2 and 4 of Section 17
   given to the developer; step 3 (Realtime public access off) waits until the trial code
   is gone. Stopped at the checkpoint.
2. Checkpoint decision (developer, 2026-12-30): CP-1 to CP-10 approved with these
   changes, CP-11 decided as "wake to channel open, no firewall rule". All are in the
   design now. Signaling and session: (1) a message of another `sid` is ignored and an
   `ice` message with an old counter is dropped, neither ends the session; a bad
   signature or wrong sender still does; (2) after the data channel is open a lost
   Realtime socket is logged and the session continues, before that each side may
   rejoin once within the 20 s limit; (3) `ServeService` holds a partial wake lock for
   the session only, with a timeout, released on every exit (D-069, Section 9);
   (4) T78 names the signaling server as a possible forger of the unsigned status.
   Server: (5) `register_device(token)` as `security definer` on `auth.uid()`, taking
   the token away from any other user's row; no client insert or update on `devices`;
   `DevicesTest` adjusted; (6) the wake data carries the target user id and the receiver
   drops a message for another account; (7) the rate limit runs in a SQL function for
   `service_role` only, through rpc; (8) a device row is deleted only on `UNREGISTERED`,
   `INVALID_ARGUMENT` is 502 with the row kept; (9) confirm the platform key variables
   before relying on them. Measurements: (10) 1 MB payload in all cells, success is
   channel open and hash verified, the 10 s median is wake to channel open, plus 5
   attempts of 5 MB in the mobile-data and relay cells for throughput; (11) both swiped
   cells 5 attempts with a new swipe each, and a new 20-attempt cell with `am kill`
   before every attempt, process checked gone; (12) screen-off cell with USB unplugged,
   first attempt after 10 minutes then every 5 minutes, owner results from `serve_log`
   by `sid`; (13) Doze cell confirms `IDLE` before every attempt and records USB
   connected; (14) `fgs` and `prio` come from the owner's log by `sid`; (15)
   `turn-credentials` deployed before any cell. Tests: (16) `galleryViewerDeleteAndSweep`
   may be fixed on the test side only. Two things done a little differently, said here
   and in the design: `wake_claim` does the rate limit and hands back the target's
   token in the same service-role call (one round trip), and each function carries its
   own copy of the key helper instead of a shared file, so a function is one paste.
   D-071 (functions validate the bearer themselves, "Verify JWT" off, key variables
   `SUPABASE_PUBLISHABLE_KEYS` and `SUPABASE_SECRET_KEYS`) and D-072 (clients write
   `devices` only through `register_device`; `wake` reaches the database only through
   `wake_claim` and `device_drop`) added.

## Milestone C log (2026-12-30)

1. Research for change 9 (Supabase docs "Environment variables" and "Migrating to
   publishable and secret API keys", read 2026-12-30): functions receive
   `SUPABASE_PUBLISHABLE_KEYS` and `SUPABASE_SECRET_KEYS` as JSON keyed by key name,
   the first key under `default`, beside the legacy `SUPABASE_ANON_KEY` and
   `SUPABASE_SERVICE_ROLE_KEY` (legacy JWT keys, deprecated for early 2027); the
   gateway's "Verify JWT" parses the bearer as a legacy JWT and the migration page says
   to deploy with it off when the new keys are in use. Both functions read the new
   variables first and report which kind they found on `GET` (names, never values).
2. Written: `supabase/migrations/0003_signaling.sql` (`devices` with `register_device`,
   `wakes` with `wake_claim` and `device_drop` for `service_role` only, `profile_by_id`,
   the two `realtime.messages` policies), `supabase/functions/turn-credentials/index.ts`,
   `supabase/functions/wake/index.ts`. Type-checked with TypeScript 5.9.3 through
   `npx` (npm cache on `D:/tools/npm-cache`, no install) against a four-line stub of
   the Deno globals: both files clean. `build/p5b/c-calls.py` written for the scripted
   calls after deployment (reads `android/secrets.properties`, prints status codes and
   shapes only). Waiting for the developer's "done".
3. Relay change (developer, 2026-12-30): coturn on the developer's own Linux server
   replaces Cloudflare TURN (P5B-2 and the Cloudflare parts of P5B-9); Cloudflare's
   public STUN server stays. `turn-credentials` rewritten: the user check unchanged,
   then coturn `use-auth-secret` credentials (`username = "<expiry>:<user id>"`,
   `credential = base64(HMAC-SHA1(secret, username))`, lifetime 3600 s, `crypto.subtle`),
   answer `iceServers` with the STUN entry first and one TURN entry with
   `transport=udp` and `transport=tcp` on 3478, no `turns:` URL (no certificate yet);
   503 `not_configured` when `TURN_HOST` or `TURN_SHARED_SECRET` is missing, which the
   app reads as `turn=none`. Function secrets `TURN_HOST` and `TURN_SHARED_SECRET`
   replace `CF_TURN_KEY_ID` and `CF_TURN_KEY_TOKEN`. Design Sections 1, 7, 14, 15 (T74,
   T75, new T82, residual) and 17 updated, D-064 amended. `c-calls.py` checks the shape
   (STUN first, two `turn:` URLs with both transports, no `turns:`, username
   `<digits>:<caller id>`, 28-character base64 credential, expiry 3600 s ahead within
   a minute) and prints neither the host nor the credential. Type check clean. `wake`
   and the migration unchanged. The server address and the secret appear nowhere in
   the repository, the logs or the reports.
4. Local relay (developer, 2026-12-30): the hosting firewall blocks the coturn ports
   until 2027-01-04, so a small TURN server on this PC stands in; app code, function
   and design unchanged apart from the measurement notes (design Sections 13 and 17).
   No Go toolchain was present (`D:\tools\go` did not exist, no zip anywhere on D: or
   in Downloads), so the official portable archive `go1.27.5.windows-amd64.zip` was
   downloaded from go.dev to `D:\tools\go-download`, its SHA-256 checked against the
   go.dev listing, and extracted to `D:\tools\go`; no installer, nothing system-wide.
   `D:\tools\pv-turn` (outside the repository): `main.go` on `github.com/pion/turn/v4`
   4.1.4 with `LongTermTURNRESTAuthHandler` (username `<expiry>:<user>`, password
   base64 HMAC-SHA1, the same scheme as coturn `use-auth-secret`), realm
   `privatevault`, 3478 udp and tcp, `RelayAddressGeneratorPortRange` 49160 to 49260,
   relay address from the command line, Pion logging at error level so no peer
   address is logged; `cmd/check/main.go` makes one allocation with a generated
   credential and prints the outcome and relay port only, and refuses an expired one;
   `run.sh` reads the Wi-Fi IPv4 address at run time. GOPATH, GOCACHE, GOMODCACHE and
   GOTMPDIR under `D:\tools`. `go vet` clean; `pv-turn.exe` 5 688 832 bytes,
   `pv-turn-check.exe` 5 535 744 bytes. A 64-hex-character random secret was written
   to `D:\tools\pv-turn\secret.txt` and not printed. The firewall rule (inbound,
   program `pv-turn.exe`, remote address local subnet) is added and removed by the
   developer. Neither the PC address nor the secret is written anywhere in the
   repository, the logs or the reports.
5. Local relay checks (2026-12-30 15:52, firewall rule added by the developer, relay
   started with `run.sh` in the background): the server listens on udp and tcp 3478;
   `pv-turn-check` from the PC with a generated credential: allocation ok (relay port
   49193, inside 49160 to 49260); with an expired credential: refused, the server log
   shows the expired-username error; from the Xiaomi over adb, `nc` to the relay on
   3478 connects and returns 0 (through the firewall rule), the same to the closed
   port 3479 times out (124). Supabase deployment and secrets not confirmed yet, so
   the server checks (`c-calls.py`) have not run. The relay keeps running only while
   tests need it.
6. Server checks (developer "done" 2026-12-30: migration run, both functions deployed
   with Verify JWT off, five function secrets set, the TURN ones pointing at the local
   relay; `python -I build/p5b/c-calls.py`, outputs `c-calls-1.txt`, `c-calls-2.txt`).
   First run 28 of 31: the three failures were in the check script, confirmed by
   probes before any change: (a) `Retry-After` and `Cache-Control` were present but
   looked up with the wrong case; (b) and (c) the two `DELETE` checks sent
   `Prefer: return=representation`, which makes PostgREST select every column of the
   deleted row, and the token column has no client grant, so 403 42501 "permission
   denied for table devices"; a plain delete by B on A's row answers 204 with
   `Content-Range */0` and A's row stays, and A's delete with `select=user_id`
   answers 200 with one row. Script fixed (case-insensitive headers; the delete checks
   now use `count=exact` and `select=user_id`, plus one check that the whole-row
   representation is refused). Second run **32 of 32**: 401 without a bearer and with
   the publishable key as bearer on both functions; both report `publishable: new,
   secret: new` (the project provides `SUPABASE_PUBLISHABLE_KEYS` and
   `SUPABASE_SECRET_KEYS`, and the new secret key works against `wake_claim`);
   `turn-credentials` answers STUN first, two `turn:` URLs udp and tcp on one host, no
   `turns:`, username `<expiry>:<caller id>` 3600 s ahead, 28-character credential,
   `Cache-Control: no-store`, and the issued credential made one allocation on the
   local relay (relay port 49249), so the secret in Supabase matches the relay's;
   `wake` 400 on a bad target, bad sid and self, 404 `no_device`, 429 with
   `Retry-After: 10` inside 10 s, 502 `{"error":"fcm","status":400}` for a made-up
   token with the row kept (FCM was reached with a valid service-account access
   token; the 400 is about the token); `devices`: direct insert and update 403 42501,
   `register_device` 204 and a second call moves `updated_at`, the same token
   registered by A removes B's row, selects return the own row only and
   `select=fcm_token` is 42501, B's delete on A's row affects 0 rows; `profile_by_id`
   returns the public profile; `wake_claim`, `device_drop` and the `wakes` table are
   42501 for a client. Note for Milestone D: the sign-out `DELETE` on `devices` must
   not ask for the whole row back (`Prefer: count=exact`, or `select=user_id`). The
   local relay was stopped after the checks.

## Milestone D log (2026-12-30)

1. Trial code removed first: `ConnectTrial.kt` deleted, the `trial_*` actions taken out
   of the debug `ScriptActivity` (`build-d0.log`, debug build clean without them). Then
   the developer turned Realtime "Allow public access" off (setup step 3); no Realtime
   test ran before that.
2. Code written as in the design (Sections 4 to 11, 13, 16): `Signaling.kt`
   (`RealtimeSignalingService`, private join with the user's token, ack-aware send,
   fixed-delay heartbeat), `SignedMessages.kt` (`MessageSigner`, `IdentitySigner`,
   message and certificate forms, `MessageVerifier` with the checkpoint 1 rules),
   `PeerSession.kt` (one peer connection and one ordered channel, 16 KiB frames,
   1 MiB high water, stats path line), `Sessions.kt` (`ConnectSession`,
   `ServeSession`, `ServeLog`, result lines of Section 13), `Serving.kt`
   (`WakeReceiver`, `ServeService` with the dataSync foreground type, the 90 s partial
   wake lock, the inline fallback, `onVaultLocked`), `DeviceRegistry.kt`
   (`register_device` on token change, removal before sign-out with
   `Prefer: count=exact`), debug `ServingKey.kt` (`ServingKeyStoreImpl`, Keystore alias
   `pv_debug_serving`, 24 h certificate; `DebugHooks` loaded by reflection), the JNI
   helpers `nativeIdentityKeypair` and `nativeIdentityAdopt`, the account service
   methods (`profileById`, `registerDevice`, `removeDevice`, `turnCredentials`, `wake`),
   `PvApp` (Firebase from the four `BuildConfig` values, no google-services plugin,
   `FirebaseInitProvider` removed), the scripted actions of Section 9 and the
   `unlocked` entry of `ScriptActivity` (the owner's phone keeps its PIN off the
   command line). Manifest: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`,
   `POST_NOTIFICATIONS`, `ServeService` and `WakeReceiver` not exported. Version 0.10.0
   (code 10). `SupabaseHttpAccountService.exchange` is `protected` so the tests can see
   every status. `SignedMessages.buildCert` takes a `MessageSigner`, so the tests sign
   certificates with fresh keys.
3. Tests of Section 16 written: `SignedMessageTest` (11), `SignalingAuthTest` (5),
   `ServerFunctionTest` (4), `DevicesTest` (4), `LoopbackChannelTest` (3), shared
   `TestUsers` (sign-in once per process, raw requests), and the manifest check as a
   host-side script (`manifest-check.py`, permissions, exported components, no
   provider). `galleryViewerDeleteAndSweep` fixed on the test side only (checkpoint
   change 16): the gallery cannot stay in front because the step under test locks the
   vault and that destroys it; the gap came from closing the destroyed scenario, which
   runs `EmptyActivity` twice and restarts the 700 ms background timer right before the
   viewer launch. Both gallery scenarios are now closed after the test and the viewer
   launch waits out the timer through the existing `ensureUnlocked()` helper. Lock
   timing unchanged.
4. Build (`d-all.sh d skip`, `build-d.log`): debug, debug androidTest, lintDebug,
   benchmark, release all built; lint 0 errors, 87 warnings (85 before 5B; the two new
   ones are `UseKtx` on `SharedPreferences.edit` in `DeviceRegistry`; a
   `DiscouragedApi` warning on `scheduleAtFixedRate` was fixed by `scheduleWithFixedDelay`,
   final lint 86 warnings, `lint-d-final.log`). Manifest check PASS on all three variants
   (10 permissions as listed in Section 16; exported exactly `LockActivity` and
   `FirebaseInstanceIdReceiver`, debug also `ScriptActivity`; no provider). APK bytes:
   debug 53 420 518, benchmark 47 417 447, release 47 405 159.
5. First T2 (`t2-d-hang.log`, stopped by hand): hung for 80 minutes in
   `LoopbackChannelTest.flippedAnnouncedHashIsAMismatch`. Diagnosed with a JDWP attach
   (`jdb`, stacks in `t2-d-hang-stacks.txt`): the test's in-memory signaling called the
   other peer connection from inside each `onIceCandidate` callback, so both WebRTC
   signaling threads waited on each other and `PeerConnection.close()` waited on them.
   Test-side only; the app forwards candidates through the Realtime channel and a
   queue. Fixed by relaying through one executor thread. The 65 tests before the hang
   had passed, including the 5 MB loopback transfer in 0.5 s.
6. Second T2 (`t2-d2.log`, `t2-d2-results.xml`): **119 tests, 2 failures, 1 skipped**
   (`LockBoundKeyTest`, no secure lock screen), 822 s, `galleryViewerDeleteAndSweep`
   passed (103 s). The two failures were wrong expectations in the new tests:
   `SignalingAuthTest.malformedTopicIsRefused` (a topic `pair:<own id>` passes the
   policy, which only requires the prefix and the caller in slot 2 or 3; only the
   caller can join such a topic, so the test now checks another prefix instead) and
   `SignedMessageTest.unknownTypeAndUnsignedStatus` (the unsigned ready lacked `ts` and
   `n`, so the verifier said stale before it reached the signature; the test now
   carries them). Both classes rerun (`t2-d3`): 16 of 16 passed. New-test timings:
   `DevicesTest` 1.6 to 3.6 s each, `ServerFunctionTest.wakeWithoutADeviceThenRateLimited`
   16 s (two 10 s limit waits), `SignalingAuthTest` joins 2.5 to 6.8 s, loopback 5 MB
   0.5 s.
7. Devices for the check: debug build installed on the emulator (fresh vault after T2,
   which erases the app vault; Google sign-in on the emulator driven by uiautomator,
   handle `@drulz_emu`, key published, device registered, notifications granted) and on
   the Xiaomi (`install -r`, no prompt, vault kept, 80 objects). Phone setup through
   `d-check.sh phone notify_permission,device_register,account_status`: the developer
   tapped Allow; log shows `notifications: allowed`, `device: registered`, profile key
   equal to the device key. Mobile data off on the phone, local relay running.
8. First connects failed at the wake: `wake Failed (502, fcm 400)`. To see FCM's reason
   the function now returns `code` and `detail` (FCM's sentence) in the 502 body and
   logs them, and the viewer prints them; the developer redeployed `wake`. The sentence
   was "Invalid data payload key: from": FCM reserves `from`. Data keys renamed to
   `viewer` and `owner` (function, `WakeReceiver`, design Section 10), `wake`
   redeployed again, debug build reinstalled on both devices. The Milestone C check
   that read the 400 for a made-up token as "about the token" was wrong: the body was
   refused for the key, before the token.
9. Two-device check (`D1d-connect-*.txt`, `D2-relay-*.txt`; emulator viewer, Xiaomi
   owner unlocked in the foreground, 1 MB payload, local relay, mobile data off):

   | | normal | relay forced |
   |---|---|---|
   | wake sent (viewer) | 4 568 ms | 3 146 ms |
   | service: owner ready (viewer) | 7 067 ms | 5 963 ms |
   | sign | ok (identity) | ok (identity) |
   | channel open (viewer) | 8 164 ms | 7 170 ms |
   | payload verified (viewer) | 11 023 ms, first byte 8 423 ms | 9 143 ms, first byte 7 347 ms |
   | path (viewer / owner) | wifi:srflx/host udp rtt 7 ms / wifi:relay/srflx udp relay-udp rtt 32 ms | wifi:relay/host udp relay-udp rtt 10 ms / wifi:host/relay udp rtt 22 ms |
   | FCM priority (owner) | delivered 1, original 1, age -232 ms | 1, 1, age -101 ms |
   | foreground service | started after 27 ms | started after 25 ms |
   | owner outcome | ok at 6 504 ms, 0 stalls | ok at 5 957 ms, 0 stalls |

   Both sides report `sign=identity` and `outcome=ok`; the owner's channel opened 3.7 s
   and 3.9 s after the push. The normal connect's selected pair already used the local
   relay on the phone's side (the phone's Wi-Fi host pairs do not form, Milestone A
   item 10), so on this network the two cells will look alike. The negative FCM age is
   clock offset between the phone and Google.
10. Wrap-up: relay, emulator and Gradle daemons stopped. `git status`: 12 tracked files
    changed (328 insertions, 18 deletions) plus the new sources, tests, functions,
    migration and docs listed above; a scan of every changed and new file and of the
    device logs found no address, key, token or email. Nothing committed. T2 was last
    run in full before item 8; the changes since are the wake detail fields, the data
    key rename and the `unlocked` entry, exercised by item 9 and by lint.

## Milestone E log (2026-12-31, second group)

Plan change (developer, 2026-12-31): development stays local until launch
preparation; the two mobile-data cells, the 5 MB throughput samples and the hosted
relay are deferred to then and recorded as "deferred, not run".

1. `git status` clean on `main` at `6989314` (first group committed). The adb server
   had stopped overnight and the phone was not enumerated by Windows at all until the
   developer re-seated the cable (about 25 minutes). The PC's Wi-Fi address had changed
   overnight (same /24): `e-turn-check.py` reported the deployed `TURN_HOST` as a stale
   address and the allocation failed; the developer set the secret to the new address
   and the check passed (host equals the Wi-Fi address, allocation ok, relay port
   49208). Mobile data was on again and was turned off by the developer. Serving key
   reissued at 10:11 (`E3-key-phone.txt`), the 81 first-group records saved to
   `E0b-serve_log_before.txt` and the log cleared. The benchmark APK from Milestone D
   predated the item 8 fixes and was rebuilt (`build-e-benchmark.log`, 2 m 4 s).
2. **Defect found and fixed.** The first swiped attempt (`E-swipe-prefix.tsv`,
   10:14) failed `unreachable` on the viewer while the owner's log read
   `fgs=started ... outcome=join_unauthorized`: the wake arrived and cold-started the
   process, the service started, the lookup refreshed the expired access token (the
   phone had been idle 14 hours), but the Realtime join sent the session object
   captured at the start of the run, so the server refused the old token. Design
   Section 5.1 intended the join to refresh first. Fix in `Sessions.kt`: all six join
   and rejoin sites run inside `AccountManager.withSession`, and an `AccountException`
   from the refresh ends the session as `unauthorized` (viewer) or
   `join_unauthorized` (owner). Debug and benchmark rebuilt (`build-e-fix.log`),
   debug installed on both devices (vault and serving key kept). The first group never
   met this because the phone was in use all evening; the first wake after a long
   pause is exactly the product case. Design Section 5.1 records it.
3. Swiped from recents, MIUI defaults (`E-swipe-default.tsv`; the developer opened
   the app and swiped it away before each attempt; the runner fires when the process
   is gone, `WAIT_SWIPE=1`): **5 of 5 ok**, process gone before every wake, cold start
   every time (age 311 to 639 ms), foreground service started in 22 to 33 ms, wake to
   channel open median 5 138 ms, worst 5 604 ms, owner path `wifi:host/srflx` 5 of 5.
   The brief expected failures here; on this MIUI 14 the swipe stops the process but
   does not block the high-priority push. The emulator now labels its own network
   `cellular` in the viewer path (an emulator label; same PC network as yesterday).
4. Swiped, Autostart on (`E-swipe-autostart.tsv`): the MIUI 14 app page has no
   Autostart entry; the list is `AutoStartManagementActivity` of the Security app,
   opened from adb for the developer, who switched PrivateVault on and off again
   afterwards. **3 attempts run, 2 ok** (wake to channel open 5 056 and 4 669 ms),
   then stopped at the developer's request (the per-attempt swipe is the one step
   that cannot be scripted; no setting at all, as attempt 3 shows, is needed on this
   phone). Attempt 2 `unreachable` with no delivery line on the phone at all: the wake
   was sent a few seconds after the swipe that stopped the process and never reached
   the app; the next wake 25 s later did. The first lost wake in 88 attempts.
   Reported as 2 of 3, not as a 5-attempt cell.
5. Notifications denied (`notif-denied.sh`, `E-notif-denied.tsv`): `pm revoke
   POST_NOTIFICATIONS` (which ends the process), Home, 5 background attempts, `pm
   grant`: **5 of 5 ok**, wake to channel open median 3 578 ms, worst 4 020 ms,
   foreground service started 24 to 29 ms after receipt in all 5, no notification
   record for the app afterwards, permission confirmed granted again.
6. Screen off, unplugged: battery 100 %, launcher in front, app locked (serving key),
   developer pressed power and unplugged at 10:47; `SCHEDULE=600:300 cells.sh
   screenoff 20` started 10:47:19. **The first run measured nothing**
   (`E-screenoff-emunet.*`): the emulator had lost its network at about 10:59 (its
   virtual Wi-Fi stopped validating and a cellular agent appeared; `ping` reported
   "Network is unreachable"), so every viewer attempt failed the handle lookup with
   `UnknownHostException` before any wake was sent, the runner saw no result line and
   timed out at 200 s five times, and stopped. No wake reached the phone, whose state
   was untouched. The PC's network and the TURN check were fine. Emulator restarted
   (`emu kill`, `emu-start-window.sh`, 40 s), server reachable again
   (`account_status`), the runner now ends an attempt on the action's `FAIL` line too
   (`outcome=viewer_exception_<class>`), and the cell was restarted at 11:42 with
   `SCHEDULE=0:300` (the phone had then been off and unplugged for 55 minutes, past the
   design's 10): attempt 1 ok, wake to channel open 5 452 ms.
   Result (`E-screenoff.*`, 11:42 to 13:17, phone screen off and unplugged throughout):
   **19 ok of 20**, wake to channel open median 4 457 ms, worst 5 757 ms; wake to
   payload median 5 170 ms, worst 11 490 ms. Attempt 18 (13:07) failed on the viewer:
   the Realtime join was refused (`connect: join NotAllowed`), so no wake was sent and
   the phone has no record of it; the next attempt five minutes later was ok. The
   viewer logs the kind only, not the server reason word (finding, below). Developer
   plugged the cable in at 13:29; battery 95 % (100 % at 10:47, 2 h 42 min unplugged,
   20 wakes), screen Dozing, app process not running. `serve_log.txt` pulled
   (`E-screenoff-serve_log.txt`, 32 records in all); all 19 ok attempts matched by sid:
   priority 1/1 for all 19, receipt to service start median 36 ms, worst 58 ms, signed
   with the serving key 19 of 19, owner path direct 15, relayed 4 (`prflx/srflx relay`).
7. Idle battery (part 4): `idle.sh start` at 13:30:57 with the cable in: battery 95 %,
   screen Dozing, app process not running, 0 socket rows for the app uid,
   `batterystats --reset`. Developer unplugged at 13:34:54; one hour, no attempts.
   Developer plugged in at 14:47; `idle.sh end` 14:47:38: battery 92 % (95 at the
   unplug), app process not running, 0 socket rows. `dumpsys batterystats --charged
   com.privatevault.app` (`E-idle-end-app.txt`): the app's uid section reads "(nothing
   executed)" for the 1 h 13 min on battery. The phone itself was not idle: screen on
   17 min 48 s in two stretches, with the MIUI video player, Reddit and Facebook in the
   per-uid list, so the whole-phone drop (145 mAh) says nothing about the app. The
   app-level reading is the result.
8. Benchmark build (part 5): `app-benchmark.apk` (10:16, with the D-073 fix) installed
   over the debug build with `install -r` at 14:48 (vault kept, no serving key, flags
   without DEBUGGABLE). Background cell `EXPECT=owner_locked cells.sh bg 20
   E-bench-bg` 14:49 to 14:56, phone screen off (Dozing, USB connected): **20 of 20
   `owner_locked`**, wake to service median 1 522 ms, worst 2 860 ms; owner session
   total median 1 413 ms; priority 1/1 all 20; service started 30 to 48 ms after
   receipt; the unsigned status message was the only message each time.
   Foreground cell: developer unlocked at 14:59 (`cells.sh fg 20 E-bench-fg`, 15:00):
   **stopped by the 5 in a row rule at attempt 16**: 11 ok of 16, median wake to
   channel open 3 338 ms, worst 3 866 ms, signed with the identity key, owner path
   direct 10, relayed 1. Attempt 12 (15:04:59): the wake arrived with the vault open,
   the identity signer was chosen, and 0.5 s later the app's 5 minute idle lock fired
   (`lock: locking (idle)`; the unlock was at 14:59:40 and the developer's touch came
   after). The session joined at 15:05:00 and the first signed message (`ready`) threw
   `IllegalStateException` ("vault not open") out of `ServeSession.run`; the service
   thread logged `serve: IllegalStateException`, no result line was written, the
   channel was not left, and the viewer waited to its limit (`unreachable`). Attempts
   13 to 16 then ran with `LockActivity` in front and ended `owner_locked` as the
   benchmark build has no serving key. Recorded in the design (Section 14 row) as a
   5C fix; not changed in 5B. The 4 locked attempts are not foreground attempts; 8 more
   run after a fresh unlock to make 20 unlocked attempts.
   Second unlock 15:11; `APPEND=1 cells.sh fg 8 E-bench-fg` 15:11 to 15:14: 8 of 8 ok.
   Foreground total: 20 unlocked attempts, **19 ok**, median wake to channel open
   3 338 ms, worst 3 866 ms (`E-bench-fg.tsv` holds 24 rows; the 4 `LockActivity`
   rows are listed, not counted). Attempt 18's owner line reads `ok_channel_closed`
   (the viewer closed first); the viewer's result was ok.
9. Part 6. Debug build reinstalled on the phone 15:15 (`install -r`, flags
   DEBUGGABLE, vault and serving key kept). Emulator `leak_scan` (`E-leak-emu`): 0
   findings, 12 files, 0 MediaStore rows. Full T2 started 15:15 (`t2-only.sh e`,
   `t2-e.log`, `t2-e-results.xml`). Developer unlocked the phone app at 15:18;
   `leak_scan,serve_key_clear,serve_status` (`E-leak-phone-phone.txt`): 0 findings, 98
   files, 0 MediaStore rows, 80 objects; serving key cleared, then absent; 32 serve
   records. T2: **119 tests, 1 failure, 0 errors, 1 skipped**, 802 s. The failure is
   `AudioCaptureTest.mutedDeniedAndOldClipsPlaySilent`, `expected:<[on]> but
   was:<[error]>` at the recording after the microphone permission is granted back.
   Emulator logcat: `audio started` 1.5 s after the recording's clock start, the first
   `AudioRecord` read 1.1 s after that, and the recorder's 2 s wait for the encoder's
   audio format expired (`audio format not ready, recording without audio`) about 100
   ms before the format arrived; the next recording 4 s later had its format in 230
   ms. Same timing case as Stage 3F runs d1, d2, d17 and d19 (`build/p3f`); no audio
   code changed in 5B. The class was rerun once after the cause was read (item 10).
10. `AudioCaptureTest` rerun alone after the cause was read (`t2-e-audio-rerun.log`,
    `-results.xml`): **3 of 3 pass**, 148 s. `lintDebug` (`lint-e.log`): the analysis
    tasks reran over the changed `Sessions.kt`, the report task was up to date, so the
    result is unchanged from Milestone D: **0 errors, 86 warnings**.
11. Wrap-up: test report written (`docs/PHASE5B_TEST_REPORT.md`), roadmap header and 5B
    row updated, relay, emulator and Gradle daemons stopped, working tree scanned for
    addresses, emails and tokens (none). Nothing committed.

## Milestone E log (2026-12-30, first group of cells)

1. `git status` clean on `main` at `bb0223e` (Phase 5B Milestones A to D committed).
   Phone: debug 0.10.0, Wi-Fi connected, mobile data off (`settings get global
   mobile_data` 0; the two LTE agents in `dumpsys connectivity` are IMS only), USB
   powered, battery 100 %, screen timeout 10 min, stay-awake off, Doze enabled.
   Emulator booted with a window (`emu-start-window.sh`), debug 0.10.0, unlocks in
   4.1 s, signed in as `@drulz_emu`, profile key equal to the device key. The relay
   firewall rule of Milestone C is still present.
2. Pre-check (`python -I build/p5b/e-turn-check.py`, relay started with `run.sh`):
   the deployed `turn-credentials` issued a credential with username
   `<expiry>:<caller>` 3600 s ahead; the host in its `turn:` URLs is an IPv4 literal
   equal to this PC's current Wi-Fi address; the credential made one allocation on the
   local relay (relay port 49197). Neither the address nor the credential was printed.
3. Serving key: the developer unlocked the app on the phone; `d-check.sh phone
   serve_log_clear,serve_key_issue,serve_status` (log `E1-key-phone.txt`): unlock
   12.6 s, 80 objects, serve log cleared (the two Milestone D records were saved to
   `E0-serve_log_before.txt` first), `serving key: issued, expires in 24 h`.
4. Cell runner `cells.sh <fg|bg|kill|doze> <n> [tag]`: restarts and unlocks the
   emulator app for every attempt (`unlock_pin=<throwaway>,connect=drulz`), sets the
   owner state first (Home intent; Home then `am kill` until `pidof` prints nothing,
   `am force-stop` as a recorded fallback that was never needed; `dumpsys deviceidle
   get deep` must print `IDLE`, re-forced otherwise), streams `logcat -s
   PrivateVault:I` from both devices for the whole cell, joins the viewer's `connect:
   result` and the owner's `serve: sid=` lines by `sid`, waits 8 s after each attempt
   (the shortest distance between two wake calls was about 24 s; the limit is 10 s),
   stops after 5 failures in a row, pulls `serve_log.txt` at the end and prints
   `e-summary.py`. The first start of the foreground cell was aborted after its first
   attempt by a counting bug in the script (a `grep -c` fallback printed a second
   `0`); that attempt succeeded (`E-fg0-*.txt`, wake to channel open 4.2 s) and is not
   counted. About 27 to 33 s per attempt; each cell took 9.5 to 11 minutes.
5. Results (viewer times from `connect:` start; intervals in ms; success is channel
   open and the 1 MB hash verified; 20 attempts each, none rate limited or skipped):

   | Cell | ok | wake to service median / worst | service to channel | channel to payload | **wake to channel open** median / worst | wake to payload | FCM prio | fgs | sign (owner) | owner path: direct / relay |
   |---|---|---|---|---|---|---|---|---|---|---|
   | Foreground, unlocked | **20/20** | 2 457 / 3 310 | 1 351 / 1 985 | 1 274 / 5 836 | **3 885 / 4 654** | 5 234 / 9 855 | 1/1 all | started all, 20 to 39 ms | identity 17, serving 3 | 16 / 4 |
   | Background (Home) | **20/20** | 2 086 / 2 730 | 1 420 / 1 671 | 1 283 / 1 956 | **3 491 / 4 006** | 4 861 / 5 889 | 1/1 all | started all, 24 to 52 ms | serving 20 | 13 / 7 |
   | Process killed (`am kill`) | **20/20** | 3 148 / 4 195 | 1 486 / 1 963 | 1 618 / 6 094 | **4 702 / 5 752** | 6 481 / 10 762 | 1/1 all | started all, 19 to 49 ms | serving 20 | 15 / 5 |
   | Doze forced | **20/20** | 2 143 / 2 656 | 1 368 / 1 924 | 1 635 / 2 606 | **3 552 / 4 171** | 5 074 / 6 249 | 1/1 all | started all, 27 to 51 ms | serving 20 | 14 / 6 |

   Paths over the 80 attempts, owner side: `wifi:host/srflx udp` 57, `wifi:relay/srflx
   udp relay-udp` 21, `relay-tcp` 1, `wifi:host/relay udp` 1; viewer side:
   `wifi:srflx/host udp` 52, `wifi:srflx/relay udp` 27, unknown 1 (background attempt
   18: the viewer's stats held no nominated pair when read; the owner recorded
   `host/srflx`). So on this network, with mobile data off, a direct Wi-Fi path did form
   in 57 of 80 attempts (the Milestone A trial never saw one with mobile data on); the
   rest went through the local relay on the owner's side. Round trips 5 to 132 ms.
   FCM message age (sent time to receipt) was -230 to +66 ms in the cells where the
   process was alive (clock offset) and 238 to 494 ms in the killed cell, which is the
   process start. Owner `outcome=ok` in all 80 (the viewer's `bye` arrived).
   Failures: none. Nothing to investigate.
6. Observations per cell. Foreground: the app's idle lock fired twice during the cell
   (attempt 8 shows `LockActivity` in front; attempts 7, 8 and 20 were signed with
   the serving key), the developer re-entered the PIN once; the cell is therefore 17
   attempts unlocked and 3 locked with the app still in front. Background: the
   launcher was in front and the process (pid 7509) stayed alive across all 20
   attempts; MIUI did not end it. Killed: `am kill` ended the process on the first try
   every time; every wake cold-started it (Firebase init, session file, serving key)
   and the service still started within 50 ms of receipt; attempt 18 ran with the
   screen off (the 10 minute timeout had just fired) and succeeded. Doze: `get deep`
   read `IDLE` before all 20 attempts without re-forcing, screen off, USB connected
   (as the design records), `unforce` afterwards; the process (pid 20266) stayed alive.
7. Design change recorded (Section 8.2): the `code` and `detail` fields of the `wake`
   502 body are for the R&D builds and go back to the status code only before release.
8. Wrap-up: relay (`pv-turn.exe`), emulator and Gradle daemons stopped (`gradlew
   --stop`: none running; the one java process left is VS Code's Gradle extension
   server, not started here). A scan of every `E-*` text, tsv and out file found no
   address, email or token. The phone is left with the screen off, Doze unforced, the
   app process alive and locked, the serving key present. `git status`: only the two
   docs changed; nothing committed.
