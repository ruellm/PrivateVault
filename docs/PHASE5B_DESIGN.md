# Phase 5B design: connecting two phones

Status: approved at the Milestone B checkpoint (2026-12-30) with sixteen changes, all
folded into the text below and listed in `docs/PHASE5B_PROGRESS.md` (Milestone B, item 2).
Decisions D-060 to D-072; nothing below is applied to the server or the product code until the developer
approves. "Measured" names a run recorded in `docs/PHASE5B_PROGRESS.md`; everything
else is design intent to be confirmed by Milestones C to E. Nothing here changes the
version 1 object format, the item header, envelope providers 1 to 3, index v1, or the
identity record of 5A.

What 5B builds and measures (brief Section 1): two signed-in installs find each other,
one wakes the other through a push message, and they open one WebRTC data channel,
direct when the network allows and through the developer's own TURN relay (coturn)
otherwise. The
channel carries 5 MB of random bytes and nothing else. The output is a go, go with
conditions, or no-go verdict on the Phase 5 model (media streamed from the owner's
phone) from measurements on the Xiaomi.

## 1. Summary

The viewer looks the owner up by handle (5A), asks a server function to send the owner a
high-priority FCM data message, and joins a private Supabase Realtime channel whose
topic names the two user ids. The owner's app receives the message, starts a foreground
service, joins the same channel, and the two exchange a WebRTC offer, answer, and ICE
candidates as broadcast messages. Every signaling message carries both user ids, a
session id, a counter, and a time, and is signed with the sender's Ed25519 identity key
of 5A; the receiver verifies against the public key on the sender's profile. The
signature covers the SDP, so it covers the DTLS fingerprint: the signaling server can
read the exchange, not change it. ICE servers come from a second function that derives
one-hour credentials for the developer's coturn server from a shared secret held as a
function secret. The data
channel runs over DTLS inside libwebrtc, packaged as `stream-webrtc-android`; the
WebSocket for Realtime is OkHttp; the push client is `firebase-messaging` alone,
initialized from `BuildConfig` values without the Google services plugin.

The owner's side can only sign while the identity key is loaded, that is while the vault
is unlocked. For the measurements the debug build issues a short-lived serving key,
certified by the identity key while unlocked and stored under a Keystore key outside
the vault; the identity key itself never leaves the vault. The same mechanism is one of
the options for 5C (Section 12).

## 2. Milestone A results (measured 2026-12-30, `docs/PHASE5B_PROGRESS.md`)

### 2.1 Gates

- `git status` clean apart from the brief. T1 21/21 Debug and Release, 0 warnings.
- T2 on the unchanged tree: 92 tests, 1 failure, 1 skipped (`LockBoundKeyTest`, no
  secure lock screen on the emulator), 756 s. The failure is
  `VideoViewerTest.galleryViewerDeleteAndSweep` with "Cannot run onActivity since
  Activity has been destroyed already" at 57.9 s: the log shows the gallery scenario's
  closing `EmptyActivity` displayed after 1 019 ms, so more than 700 ms passed without
  an app activity before `VideoActivity` started, the background lock of D-020 fired
  (`lock: locking (background)`), the viewer finished itself and `LockActivity` came
  up, and the test's next `onActivity` found a destroyed activity. The same mechanism
  as the October flake; emulator timing; no 5A or 5B change touches it. Not rerun, per
  the developer's rule. A test-side change (re-unlock when locked before the viewer
  launch, or launching the viewer with the gallery still in front) is left for the
  developer to decide.

### 2.2 Libraries (Maven metadata and artifacts read 2026-12-30)

| Library | Version | Facts |
|---|---|---|
| `io.getstream:stream-webrtc-android` | 1.3.10 (2025-09-11; the newest, `1.3.11-SNAPSHOT` only after it) | Apache 2.0 over BSD libwebrtc; POM depends on `kotlin-stdlib` 1.9.25 and `androidx.annotation` 1.9.1 only; manifest declares `INTERNET` and `ACCESS_NETWORK_STATE`, minSdk 21; native library `libjingle_peerconnection_so.so` 11 541 096 bytes arm64-v8a, 12 819 952 x86_64 (both 16 KB page aligned, `LOAD` align 0x4000); 417 classes |
| `com.squareup.okhttp3:okhttp` | 5.4.0 (2026-06-08); 5.5.1 is the newest but its Android variant requires compileSdk 37, which AGP 8.9.3 does not support (measured: the first trial build failed on `checkDebugAarMetadata`); 5.4.0 is the newest that accepts compileSdk 36 | depends on `okio` 3.17.0 and `kotlin-stdlib` 2.1.21; the WebSocket client only |
| `com.google.firebase:firebase-messaging` | 26.0.3 (2026-12-09, BoM 35.3.0) | minSdk 24; manifest declares `ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS`, `WAKE_LOCK`, `com.google.android.c2dm.permission.RECEIVE`; components `FirebaseInstanceIdReceiver` (**exported**, permission `com.google.android.c2dm.permission.SEND`), `FirebaseMessagingService` (not exported), `ComponentDiscoveryService`; POM pulls `firebase-common` 23.0.0, `firebase-components`, `firebase-datatransport` 21.0.0, `firebase-encoders*`, `firebase-iid-interop`, `firebase-installations` 20.0.0, `firebase-measurement-connector` 19.0.0 (an interface, no analytics), `transport-*` 5.0.0, `play-services-base` and `-basement` 18.9.0 (raise from 18.5.0), `play-services-tasks` 18.4.1, `play-services-cloud-messaging` 17.4.0, `play-services-stats` 17.0.2 |

### 2.3 Trial: emulator to Xiaomi data channel

Debug-only code (`ConnectTrial.kt`, two scripted actions `trial_serve=` and
`trial_connect=`; removed in Milestone D once the real classes exist): a public
Realtime channel joined with the publishable key, unsigned JSON messages (hello, ready,
offer, answer, ice, bye), one PeerConnection per side with `stun:stun.cloudflare.com:3478`,
one ordered data channel, a 5 MB random payload with its SHA-256 sent first, verified by
the receiver. Both devices were on the home network: the Xiaomi on its Wi-Fi with mobile
data also on (LTE connected, Wi-Fi the default), the emulator behind the PC (NAT inside
the emulator process, then the PC on the same Wi-Fi). Nine runs; the log lines hold
timings, candidate types, network types and counts only. Full table in
`docs/PHASE5B_PROGRESS.md` items 9 and 10.

| Result | Value |
|---|---|
| Realtime join, both sides | 1.0 to 2.6 s after the action starts (TLS handshake included) |
| Offer sent to answer received (viewer) | 0.2 to 0.3 s |
| Join to channel open (viewer) | 2.4 to 4.5 s in the six runs that connected |
| 5 MB verified | 22.5 to 78.8 s of transfer (0.5 to 1.9 Mbit/s); 4 881 to 2 830 sender stalls at the 1 MiB high water mark |
| Round trip on the selected pair | 74 to 406 ms |
| Selected pair, phone side | `cellular:srflx` to `prflx` in every run that connected (t9 dump; t1 to t5 show the same candidate types) |
| Runs that did not connect | t6, t7, t8: the phone gathered no cellular candidate, ICE failed on both sides with no pair in the stats |
| Phone Realtime socket | dropped twice while the phone screen was off behind the lock screen (t2 mid-transfer, t3 before the offer); fine while the screen was on |

What this says about the environment, and it matters for Section 13:

1. **The Wi-Fi path between the phone and the emulator never formed.** The emulator's
   host candidate is a private address inside the emulator process; the phone's checks
   to it cannot route. The emulator's checks to the phone's Wi-Fi host candidate left
   through the PC but no peer-reflexive pair ever appeared on the phone, so either the
   PC or the phone side drops them (the phone also cannot ping the PC, while the PC
   pings the phone in 5 ms, which points at the Windows firewall profile of the PC's
   Wi-Fi adapter or at the emulator's NAT). Checks to the router's public address from
   inside (hairpin) fail on this router.
2. **Every connection that worked went over the phone's LTE link** to the home
   network's public address: the pair the phone selected is its cellular
   server-reflexive candidate. Android lets WebRTC use the non-default network, so the
   phone's traffic left on mobile data although Wi-Fi was the default. When the LTE
   candidate did not gather (three runs in a row, cause not visible from the app), there
   was no path at all.
3. So the brief's five "same Wi-Fi" cells cannot be same-Wi-Fi here without a change on
   the PC, and the direct path that is available is a real NAT traversal (phone on
   LTE, viewer behind the home router), with 74 to 400 ms round trips and 1 to 2 Mbit/s.
   The 5 MB payload takes 20 to 80 s on it; the brief's "median wake to payload under
   10 s" cannot be met on this path by any implementation.
4. Without TURN the attempts fail outright whenever LTE is not usable, so TURN is not a
   fallback for one cell but the path most attempts would take on this network with
   mobile data off. The relay cell is therefore the important one, and the
   `turn-credentials` function has to exist before any Section 6 cell, not only before
   the relay cell.

Section 13 proposes how to read the cells against this (CP-11). The trial code is
single-threaded in the wrong places (signaling callbacks on the OkHttp thread,
`getStats` waited on with a latch) and has no retries; none of it is kept.

### 2.4 APK cost and manifest (trial build, 2026-12-30)

| Build | 5A bytes | with the three libraries | Delta | Classes 5A | Classes now |
|---|---|---|---|---|---|
| debug | 25 460 440 | 60 344 496 | +34 884 056 | 15 507 | 18 201 |
| benchmark | 19 374 501 | 47 319 079 | +27 944 578 | 15 337 | 17 996 |
| release (unsigned) | 19 366 309 | 47 306 791 | +27 940 482 | 15 337 | 17 996 |

The WebRTC native library is stored uncompressed (16 KB page alignment): arm64-v8a
11 541 096 bytes, x86_64 12 819 952 bytes. A release APK with one ABI would be about
34.5 MB (arm64-v8a) or 35.8 MB (x86_64); the rest of the growth is Dex (+2 659 classes
kept after R8: `org.webrtc` 496, `okhttp3` 371, `okio` 124, `com.google.firebase` 449,
`com.google.android.datatransport` 317, Play services 2 040 to 2 113) and Firebase
resources. Phase 6 decides between ABI splits, an App Bundle, or accepting the size
(CP-1); 5B ships the universal APK.

Merged release manifest after the trial build, against 5A:

| Element | Change |
|---|---|
| Permissions | `INTERNET` (already), `ACCESS_NETWORK_STATE` and `WAKE_LOCK` (the 5A removal rules dropped; Section 9), `POST_NOTIFICATIONS` (firebase-messaging), `com.google.android.c2dm.permission.RECEIVE` (firebase-messaging) |
| Services | `FirebaseMessagingService`, `ComponentDiscoveryService`, `TransportBackendDiscovery`, `JobInfoSchedulerService` (`BIND_JOB_SERVICE`), all not exported; 5B adds `ServeService` (Section 10) and the app's own `FirebaseMessagingService` subclass |
| Receivers | `FirebaseInstanceIdReceiver`, **exported**, guarded by `com.google.android.c2dm.permission.SEND` (only Play services holds it); `AlarmManagerSchedulerBroadcastReceiver`, not exported |
| Providers | `FirebaseInitProvider`, not exported; removed in Section 9 since the app initializes Firebase itself |
| Raised transitive versions | play-services-base 18.5.0 to 18.9.0, -basement 18.5.0 to 18.10.0, -tasks 18.2.0 to 18.4.1, okio 3.4.0 to 3.17.0, firebase-components 19.0.0 to 20.0.0 |

Lint: 0 errors, 85 warnings (same count as 5A).

## 3. Decisions in this document

| ID | Choice | Section |
|---|---|---|
| D-060 | `stream-webrtc-android` 1.3.10, data channel only | 4 |
| D-061 | Signaling over Supabase Realtime Broadcast, private channel, own Phoenix client over OkHttp WebSocket behind `SignalingService` | 5 |
| D-062 | Topic `pair:<smaller id>:<larger id>`; `realtime.messages` policies for the two members, broadcast only | 5.3 |
| D-063 | Signed signaling message format and acceptance rules | 6 |
| D-064 | `turn-credentials` function; STUN always, TURN when the function answers; the relay is the developer's coturn server with `use-auth-secret` credentials (amended 2026-12-30, from Cloudflare TURN) | 7 |
| D-065 | `devices` table, `wake` function, `profile_by_id` lookup | 8 |
| D-066 | Firebase initialized from `BuildConfig`, `FirebaseInitProvider` removed, `POST_NOTIFICATIONS` requested at sign-in | 9 |
| D-067 | Foreground service type `dataSync`; inline fallback when the start is refused | 10 |
| D-068 | Serving key certified by the identity key (debug build issues it; every build verifies it) | 11 |
| D-069 | Version 0.10.0; `ACCESS_NETWORK_STATE` and `WAKE_LOCK` stay in the manifest; `ServeService` holds one partial wake lock for the session, with a timeout, released on every exit | 9 |
| D-070 | Every measured attempt records its path and network type; the Section 7 criterion is scored on wake to channel open with a 1 MB payload, throughput reported from 5 MB attempts | 2.3, 13 |
| D-071 | Both functions validate the user bearer themselves against `/auth/v1/user` and run with the gateway's "Verify JWT" off; the platform's key variables are read as `SUPABASE_PUBLISHABLE_KEYS` and `SUPABASE_SECRET_KEYS` (`default`), legacy names as fallback | 7, 8 |
| D-072 | Clients write `devices` only through `register_device`; the `wake` function reaches the database only through `wake_claim`, executable by `service_role` alone | 8 |

## 4. WebRTC (P5B-5; D-060)

`stream-webrtc-android` 1.3.10 is the only maintained prebuilt libwebrtc on Maven
Central with current patches and 16 KB aligned libraries; the alternative is building
libwebrtc from source (hours per build, a toolchain of its own). The app uses
`PeerConnectionFactory`, `PeerConnection`, `DataChannel`, `IceCandidate`,
`SessionDescription`, `RTCStatsReport` and nothing else: no audio or video track, no
camera or microphone module, no EGL. `PeerConnectionFactory.initialize` runs once per
process on first use with the internal tracer off. Configuration: unified plan,
`bundlePolicy MAXBUNDLE`, `rtcpMuxPolicy REQUIRE`, `iceTransportsType ALL` (or `RELAY`
when the viewer asks for a forced relay), ICE servers from Section 7. One data channel,
label `pv`, ordered, reliable, created by the viewer with the offer; the owner receives
it through `onDataChannel`. Transfer: the owner sends one text frame with the byte count
and the SHA-256 of the payload, then 16 KiB binary frames, pausing while
`bufferedAmount` exceeds 1 MiB; the viewer hashes as it receives and compares at the
announced size. The selected path is read from `getStats`: the nominated succeeded
`candidate-pair`, its local and remote `candidateType` (`host`, `srflx`, `prflx`,
`relay`) and protocol. Nothing else from the stats is logged.

Cost: 24.4 MB of native code for the two ABIs the app ships (stored uncompressed, as AGP
does for targetSdk 23 and above), 417 classes, measured in 2.4 against the Stage 5A
sizes. The release and benchmark variants carry the same libraries; per-ABI delivery
(splits or a bundle) is a Phase 6 item and the per-ABI figures in 2.4 are the total
less the other ABI's library.

## 5. Signaling (P5B-6, P5B-7; D-061, D-062)

### 5.1 Transport

Supabase Realtime Broadcast on a private channel over one WebSocket. The platform has no
WebSocket client; OkHttp 5.4.0 is used for the WebSocket only (no HTTP call goes through
it; `SupabaseHttpAccountService` keeps `HttpsURLConnection`). The Realtime protocol
(version 1.0.0, JSON objects, read 2026-12-30) as the app speaks it:

| Step | Frame |
|---|---|
| Connect | `wss://<ref>.supabase.co/realtime/v1/websocket?apikey=<publishable key>&vsn=1.0.0` |
| Join | `{"topic":"realtime:pair:<a>:<b>","event":"phx_join","ref":"1","join_ref":"1","payload":{"config":{"broadcast":{"ack":true,"self":false},"presence":{"enabled":false},"private":true},"access_token":"<user JWT>"}}`; reply `phx_reply` with `status` `ok`, or `error` with `response.reason` |
| Heartbeat | every 25 s: `{"topic":"phoenix","event":"heartbeat","payload":{},"ref":"<n>"}` |
| Send | `{"topic":"realtime:pair:...","event":"broadcast","ref":"<n>","payload":{"type":"broadcast","event":"sig","payload":<signed message>}}`; with `ack` on, the reply carries `status` and, when refused by the insert policy, `response.error` `unauthorized` |
| Receive | the same shape without `ref`; only `payload.event == "sig"` is read |
| Leave | `phx_leave`, then WebSocket close 1000 |

The interface, a sibling of `AccountService`:

```kotlin
interface SignalingService {
    // Joins the topic with the session's bearer; blocks until the join reply.
    fun join(session: Session, topic: String, listener: SignalingListener): SignalingChannel
}
interface SignalingChannel {
    fun send(message: JSONObject): Boolean   // false when the server refused the insert
    fun leave()
}
interface SignalingListener {
    fun onMessage(message: JSONObject)
    fun onClosed(reason: String)             // status words only
}
```

`RealtimeSignalingService` is the one class that imports OkHttp. A join reply other than
`ok` is `SignalingException(kind)` with kinds `NotAllowed` (policy refused),
`Unauthorized` (token refused), `Offline`, `Protocol`. Sessions last well under the
token lifetime, so the `access_token` refresh event is not sent; every join and rejoin
runs inside `AccountManager.withSession`, so a token within 60 s of expiry is refreshed
first (Milestone E found the first wake after an overnight pause failing with
`join_unauthorized`: the join sent the session captured at the start of the run while
only the HTTP calls refreshed; fixed 2026-12-31). One
connection per session; it is closed with the session. A dropped socket before the data
channel is open: the side that lost it rejoins once (new WebSocket, same topic, same
counters) within the session's 20 s limit, logged as `signaling: rejoined after <ms>`;
Broadcast keeps no history, so a message sent during the gap is lost and the session
then fails at the limit like any other. A second loss, or a loss after the channel is
open, is logged (`signaling: lost after open`) and the session continues on the data
channel; `bye` may then not arrive and the channel close ends the peer's session instead.

### 5.2 Topic

`pair:<smaller user id>:<larger user id>` (string comparison of the two UUIDs). Both
sides compute it from the two ids they already hold: the viewer from the lookup, the
owner from the wake message. The viewer joins before it asks for the wake, so nothing
the owner sends is missed.

### 5.3 Authorization (migration `0003_signaling.sql`, Section 8)

Two policies on `realtime.messages` for `authenticated`, `select` (receive) and `insert`
(send), both:

```sql
realtime.messages.extension = 'broadcast'
and split_part(realtime.topic(), ':', 1) = 'pair'
and (select auth.uid()::text) in (split_part(realtime.topic(), ':', 2), split_part(realtime.topic(), ':', 3))
```

`realtime.topic()` returns the topic without the `realtime:` prefix. Presence and
Postgres changes are not allowed (the `extension` test). "Allow public access" is turned
off in Realtime Settings by the developer (setup step 3) after the Milestone A trial, so
every channel must be private and pass these policies. The table's row-level security is
already on in the hosted project; the migration does not alter the table (the docs warn
that `alter table realtime.messages` fails with 42501). Anyone can name a topic with
another user's id in it; that lets them talk only to a peer who chose to join the same
topic, and a peer verifies every message against the sender's profile key (Section 6).
In 5C the policy narrows to pairs with a share between them.

## 6. Signed messages (P5B-8; D-063)

Every signaling message is one JSON object:

| Field | Content |
|---|---|
| `v` | 1 |
| `from`, `to` | the sender's and the receiver's user ids |
| `sid` | 16 random bytes as hex, chosen by the viewer, carried in the wake message, adopted by the owner |
| `n` | per-sender counter from 1, strictly increasing within the session |
| `ts` | sender's wall clock, Unix ms |
| `type` | `ready`, `offer`, `answer`, `ice`, `bye`, `status` |
| `body` | a JSON text (a string, so both sides sign the same bytes): `offer` and `answer` carry `sdp`; `answer` also `size` and `sha256` of the payload; `ice` carries `mid`, `mline`, `cand`; `ready` and `bye` are `{}`; `status` carries `reason` |
| `sig` | base64 of the 64-byte Ed25519 signature over the UTF-8 bytes of `"pv-sig-1\n" + v + "\n" + from + "\n" + to + "\n" + sid + "\n" + n + "\n" + ts + "\n" + type + "\n" + body` |
| `cert` | optional (Section 11): the serving key certificate when the message is signed with a serving key rather than the identity key |

The topic is shared by every session of the pair, so a message whose `sid` is not the
session's is ignored (logged once per foreign `sid` as `other session`) and the session
continues. An `ice` message whose `n` is not greater than the last accepted `n` from
that sender is dropped (`stale candidate`) and the session continues: candidates may be
re-sent after a rejoin. The receiver drops the message, **ends the session** and logs
the reason word (never the content) when: `to` is not its own id; `from` is not the
peer of the session; `ts` is more than 60 s from its own clock; a message other than
`ice` repeats or lowers `n`; or the signature does not verify under the peer's key.
The peer's key is the profile's `identity_public_key`: the viewer
has it from `find_profile`; the owner fetches it with `profile_by_id(<from>)` (new in
`0003`, Section 8) when the wake arrives. A profile without a key ends the session with
`no key`. Both the viewer and the owner sign with `IdentityKeys.sign` when the vault is
open; the owner may sign with a certified serving key (Section 11); the viewer always
signs with the identity key (its vault is open: `connect=` runs from the unlocked vault
screen).

What this gives: the SDP, and in it the DTLS certificate fingerprint of each side, is
bound to the identity key of the account that sent it, so a signaling server or anyone
who can write to the channel cannot replace a fingerprint or inject candidates without
the identity key. What it does not give: confidentiality of the SDP (the server reads
candidate addresses), or protection against a compromised identity key.

`status` messages are the one exception: an owner whose vault is locked and who holds
no serving key cannot sign, and answers `status` with `reason` `owner_locked`,
unsigned. The viewer reports it and ends the session; it never acts on an unsigned
message beyond reporting its reason word. A forged `owner_locked` can therefore end a
session early (a denial, not a compromise); that is recorded in Section 15.

The signing primitive is the core's `pv_identity_sign` and `pv_identity_verify`
(libsodium `crypto_sign_detached`); no new cryptography. The core is unchanged unless
Milestone D finds a need for a helper (none expected: the message bytes are built in
Kotlin and handed to the existing JNI functions).

## 7. TURN credentials (P5B-9; D-064)

Edge Function `turn-credentials` (`supabase/functions/turn-credentials/index.ts`):

1. Requires `Authorization: Bearer <user JWT>`; validates it by calling
   `GET {SUPABASE_URL}/auth/v1/user` with that bearer and the project's publishable key
   as `apikey` (the function's own check; D-071 on why the gateway's "Verify JWT" switch
   is off for both functions). 401 when refused.
2. Derives coturn REST credentials (the `use-auth-secret` scheme; change of
   2026-12-30, replacing the Cloudflare TURN call of P5B-2 and the Cloudflare parts of
   P5B-9): `username = "<unix expiry seconds>:<user id>"` with the expiry 3600 s ahead,
   `credential = base64(HMAC-SHA1(TURN_SHARED_SECRET, username))` through
   `crypto.subtle`. No call leaves the function.
3. Returns `{"iceServers": [{"urls": ["stun:stun.cloudflare.com:3478"]}, {"urls":
   ["turn:<TURN_HOST>:3478?transport=udp", "turn:<TURN_HOST>:3478?transport=tcp"],
   "username": ..., "credential": ...}]}` with `Cache-Control: no-store`. No `turns:`
   URL yet: the server has no certificate for TLS. 503 `not_configured` when
   `TURN_HOST` or `TURN_SHARED_SECRET` is missing; the app then runs direct only and
   reports `turn=none`. Cloudflare's public STUN server stays the STUN entry.

Why the gateway's "Verify JWT" switch is off for both functions (D-071): the switch
makes the platform parse the bearer as a JWT signed with the project's legacy secret
before the function runs; Supabase's migration page for the new API keys says functions
reached with those keys need `verify_jwt` off, and a 401 from the gateway leaves no
function log to tell it from the function's own 401. Both functions check the bearer
against the project's Auth server on every call, which is the check the gateway would
make, with the function's log and status words when it fails.

The app (`PeerSession`) always configures `stun:stun.cloudflare.com:3478`, adds the
function's servers when the call succeeds, and reports `turn: none` in the session
result when it fails (brief Section 8). The credentials live in memory for the session.
The shared secret never reaches the app; the credentials the app receives let it relay
through the developer's server for an hour and are the residual noted in Section 15.
The relay's address and the shared secret are function secrets and appear nowhere in
the repository, the logs or the reports; the app logs the candidate type `relay` and
the transport, never the host.

## 8. Devices, wake, lookup by id (P5B-10; D-065)

### 8.1 Migration `0003_signaling.sql`

- `public.devices` (`user_id uuid primary key references auth.users on delete cascade`,
  `fcm_token text not null check (length(fcm_token) between 20 and 4096)`,
  `updated_at timestamptz not null default now()`). Clients never insert or update the
  table (checkpoint change 5): `register_device(token text)`, `security definer`,
  execute for `authenticated` only, takes the user from `auth.uid()`, deletes the rows
  of any other user that hold the same token (a device that changed accounts), and
  upserts the caller's row. Row-level security for the rest: select of the own row
  (`user_id`, `updated_at` granted; the token column has no client grant at all) and
  delete of the own row (sign-out). Only the `wake` function reads a token, through
  `wake_claim` below. One device per user in 5B (the primary key); a second install
  replaces the token.
- `public.wakes` (`caller_id uuid`, `target_id uuid`, `sent_at timestamptz`, primary key
  (`caller_id`, `target_id`)), no client grants; the rate-limit record.
- `public.wake_claim(caller uuid, target uuid) returns table (allowed boolean, token text)`,
  `security definer`, `set search_path = ''`, execute revoked from `public`, `anon` and
  `authenticated`, granted to `service_role` only (checkpoint change 7): records the wake
  (`insert ... on conflict do update set sent_at = now() where wakes.sent_at < now() -
  interval '10 seconds'`) and returns `allowed = false` when the record was not updated;
  otherwise `allowed = true` and the target's token, or `null` when the target has no
  device. One call does both so the `wake` function makes one database round trip; the
  function is the only reader of `devices.fcm_token`. `device_drop(target uuid, token
  text) returns integer`, same grants, deletes the row for a token FCM reports as
  unregistered.
- `public.profile_by_id(user_id uuid) returns setof profile_public`, `security definer`,
  `stable`, `set search_path = ''`, execute for `authenticated` only: the same columns as
  `find_profile`, for a known id. Needed by the owner to verify the viewer's signature.
- The two `realtime.messages` policies of 5.3.

### 8.2 Function `wake` (`supabase/functions/wake/index.ts`)

Request: `POST`, bearer user JWT, JSON `{"target": "<user id>", "sid": "<32 hex>"}`.

1. Validate the bearer as in Section 7; `caller` is the user id it returns. 400 when
   `target` is not a UUID, `sid` not 32 hex characters, or `target == caller`.
2. `POST {SUPABASE_URL}/rest/v1/rpc/wake_claim` with the secret key as `apikey`
   (service role) and `{"caller": ..., "target": ...}`: `allowed = false` means 429 with
   `Retry-After: 10`; the record is written before the send, so a failed send still
   counts. A refused or failed rpc is 502 `{"error":"db"}` with the PostgREST status in
   the function log (status only).
3. `token = null` from the same call means 404 `{"error":"no_device"}`.
4. OAuth 2 access token for the service account: a JWT (`RS256` through
   `crypto.subtle`, `iss` `FIREBASE_CLIENT_EMAIL`, scope
   `https://www.googleapis.com/auth/firebase.messaging`, 1 h) exchanged at
   `https://oauth2.googleapis.com/token`; cached in the module for 50 minutes.
5. `POST https://fcm.googleapis.com/v1/projects/{FIREBASE_PROJECT_ID}/messages:send`
   with `{"message": {"token": <token>, "android": {"priority": "high", "ttl": "20s"},
   "data": {"type": "wake", "viewer": <caller>, "owner": <target>, "sid": <sid>}}}`. No
   `notification` key: data only. `owner` lets the receiver drop a message meant for an
   account that is no longer signed in on the device (checkpoint change 6). The keys are
   `viewer` and `owner` because FCM reserves `from` as a data key (it answered 400
   "Invalid data payload key: from" in the Milestone D check); the signaling messages
   keep `from` and `to`.
6. FCM 404 with error code `UNREGISTERED`: delete the device row through
   `device_drop(target, token)` (service role only, matches the token so a row
   re-registered meanwhile stays) and answer 410 `{"error":"stale_device"}`. Every other FCM
   error, `INVALID_ARGUMENT` included, keeps the row and answers 502
   `{"error":"fcm","status":<FCM http status>,"code":<FCM status word>,"detail":<FCM's
   error sentence, 160 characters at most, never the token>}` (checkpoint change 8; the
   viewer logs status, code and sentence after `wake Failed`). The `code` and `detail`
   fields exist for the R&D builds, where the viewer's log is the only way to see why
   FCM refused a send; before release the 502 body goes back to the status code only
   (`{"error":"fcm","status":<FCM http status>}`), so a caller learns nothing about
   another user's device beyond the failure (recorded 2026-12-30 for the Phase 6
   checklist). Success 200
   `{"sent": true}`. Neither the token nor the FCM message name is returned or logged.

Secrets: `FIREBASE_PROJECT_ID`, `FIREBASE_CLIENT_EMAIL`, `FIREBASE_PRIVATE_KEY` (the
PEM, `\n` sequences turned into newlines by the function), `TURN_HOST`,
`TURN_SHARED_SECRET`. The platform's own variables (checkpoint change 9, Supabase
"Environment variables" and "Migrating to publishable and secret API keys" pages read
2026-12-30): `SUPABASE_URL`; `SUPABASE_PUBLISHABLE_KEYS` and `SUPABASE_SECRET_KEYS`,
each a JSON object keyed by key name with the project's first key under `default`; and
the legacy `SUPABASE_ANON_KEY` and `SUPABASE_SERVICE_ROLE_KEY`, which hold the legacy
JWT keys and stop working once legacy keys are disabled in the project. The functions
read the `default` entry of the new variables and fall back to the legacy names only
when the new variables are absent (the same twenty lines at the top of both files, so
each function is one paste in the dashboard editor). Whether the
new variables exist in this project is checked before anything relies on them: each
function answers `GET` with a user bearer by `{"keys":{"publishable":"new|legacy|none",
"secret":"new|legacy|none"}}` (names found, never values), and the Milestone C scripted
calls exercise both keys (the publishable key against `/auth/v1/user`, the secret key
against `wake_claim`). Result (Milestone C item 6): both functions report `new` for
both, so this project provides the new variables and the legacy fallback is not used. The developer creates both functions in the dashboard editor
from the committed sources, with "Verify JWT" **off** (D-071), and deploys them (setup
step 5); no CLI.

### 8.3 `DeviceRegistry` (Android)

Owns the FCM token: `FirebaseMessaging.getInstance().token` after sign-in and on
`onNewToken`, registered through `AccountService.registerDevice(token)`
(`POST /rest/v1/rpc/register_device` with the session bearer). Sign-out deletes
the own row first (`DELETE /rest/v1/devices?user_id=eq.<id>` with `Prefer: count=exact`
and no representation: asking for the deleted row back fails on the token column, which
clients cannot select; Milestone C item 6), then logs out; a failed
delete is logged by kind and does not stop the sign-out. Erase does the same through
the erase hook. The token itself is never logged; the log says `device: registered`,
`device: removed`, or the error kind.

## 9. Firebase in the app, manifest, build (P5B-11; D-066, D-069)

- `firebase-messaging` 26.0.3 only. `PvApp.onCreate` builds `FirebaseOptions` from
  `BuildConfig.FIREBASE_PROJECT_ID`, `FIREBASE_APP_ID`, `FIREBASE_API_KEY`,
  `FIREBASE_SENDER_ID` (from `android/secrets.properties`, names in the example file)
  and calls `FirebaseApp.initializeApp(context, options)`; with any value empty the push
  features report "not configured" and nothing initializes. The library's
  `com.google.firebase.provider.FirebaseInitProvider` is removed by a merge rule: it
  reads resources that the google-services plugin would generate, which do not exist
  here, and the app initializes by hand. No `google-services.json` in the repository.
- Manifest entries the library adds, to be confirmed on the merged manifest at
  Milestone D: permissions `ACCESS_NETWORK_STATE`, `WAKE_LOCK`, `POST_NOTIFICATIONS`,
  `com.google.android.c2dm.permission.RECEIVE`; receiver `FirebaseInstanceIdReceiver`
  **exported** with permission `com.google.android.c2dm.permission.SEND` (only Play
  services holds it) and the second allowed export of the app, recorded as such;
  services `FirebaseMessagingService` (not exported; the app's `WakeReceiver` extends it
  and is declared with the `com.google.firebase.MESSAGING_EVENT` intent filter at a
  higher priority, not exported), `ComponentDiscoveryService`; from `firebase-datatransport`
  and `transport-runtime`: `TransportBackendDiscovery`, `JobInfoSchedulerService`
  (permission `BIND_JOB_SERVICE`), `AlarmManagerSchedulerBroadcastReceiver`; from
  `firebase-common`: `FirebaseInitProvider` (removed).
- The app adds `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` and the service
  `ServeService` with `foregroundServiceType="dataSync"`, not exported. The merge rules
  of 3D that removed `ACCESS_NETWORK_STATE` and `WAKE_LOCK` (declared by media3) go:
  WebRTC and FCM declare and use both, and the app now uses `WAKE_LOCK` itself (D-069,
  checkpoint change 3): `ServeService` acquires one partial wake lock, tag
  `PrivateVault:serve`, when it starts, with a 90 s timeout (the session's 60 s
  no-progress limit plus margin), and releases it in `onDestroy` and on every exit of
  the session (done, `bye`, timeout, lock of the vault, refused start). The inline
  fallback of Section 10 holds the same lock for its run, 30 s timeout. No other
  component holds a wake lock; `dumpsys batterystats` in Section 13 shows the lock's
  total time.
- `POST_NOTIFICATIONS` is requested once at sign-in on Android 13 and later. Reason:
  the foreground service notification is the only user-visible result of a wake, and
  FCM's documentation says messages that do not result in user-facing notifications are
  deprioritized over time per app instance (Section 10). The behaviour with the
  permission denied is measured once (Section 13).
- Version 0.9.0 to 0.10.0 (code 10). Kotlin, AGP, Gradle unchanged.
- Scripted actions (debug build): `connect=<handle>`, `force_relay=1` and
  `payload_mb=<n>` (before `connect=`), `serve_status` (prints the serving key state
  and the last session records; also accepted before the unlock, from the log file),
  `serve_log_clear`, `serve_key_issue` and `serve_key_clear` (Section 11),
  `device_register`, `notify_permission`; `trial_*` removed. `ScriptActivity` accepts
  `unlocked` as the first action when the user already opened the vault on the screen
  (the owner's phone, whose PIN never goes on a command line); the rest of the list goes
  to `MainActivity` as after `unlock_pin=`.

## 10. Waking the owner (P5B-12; D-067)

`WakeReceiver` (a `FirebaseMessagingService`) handles `onMessageReceived`:

1. Logs `wake: priority <delivered> original <original>` from `RemoteMessage.priority`
   and `originalPriority` (1 high, 2 normal, 0 unknown), the message age
   (`sentTime` to now) and nothing from the data but `type`. A message without
   `type == "wake"`, a malformed `viewer`, `owner` or `sid`, no signed-in session, or an
   `owner` that is not the signed-in user's id (checkpoint change 6) is logged by reason
   word and dropped.
2. Starts `ServeService` with `startForegroundService` and the two values. The service
   calls `startForeground(id, notification, FOREGROUND_SERVICE_TYPE_DATA_SYNC)` at once
   and logs `serve: foreground started after <ms>` (from the message receipt).
3. When the start throws `ForegroundServiceStartNotAllowedException` (the page on
   background start restrictions says this is what a downgraded message gets), the
   receiver logs `serve: foreground refused, inline` and runs the session on the
   receiver's own worker within the time FCM gives the handler ("several seconds"; the
   measurement records how far it gets). The result line then says `fgs: refused`.

Why `dataSync` (research in `docs/PHASE5B_PROGRESS.md` item 4): `shortService` would do
for 5B's one-minute sessions but ends after about 3 minutes and cannot be extended from
the background, which rules it out for the video sessions of 5D; `remoteMessaging` is
documented for text message transfer between a user's devices, so declaring it would
misstate the use. `dataSync` matches "transfer data between devices over a network";
its costs are the type permission and, for apps targeting Android 15 (the app targets
35), a cap of 6 hours of background running per 24 hours with `onTimeout`, which the
service handles by stopping; a product that serves for hours a day revisits this in
Phase 6. The exemption that lets the service start from the background is the
high-priority FCM delivery; no battery-optimization exemption is asked for.

The service: joins the pair topic, fetches TURN credentials, sends `ready`, answers the
first valid offer, serves the payload, sends nothing after `bye`, and stops after the
session, after 60 s without progress, or when the lock controller locks the vault
while a session signed by the identity key is running (a session signed by a serving
key continues, since it does not depend on the vault). Notification: channel
"Connections", low importance, text "PrivateVault is connecting", no name, no handle,
no content; removed when the service stops.

FCM priority and what the notification does (checkpoint question 3): the original and
delivered priority of every wake are logged and go into the result table per attempt.
A delivered priority of normal means the background start exemption does not apply;
the start is attempted and the exception recorded, then the inline fallback runs. A
notification cannot restore the exemption for that message: the exemption list on the
Android page has no entry for "a notification is showing", only for the high-priority
delivery itself and for a user action on a notification. What the notification does
is feed FCM's heuristic for the future: FCM lowers priority for app instances whose
messages do not produce user-facing notifications over 7 days, and documents that
visible notifications keep high priority eligible. So the service notification, shown
with `POST_NOTIFICATIONS` granted, is the measure against downgrade of later wakes,
and the per-attempt log shows whether it worked during the measurement days. A
downgrade also means the message may be delivered late in Doze, which the age field
shows.

## 11. Signing on the owner's side when the vault is locked (checkpoint question 1; D-068)

The identity key is under the VMK and wiped at lock, so a locked owner cannot sign. For
the measurements, the debug build issues a **serving key**:

- `serve_key_issue` (scripted, debug build, vault unlocked): the core generates an
  Ed25519 pair (`pv_identity_keypair`, the existing function, into Kotlin buffers for
  this key only); the identity key signs a certificate
  `"pv-cert-1\n" + owner id + "\n" + base64(serving public key) + "\n" + issued ms + "\n" + expires ms`
  with expiry 24 hours; the serving secret key is stored in
  `files/debug/serving_key.bin`, AES-GCM under a Keystore key alias `pv_debug_serving`
  (`KeystoreKeyProvider` as for the session file, no user authentication), the
  certificate beside it as plain JSON (it is public). The identity key is used for one
  signature and is not copied anywhere; the serving key is a different key.
- `ServeService` loads the serving key without the PIN when the vault is locked and
  signs messages with it, adding `cert` (`owner`, `pub`, `issued`, `expires`, `sig`)
  to each message. When the vault is unlocked it signs with the identity key and omits
  `cert`.
- The viewer's verifier (main source set, every build): when `cert` is present, checks
  `cert.owner == from`, `expires` in the future and `issued` in the past by its clock,
  the certificate signature under the profile key, then the message signature under
  `cert.pub`; without `cert`, the message signature under the profile key.
- `serve_key_clear` deletes the file and the alias; the key also goes with erase. The
  serving key is never written to logs, docs or reports; `serve_status` prints
  `serving key: present, expires in <h>` or `absent`.
- The benchmark and release builds have no issue action and no storage for a serving
  key; they verify certificates like the debug build (a valid certificate needs the
  identity key, so accepting it is no new trust). This is the seam for 5C option (b)
  or (c2) in Section 12.

Separate results (the viewer's result line, Section 13): `wake` (the `wake` call
returned 200), `service` (the owner's `ready` or `status` arrived: the service started
and joined), `sign` (the `ready` verified, or `owner_locked`, `bad signature`,
`no key`), `channel` (data channel open), `payload` (hash verified). A signing failure
shows as `service ok, sign <reason>`, never as a wake failure.

## 12. The 3.3 options for 5C (no work in 5B)

| Option | What it means | For the 5C design |
|---|---|---|
| (a) The owner approves each view | A wake shows a notification; the owner opens the app and enters the PIN; the session runs while unlocked. The identity key and every DEK stay under the PIN. | Simplest key handling; the "owner online" model becomes "owner present and attentive"; latency is human-scale (seconds to minutes); a viewer waiting for a lock screen tap. Measured in 5B as the foreground cell only. |
| (b) Per-share serving key under a Keystore key without PIN | At share time, while unlocked, the app wraps the shared item's DEK under a share key held in Keystore (no user authentication, optionally `setUnlockedDeviceRequired` so the phone must be unlocked, not the app), and issues a serving key certificate as in Section 11 with a long or share-bound expiry. While locked, the service can sign and decrypt shared items only. | The vault's PIN no longer protects shared items against a device compromise with Keystore access (rooted device, or malware on an unlocked phone); everything unshared keeps the PIN. Needs a per-share key record outside the vault and a revocation that deletes it. The 5B serving key is this mechanism without the DEK part. |
| (c1) Serving window after unlock | The VMK (or the identity key and the shared DEKs) is kept under a Keystore key for a fixed window after the last unlock (hours), then wiped; serving works inside the window. | Smaller exposure window than (b) but exposes the whole vault key during it; the PIN becomes a periodic rather than a per-use gate. |
| (c2) Owner approves once per recipient per period | A notification asks the owner to approve a recipient for 24 hours; approval, done unlocked, issues a serving key certificate and wraps the recipient's shared DEKs as in (b), with the expiry in the certificate. | The 5B mechanism exactly (Section 11) plus the DEK wrap; the owner is asked once a day per recipient, not per view; expiry bounds the exposure. |

The developer decides before 5C; 5B's measurements (how often the owner's phone can be
woken at all) decide whether any of (b), (c1), (c2) is worth building.

## 13. Measurement plan (brief Section 6; checkpoint question 2)

Owner: Xiaomi, debug 0.10.0, signed in as `@drulz`, serving key issued at the start of
the day (Section 11). Viewer: emulator, debug 0.10.0, signed in as `@drulz_emu`,
unlocked, driven by `emu-5b.sh` through `ScriptActivity`: `unlock_pin=<throwaway>,
connect=drulz` (with `force_relay=1,` in front for the relay cell). A host script
(`build/p5b/cells.sh <cell> <n>`) runs the attempts, waits at least 12 s between them
(the wake rate limit is 10 s), streams `logcat -s PrivateVault:I` from both devices,
and collects one result line per attempt from the viewer:

```
connect: result sid=<first 8 hex> wake=<ms> service=<ms|none> sign=<ok|owner_locked|bad_signature|no_key|none> channel=<ms|none> payload=<ms|none> size=<bytes> path=<net:local/remote proto|none> turn=<ok|none> outcome=<ok|unreachable|not_allowed|connect_failed|hash_mismatch|...>
```

Times are from the moment `connect=` starts; the brief's three intervals come from
them (wake sent to service started = `service - wake`; service started to channel
open = `channel - service`; channel open to payload verified = `payload - channel`).
The viewer cannot know the owner's foreground service result or the delivered FCM
priority (checkpoint change 14); the owner writes one line per wake to
`files/debug/serve_log.txt` (debug build; timings, reason words and the first 8 hex of
the `sid`, nothing else) and to logcat:

```
serve: sid=<first 8 hex> prio=<delivered>/<original> age=<ms> fgs=<started|refused|inline> after=<ms> sign=<identity|serving|none> outcome=<word> <ms>
```

`serve_status` prints the file; the cell script pulls it after the cell (or after the
screen-off cell's 105 minutes) and joins both sides by `sid`. The result table has one
row per attempt with the viewer's and the owner's fields side by side.

The payload is **1 MB** of random bytes in every cell (checkpoint change 10); the
mobile-data and relay cells add 5 attempts of 5 MB each, for throughput only. A success
is an attempt whose data channel opened and whose payload hash verified. At least 12 s
between attempts (the wake rate limit is 10 s). `turn-credentials` is deployed before
any cell (change 15). Cells, the owner's state set as follows:

| Cell | Attempts | How the state is set | Who |
|---|---|---|---|
| Foreground, unlocked | 20 | the developer unlocks the app on the phone and leaves it on the vault screen | developer |
| Background (Home) | 20 | `am start` of the home intent from adb after the unlock; the app locks itself after 700 ms | Claude Code |
| Background, process killed | 20 | after Home, `am kill com.privatevault.app` before every attempt; `pidof com.privatevault.app` must print nothing before the attempt starts, and the attempt is not counted otherwise (change 11) | Claude Code |
| Screen off | 20 | the developer presses power and unplugs USB; the first attempt starts 10 minutes later, then one every 5 minutes, about 105 minutes in all; the viewer's lines come live, the owner's from `serve_log.txt` after USB is back, joined by `sid` (change 12) | developer, then Claude Code |
| Doze forced | 20 | `dumpsys deviceidle force-idle` with the screen off; `dumpsys deviceidle get deep` must print `IDLE` before every attempt, re-forced when it does not; USB stays connected and the report says so (change 13); `unforce` afterwards | Claude Code |
| Swiped from recents | 5 | the developer swipes the app away before every attempt (change 11) | developer |
| Swiped, MIUI autostart on | 5 | the developer enables Autostart for PrivateVault (Settings, Apps, Manage apps, PrivateVault, Autostart), swipes the app away before every attempt; restores the setting afterwards | developer |
| Background, mobile data | 20 + 5 of 5 MB | the developer turns Wi-Fi off on the phone (mobile data on); the emulator stays on the PC's network | developer |
| Background, relay forced | 20 + 5 of 5 MB | as above with `force_relay=1` on the viewer | developer, Claude Code |

**The network of the "same Wi-Fi" cells (Section 2.3; CP-11).** On this home network
the phone and the emulator do not reach each other over Wi-Fi, and the direct path that
does form runs over the phone's LTE link to the home router (74 to 400 ms, 1 to 2 Mbit/s,
and absent in a third of the trial runs). So the plan records the path of every attempt
(`path=` with the network type, as in the trial) and reads the cells as follows:

- The five "same Wi-Fi" cells (and the process-killed cell) run with the phone on
  Wi-Fi and **mobile data off** (the developer switches it when asked), so every
  attempt uses the same network. Until the hosted relay is reachable (its ports are
  closed by the hosting firewall until 2027-01-04), the relay is a small TURN server
  on the PC built on the Pion TURN library, outside the repository, started only while
  tests need it and stopped with the other background processes; `turn-credentials`
  issues the same credentials for it (only the values of `TURN_HOST` and
  `TURN_SHARED_SECRET` differ). On this network a direct Wi-Fi pair does not form,
  so these attempts are expected to end on the relay; the report shows the count per
  path. The wake, service and signing figures do not depend on the path and are the
  primary result of these cells; channel open and payload are reported per path.
- The PC gets one inbound firewall rule for the local TURN server's executable,
  local subnet only, added and removed by the developer (this supersedes the CP-11
  "no firewall rule" for the emulator's process, which stays out). The cells are
  reported with the path each attempt took; the brief's "same Wi-Fi" column is
  corrected to "home Wi-Fi, through the local relay" in the test report.
- The time criterion is **wake to channel open** (median under 10 s). Wake to payload
  and the throughput are reported as information, from the 1 MB payload in every cell
  and the 5 MB attempts of the two mobile-data cells.
- The two mobile-data cells need the hosted relay (the local one is not reachable
  from LTE) and are recorded as not run until it is; on this network they are also
  the cells that show what most users would see when the owner is away from home.


Also measured: APK size per ABI and in total (Section 2.4 and the Milestone D build);
the manifest diff; one hour idle on the phone, signed in, screen off:
`dumpsys batterystats --reset` at the start and `dumpsys batterystats
com.privatevault.app` at the end (wake locks, network, CPU of the app's uid), and the
app's sockets from `/proc/net/tcp6` filtered by its uid at three points during the
hour (expected none: FCM's connection belongs to Play services); the `POST_NOTIFICATIONS`
denied case once (five attempts of the background cell with the permission revoked
through `pm revoke`).

Benchmark build repeat (checkpoint question 2): the benchmark build has no serving key
and no scripted actions, and the background cell locks the vault 700 ms after Home, so
the owner cannot sign there. The repeat therefore measures what the pipeline does up to
signing: `wake`, `service` (the owner's `status owner_locked` arrives, which shows FCM
delivery, the foreground service start, the Realtime join and the lookup all worked in
the optimized build) and reports `sign=owner_locked`, with channel and payload not
measured. The benchmark build writes no `serve_log.txt`; its `fgs` and `prio` come from
logcat while USB is connected. To get the data channel figures from the optimized build as well, the
foreground-unlocked cell is repeated on the benchmark build (the owner's app open and
unlocked, so the identity key signs). Both repeats are 20 attempts and are reported as
such; the brief's "repeat the background cell once" is read as one series.

Phone taps the developer does: install (if MIUI asks), unlock for the foreground cell,
power button for the screen-off cells, swipe for the recents cells, the Autostart
setting and its restore, Wi-Fi off and on.

Verdict (brief Section 7, decided at the checkpoint): go when the background,
process-killed, screen-off and Doze cells each reach 18 of 20 with a median wake to
channel open under 10 s and the mobile-data cells 18 of 20 with TURN as the fallback;
go with conditions when that holds only with autostart on; no-go when background or
Doze stay under 15 of 20 with autostart on. A success is an attempt whose channel opened
and whose 1 MB payload hash verified, whatever the path. The swiped cells (5 attempts)
inform the verdict but have no threshold of their own.

## 14. Failure handling (brief Section 8)

| Situation | Behaviour | Test |
|---|---|---|
| Owner does not answer within 20 s of the wake | viewer reports `unreachable`, leaves | T2 (a target without a device row gets 404 `no_device` from `wake`, reported as `owner has no device`), T3 |
| Signature fails, stale, replayed (not `ice`), wrong addressee, wrong sender | message dropped, session ended, reason word logged | T2 `SignedMessageTest` |
| Message of another session on the pair topic; `ice` with an old counter | dropped, session continues | T2 `SignedMessageTest` |
| Realtime socket lost before the channel opens | one rejoin within the 20 s limit; a second loss ends the session `Offline` | T2 (socket closed by the test between join and offer) |
| Realtime socket lost after the channel opens | logged, session continues on the data channel | T2 loopback with the signaling closed after open |
| TURN credentials unavailable (function 503 `not_configured`, 5xx, offline) | direct only; result `turn=none` | T2 (a stubbed function URL that refuses) |
| Relay unreachable with credentials in hand | ICE has no relay pair; direct pairs only; the relay cell fails with `connect_failed` | T3 relay cell |
| Realtime join refused | `not_allowed` | T2 with user A on `pair:<B>:<random>` |
| Wake rate limit | 429 within 10 s; the viewer reports `rate_limited` and the attempt is not counted | T2 |
| Lock on either side during a session | the viewer's lock closes `MainActivity` and ends the session; the owner's lock stops the service when the session is signed by the identity key | T2 (owner side through `LockController`), T3 |
| Owner's lock in the window between the wake and the first signed message (seen once, Milestone E benchmark foreground attempt 12) | the identity signer throws `IllegalStateException` inside `ServeSession.run`, caught by the service thread, no result line, no `leave()`, the viewer waits to its 20 s limit (`unreachable`). Intended: the session ends `vault_locked` with a result line and sends the unsigned `status owner_locked` so the viewer fails fast. To fix in 5C: check the cancel event before every signed send, catch the signer's exception in `run` and finish `vault_locked` | T3 benchmark repeat (the race is not provokable on demand) |
| Vault locked on the owner side, no serving key | `status owner_locked`, unsigned; viewer reports `sign=owner_locked` | T3 benchmark repeat |
| Downgraded FCM priority | logged; foreground start refused; inline fallback; `fgs=refused` | T3 (when it happens; not provokable) |
| Payload hash mismatch | `hash_mismatch`, session ended | T2 loopback with a flipped byte |
| Data channel does not open within 20 s of the answer | `connect_failed` with the ICE state | T3 |

## 15. Threat model deltas (for `docs/THREAT_MODEL.md` Section 14)

What 5B claims, and only this: **two signed-in users can be connected by a data channel
whose signaling is signed by their identity keys and authorized to the pair; the
server, the relay and the push service carry opaque or signed data and never the
payload in clear; the test payload is random bytes.** No claim about media (none moves
in 5B), about the server's own security, the relay server's, or Google's.

New assets: the FCM token (the `devices` row, readable by the `wake` function only; in
the app's Firebase storage); TURN credentials (one hour, in memory); the serving key
and its certificate (debug build, Keystore-wrapped file outside the vault, 24 h); the
session id and counters (memory); the 5 MB payload (random, memory).

| # | Threat | Position |
|---|---|---|
| T70 | The signaling server alters an offer, answer or candidate | every message signed; the SDP's DTLS fingerprint is inside the signed bytes; altered messages are dropped and end the session (T2) |
| T71 | The signaling server or another member reads the signaling | the server sees both user ids, times, the SDP (codec-free, data channel only), candidate addresses (LAN and public IPs) and DTLS fingerprints; the payload never passes through it |
| T72 | A third user joins the pair's channel | `realtime.messages` policies: only the two ids in the topic may send or receive (T2); a third party who knows both ids cannot join; messages from anyone else fail the `from` and signature checks |
| T73 | Replay of a captured message or session | `sid`, strictly increasing `n` and a 60 s `ts` window; a replayed offer would also carry a stale DTLS fingerprint that no running peer holds |
| T74 | The relay reads or alters the data | TURN carries DTLS-protected SCTP; the relay is the developer's own coturn server, which sees both peers' addresses, volumes and timing and is one more host to keep patched; keys never leave the peers |
| T75 | TURN credential abuse | any signed-in user can fetch one-hour credentials and relay arbitrary traffic through the developer's server (bandwidth cost, abuse reports to the server's provider); bounded by the TTL, the JWT requirement and coturn's own quotas (`user-quota`, `total-quota`, `max-bps`, set on the server); a per-share grant is 5C; the shared secret is a function secret |
| T82 | The relay address as a target | the TURN URLs carry the server's host; anyone signed in learns it, so the server is exposed as any public TURN server is; its address appears in no log, document or report of this repository |
| T76 | Push service knowledge | Google sees that the owner's device received a message with the caller's user id and a session id; it does not see the handle, the outcome or the payload; a push without `from` would need a session table on the server (noted, not built) |
| T77 | Unsolicited wakes | `wake` needs a valid session and is limited to one per caller and target per 10 s; in 5C it also needs a share; a stranger with the target's id can still wake the device six times a minute: a battery nuisance, noted for 5C |
| T78 | Forged `owner_locked` status | an unsigned status ends the viewer's wait early; the pair's other member or the signaling server itself (which can write to the channel) can forge it; denial of one attempt only, never a wrong connection |
| T79 | Serving key exposure (debug build) | a copy of the Keystore-wrapped file is useless without the Keystore key; on a rooted device the serving key signs signaling for up to 24 h; it cannot open the vault or read any object; the identity key is not exposed |
| T80 | The second exported component | `FirebaseInstanceIdReceiver` accepts intents only from holders of `com.google.android.c2dm.permission.SEND` (Play services); the app's handler validates `type`, `from`, `sid` and needs a session before doing anything |
| T81 | Network code reaching the vault | the connection layer holds no `Vault` reference; it calls `IdentityKeys.sign` (or the serving key) and reads a random buffer; grep in review as at Milestone E of 5A |

Residual: candidate addresses and timing are visible to Supabase and, on the relayed
path, to the developer's relay server; the
owner's phone is reachable by anyone who knows the user id, within the rate limit; FCM
priority is Google's decision and is logged, not controlled; the libwebrtc build is a
third party's packaging of a BSD project and is trusted as such.

## 16. Test plan (brief Section 10)

**T1**: the 21 existing tests; no core change expected.

**T2** (emulator), the 92 existing tests (`galleryViewerDeleteAndSweep` changed on the
test side only, checkpoint change 16. The gallery cannot stay in front: the step under
test locks the vault, which destroys it. What opened the gap was closing the destroyed
scenario, which runs `EmptyActivity` twice and starts the 700 ms background timer
again right before the viewer launch. The two gallery scenarios are now closed after
the test, and the viewer launch waits for the timer of the gallery's own stop through
the test's `ensureUnlocked()` helper; the lock timing itself is unchanged) plus:

| Test | Checks |
|---|---|
| `SignedMessageTest` | sign and verify a message with a fresh identity key; a flipped signature byte, a wrong `to`, a wrong `from`, a `ts` 61 s old, a replayed `n`, a wrong `sid` are each refused with the reason word; a certificate signed by the identity key makes a serving-key signature verify; an expired or forged certificate is refused |
| `SignalingAuthTest` (test users A and B, D-058) | A joins `pair:<A>:<B>` (sorted) with `private: true`: ok, and a broadcast from B reaches A; A joining `pair:<B>:<random id>` is refused; a join with the publishable key only (no user token) is refused |
| `ServerFunctionTest` | `turn-credentials` without a bearer 401, with one 200 and `iceServers` containing a `stun:` and a `turn:` URL with `username` and `credential` (not printed); `wake` without a bearer 401, with B as target and no device row 404 `no_device`, after B registers a synthetic token: a first call then a second within 10 s gives 429 (the first answers 410 or 502 since the token is synthetic; both counted as sent for the limit) |
| `DevicesTest` | a direct `POST /rest/v1/devices` by A is refused (42501); `register_device` by A creates the row and a second call replaces it (`updated_at` moves); B calling `register_device` with A's token removes A's row and creates B's; A's select returns its own row only (`user_id`, `updated_at`), never a token column (42501 on `select=fcm_token`); B cannot delete A's row (0 rows); A deletes its row |
| `LoopbackChannelTest` | two `PeerSession`s in one process on the emulator, signaling through an in-memory `SignalingService`, STUN only: the 5 MB payload arrives and the hash verifies; with one byte flipped in the announced hash the viewer reports `hash_mismatch` |
| manifest check (host side, `manifest-check.py` over the `aapt2` dump of each merged manifest, run by the build script) | all three variants: permissions exactly `CAMERA`, `RECORD_AUDIO`, `INTERNET`, `ACCESS_NETWORK_STATE`, `WAKE_LOCK`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `com.google.android.c2dm.permission.RECEIVE` plus the AGP permission; exported components exactly `LockActivity` and `FirebaseInstanceIdReceiver` (debug also `ScriptActivity`); no provider |

**T3** (Xiaomi and emulator): install the debug build on both; `serve_key_issue` on the
phone after the developer's unlock; the Section 13 cells; the one-hour idle
observation; `leak_scan` zero on both; the benchmark build repeats; restore the MIUI
settings; `serve_key_clear`.

## 17. Developer setup (brief Section 4) and what each step needs

| Step | When | Values |
|---|---|---|
| 1 coturn on the developer's server | before Milestone C | `use-auth-secret` with a `static-auth-secret`, `realm`, listening on 3478 udp and tcp, the relay port range open; the host name and the secret into function secrets `TURN_HOST`, `TURN_SHARED_SECRET` (replaces the Cloudflare TURN key, 2026-12-30). Interim until 2027-01-04: the local Pion TURN server on the PC (`D:\tools\pv-turn`, realm `privatevault`, 3478 udp and tcp, relay ports 49160 to 49260), with the PC's Wi-Fi address and its own secret in the two function secrets; one inbound firewall rule for its executable, local subnet only |
| 2 Firebase project and Android app | before Milestone C | `FIREBASE_PROJECT_ID`, `FIREBASE_APP_ID`, `FIREBASE_API_KEY`, `FIREBASE_SENDER_ID` into `android/secrets.properties`; service account JSON kept outside the repository |
| 3 Realtime "Allow public access" off | after the Milestone A trial, before Milestone D's T2 | none |
| 4 Function secrets | before Milestone C's function checks | `FIREBASE_PROJECT_ID`, `FIREBASE_CLIENT_EMAIL`, `FIREBASE_PRIVATE_KEY`, `TURN_HOST`, `TURN_SHARED_SECRET` |
| 5 Migration and functions | Milestone C, when told | paste `0003_signaling.sql`; create `turn-credentials` and `wake` from the two `index.ts` sources, "Verify JWT" off, deploy |
| 6 MIUI autostart and battery saver | T3 only, when asked; restored afterwards | none |

## 18. Checkpoint items

| ID | Item | Proposal |
|---|---|---|
| CP-1 | WebRTC library and APK cost (Sections 2.4, 4) | accept 1.3.10 and the measured cost; per-ABI delivery in Phase 6 |
| CP-2 | Signaling client and topic policy (Section 5) | own Phoenix client over OkHttp; `pair:` topic with the two-member policies |
| CP-3 | Message format and the unsigned `status` exception (Section 6) | as written |
| CP-4 | Functions and schema (Sections 7, 8), `profile_by_id` added | as written |
| CP-5 | Firebase without the plugin; `POST_NOTIFICATIONS` requested at sign-in; `FirebaseInitProvider` removed; `ACCESS_NETWORK_STATE` and `WAKE_LOCK` back (Section 9) | as written |
| CP-6 | Foreground service type `dataSync` with the inline fallback (Section 10) | as written |
| CP-7 | Serving key for the measurements (Section 11), verifier in every build | as written |
| CP-8 | Measurement plan, the screen-off reading, the benchmark repeats (Section 13) | as written |
| CP-9 | Go, no-go criteria (Section 13) | as in the brief |
| CP-10 | Version 0.10.0 | as written |
| CP-11 | The network of the Section 6 cells (Sections 2.3, 13): the cells record the path per attempt; one firewall rule try for the Wi-Fi path with approval; the criterion scored on wake to channel open, payload reported with throughput | as written; the alternative is a 1 MB payload criterion |

Decision (developer, 2026-12-30): CP-1 to CP-10 approved with sixteen changes, now in
the text (sessions and signaling 1 to 4, server 5 to 9, measurements 10 to 15, tests
16; the list is in `docs/PHASE5B_PROGRESS.md`, Milestone B item 2). CP-11: the time
criterion is wake to channel open; no firewall rule on the PC.

## 19. Seams for 5C and later

- `SignalingService` and `PeerSession` take a topic and a peer key; 5C adds the share
  check to the policies and the `wake` function and passes the same objects.
- The signed message `body` is JSON text; 5C adds message types for share records and
  view logging without changing the envelope.
- The serving key certificate is the delegation primitive for options (b) and (c2).
- `devices` is one row per user; a `device_id` column and a `(user_id, device_id)` key
  make it multi-device later.
- The data channel transfer is a byte stream with a size and hash announcement; 5C's
  photo serving and 5D's segments replace the random buffer with decrypted bytes and
  add their own framing on top.
