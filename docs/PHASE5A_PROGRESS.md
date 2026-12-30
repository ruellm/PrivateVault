# Phase 5A progress

Working log for Claude Code sessions. Updated after each milestone. Newest state first.
Brief: `PHASE5A_BRIEF.md` (repository root, supplied by the developer).

## Current state (2026-12-30, midday)

Stage 5A complete through Milestone E, uncommitted: T3 done on the Xiaomi and the
emulator (design Section 10.2), D-059 (sign-ups for Google only through a Before User
Created hook, `supabase/migrations/0002_signup_hook.sql`, applied and registered by the
developer), threat model Section 13, `docs/PHASE5A_TEST_REPORT.md`. Final T1 and T2 runs
are items 34 and 35. Nothing committed; git read-only. Devices: the Xiaomi holds the
benchmark 0.9.0, 80 objects, signed in as `@drulz`; the emulator was left after the final
T2 run (the app uninstalled by it); the profiles table holds `drulz`, `drulz_emu`,
`t2_user_a`, `t2_user_b`.

## Milestone E log (2026-12-30)

29. Debug 0.9.0 installed on the Xiaomi over the benchmark 0.8.0 (no prompt this time),
    vault kept (80 objects). Emulator reinstalled fresh (`emu-5a.sh install`) because
    the T2 run removes the app. Phone log streamed to `E-phone.raw` (masked copy
    `E-phone.txt`).
30. First phone sign-in refused: `account: sign-in rejected (Rejected, signup_disabled)`.
    "Allow new users to sign up" is project-wide, not per provider (the emulator account
    existed from Milestone A, the phone account did not). Developer chose option 1:
    `0002_signup_hook.sql` (Before User Created hook, Google only) pasted and registered,
    the switch turned on; recorded as D-059, design status, Sections 6, 10 and 12.
    `AccountServiceTest.emailSignUpIsRefusedByTheHook` added; class run `t2-class.sh
    E-hook AccountServiceTest`: 10/10 (`t2-E-hook-results.xml`).
31. T3 as in design Section 10.2: phone `@drulz` (key `8d72 86be 7a99 3e37`), emulator
    `@drulz_emu` (key `7410 9c90 2dfe 847c`); each found the other with the matching
    key; the phone handle refused on the emulator as taken; sign-out and sign-in,
    lock and unlock, leak scans (88 and 5 files, 0 findings), `SECURE` on the account
    windows of both devices, blank recents card on the phone, black recents capture on
    the emulator; benchmark 0.9.0 installed over debug on the phone, unlock 972 ms,
    sign-out and sign-in 4.2 s with the same handle and key. Emulator logs
    `E-emu-signin.txt`, `E-emu-actions.txt`, `E-emu-actions2.txt`; recents captures
    `E-phone-recents.png`, `E-emu-recents.png`.
32. `docs/THREAT_MODEL.md` Section 13 written (assets, T60 to T68, residual risks);
    T68 added to the design Section 11.
33. `docs/PHASE5A_TEST_REPORT.md` written (brief Section 11).
34. T1 (`t1.sh e`, `t1e-*.log`): Debug **21/21** (55.5 s), Release **21/21** (22.7 s),
    0 warnings. Core unchanged since Milestone C.
35. Final full T2 (`t2-only.sh e`, `t2-e.log`, `t2-e-results.xml`, logcat
    `t2-e-logcat.txt`, emulator up since 08:30): **92 tests, 2 failures, 1 skipped**,
    716 s. The 15 new tests passed (hook test 0.45 s). Failures, investigated and not
    rerun (developer's rule): `VideoCaptureTest.recordPlayStopsAndOrphans`, the
    capture-screen recording got `CAMERA_ERROR` after the viewfinder surface was
    destroyed and recreated during session configuration (`createSurfaceFromGbp:
    Failed to query Surface width: No such device (-19)`, `Failed to create capture
    session`), the Stage 3E emulator camera race; `VideoViewerTest.galleryViewerDeleteAndSweep`,
    "position 763 while paused at 656", 7 ms over the 100 ms allowance with 15 of 24
    frames dropped and the main thread skipping 36 to 57 frames just before, a
    different failure from October's. Both tests passed in `d2` and `d5` the same day;
    no 5A change touches them. Details in the test report, Defects and findings.

## Milestone D log, resumed (2026-12-30)

25. `git status` (35 entries) and `git diff --stat` (18 tracked files, 454 insertions,
    11 deletions) match the stop entry of 2026-12-29; nothing changed overnight.
26. Emulator booted with a window (`emu-start-window.sh`, 62 s), no dialog. Build
    `d-all.sh d5` (`build-d5.log`, 2 m 20 s after the daemon restart): all variants,
    lint 0 errors 83 warnings. APK sizes debug 25 460 440, benchmark 19 374 501, release
    19 366 309 bytes; classes debug 15 507, benchmark and release 15 337; media3 2637 /
    2577, `androidx.camera.video` 0. Merged manifests (`d5-manifest-*.txt`) as item 22;
    dependency trees `deps-d5-*.txt`. `docs/DEPENDENCIES.md` got the Phase 5A section
    (resolved versions, sizes, manifest facts) and a corrected "Not used" line.
27. T2 (`t2-d5.log`, `t2-d5-results.xml`, logcat `t2-d5-logcat.txt`): **91 tests, 0
    failures, 0 errors, 1 skipped** (`LockBoundKeyTest`), 744 s. The three cases of item
    23: `anonGetsNothing` passed (0.7 s), `scanFindsNothingBeforeAndAfterCaptures` passed
    (3.1 s), `recordWithAudioReadsAndPlays` passed (16.0 s, `audio_clamped=0`,
    `audio_before_zero=13`, 376 frames pushed, 363 moved). `galleryViewerDeleteAndSweep`
    passed (94.8 s). The new offline case passed. The 14 new tests and their times are
    in the design Section 10.1.
28. Design: status paragraph, Section 9.1 (build results, manifests, resolved
    dependencies, deviations: SHA-256 fingerprint, `publishKey` in `ProfileRepository`,
    direct `PATCH`, 401 before any code) and Section 10.1 (T2 results) written. Stopped
    after T2 as asked; Milestone E not started.

## Stopped 2026-12-29 23:30

21. Written for Milestone D (uncommitted). Core and bridge: identity JNI functions in
    `jni_bridge.cpp` (`nativeIdentityExists`, `Ensure`, `Sign`, `Verify`, `Free`; the
    secret key stays in guarded native memory behind a handle), `NativeBridge.kt` and
    `Vault.kt` additions. App: `AccountService.kt` (interface, `Session`, `Profile`,
    `PeerProfile`, `AccountException`, `Handles`), `SupabaseHttpAccountService.kt`
    (option B, `HttpURLConnection`, the only class that knows the endpoints),
    `SessionStore.kt` (Keystore AES-GCM, `files/account/session.bin`),
    `AccountManager.kt` (Credential Manager sign-in, refresh, sign-out),
    `IdentityKeys.kt`, `ProfileRepository.kt`, `AccountActivity.kt` (panel, handle
    picker, exact find), `MainActivity.kt` (account button, scripted actions
    `account_status`, `handle_check=`, `find=`), `LockController.kt` (key wipe on lock
    and erase, `eraseHook`), `PvApp.kt` wiring. Manifest: `INTERNET`, `AccountActivity`,
    merge rules removing `USE_BIOMETRIC`, `USE_FINGERPRINT` and `RevocationBoundService`
    (with `tools:ignore="MissingClass"`, which the first lint run demanded). Gradle:
    version 0.9.0 (code 9), serialization plugin and supabase-kt removed, Credential
    Manager 1.6.0 and googleid 1.2.1 as `implementation`, the four `TEST_*` values
    passed as base64 instrumentation arguments. Trial code removed (`SignInTrial.kt`,
    `AccountProbes.kt`, the trial manifest lines). Tests: `AccountServiceTest` (9 cases
    against the project, including the direct REST select and an offline case added
    after the first run), `IdentityKeysTest` (4), `SessionStoreTest` (1). Design note:
    the fingerprint uses SHA-256, not BLAKE2b (design Section 5.2 updated).
22. Build `d-all.sh d2` (`build-d2.log`): all variants, lint 0 errors 83 warnings. APK
    sizes debug 24 670 603, benchmark 19 374 501, release 19 366 309 bytes (3F: 20 534 304,
    15 882 043, 15 873 851); classes debug 15 507, benchmark and release 15 337. Merged
    release and benchmark manifests (`d2-manifest-*.txt`): permissions `CAMERA`,
    `RECORD_AUDIO`, `INTERNET` plus the AGP `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`
    as before; `LockActivity` the only export; the four Credential Manager and Play
    activities `exported=false`; services `MetadataHolderService` (camera, as before)
    and `CredentialProviderMetadataHolder`, both not exported; `RevocationBoundService`
    and the biometric permissions absent. Debug adds `ScriptActivity` (exported, debug
    only) and `VideoProbeActivity`.
23. First T2 (`t2-d2.log`, `t2-d2-results.xml`, logcat `t2-d2-logcat.txt`): 90 tests,
    3 failures, 1 skipped (`LockBoundKeyTest`), 757 s. `galleryViewerDeleteAndSweep`
    passed (99.8 s). The failures and what was done:
    - `AccountServiceTest.anonGetsNothing`: an anonymous table read answers 401 with
      Postgres code 42501; `mapError` checked the code first and said `Rejected`. Fixed:
      status 401 maps to `Unauthorized` before any code.
    - `LeakScanTest.scanFindsNothingBeforeAndAfterCaptures`: `captureSession.reserve()`
      returned false because `IdentityKeysTest.appLockWipesTheKey` left the capture
      session closing after its last lock. Fixed: the test's `finally` calls
      `captureSession.resume()`, as `AudioCaptureTest.tearDown` already does.
    - `AudioCaptureTest.recordWithAudioReadsAndPlays`: `audio_clamped=1` (one audio
      frame landed past the segment 1 to 2 cut at 6482 ms and was clamped into segment
      2; 368 frames pushed, 359 moved, 9 before zero). No 5A change touches the
      recorder, the audio queue, or the segment writer; the emulator audio HAL logged
      repeated late `pcm_readi` reads during the recording. Not fixed; recorded as
      emulator timing, to be watched in the next full run.
24. Rebuild with the fixes (`d-all.sh d3`, `build-d3.log`): lint clean, debug APK
    25 460 440 bytes, benchmark and release unchanged. Its T2 stage failed to compile
    because the offline test was being edited at the same time (wrong argument order);
    corrected. The second full run (`t2-only.sh d4`) was started and **cut off by the
    developer's stop at 23:30**; `t2-d4.log` is partial and no results file exists for
    it. Gradle daemons stopped, emulator shut down (`adb emu kill`), adb server stopped.
    The Xiaomi was not touched.

## Milestone C log (2026-12-29)

17. Checkpoint approved with amendments (recorded in `docs/PHASE5A_DESIGN.md` status
    paragraph and Sections 3, 4.1, 6, 7, 10, 12; `docs/DECISIONS.md` D-051 to D-058;
    `docs/ROADMAP.md` Phase 4 dropped, Phase 5 rows). `find_profile` returns `user_id`
    because 5C addresses a share record by the recipient's user id (said in D-056).
18. Core: `src/vault_core/src/identity.cpp` (new), `pv.h` (constants, `PV_ERR_IDENTITY_VERIFY`
    33, `PV_ERR_NOT_IDENTITY` 34, six functions), `pv_init.cpp` (two names),
    `vault_internal.h` (the record file names), `envelope3.cpp` (`destroy_files` removes
    the record and its partial), `CMakeLists.txt`; `tests/core/test_identity.cpp` (new)
    registered in `tests/core/CMakeLists.txt`. No JNI yet (Milestone D).
19. T1 (`t1.sh c`, then `c2`): the first configure failed because Visual Studio had
    moved from MSVC 14.51.36231 to 14.52.37025 during the pause and the CMake cache of
    `build/windows-x64-tests` still named the old `cl.exe` (vcpkg rebuilt libsodium for
    the new compiler hash on the way). `CMakeCache.txt` and `CMakeFiles` of that build
    directory were deleted and the run repeated: Debug **21/21** (53.2 s), Release
    **21/21** (28.2 s), 0 build warnings, `test_identity` 0.24 s and 0.21 s. Logs
    `t1c2-*.log`.

    ```
    cmake --preset windows-x64-tests
    cmake --build --preset windows-x64-tests-debug;   ctest --preset windows-x64-tests-debug
    cmake --build --preset windows-x64-tests-release; ctest --preset windows-x64-tests-release
    ```

20. Schema: `supabase/migrations/0001_profiles.sql` (121 lines): the table with the
    checks (format, reserved handles, display name length, key length, plan values), the
    `profiles_key_touch` trigger on insert and update, row-level security with own-row
    select, insert, and update policies, `revoke all` plus column grants, the composite
    type `profile_public`, the `security definer` functions `find_profile(handle)` and
    `handle_available(handle)` with `search_path` empty and execute for `authenticated`
    only. Not applied yet. `android/secrets.properties.example` gained the four `TEST_*`
    names of D-058. Stopped for the developer to paste the SQL.

## Milestone A log, resumed after a two-month pause (2026-12-29)

11. `git status`: the seven modified and five untracked files of item 9 unchanged;
    `main` still at `8233b77`. The developer had replaced the October Supabase project
    with a new one and refilled `android/secrets.properties` (three names, values
    present; checked by length only). The Xiaomi was attached and, after the USB
    debugging prompt, authorized; nothing was done on it.
12. Emulator booted with a window (`emu-start-window.sh`). `dumpsys account`: one Google
    account; its address was shown to the developer masked, in chat only, and added as
    a test user on the consent screen.
13. Trial rebuilt (`build-trial3.log`, 2 m 15 s) and installed with the vault kept
    (`install-keep`); scripted unlock passed. First `signin_trial` run (`A2-signin.txt`,
    `A2-signin-b.txt`): the emulator showed a "System UI isn't responding" dialog
    (tapped Wait), then the Credential Manager sheet, then the Google consent screen
    (both tapped by uiautomator); ID token after 160 s, `aud` equal to the Web client,
    `nonce` equal to the hash, `iss` accounts.google.com, 3600 s. The Supabase client
    refused to start: the configured URL was the REST endpoint (`.../rest/v1`). The
    suffix was removed from `secrets.properties` by a pattern edit (nothing printed);
    `secrets.properties.example` now says the URL is the bare project URL.
14. Milestone B measurement of the second library option (`measure-plain.sh`, results
    `plain-*` under `build/p5a/`): the debug APK with `credentials` 1.6.0,
    `credentials-play-services-auth` 1.6.0, and the Google ID library 1.2.1 only, no
    `supabase-kt`, Ktor, or serialization plugin, `SignInTrial.kt` replaced by a stub for
    the build. The first attempt with Kotlin back at 2.1.10 failed: `googleid-1.2.1` is
    compiled with Kotlin 2.4.0 ("binary version of its metadata is 2.4.0, expected
    2.1.0"), so Kotlin 2.4.21 is needed by Credential Manager sign-in itself. Second
    attempt with Kotlin 2.4.21: BUILD SUCCESSFUL in 2 m 27 s, APK **24 539 679 bytes,
    15 450 classes, 85 modules** against the baseline 20 534 304 / 12 342 / 69 and the
    supabase-kt trial 35 420 022 / 23 046 / 178. Manifest: the same permissions and
    components as the trial (`INTERNET`, `USE_BIOMETRIC`, `USE_FINGERPRINT`; four hidden
    activities; `CredentialProviderMetadataHolder`; exported `RevocationBoundService`);
    no lifecycle, startup, or coroutines raise; `core`, `appcompat`, `fragment`,
    `collection` raised as in the trial. Every edited file was restored by the script
    (md5 match) and `git diff --stat` showed the same 7 files, 52 insertions, 4 deletions
    as before; the developer asked for that check and it was done before anything else.
15. Trial rebuilt with the corrected URL (`build-trial4.log`, 1 m 8 s; APK 35 420 022
    bytes, the October size; the 36 161 015-byte APK of item 13 was an incremental-build
    artifact with the same class count). Second `signin_trial` run (`A3-signin.txt`):
    ID token after 23 s (no consent screen this time), claims as in item 13; **Supabase
    session after 2.8 s**: user id (first 8 characters logged), `aud authenticated`,
    provider `google`, email on the user object, bearer, 3600 s, refresh token present;
    Postgrest `profiles` select **404 PGRST205** (table not created yet, expected);
    sign-out cleared the session. `signin_trial=badnonce` (`A4-badnonce.txt`): the same
    valid token with a different raw nonce, **Supabase 400 "Nonces mismatch"**. The
    publishable key form (`sb_publishable_`) works as the `apikey`.
16. Milestone A gate met. `docs/PHASE5A_DESIGN.md` written (Milestone B). Stopped at the
    checkpoint. Not done in this session: the Xiaomi (nothing needed in Milestone A),
    any schema, any core code.

## Milestone A log (2026-10-27)

## Milestone A log (2026-10-27)

1. `git status`: clean apart from the untracked brief `PHASE5A_BRIEF.md` (at the
   repository root, not under `docs/`). Branch `main` at `8233b77`. The Xiaomi was
   attached; the emulator was booted by the helper script.
2. Helper scripts (not committed, `build/p5a/`): `t1.sh`, `d-all.sh`, `t2-only.sh`,
   `t2-class.sh`, `emu-start.sh` (headless), `emu-start-audio.sh`, `emu-start-window.sh`
   (with a window, for the account setup), `emu-5a.sh` (install, actions, UI dump and tap
   with addresses masked). Logs under `build/p5a/`.
3. T1 on the unchanged tree (`t1.sh a`, logs `t1a-*.log`): Debug **20/20** (55.8 s),
   Release **20/20** (20.9 s), 0 warnings.

   ```
   cmake --preset windows-x64-tests
   cmake --build --preset windows-x64-tests-debug;   ctest --preset windows-x64-tests-debug
   cmake --build --preset windows-x64-tests-release; ctest --preset windows-x64-tests-release
   ```

4. T2 on the unchanged tree (`d-all.sh a`, logs `build-a.log`, `t2-a.log`,
   `t2-a-results.xml`): build of all variants, lint 0 errors 95 warnings; **77 tests,
   1 failure, 0 errors, 1 skipped** (`LockBoundKeyTest`), 818 s. The failure:
   `VideoViewerTest.galleryViewerDeleteAndSweep`, "Cannot run onActivity since Activity
   has been destroyed already" from `ActivityScenario.onActivity` 62 s into the test. The
   class rerun alone (`t2-class.sh a-vv VideoViewerTest`, `t2-a-vv-results.xml`) passed
   **2/2** (the same case in 104.7 s), and the suite passed 77/77 at the end of Stage 3F
   with this code, so the failure is recorded as a flake, not investigated. **Rule from
   the developer: if it fails again in a later run, investigate it instead of rerunning.**
   Class scan unchanged (debug 2637 media3 classes, benchmark and release 2577); merged
   manifests `CAMERA` and `RECORD_AUDIO` on every variant; APK sizes debug 20 534 304,
   benchmark 15 882 043, release 15 873 851 bytes.

   ```
   $env:JAVA_HOME = "D:\tools\jdk-21"; cd android
   gradlew.bat assembleDebug assembleDebugAndroidTest lintDebug assembleBenchmark assembleRelease
   gradlew.bat connectedDebugAndroidTest
   ```

5. Signing keys: both the debug and the benchmark variant are signed with the Android
   debug key (`signingConfigs.getByName("debug")` in `android/app/build.gradle.kts`),
   `C:\Users\Ruell\.android\debug.keystore`, alias `androiddebugkey`, valid 2026-07-14 to
   2056-07-06. SHA-1 `7E:0D:FA:99:5A:6C:49:34:D5:F5:38:61:43:19:91:DC:B0:DD:4E:13`. One
   Android OAuth client therefore covers both variants (Google Cloud refuses a second
   client with the same package name and fingerprint).
6. Library versions (Maven metadata read 2026-10-27):

   | Library | Newest stable | Note |
   |---|---|---|
   | `io.github.jan-tennert.supabase:auth-kt`, `postgrest-kt` | 3.8.0 (2026-08-27; 3.9.0-beta-1 on 2026-10-08) | compiled with Kotlin 2.4.0; depends on Ktor 3.5.1, kotlinx-serialization-json 1.11.0, coroutines 1.11.0, kotlinx-datetime 0.8.0, kermit 2.1.0, okio 3.17.0, cryptography-kotlin 0.6.0, multiplatform-settings 1.3.0, androidx.startup 1.2.0, androidx.browser 1.10.0, lifecycle-process 2.10.0; postgrest-kt adds kotlin-reflect 2.4.0. 3.5.0 and 3.6.0 are compiled with Kotlin 2.3.x; nothing current is readable by the Kotlin 2.1.10 compiler of the project (metadata one minor version ahead at most). |
   | `io.ktor:ktor-client-android`, `ktor-client-okhttp` | 3.6.0 (2026-09-16) | the engine is pinned to 3.5.1 to match supabase-kt |
   | `androidx.credentials:credentials`, `credentials-play-services-auth` | 1.6.0 (1.7.0-alpha03 on 2026-07-29) | compiled against Kotlin 2.1.20 |
   | `com.google.android.libraries.identity.googleid:googleid` | 1.2.1 (2026-09-16) | depends on credentials 1.6.0 |
   | Kotlin Gradle plugin | 2.4.21 | KGP 2.4.20 to 2.4.21 supports Gradle 7.6.3 to 9.7.0 and AGP 8.5.2 to 9.3.1, so Gradle 8.11.1 and AGP 8.9.3 stay |

   The `auth-kt-android` AAR registers `SupabaseInitializer` through the
   `androidx.startup.InitializationProvider`, which the main manifest removes (D-013);
   the initializer only serves the browser-based OAuth flow and the process lifecycle
   hooks, neither of which the ID token flow needs. The trial therefore configures `Auth`
   with `enableLifecycleCallbacks = false`, no storage auto load, and a memory session
   manager (the library default, `SettingsSessionManager`, also needs the startup
   provider).
7. Emulator image: `Pixel_8_API_35` is `google_apis_playstore` x86_64 (Google Play
   image), Play services 26.37.37, `com.android.credentialmanager` present. No Google
   account was on it (an earlier count in chat read an authenticator type as an account
   and was corrected). The Xiaomi: Play services 26.41.31, one Google account.
8. Developer setup steps 1 to 3 done by the developer (Supabase project in Singapore,
   Google Cloud project with the consent screen in testing and both Gmail accounts as
   test users, a Web client with the Supabase callback URL and an Android client for
   `com.privatevault.app` with the SHA-1 above, the Google provider enabled with the Web
   client ID and secret, "skip nonce check" off). The emulator was restarted with a
   window (`emu-start-window.sh`, 40 s) after the T2 baseline, and the developer added
   the second Google account in its Settings (`dumpsys account`: 1 account).
9. Trial build (uncommitted, to be reduced or removed after the checkpoint):
   `android/settings.gradle.kts` Kotlin plugin 2.1.10 to 2.4.21 plus the serialization
   plugin; `android/app/build.gradle.kts` reads `secrets.properties` into `BuildConfig`
   (`SUPABASE_URL`, `SUPABASE_ANON_KEY`, `GOOGLE_WEB_CLIENT_ID`), `kotlinOptions` replaced
   by `kotlin { compilerOptions }` (an error since Kotlin 2.2), the trial dependencies as
   `debugImplementation`; the debug manifest declares `INTERNET`; `AccountProbes`
   (main set seam), `SignInTrial` (debug), `MainActivity` routes `signin_trial`.
   `android/secrets.properties.example` committed, `android/secrets.properties` ignored
   (`.gitignore`).
10. Trial build measured (`build-trial2.log`, `deps-trial-debug.txt`,
    `trial-manifest-debug.txt`): BUILD SUCCESSFUL in 44 s after one fix (the client
    `close()` is a suspend function); the existing code compiles under Kotlin 2.4.21
    without a change beyond the `compilerOptions` block; one Gradle warning (KGP 2.4.21
    calls Gradle 8.11.1 deprecated: "the minimum supported Gradle version will become
    8.14.4 in Kotlin 2.5.0"). Debug APK **35 420 022 bytes against 20 534 304**
    (+14.9 MB, R8 off), **23 046 classes defined against 12 342**: kotlin-reflect 2360
    (pulled by `postgrest-kt`), Play services 2054, supabase-kt 810, Ktor about 1700,
    cryptography-kotlin 641, kotlinx-datetime about 370, credentials about 530,
    multiplatform-settings 191, okio 124, androidx.browser 84. Resolved debug graph 178
    artifacts against 69; raised on the way: `androidx.core` 1.13.0 to 1.15.0,
    `appcompat` 1.1.0 to 1.2.0, `fragment` 1.1.0 to 1.5.7, `lifecycle` 2.6.2 to 2.10.0,
    `startup-runtime` 1.1.1 to 1.2.0, coroutines 1.9.0 to 1.11.0, `kotlin-stdlib` 2.1.20
    to 2.4.21. Merged debug manifest: permissions `INTERNET` (declared by the trial),
    `USE_BIOMETRIC` and `USE_FINGERPRINT` (from `androidx.biometric` 1.1.0 through
    `credentials`), components added by `credentials-play-services-auth` and
    `play-services-auth` 21.1.1: `CredentialProviderMetadataHolder` service, two hidden
    activities, `SignInHubActivity`, `GoogleApiActivity` (all not exported), and
    **`RevocationBoundService`, exported, guarded by a Play services signature
    permission**. The two biometric permissions and the exported service must be removed
    by merge rules if the dependency stays (brief 3.2 P5-13, D-019). The trial build
    installed on the emulator over a fresh vault (`emu-5a.sh install`): vault created, no
    crash.
