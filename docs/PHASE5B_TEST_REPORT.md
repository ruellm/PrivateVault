# Phase 5B test report

Date: 2026-12-31. Format per `PHASE5B_BRIEF.md` Section 13. Every result below comes from
a command that was run and a log line that was read; nothing is inferred. Measured values
are marked; everything else is design reasoning. No token, key, FCM token, ICE credential,
SDP body, IP address, PIN or email address appears here; the log lines carry timings,
reason words and candidate types only.

## Status

**Measured on Wi-Fi; mobile data not tested.** Two signed-in installs find each other by
handle, the viewer wakes the owner's phone with a high-priority FCM data message, the
owner's app starts a foreground service, both join a private Supabase Realtime channel
and exchange signed offer, answer and candidates, and one WebRTC data channel carries a
1 MB random payload whose SHA-256 the viewer verifies. On the Xiaomi (owner) and the
emulator (viewer), both on the home Wi-Fi with the phone's mobile data off and a TURN
relay on the PC, the four first-group cells (foreground, background, process killed,
forced Doze) succeeded **80 of 80** with medians of 3.5 to 4.7 s from the wake call to
the open channel; the swiped-from-recents, notification-denied, screen-off and benchmark
cells are below: swiped from recents **5 of 5** with MIUI defaults, notification
permission denied **5 of 5**, screen off and unplugged for up to 2.5 hours **19 of 20**,
benchmark build **20 of 20** `owner_locked` in the background and **19 of 20** in the
foreground. Over the idle hour the app executed nothing and held no socket. Leak scans
on both devices found nothing. Development stays local until launch preparation (developer,
2026-12-31), so the two mobile-data cells, the 5 MB throughput samples and the hosted
relay are **deferred, not run**, and the verdict in the Verdict section covers Wi-Fi
only. One defect was found and fixed during the measurements: the first wake after a
long pause failed because the Realtime join reused an expired access token (D-073).

## Environment

| Component | Version or value |
|---|---|
| Core | unchanged from 5A (C++20, libsodium 1.0.22); the signing primitive is `pv_identity_sign`, the serving key uses `pv_identity_keypair`; two JNI helpers added (`nativeIdentityKeypair`, `nativeIdentityAdopt`) |
| Android | Kotlin 2.4.21, AGP 8.9.3, Gradle 8.11.1, compileSdk 36, minSdk 28, targetSdk 35, JDK `D:\tools\jdk-21`; app 0.10.0 (code 10) |
| New dependencies | `io.getstream:stream-webrtc-android` 1.3.10, `com.squareup.okhttp3:okhttp` 5.4.0 (WebSocket only), `com.google.firebase:firebase-messaging` 26.0.3; transitive raises in `docs/DEPENDENCIES.md` (Phase 5B) |
| Foreground service | type `dataSync` (`FOREGROUND_SERVICE_DATA_SYNC`), started from the FCM handler under the high-priority delivery exemption; inline fallback when refused (never needed, see T3) |
| Firebase | `firebase-messaging` alone, initialized by `PvApp` from four `BuildConfig` values out of `android/secrets.properties`; no google-services plugin, no `google-services.json`, `FirebaseInitProvider` removed by a merge rule |
| Server | Supabase project of 5A: migration `0003_signaling.sql`, Edge Functions `turn-credentials` and `wake` with "Verify JWT" off (D-071), five function secrets; Realtime "Allow public access" off |
| Relay | Pion TURN server (`github.com/pion/turn/v4` 4.1.4, portable Go 1.27.5) on the PC, outside the repository, realm `privatevault`, 3478 udp and tcp, relay ports 49160 to 49260, coturn `use-auth-secret` credential scheme; one inbound firewall rule for its executable, local subnet; started only while cells ran. The developer's coturn server is deferred with the mobile-data cells |
| STUN | `stun.cloudflare.com:3478` |
| Emulator (viewer) | `Pixel_8_API_35`, Play services image, SwiftShader, with a window; debug 0.10.0, `@drulz_emu` |
| Phone (owner) | Xiaomi 2201116SG (veux), Android 13, MIUI 14, Play services 26.49.34; debug 0.10.0 with the vault of 80 objects kept; `@drulz`; mobile data off during every cell (checked with `settings get global mobile_data`) |
| Secrets | `android/secrets.properties` (ignored): the 5A values plus `FIREBASE_PROJECT_ID`, `FIREBASE_APP_ID`, `FIREBASE_API_KEY`, `FIREBASE_SENDER_ID`; function secrets `FIREBASE_PROJECT_ID`, `FIREBASE_CLIENT_EMAIL`, `FIREBASE_PRIVATE_KEY`, `TURN_HOST`, `TURN_SHARED_SECRET` in the Supabase dashboard only |

## Architecture changes

`docs/PHASE5B_DESIGN.md` Sections 4 to 11. New classes, all in `com.privatevault.app`:

| Class | Role |
|---|---|
| `SignalingService`, `RealtimeSignalingService` (`Signaling.kt`) | private Realtime channel join with the user's access token, heartbeat every 25 s, ack-aware broadcast send, leave; the one class that imports OkHttp |
| `SignedMessages`, `MessageSigner`, `IdentitySigner`, `MessageVerifier` | the message format of the next section, the certificate form, the acceptance rules |
| `PeerSession` | one `PeerConnection` and one ordered data channel, 16 KiB frames, 1 MiB high-water mark, the selected candidate pair from `getStats` as `<network>:<local type>/<remote type> <protocol>` |
| `ConnectSession`, `ServeSession`, `ServeLog` (`Sessions.kt`) | the viewer's and the owner's side of one session as a single-threaded event loop; the result lines of the Measurements section; the owner's `files/debug/serve_log.txt` |
| `WakeReceiver`, `ServeService` (`Serving.kt`) | the FCM handler and the `dataSync` foreground service with its 90 s partial wake lock and the inline fallback |
| `DeviceRegistry` | FCM token to `register_device` on sign-in and token change; own row deleted before sign-out |
| `ServingKeyStoreImpl` (debug source set) | the serving key of D-068, Keystore-wrapped, certified by the identity key |
| `AccountService` additions | `profileById`, `registerDevice`, `removeDevice`, `turnCredentials`, `wake` over `HttpsURLConnection` |

Scripted actions (debug): `connect=<handle>`, `force_relay=1`, `payload_mb=<n>`,
`serve_status`, `serve_log_clear`, `serve_key_issue`, `serve_key_clear`,
`device_register`, `notify_permission`; `ScriptActivity` accepts `unlocked` as the first
action so the owner's phone never takes its PIN from a command line. Vault, capture and
viewer code unchanged; the connection layer holds no `Vault` reference (grep at
Milestone E, T81).

## Signaling message format (as implemented, D-063)

One JSON object per message: `v` 1, `from`, `to` (user ids), `sid` (16 random bytes as
hex, chosen by the viewer, carried in the wake), `n` (per-sender counter from 1), `ts`
(sender's Unix ms), `type` (`ready`, `offer`, `answer`, `ice`, `bye`, `status`), `body`
(a JSON text: `offer` carries `sdp` and the wanted `size`; `answer` carries `sdp`, `size`
and `sha256`; `ice` carries `mid`, `mline`, `cand`; `status` carries `reason`), `sig`
(base64 Ed25519 over `"pv-sig-1\n" + v + "\n" + from + "\n" + to + "\n" + sid + "\n" + n + "\n" + ts + "\n" + type + "\n" + body`), and
optional `cert` (`owner`, `pub`, `issued`, `expires`, `sig` over `"pv-cert-1\n" + owner + "\n" + pub + "\n" + issued + "\n" + expires`,
signed by the identity key). The receiver ends the session on a wrong `to` or `from`, a
`ts` more than 60 s off, a repeated or lower `n` on anything but `ice`, or a bad
signature; it ignores another `sid` and an `ice` with an old counter. The only unsigned
message is `status owner_locked`.

## Server objects as deployed (Milestone C, checked by `c-calls.py` 32 of 32)

| Object | What it is |
|---|---|
| `public.devices` | `user_id` primary key, `fcm_token` (no client grant), `updated_at`; row-level security: select of the own row (`user_id`, `updated_at`), delete of the own row |
| `public.register_device(token)` | `security definer`, `authenticated`: removes the token from any other user's row, upserts the caller's |
| `public.wakes`, `public.wake_claim(caller, target)`, `public.device_drop(target, token)` | the rate-limit record and the two `service_role`-only functions the `wake` function calls |
| `public.profile_by_id(user_id)` | `security definer`, `authenticated`: the public profile for a known id |
| `realtime.messages` policies | select and insert for `authenticated` when `extension = 'broadcast'`, the topic starts with `pair` and `auth.uid()` is in slot 2 or 3 |
| Edge Function `turn-credentials` | bearer validated against `/auth/v1/user`; answers STUN first and one TURN entry (udp and tcp on 3478) with `username = "<expiry>:<user id>"`, 3600 s, and an HMAC-SHA1 credential; 503 `not_configured` without the secrets |
| Edge Function `wake` | bearer validated; 400 on a bad target or sid or self; `wake_claim`; 429 with `Retry-After: 10` inside 10 s; 404 `no_device`; FCM v1 send, high priority, data only (`type`, `viewer`, `owner`, `sid`); 410 `stale_device` on `UNREGISTERED` (row dropped); 502 with FCM's status, code and sentence otherwise (R&D form; status code only before release) |

## Commands

```
# pre-checks (relay running)
python -I build/p5b/e-turn-check.py            # credential shape, TURN_HOST = PC Wi-Fi address, one allocation
bash build/p5b/d-check.sh phone serve_log_clear,serve_key_issue,serve_status   # after the developer's unlock
# cells (viewer restarted and unlocked per attempt; owner state set per attempt)
bash build/p5b/cells.sh fg 20 E-fg
bash build/p5b/cells.sh bg 20 E-bg
bash build/p5b/cells.sh kill 20 E-kill
bash build/p5b/cells.sh doze 20 E-doze          # dumpsys deviceidle force-idle, IDLE checked before every attempt
WAIT_SWIPE=1 bash build/p5b/cells.sh swipe 5 E-swipe-default     # fires when the swiped process is gone
bash build/p5b/notif-denied.sh 5                # pm revoke POST_NOTIFICATIONS, 5 background attempts, pm grant
SCHEDULE=600:300 bash build/p5b/cells.sh screenoff 20 E-screenoff # phone unplugged; owner lines joined from serve_log.txt
bash build/p5b/idle.sh start | end              # one hour idle: batterystats reset, sockets, battery, batterystats
python -I build/p5b/e-summary.py <tag> [expected outcome]
```

Every Gradle call sets `JAVA_HOME=D:/tools/jdk-21`. The result lines:

```
viewer: connect: result sid=<8 hex> wake=<ms> service=<ms|none> sign=<ok|owner_locked|...> channel=<ms|none> payload=<ms|none> size=<bytes> path=<net:local/remote proto rtt> turn=<ok|none> outcome=<word>
owner:  serve: sid=<8 hex> prio=<delivered>/<original> age=<ms> fgs=<started|refused|inline> after=<ms> sign=<identity|serving|none> outcome=<word> <ms> path=<...>
```

Times on the viewer are from the start of `connect=`; the brief's intervals are
differences of them (wake sent to service started = `service - wake`, and so on).

## T1 (Windows)

The core is unchanged apart from the two JNI helpers in the Android bridge, which T1
does not build. Milestone A on the unchanged tree: Debug **21/21** (73.1 s), Release
**21/21** (24.2 s), 0 warnings (`t1a-*.log`).

## T2 (emulator)

Milestone D (`t2-d2`, `t2-d3`): **119 tests, 2 failures, 1 skipped** in 822 s, both
failures wrong expectations in the new tests and both passing on the rerun of their two
classes (16 of 16). New tests: `SignedMessageTest` 11, `SignalingAuthTest` 5,
`ServerFunctionTest` 4, `DevicesTest` 4, `LoopbackChannelTest` 3 (5 MB loopback 0.5 s);
`VideoViewerTest.galleryViewerDeleteAndSweep` fixed on the test side (checkpoint change
16) and passing. The host-side manifest check passes on all three variants.

Final run, Milestone E part 6 (`t2-e`, 2026-12-31 15:15, after the D-073 change):
**119 tests, 1 failure, 0 errors, 1 skipped**, 802 s. The failure is
`AudioCaptureTest.mutedDeniedAndOldClipsPlaySilent` (`expected:<[on]> but
was:<[error]>`) at the recording made right after the microphone permission is granted
back: the emulator delivered the first audio read 1.5 s after the recording started
and the recorder's 2 s wait for the encoder's audio format expired about 100 ms before
the format arrived, so the clip was marked `audio=error`. The same timing case failed
four Stage 3F development runs and passed the final one; no audio code changed in 5B.
After reading the cause the class was rerun once: **3 of 3 pass** (148 s). `lintDebug`
after the change: **0 errors, 86 warnings**, unchanged from Milestone D.

## T3 (Xiaomi and emulator)

| Step | Result |
|---|---|
| Debug 0.10.0 on both devices, vault kept on the phone (80 objects) | `install -r`, no prompt (measured twice: Milestone D and the fixed build of 2026-12-31) |
| Notifications allowed, device registered, profile key equal to the device key on both | `notify_permission,device_register,account_status` (Milestone D item 7) |
| Pre-check before each group: credential from the deployed `turn-credentials` allocates on the local relay, `TURN_HOST` equals the PC's Wi-Fi address | pass 2026-12-30 (relay port 49197); on 2026-12-31 the PC's address had changed overnight, the check reported the mismatch and the failed allocation, the developer updated the secret, pass (relay port 49208) |
| Serving key issued after the developer's unlock | `issued, expires in 24 h` on 2026-12-30 20:14 and 2026-12-31 10:11 |
| The Section 6 cells | Measurements section |
| `leak_scan` on both devices, `serve_key_clear`, final T2 | part 6, below |

### Part 6 (2026-12-31)

- Emulator `leak_scan` (before T2, which reinstalls the app): **0 findings, 12 files
  scanned**, 0 MediaStore rows owned by the app.
- Xiaomi `leak_scan` after the debug build was reinstalled over the benchmark build:
  **0 findings, 98 files scanned**, 0 MediaStore rows owned by the app; vault of 80
  objects; `serve_key_clear` then `serve_status`: serving key absent, 32 serve records.
- Final T2: 119 tests, 1 timing failure investigated and the class rerun 3 of 3; T2
  section above.

## Measurements (brief Section 6; design Section 13)

Owner: Xiaomi, debug 0.10.0, Wi-Fi, mobile data off, USB connected unless stated.
Viewer: emulator, restarted and unlocked for every attempt. Payload 1 MB. Success: data
channel open and the hash verified. At least 24 s between wake calls (limit 10 s). No
attempt was rate limited or skipped. Intervals in ms, median / worst.

### First group (2026-12-30, `E-fg`, `E-bg`, `E-kill`, `E-doze`)

| Cell | ok | wake to service | service to channel | channel to payload | **wake to channel open** | wake to payload | FCM priority | foreground service | owner sign | owner path direct / relay |
|---|---|---|---|---|---|---|---|---|---|---|
| Foreground, unlocked | **20/20** | 2 457 / 3 310 | 1 351 / 1 985 | 1 274 / 5 836 | **3 885 / 4 654** | 5 234 / 9 855 | high/high 20 | started 20 (20 to 39 ms) | identity 17, serving 3 | 16 / 4 |
| Background (Home) | **20/20** | 2 086 / 2 730 | 1 420 / 1 671 | 1 283 / 1 956 | **3 491 / 4 006** | 4 861 / 5 889 | high/high 20 | started 20 (24 to 52 ms) | serving 20 | 13 / 7 |
| Process killed (`am kill`) | **20/20** | 3 148 / 4 195 | 1 486 / 1 963 | 1 618 / 6 094 | **4 702 / 5 752** | 6 481 / 10 762 | high/high 20 | started 20 (19 to 49 ms) | serving 20 | 15 / 5 |
| Doze forced | **20/20** | 2 143 / 2 656 | 1 368 / 1 924 | 1 635 / 2 606 | **3 552 / 4 171** | 5 074 / 6 249 | high/high 20 | started 20 (27 to 51 ms) | serving 20 | 14 / 6 |

Notes (measured): the foreground cell's idle lock fired twice, so 3 of its 20 attempts
were signed by the serving key with the app still in front; the background process
stayed alive through its 20 attempts; every killed-cell wake cold-started the process
(FCM message age 238 to 494 ms against -230 to +66 ms with the process alive) and the
service still started within 50 ms of receipt; the Doze cell read `IDLE` before all 20
attempts with the screen off and USB connected. Paths over the 80 attempts, owner side:
`wifi:host/srflx udp` 57, relay 23 (22 udp, 1 tcp); a direct Wi-Fi pair formed in
71 % of attempts with mobile data off, where the Milestone A trial (mobile data on)
never saw one. Round trips 5 to 132 ms.

### Second group (2026-12-31)

| Cell | Attempts | ok | **wake to channel open** | Notes |
|---|---|---|---|---|
| Swiped from recents, MIUI defaults (`E-swipe-default`) | 5 | **5/5** | **5 138 / 5 604** | the developer opened the app and swiped it away before each attempt; the process was gone before every wake and was cold-started (age 311 to 639 ms); service started in 22 to 33 ms; owner path direct 5 of 5. The brief expected failures here |
| Swiped, Autostart on (`E-swipe-autostart`) | 3 (stopped by the developer; the per-attempt swipe cannot be scripted) | **2/3** | 5 056 and 4 669 | attempt 2 `unreachable` with no delivery line on the phone: the wake was sent a few seconds after the swipe and never reached the app; the next wake 25 s later did. The MIUI 14 app page has no Autostart entry; the Security app's list (`AutoStartManagementActivity`) was used and the setting restored afterwards |
| Notifications denied (`E-notif-denied`) | 5, background | **5/5** | **3 578 / 4 020** | `pm revoke POST_NOTIFICATIONS` (ends the process), Home, 5 attempts, `pm grant`; the service started 24 to 29 ms after receipt in all 5 without a visible notification; permission confirmed granted again |
| Screen off, unplugged (`E-screenoff`) | 20 | **19/20** | **4 457 / 5 757** | phone off and unplugged from 10:47; attempts from 11:42, every 5 minutes, to 13:17; all 19 wakes priority 1/1, service started 13 to 58 ms after receipt, serving key 19 of 19, owner path direct 15, relayed 4; attempt 18 failed on the viewer before any wake was sent (Realtime join refused once, finding 8); battery 100 to 95 % over 2 h 42 min with 20 wakes |
| Background, mobile data | 20 + 5 of 5 MB | **deferred, not run** | | development stays local until launch preparation (developer, 2026-12-31); needs the hosted relay |
| Background, relay forced, mobile data | 20 + 5 of 5 MB | **deferred, not run** | | same |

Before the second group one attempt ran on the previous day's build and failed
(`E-swipe-prefix`): the wake arrived and cold-started the process, the service started,
and the Realtime join was refused (`join_unauthorized`). Cause and fix in Defects and
findings. The build with the fix (10:15) ran every attempt of the second group.

### Benchmark build repeats (part 5)

The benchmark build (non-debuggable, no debug serving key, `app-benchmark.apk` of
10:16 with the D-073 fix) installed over the debug build at 14:48, vault kept.

| Cell | Attempts | Result | Timing | Notes |
|---|---|---|---|---|
| Background, locked (`E-bench-bg`) | 20 | **20/20 `owner_locked`** (the expected result) | wake call to service start median 1 522 ms, worst 2 860 ms; owner session total median 1 413 ms | screen off (Dozing), USB connected; priority 1/1 all 20; service started 30 to 48 ms after receipt; the unsigned `status owner_locked` was the only message; the viewer reported `sign=owner_locked` each time |
| Foreground, unlocked (`E-bench-fg`) | 20 unlocked attempts (24 run) | **19/20** | wake to channel open median 3 338 ms, worst 3 866 ms; wake to payload median 4 395 ms, worst 6 600 ms | signed with the identity key 19 of 19; owner path direct 16, relayed 2, unknown 1; the app's 5 minute idle lock fired during the first run (15:04:59), so attempts 13 to 16 ran against `LockActivity` and ended `owner_locked` (the stop rule ended the run at 16); they are not foreground attempts and are listed, not counted. Attempt 12 is finding 10. After a second unlock, attempts 17 to 24 ran 8 of 8 ok |

Attempt 18's owner line reads `ok_channel_closed`: the viewer closed the channel after
verifying the payload before the owner's close ran. The viewer's result was `ok`.

### One hour idle (part 4)

Signed in, screen off, unplugged, no attempts, 13:34 to 14:47 (1 h 13 min on battery).
`idle.sh start` with the cable in: battery 95 %, app process not running, 0 socket rows
for the app's uid in `/proc/net/{tcp,tcp6,udp,udp6}`, `batterystats --reset`.
`idle.sh end` after the cable was back: battery 92 %, process still not running, 0
socket rows. `dumpsys batterystats --charged com.privatevault.app`: the app's uid
section reads **"(nothing executed)"**. The app keeps no connection open while idle;
the push is the only path in.

The phone itself was not idle: its stats show the screen on for 17 min 48 s in two
stretches, with the MIUI video player, Reddit and Facebook in the per-uid list, so the
whole-phone drop (145 mAh) says nothing about the app. The app-level reading is the
result.

## Verdict (brief Section 7; design Section 13)

**Go on Wi-Fi; mobile data not tested; not a full go.** The brief's go criterion has
two halves. The Wi-Fi half holds: background **20/20**, screen off and unplugged
**19/20**, forced Doze **20/20**, process killed **20/20**, and without MIUI Autostart
(the swiped cell passed 5 of 5 with MIUI defaults, so the "go with conditions" case
did not arise). Intervals over those four cells (per-cell medians, then per-cell worst
cases, from the tables above): wake call to channel open, the criterion, medians 3.5
to 4.7 s and worst cases 4.0 to 5.8 s; wake call to verified payload medians 4.9 to
6.5 s and worst cases 5.9 to 11.5 s (the killed cell's 6.5 s median and the screen-off
cell's 11.5 s worst case are the slowest; the criterion is under 10 s for the
median). The mobile-data half (two cells, at least 18 of 20
with TURN as fallback) was **not run**: development stays local until launch
preparation, and those cells need the hosted relay. The verdict is therefore a Wi-Fi
go with the mobile-data half open, to be measured at launch preparation before the
Phase 5 model is called confirmed. Evidence: the Measurements tables above, the raw
`E-*.tsv`, `E-*-emu.txt`, `E-*-phone.txt` and `E-*-serve_log.txt` files under
`build/p5b/` (not committed), and the progress log.

What the Wi-Fi result does not cover: a phone on another network than the viewer,
NAT types other than this home router's, mobile radios, the hosted relay's latency,
MIUI battery saver settings other than defaults, and payloads above 1 MB.

## APK size and manifest (measured, `d-all.sh d`)

| Build | Bytes | 5A bytes | Growth |
|---|---|---|---|
| debug | 53 420 518 | 25 460 440 | +27 960 078 |
| benchmark | 47 417 447 | 19 374 501 | +28 042 946 |
| release (unsigned) | 47 405 159 | 19 366 309 | +28 038 850 |

The WebRTC native library is stored uncompressed: arm64-v8a 11 541 096 bytes, x86_64
12 819 952 bytes; a release APK with one ABI would be about 34.5 MB (arm64-v8a) or
35.8 MB (x86_64). Classes on the trial build with the three libraries: release and
benchmark 17 996 (5A 15 337), debug 18 201. Lint 0 errors, 86 warnings (85 in 5A; the
new one is `UseKtx` on `SharedPreferences.edit` in `DeviceRegistry`).

Manifest changes against 5A (all three variants, `manifest-check.py` PASS): permissions
`ACCESS_NETWORK_STATE`, `WAKE_LOCK` (the 3D removal rules dropped), `POST_NOTIFICATIONS`,
`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`,
`com.google.android.c2dm.permission.RECEIVE`; services `ServeService` (`dataSync`),
`WakeReceiver`, `FirebaseMessagingService`, `ComponentDiscoveryService`,
`TransportBackendDiscovery`, `JobInfoSchedulerService`, none exported; receivers
`FirebaseInstanceIdReceiver` **exported**, guarded by
`com.google.android.c2dm.permission.SEND` (the second allowed export, recorded in
`docs/THREAT_MODEL.md` T80) and `AlarmManagerSchedulerBroadcastReceiver`; the
`FirebaseInitProvider` removed. Exported components exactly `LockActivity` and
`FirebaseInstanceIdReceiver` (debug also `ScriptActivity`).

## Battery observation (part 4)

Measured: 100 to 95 % over 2 h 42 min unplugged with 20 wakes (part 3), then 95 to
92 % over 1 h 13 min with no wakes and the phone in use for 18 minutes (part 4). The
app's own accounting over the idle period is "(nothing executed)". Per wake the
foreground service ran 1.1 to 11.7 s (owner session total) and released its 90 s
partial wake lock at the end. No measurement separates the app's share of the first
period; the first group's 80 wakes ran with USB connected.

## The 3.3 options for 5C (design Section 12; no work in 5B)

| Option | Meaning | What 5B measured that bears on it |
|---|---|---|
| (a) The owner approves each view | a notification, the owner enters the PIN, the session runs unlocked | the foreground cell: 20 of 20 once the app is open; the human step is the latency |
| (b) Per-share serving key under a Keystore key without PIN | the shared item's DEK and a serving key certificate wrapped at share time; serving works while locked | the serving key of D-068 is this mechanism without the DEK part; it signed 94 of the 111 owner sessions recorded in the debug-build cells (the first group, the swiped, notification-denied and screen-off cells; the other 17 were signed by the identity key in the foreground cell with the vault open), through cold starts, Doze and 2.5 hours off and unplugged |
| (c1) Serving window after unlock | the vault key kept under Keystore for a fixed window after the last unlock | not measured; a smaller window than (b) but exposes the whole vault key during it |
| (c2) Owner approves once per recipient per period | a daily approval issues a certificate and wraps the recipient's DEKs | the 5B mechanism exactly plus the DEK wrap; the 24 h certificate expiry was exercised (keys reissued each day) |

The measurements say the owner's phone can be woken reliably while locked, on Wi-Fi,
so (b) or (c2) are worth building; the developer decides before 5C.

## Defects and findings

1. **Stale token at the Realtime join (fixed, D-073).** The first wake after a 14 hour
   pause (2026-12-31 10:14) was delivered, the service started, the lookup refreshed the
   expired access token, and the join sent the session object captured at the start of
   the run, so the server refused it (`join_unauthorized`; the viewer saw
   `unreachable`). Design Section 5.1 intended the join to refresh first. All six join
   and rejoin sites now run inside `AccountManager.withSession`. The first group never
   met this because the phone had been in use all evening. The failed attempt is kept
   (`E-swipe-prefix.tsv`) and not counted in any cell.
2. **One lost wake in 157 sent.** Autostart cell attempt 2 (1 of that cell's 3; the
   other 156 wakes of all recorded attempts arrived): no `wake:` line on the phone at
   all; the wake was sent within seconds of the swipe that had just stopped the
   process. Not reproduced; recorded, not explained. For 5C: the viewer sends a second
   wake when the owner has not answered, after the `wake` function's 10 s rate limit
   has passed and within the viewer's 20 s wait.
3. **FCM reserves the data key `from`** (Milestone D): the first connects failed with
   502 `Invalid data payload key: from`; the keys are `viewer` and `owner`.
4. **The viewer's path read `unknown` once** (background attempt 18): `getStats` held no
   nominated pair at read time; the owner recorded `host/srflx`. Cosmetic.
5. **The MIUI app page has no Autostart entry**; the setting lives in the Security
   app's Autostart list, reachable from adb as
   `com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity`.
6. **The PC's Wi-Fi address changed overnight**, which made the deployed `TURN_HOST`
   stale; the pre-check script caught it. The hosted relay has a fixed host name and
   does not have this problem.
7. **The runner's first version miscounted** result lines (two `0`s from a `grep -c`
   fallback); the aborted first attempt succeeded and is kept apart (`E-fg0-*`).
8. **One Realtime join refused on the viewer** (screen-off attempt 18, 13:07): the
   join reply was not `ok` and the client classed it `NotAllowed`; the retry five
   minutes later joined. The client logs the kind only; the server's reason word is in
   the exception message and not in the log line, so the cause is not known. Logging
   the reason word (no secrets in it) is a small change for 5C. Not a phone failure:
   no wake was sent.
9. **The emulator lost its network once** (10:59, virtual Wi-Fi stopped validating):
   every viewer attempt of the first screen-off run failed its handle lookup before
   sending a wake; that run is kept apart (`E-screenoff-emunet.*`) and not counted.
   The runner now ends an attempt on the action's failure line too.
10. **Lock race in the owner's session (recorded for 5C; design Section 14).**
    Benchmark foreground attempt 12: the wake arrived with the vault open, so the
    identity signer was chosen; 0.5 s later the app's 5 minute idle lock fired. The
    lock controller's cancel is read from the event queue, but the first signed
    message (`ready`) is built before the queue is read, and the signer threw
    `IllegalStateException` ("vault not open") out of `ServeSession.run`. The service
    thread logged the class name, no result line was written, the channel was not
    left, and the viewer waited to its 20 s limit (`unreachable`). Intended behaviour
    is `vault_locked` with the unsigned `status owner_locked` sent so the viewer fails
    fast. Not changed in 5B.

## Known limits (assumptions, not measured unless marked)

- Mobile data is not tested: every cell ran with the phone on the home Wi-Fi and
  mobile data off, through a relay on the same LAN. What an owner away from home sees
  (LTE, carrier NAT, the hosted relay) is the deferred work.
- The Milestone A trial (measured) showed that with mobile data on the phone's WebRTC
  traffic left over LTE even with Wi-Fi as the default network, at 1 to 2 Mbit/s and
  with a third of attempts failing to gather an LTE candidate; the product will meet
  that network.
- One phone, one MIUI version. The swipe result (5 of 5 with defaults) is this phone's;
  other vendors' recents behaviour is not measured.
- FCM priority was high on every delivered wake: 155 owner records with `prio=1/1`
  (111 in the debug-build cells, 43 in the benchmark cells, 1 pre-fix attempt) plus
  the benchmark attempt whose session died before its record (receipt line priority
  1). Google's downgrade heuristic was not provoked and the inline fallback never ran.
- The relay path was taken by 23 of 80 first-group attempts on the owner's side even
  with both devices on one LAN; the hosted relay's latency is not measured.
- The serving key is a debug-build mechanism; the benchmark build signs only while
  unlocked (part 5 measures `owner_locked` in the background).
- The emulator labels its network `cellular` after its virtual Wi-Fi drops and `wifi`
  otherwise (both labels appear in today's viewer paths); both are the PC's network.

## Questions answered before the commit (developer, 2026-12-31)

1. **The "Swiped, Autostart on" cell (2 of 3).** The three attempts that ran
   (`E-swipe-autostart.tsv`):
   - attempt 1, 10:35:31: viewer `outcome=ok`; owner `outcome=ok`, signed with the
     serving key, wake to channel open 8 450 ms from the action start (5 056 ms from
     the wake call);
   - attempt 2, 10:37:31: viewer `outcome=unreachable` (the `wake` call returned ok at
     3 972 ms, then no `status`, `ready` or offer arrived within the 20 s limit, so
     `service=none`, `channel=none`); owner: **no record** for its sid in
     `serve_log.txt` and no `wake:` receipt line in the phone's logcat buffer read at
     the time (that excerpt was read, not kept as a file; the raw logcat of the cell
     was removed when the runner was stopped). FCM accepted the message; the phone
     never received it. The swipe that stopped the process came 2 to 3 s before the
     wake was sent;
   - attempt 3, 10:38:22: viewer `outcome=ok`; owner `outcome=ok`, serving key, 4 669
     ms from the wake call to the open channel. This attempt completed; it was not cut
     off.
   The stop request ended the cell while the runner was waiting for the fourth swipe
   (10:38:47); attempts 4 and 5 never started. Autostart was switched off again
   afterwards by the developer.
2. **Did the full T2 run include the D-073 change?** Yes. `Sessions.kt` was last
   saved at 10:15:23; the build that followed (`build-e-fix.log`) ran
   `compileDebugKotlin` and `packageDebug`, producing `app-debug.apk` at 10:15:55.
   The T2 run at 15:15 (`t2-e.log`) found `compileDebugKotlin` and `packageDebug`
   up to date against those sources and installed that APK, so every test ran on the
   code with the six joins inside `withSession`. The same APK ran the second-group
   cells from 10:16 on. No extra test run was needed; the tests that touch sign-in,
   the session store and the Realtime join (`AccountServiceTest`, `SessionStoreTest`,
   `SignalingAuthTest`, `ViewerLoaderTest`) all passed in that run.

## Acceptance checklist (brief Section 11)

| # | Criterion | Result |
|---|---|---|
| 1 | Phase 1 to 5A T1 and T2 suites pass (known emulator cases investigated, not rerun) | T1 21/21 both configurations (Milestone A); T2 119 tests, 1 skipped, 1 emulator timing failure in the audio permission test, investigated from the log, then the class rerun once 3 of 3 |
| 2 | Private Realtime channel only the two users can join; every message signed and verified against the identity key | `realtime.messages` policies (Milestone C, `c-calls.py` 32 of 32; `SignalingAuthTest` 5); `SignedMessageTest` 11; the one unsigned message is `status owner_locked` (D-068) |
| 3 | TURN key and Firebase credentials only as function secrets | `FIREBASE_PROJECT_ID`, `FIREBASE_CLIENT_EMAIL`, `FIREBASE_PRIVATE_KEY`, `TURN_HOST` and `TURN_SHARED_SECRET`, set by the developer in the Supabase dashboard (Edge Functions, Secrets; no CLI was used); the functions read them with `Deno.env.get`; no copy in the repository, the app or the logs |
| 4 | Xiaomi woken by a high-priority FCM data message, serves through a foreground service | 156 of the 157 wakes sent reached the phone, all at priority 1/1, and the service started within 60 ms of receipt each time. The 157 are: 112 in the debug-build cells (113 attempts; screen-off attempt 18 sent none), 1 pre-fix attempt, 44 in the benchmark cells (20 background, 24 foreground). The one lost is Autostart attempt 2 (finding 2) |
| 5 | Every Section 6 cell measured or reported as not run with the reason | Measurements section: 8 cells measured, 2 deferred (mobile data), Autostart cell 3 of 5 |
| 6 | Verdict against Section 7 with the evidence | Verdict section: go on Wi-Fi, mobile data not tested |
| 7 | Manifest changes listed; the FCM receiver recorded as the second allowed export | APK size and manifest section; in the merged manifests of all three variants the exported components are `LockActivity` and the receiver `FirebaseInstanceIdReceiver` (guarded by `com.google.android.c2dm.permission.SEND`), the debug variant also `ScriptActivity`; no service is exported. The receiver is the second allowed export after `LockActivity` (`docs/THREAT_MODEL.md` T80) |
| 8 | Threat model Section 14 | `docs/THREAT_MODEL.md` Section 14: assets, T70 to T83, residual risks |
| 9 | The 3.3 options written up | design Section 12 and the table above |
| 10 | Measured facts separated from assumptions | measured sections carry run tags and timestamps; Known limits lists the assumptions |

## Devices after Stage 5B

- Xiaomi: debug 0.10.0 (fixed build of 10:15), vault of 80 synthetic objects kept,
  serving key cleared (`serve_key_clear`, `serve_status` reads absent), `serve_log.txt`
  holds 32 records (debug file, sids and timings only), notification permission
  granted, MIUI Autostart off (as found), battery saver untouched, mobile data off
  (the developer turned it off for the measurements), Wi-Fi on.
- Emulator (Pixel_8_API_35): after the final T2 run the test runner has reinstalled
  the debug build with a fresh vault and the viewer account signed out (the T2 run
  uninstalls the app); the viewer handle still exists on the server.
- PC: relay, emulator and Gradle daemons stopped at the end of the session.

## Files changed

- `android/app/src/main/java/com/privatevault/app/Sessions.kt`: every Realtime join and
  rejoin runs inside `AccountManager.withSession` (D-073).
- `docs/PHASE5B_DESIGN.md`: Section 5.1 (join inside `withSession`), Section 14 (lock
  race row), Section 8.2 (502 body fields revert before release, committed earlier).
- `docs/PHASE5B_PROGRESS.md`: Milestone E second-group log and current state.
- `docs/PHASE5B_TEST_REPORT.md`: this report.
- `docs/THREAT_MODEL.md`: Section 14.
- `docs/DECISIONS.md`: D-060 to D-073.
- `docs/DEPENDENCIES.md`: Phase 5B section.
- `docs/ROADMAP.md`: 5A complete, 5B measured on Wi-Fi with the deferred items.

## Suggested commit message

```
Phase 5B: Milestone E second group and test report

Swiped, notification denied, screen off unplugged, idle hour and benchmark
cells measured on Wi-Fi; mobile data, 5 MB samples and the hosted relay
deferred to launch preparation. Realtime joins now refresh the session
first (D-073). Threat model Section 14, decisions D-060 to D-073,
dependencies and roadmap updated.
```
