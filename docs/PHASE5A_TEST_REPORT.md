# Phase 5A test report

Date: 2026-12-30. Format per `PHASE5A_BRIEF.md` Section 11. Every result below comes from
a command that was run or a screen that was read through `uiautomator dump`; nothing is
inferred. Measured values are marked; everything else is design reasoning. No token,
nonce, key, PIN, or email address appears here; display names and handles are the
developer's choice for the test.

## Status

**Complete, uncommitted.** A user signs in with Google through Android Credential Manager;
the ID token (with the nonce rule of P5-7) is exchanged at Supabase Auth for a session,
kept in memory and in a file encrypted under an Android Keystore key. The first sign-in
creates an Ed25519 key pair inside the vault (`identity.pvo` beside `vault.key`, a
version 1 object under the vault master key) and a `profiles` row with a unique handle,
a display name, the public key and a server-set `plan`. Users find each other by exact
handle only, through a `security definer` function; a direct read of the table returns
the caller's row and nothing else. The loaded secret key is wiped at every lock and
reloaded at the next use. All server calls go through one Kotlin interface
(`AccountService`) with one implementation over the platform `HttpsURLConnection`; no
Supabase library, no Ktor. T1 21/21 Debug and Release; T2 91 tests, 0 failures, 1 skipped on the run that
closed Milestone D, then 92 tests with 2 failures in untouched Stage 3F tests on the
final run after a day of emulator use (both investigated below, neither rerun); T3 done on the
Xiaomi (debug and benchmark builds) and the emulator with two profiles that found each
other with matching key fingerprints. One setup fact changed the plan during T3:
Supabase's "Allow new users to sign up" is project-wide, so it is on and a Before User
Created hook refuses every provider but Google (D-059).

## Environment

| Component | Version or value |
|---|---|
| Core | C++20, libsodium 1.0.22 (vcpkg 2026.07.29), MSVC 14.52 (moved from 14.51 during the pause) |
| Android | Kotlin 2.4.21 (from 2.1.10; required by the Google ID library), AGP 8.9.3, Gradle 8.11.1, compileSdk 36, minSdk 28, targetSdk 35, JDK `D:\tools\jdk-21` |
| New dependencies | `androidx.credentials:credentials` 1.6.0, `credentials-play-services-auth` 1.6.0, `googleid` 1.2.1; resolved Play libraries in `docs/DEPENDENCIES.md` (Phase 5A) |
| Server | Supabase project (Singapore region) with Google and Email providers; Postgrest over `/rest/v1`, Auth over `/auth/v1`; publishable key as `apikey` |
| Google Cloud | one Web client (audience of the ID token, `GOOGLE_WEB_CLIENT_ID`), one Android client (debug SHA-1, shared by the debug and benchmark builds); consent screen in testing with the two Google accounts as test users |
| Emulator | `Pixel_8_API_35`, `google_apis_playstore` x86_64, Play services 26.37.37, SwiftShader, booted with a window |
| Phone | Xiaomi 2201116SG (veux), Android 13, MIUI 14; vault from 2026-10-14 with 80 objects kept |
| Secrets | `android/secrets.properties` (ignored by git; `android/secrets.properties.example` committed): `SUPABASE_URL`, `SUPABASE_ANON_KEY`, `GOOGLE_WEB_CLIENT_ID`, and the four `TEST_*` values of the email test users, which reach the test APK as base64 instrumentation arguments and never `BuildConfig` |

## Architecture changes

- **Core** (`src/vault_core/src/identity.cpp`, additive C ABI in `pv.h`):
  `pv_identity_keypair`, `pv_identity_sign`, `pv_identity_verify` (libsodium
  `crypto_sign`), `pv_identity_store`, `pv_identity_load`, `pv_identity_exists`. The
  record is a version 1 object written to `identity.pvo` (partial file and rename; a
  second store is refused with `PV_ERR_DEST_EXISTS`); plaintext is a 16-byte header
  (`PVIDKEY1`, version 1, key type 1) and the 96 key bytes. New codes
  `PV_ERR_IDENTITY_VERIFY` 33 and `PV_ERR_NOT_IDENTITY` 34. `vault_destroy_files`
  removes the record and its partial. No change to the object format, the item header,
  or the envelope providers.
- **JNI** (`jni_bridge.cpp`): `nativeIdentityExists`, `nativeIdentityEnsure` (load or
  create and store; the secret key stays in `pv_secure_alloc` memory behind a handle),
  `nativeIdentitySign`, `nativeIdentityVerify`, `nativeIdentityFree`.
- **Account layer** (new Kotlin files): `AccountService.kt` (interface, `Session`,
  `Profile`, `PeerProfile`, `AccountException` with seven kinds, `Handles` rules),
  `SupabaseHttpAccountService.kt` (the only class that knows the endpoints; 5 s
  connect and 15 s read timeouts; HTTPS required), `SessionStore.kt`
  (`files/account/session.bin`, one version byte, a 12-byte IV, AES-GCM under Keystore
  alias `pv_account_session`; any failure to read means signed out and the file goes),
  `AccountManager.kt` (Credential Manager sign-in with a fresh 32-byte nonce, refresh
  60 s before expiry and once after an `Unauthorized`, local sign-out on a refused
  refresh, server logout on sign-out), `IdentityKeys.kt` (ensure, sign, wipe,
  fingerprint), `ProfileRepository.kt` (own row cache, create, name update, key
  publish, availability, exact find).
- **Screens**: `AccountActivity` with three in-activity modes (panel, handle picker,
  find), `FLAG_SECURE`, finished by the lock listener; the vault screen's account
  button and three scripted actions (`account_status`, `handle_check=`, `find=`).
- **Lock**: `LockController` wipes the loaded identity key at every lock and before an
  erase; an erase hook destroys the session file and the Keystore alias and clears the
  profile cache.
- **Manifest and build**: `INTERNET` added; merge rules remove `USE_BIOMETRIC`,
  `USE_FINGERPRINT` and the exported `RevocationBoundService` brought by the Play
  libraries; `AccountActivity` not exported; version 0.9.0 (code 9); the serialization
  plugin and the Milestone A trial code removed.
- **Implementation deviations from the design** (design Section 9.1): the key
  fingerprint is the first 8 bytes of SHA-256 (platform digest) rather than BLAKE2b;
  the key publish lives in `ProfileRepository.publishKey` rather than `IdentityKeys`;
  the Postgrest update goes out as a direct `PATCH` request rather than a method
  override header; a 401 maps to `Unauthorized` before any Postgres code, because an
  anonymous table read answers 401 with code 42501.

## Schema and row-level security as applied

`supabase/migrations/0001_profiles.sql` (applied 2026-12-29, "Success. No rows returned")
and `0002_signup_hook.sql` (applied 2026-12-30), both pasted by the developer:

- `profiles`: `user_id` (primary key, references `auth.users` on delete cascade),
  `handle` unique with check `^[a-z0-9_]{3,20}$` and not in `admin`, `support`,
  `privatevault`, `official`, `help`; `display_name` up to 40 characters;
  `identity_public_key` (32 bytes base64 or null); `key_updated_at`; `plan` in
  `free`, `premium`, default `free`; `created_at`.
- Trigger `profiles_key_touch` before insert or update sets `key_updated_at` on an
  insert that carries a key and on every key change.
- Row-level security on: select, insert and update of the own row only
  (`user_id = auth.uid()`); no delete policy; no listing.
- Grants: `revoke all` from `anon` and `authenticated`; `authenticated` may select
  every column, insert `user_id`, `handle`, `display_name`, `identity_public_key`, and
  update `display_name`, `identity_public_key`. `plan`, `key_updated_at` and the handle
  after creation are out of reach of every client (42501).
- `find_profile(handle text)` returns zero or one `profile_public` (`user_id`, `handle`,
  `display_name`, `identity_public_key`, `key_updated_at`); `handle_available(handle
  text)` returns boolean. Both `security definer`, `stable`, `set search_path = ''`,
  execute granted to `authenticated` only. Neither returns `plan` or anything from
  `auth`.
- `pv_before_user_created(event jsonb)`: registered as the Before User Created hook;
  returns an error object (`http_code` 403, "Sign up with Google only.") unless the
  provider is `google`; execute granted to `supabase_auth_admin` only. "Allow new users
  to sign up" is on. The Email provider stays on for the two test users of D-058.

Measured against the project (T2 table): the own-row select, the write refusals, the
reserved handle, the uniqueness race, the trigger behaviour, the anonymous refusals and
the hook refusal.

## Identity key storage

| Item | Where | Measured |
|---|---|---|
| Secret and public key at rest | `files/vault/identity.pvo`, 257 bytes on the phone (the 112-byte plaintext in one version 1 chunk) | created 09:34 with the first profile; unchanged through sign-out, sign-in, lock, unlock and the benchmark install |
| Secret key in use | guarded native memory (`pv_secure_alloc`), reached through a JNI handle; never a Java array | `appLockWipesTheKey`: `loaded` false after every lock, same public key after the reload |
| Public key | the profile row (base64), the lookup results, the Account panel as a 16-hex-digit fingerprint | both devices showed the same fingerprint for a peer as the peer's own panel |
| Erase | `vault_destroy_files` removes the record; the erase hook removes the session file and the Keystore alias | T2 `appLockWipesTheKey` (new vault, new key), `SessionStoreTest` |

## Commands

Helper scripts live in `build/p5a/` (git-ignored). Every Gradle call sets
`JAVA_HOME=D:/tools/jdk-21`.

```
# T1 (build/p5a/t1.sh e)
cmake --preset windows-x64-tests
cmake --build --preset windows-x64-tests-debug   && ctest --preset windows-x64-tests-debug
cmake --build --preset windows-x64-tests-release && ctest --preset windows-x64-tests-release

# Build, lint, APK scan, merged manifests, dependency trees, T2 (build/p5a/d-all.sh d5)
gradlew.bat assembleDebug assembleDebugAndroidTest lintDebug assembleBenchmark assembleRelease
aapt2 dump xmltree --file AndroidManifest.xml <apk>
python -I build/p3b/dexclasses.py <apks>
gradlew.bat :app:dependencies --configuration releaseRuntimeClasspath
gradlew.bat connectedDebugAndroidTest                       # ANDROID_SERIAL=emulator-5554
gradlew.bat connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.privatevault.app.AccountServiceTest

# T3 (emulator by uiautomator dump and input tap; phone by the developer)
emulator.exe -avd Pixel_8_API_35 -no-boot-anim -no-snapshot -gpu swiftshader_indirect
adb install -r app-debug.apk        # both devices; then app-benchmark.apk on the phone
adb shell am start -n com.privatevault.app/.ScriptActivity --es actions "unlock_pin=<throwaway>,account_status,find=drulz,handle_check=admin,leak_scan,lock,account_status"
adb shell uiautomator dump /sdcard/window_dump.xml ; adb shell input tap <x> <y>
adb shell dumpsys window windows   # SECURE on AccountActivity
adb exec-out screencap -p > recents.png   # with the recents view open
adb logcat -s PrivateVault:I
```

Logs: `build/p5a/t1e-*.log`, `build-d5.log`, `t2-d5.log`, `t2-d5-results.xml`,
`t2-E-hook-results.xml`, `t2-e.log`, `t2-e-results.xml`, `d5-manifest-*.txt`,
`deps-d5-*.txt`, `E-phone.txt`, `E-emu-signin.txt`, `E-emu-actions.txt`,
`E-emu-actions2.txt`, `E-phone-recents.png`, `E-emu-recents.png`.

## T1 (Windows, `t1.sh e`, 2026-12-30)

| Build | Result | Time | Warnings |
|---|---|---|---|
| Debug | 21/21 | 55.5 s | 0 |
| Release | 21/21 | 22.7 s | 0 |

New: `test_identity` (key pair round trip; a changed message byte, a shorter message, a
changed signature byte and a different public key all return `PV_ERR_IDENTITY_VERIFY`;
store then load returns the same 96 bytes under the right VMK; a second store is
refused; load under another VMK fails and leaves both output buffers zero; wrong magic,
version, key type and length give `PV_ERR_NOT_IDENTITY`; a damaged ciphertext fails
authentication; `destroy_files` removes the record and a stale partial; the record is
a version 1 object and `objects/` stays empty; arguments and error names). The 20
earlier tests unchanged.

## T2 (emulator)

| Run | Tests | Failures | Skipped | Time |
|---|---|---|---|---|
| `d2` 2026-12-29, first run of the Milestone D code | 90 | 3 | 1 | 757 s |
| `d5` 2026-12-30, with the fixes | 91 | 0 | 1 | 744 s |
| `E-hook` 2026-12-30, `AccountServiceTest` alone after the hook | 10 | 0 | 0 | 11 s |
| `e` 2026-12-30, final full run with the hook test, emulator up since 08:30 | 92 | 2 | 1 | 716 s |

The skipped test is `LockBoundKeyTest` on every run (the emulator has no secure lock
screen). The two failures of run `e` are in Stage 3F tests that no 5A change touches
(`VideoCaptureTest.recordPlayStopsAndOrphans`, `VideoViewerTest.galleryViewerDeleteAndSweep`);
both passed in `d2` and `d5` the same day; per the developer's rule they were
investigated from the log and not rerun (Defects and findings below). The 15 new tests
passed in every run they were part of. The three `d2` failures and their fixes: `anonGetsNothing` (401 with code
42501 was mapped by the code first; now status 401 wins), `scanFindsNothingBeforeAndAfterCaptures`
(the new identity test left the capture session closing after its lock; its teardown
now resumes it as the audio test does), `recordWithAudioReadsAndPlays` (one audio
frame clamped at a segment cut while the emulator audio HAL logged late reads; no 5A
change touches the recorder; 0 clamped in the two runs since). `galleryViewerDeleteAndSweep`,
a flake in October, passed in every run of this stage (99.8 s, 94.8 s).

The 15 new tests (what each checks, times from `d5` and `E-hook`):

| Test | Checks |
|---|---|
| `AccountServiceTest.directSelectReturnsOnlyTheOwnRow` | `GET /rest/v1/profiles` for each test user returns one row, the caller's; `ownProfile` reads handle, user id and `plan` `free` |
| `AccountServiceTest.anonGetsNothing` | no bearer: the table and both functions answer `Unauthorized` |
| `AccountServiceTest.handlesAreUniqueAndRulesHold` | B inserting A's handle: `Conflict` (23505); a reserved handle: `Rejected`; `handle_available` false for taken, reserved and malformed, true for a fresh one; the client rules agree |
| `AccountServiceTest.lookupReturnsPublicFieldsOnly` | `find_profile` returns handle, display name, key, key time, user id and no `email` or `plan` key; an unknown handle gives an empty array |
| `AccountServiceTest.otherUsersRowCannotBeWritten` | B's `PATCH` on A's row changes nothing; an update naming `plan` or `handle` is `Rejected` (42501) |
| `AccountServiceTest.ownRowUpdatesAndKeyTimeFollowsTheKey` | name update; `key_updated_at` unchanged when the same key is written again, changed with a new key that the other user's lookup then shows; null for the row without a key; a 31-byte key `Rejected` |
| `AccountServiceTest.refreshAndSignOut` | refresh gives a new refresh token for the same user; after sign-out the refresh token is refused; a wrong bearer is `Unauthorized` |
| `AccountServiceTest.managerRefreshesAndFailsClosed` | an expired bearer forces one refresh; a dead refresh token signs the manager out and clears the session file |
| `AccountServiceTest.offlineIsReportedAsOffline` | a refused local port: every call `Offline`; the manager keeps its session |
| `AccountServiceTest.emailSignUpIsRefusedByTheHook` | a synthetic email sign-up through `/auth/v1/signup` is `Rejected`; a password sign-in with that address is refused afterwards (D-059) |
| `IdentityKeysTest.createdOnceAndReusedAcrossReload` | `identity.pvo` created once (no partial, `objects/` empty); sign and verify, a changed message fails; wipe then reload gives the same key; a fresh `IdentityKeys` over the same vault the same; a new vault a different key |
| `IdentityKeysTest.failsClosedWithoutVaultOrUnderWrongKey` | `ensure` without an open vault throws; under another VMK it fails and leaves no key loaded; a damaged record fails authentication |
| `IdentityKeysTest.fingerprintIsStableAndShort` | 19 characters, stable, "no key" for null |
| `IdentityKeysTest.appLockWipesTheKey` | through `LockController`: lock wipes the key, unlock reloads the same one, erase removes the record and a new vault gets a new key |
| `SessionStoreTest.roundTripAndFailClosed` | all four fields round trip; the tokens do not appear in the file bytes; a flipped byte or 64 zero bytes load as null and delete the file; `clear` |

The server tests skip with the D-058 reason when the instrumentation arguments are
absent. The rows `t2_user_a` and `t2_user_b` stay in the table between runs.

## T3 (Xiaomi and emulator, 2026-12-30)

| Step | Xiaomi (debug 0.9.0, then benchmark 0.9.0) | Emulator (debug 0.9.0) | Result |
|---|---|---|---|
| Install, vault kept | `adb install -r`, no prompt; 80 objects and `vault.key` from 2026-10-14 in place | fresh throwaway vault (the T2 run removes the app) | pass |
| Google sign-in | first attempt refused with `signup_disabled` (project-wide switch off; the emulator account existed from Milestone A); after D-059 signed in 4.6 s after the tap | sheet, "Continue", session in 31 s with the uiautomator taps; no consent page (given at Milestone A) | pass after D-059 |
| Handle picker | `drulz` (developer's choice); `identity.pvo` written with the row | `drulz` refused as "taken or not allowed"; `drulz_emu` "available", created | pass |
| Account panel | `@drulz`, plan free, key `8d72 86be 7a99 3e37`, this device the same | `@drulz_emu`, plan free, key `7410 9c90 2dfe 847c`, this device the same | pass |
| Find the other by exact handle | `drulz_emu`: display name and key `7410 9c90 2dfe 847c` | `drulz`: display name and key `8d72 86be 7a99 3e37`; unknown handle "no such user"; `admin` "not allowed"; `drulz_emu` "taken" | pass, fingerprints equal both ways |
| Sign out, sign in again | same `@drulz`, same key; `session.bin` rewritten, `identity.pvo` untouched; one dismissed sheet logged as `GetCredentialCancellationException`, no state change | covered by T2 `refreshAndSignOut` | pass |
| Lock, unlock | still signed in; the panel shows the same device key after the unlock | `account_status` after `lock`: "vault not open"; after the next unlock: signed in, same key, `key loaded true` | pass |
| `leak_scan` | 0 findings, 88 files scanned, 0 MediaStore rows | 0 findings, 5 files scanned, 0 MediaStore rows | pass |
| `FLAG_SECURE` | `AccountActivity` windows carry `SECURE` (`dumpsys window`) | same | pass |
| Recents | the PrivateVault card is blank (recents screenshot) | recents capture black apart from the Screenshot and Select labels | pass |
| Benchmark build | installed over debug, vault kept; unlock 972 ms; the panel opened from the saved session; sign-out and a new sign-in in 4.2 s, same handle and key; `SECURE` present | debug only | pass |

The developer did every tap on the phone and compared the fingerprints on the two
screens by eye; the panel texts above were read from the phone through `uiautomator
dump`. No screenshot of an app window exists (all are `FLAG_SECURE`).

## Manifest and APK size (measured, `d-all.sh d5`)

| Variant | APK bytes | Stage 3F | Classes defined |
|---|---|---|---|
| Debug | 25 460 440 | 20 534 304 | 15 507 |
| Benchmark | 19 374 501 | 15 882 043 | 15 337 |
| Release (unsigned) | 19 366 309 | 15 873 851 | 15 337 |

Lint 0 errors, 83 warnings (95 before 5A). media3 classes unchanged (2637 debug, 2577
others); `androidx.camera.video` 0. Merged release and benchmark manifests: permissions
`CAMERA`, `RECORD_AUDIO`, `INTERNET` and the AGP `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`
as before; 11 activities, the seven own ones with `LockActivity` the only export and
four from the libraries all `exported=false`; two services, neither exported
(`MetadataHolderService` from CameraX as before, `CredentialProviderMetadataHolder`); no
receiver, no provider; `USE_BIOMETRIC`, `USE_FINGERPRINT` and `RevocationBoundService`
absent. The debug manifest adds `ScriptActivity` (exported, debug only) and
`VideoProbeActivity`. The Milestone B measurement of the two library options is in the
design Section 2.3 (supabase-kt with Ktor would have added 14.9 MB and 10 704 classes
to the debug APK against 4.0 MB and 3 108 for the chosen path).

## Defects and findings

- **`VideoCaptureTest.recordPlayStopsAndOrphans`, run `e` (measured from
  `build/p5a/t2-e-logcat.txt`)**: the capture-screen recording (`record=3000`) ended
  with `CAMERA_ERROR` after 0 frames. The log shows the viewfinder surface destroyed and
  recreated while the camera session was being configured (`SurfaceViewImpl: Surface
  destroyed`, `Surface closed`, then `cameraserver: createSurfaceFromGbp: Camera 10:
  Failed to query Surface width: No such device (-19)` and `CameraCaptureSession:
  Failed to create capture session; configuration failed`). The two recordings before
  it in the same test succeeded (100 frames, 3 segments). This is the emulator camera
  race noted at Stage 3E (a session bound while the previous surface closes); the
  camera and capture code are unchanged in 5A. Not rerun.
- **`VideoViewerTest.galleryViewerDeleteAndSweep`, run `e` (measured)**: "position 763
  while paused at 656": the test pauses at 656 ms, sleeps 600 ms and allows 100 ms of
  drift; the player reported `paused` 0.7 s after `playing` and the position had moved
  107 ms. The same playback logged 15 dropped frames out of 24 and the main thread
  skipped 36 to 57 frames three times in the seconds before (SwiftShader, after 2.5
  hours of emulator use). The pause itself worked (`isPlaying` false). This is a
  different failure from the October flake (an activity destroyed before `onActivity`).
  The bound is tight for this emulator; a change (reading the position in the same
  `onActivity` block as the pause, or 250 ms of allowance) is left for the developer to
  decide, since the test passed in the two earlier runs of the day and the viewer code
  is unchanged in 5A. Not rerun.
- **First Google sign-in on the phone refused (`signup_disabled`)**: a setup fact, not
  a code defect; resolved by D-059 (Section "Schema and row-level security").
- **Lint `MissingClass`** on the `RevocationBoundService` removal: `tools:ignore` added,
  as for the startup provider removal of D-013.
- **Three first-run T2 failures of the Milestone D code** (run `d2`): listed under T2;
  two were 5A test or mapping errors, fixed; the third an audio-clamp timing case in 3F
  code, 0 clamped in the three runs since.

## Known limits (assumptions, not measured unless marked)

- Fingerprints are compared by eye; there is no second channel and no
  trust-on-first-use record (5C).
- A lookup needs the exact handle; the server's rate limits are the only brake on
  guessing handles one call at a time.
- Supabase's logout revokes the refresh token; the access token lives to its expiry
  (about an hour; measured in T2 `refreshAndSignOut`).
- Right after a process start the vault screen's account button reads "Account"
  without the handle until the profile has been fetched once (seen on the benchmark
  build in T3; the panel itself is right).
- The display name offered at the first sign-in is the Google given name; the user can
  change it in the picker or the panel.
- The benchmark and release builds have no scripted path; their account checks are by
  hand.
- The emulator audio test clamped one frame in one of three runs of this stage while
  the emulator audio HAL logged late reads; untouched 3F code, watched.
- Kotlin 2.4.21 warns that Gradle 8.11.1 is deprecated for Kotlin 2.5 (no Gradle
  upgrade in 5A, brief rule 4).
- The Play libraries bring four hidden activities and a metadata service into every
  variant; they are not exported and the sign-in sheet needs them.
- Supabase's logging and retention of sign-in events, lookups and IP addresses are the
  provider's.

## Acceptance checklist (brief Section 9)

| # | Criterion | Evidence |
|---|---|---|
| 1 | Phase 1 to 3 T1 and T2 suites pass | T1 21/21 Debug and Release (the 20 earlier tests among them); T2 `d5` 91 tests 0 failures with the 77 Stage 3F tests included; the final run `e` had 2 emulator-timing failures in 3F tests, investigated and not rerun (Defects and findings) |
| 2 | Google sign-in on the Xiaomi and the emulator through Supabase with the nonce rule | T3 both devices; nonce rule measured at Milestone A (raw nonce base64url to Supabase, SHA-256 hex to Google; a mismatch refused with "Nonces mismatch") |
| 3 | Handles unique, by the rules, the only way to find each other | constraints and T2 `handlesAreUniqueAndRulesHold`; T3 `drulz` refused on the second device; no listing (T2 `directSelectReturnsOnlyTheOwnRow`), no prefix search (CP-4 b) |
| 4 | One identity key per installation inside the vault, public half on the profile, signatures verify across devices | `identity.pvo` under the VMK; T2 `createdOnceAndReusedAcrossReload` (sign and verify with the stored key), `appLockWipesTheKey`; T3 fingerprints of the profile and the device equal on both devices, each peer's lookup equal to the peer's panel. Cross-device verification of a signature has no user path in 5A (5B) and is covered by the core test and the libsodium primitive |
| 5 | Row-level security blocks writing another user's profile and reading emails | T2 `otherUsersRowCannotBeWritten`, `lookupReturnsPublicFieldsOnly`, `directSelectReturnsOnlyTheOwnRow`; the table has no email column and the app has no grant on `auth` |
| 6 | No Supabase secret key in the app or the repository; `secrets.properties` ignored | the app holds the publishable key only; `.gitignore` carries `android/secrets.properties`; `git status` does not list it; pattern scans of the changed files found no key, token or address |
| 7 | Manifest adds `INTERNET` only; no network use in vault, capture or viewer code | merged manifests above; `HttpsURLConnection` appears in `SupabaseHttpAccountService.kt` only and Credential Manager in `AccountManager.kt` only (grep over `app/src/main`); the account layer holds no `Vault` reference |
| 8 | Threat model Section 13 covers the server, the session tokens and the identity key | `docs/THREAT_MODEL.md` Section 13 (assets, T60 to T68, residual risks) |
| 9 | Report separates measured facts from assumptions | "measured" marked throughout; the Known limits section holds the assumptions |

## Devices after Stage 5A

- Xiaomi: benchmark 0.9.0, 80 objects (unchanged), signed in as `@drulz`, the identity
  record from 2026-12-30 09:34.
- Emulator: the app removed by the final T2 run; its profile `@drulz_emu` remains on
  the server with its key.
- Server: four profile rows (`drulz`, `drulz_emu`, `t2_user_a`, `t2_user_b`), the hook
  registered, sign-ups on for Google only.

## Files changed

Modified: `.gitignore`, `android/app/build.gradle.kts`, `android/settings.gradle.kts`,
`android/app/src/main/AndroidManifest.xml`, `android/app/src/main/cpp/jni_bridge.cpp`,
`LockController.kt`, `MainActivity.kt`, `NativeBridge.kt`, `PvApp.kt`, `Vault.kt`,
`src/vault_core/CMakeLists.txt`, `src/vault_core/include/pv/pv.h`,
`src/vault_core/src/envelope3.cpp`, `pv_init.cpp`, `vault_internal.h`,
`tests/core/CMakeLists.txt`, `docs/DECISIONS.md` (D-051 to D-059),
`docs/DEPENDENCIES.md`, `docs/ROADMAP.md`, `docs/THREAT_MODEL.md` (Section 13).

New: `src/vault_core/src/identity.cpp`, `tests/core/test_identity.cpp`,
`supabase/migrations/0001_profiles.sql`, `supabase/migrations/0002_signup_hook.sql`,
`AccountService.kt`, `SupabaseHttpAccountService.kt`, `SessionStore.kt`,
`AccountManager.kt`, `IdentityKeys.kt`, `ProfileRepository.kt`, `AccountActivity.kt`,
`androidTest`: `AccountServiceTest.kt`, `IdentityKeysTest.kt`, `SessionStoreTest.kt`;
`android/secrets.properties.example`; `docs/PHASE5A_DESIGN.md`,
`docs/PHASE5A_PROGRESS.md`, `docs/PHASE5A_TEST_REPORT.md`; `PHASE5A_BRIEF.md`
(developer's).

Removed during the stage (never committed): the Milestone A trial `SignInTrial.kt`,
`AccountProbes.kt`, the supabase-kt and Ktor lines, the serialization plugin.

## Suggested commit message

```
Phase 5A: Google sign-in, handles, device identity keys

Core: Ed25519 identity key pair through libsodium crypto_sign, stored as
a version 1 object identity.pvo beside vault.key under the VMK
(pv_identity_keypair/sign/verify/store/load/exists, codes 33 and 34,
removed by destroy); test_identity. Android: AccountService interface
with one implementation over the platform HttpsURLConnection (Supabase
Auth and Postgrest, no client library), Credential Manager sign-in with
the nonce rule, session file under a Keystore AES-GCM key, IdentityKeys
in guarded native memory wiped at lock, ProfileRepository, AccountActivity
(panel, handle picker, exact find), scripted actions, erase hook. Schema:
profiles with own-row policies, column grants, key_updated_at trigger,
reserved handles, find_profile and handle_available as security definer,
plan column set by the server only; Before User Created hook for Google
only sign-ups. Manifest: INTERNET; biometric permissions and the Play
revocation service removed by merge rules. Kotlin 2.4.21, version 0.9.0.
T1 21/21; T2 91 tests 0 failures 1 skipped, the final 92-test run with
two emulator-timing failures in 3F tests investigated; T3 on the Xiaomi
and the emulator. Docs: design, progress, test report, DECISIONS D-051 to D-059,
DEPENDENCIES, ROADMAP, THREAT_MODEL Section 13.
```
