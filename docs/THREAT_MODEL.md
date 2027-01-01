# Threat model: encrypted storage and capture prototype

Written 2026-10-12 for the Phase 1 Milestone B checkpoint; extended 2026-10-13 for Phase 2
(Section 6). It covers what Phases 1 and 2 build: an encrypted object store on Windows
(password protected) and Android (Keystore protected), and in-app photo capture into that
store on Android. Sharing, viewing, and networking are later phases and will need their own
threat models.

This document describes the prototype's intended properties. It does not claim that the
prototype has been audited or that it is suitable for real private media.

## 1. Assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| Object plaintext (future photos and videos; synthetic data in Phase 1) | Only in process memory during encrypt or decrypt; CLI decrypt writes it to a user chosen output file | Transient, except the user's own decrypt output |
| Per-object data encryption key (DEK) | Object header, wrapped by the vault master key; in memory while that object is processed | One per object, lives as long as the object |
| Vault master key (VMK) | `vault.key` envelope, wrapped by the platform key; in memory while the vault is open | One per vault |
| Key encryption key (KEK) | Desktop: derived from the password in memory, never stored. Android: inside Android Keystore, never exported | Desktop: per session. Android: until uninstall, clear data, or factory reset |
| Password (desktop only) | Typed into a no-echo prompt or piped through stdin in scripts; held in memory until the KDF finishes | Seconds |
| Metadata | Object count, ciphertext sizes, file timestamps, random object IDs, envelope KDF parameters | Visible on disk |
| Temporary files | `.pvo.partial` while writing an object; a temporary output file while decrypting | Until rename or failure cleanup |

## 2. Attackers and threats in scope

| # | Threat | Attacker capability | Intended defence in Phase 1 |
|---|---|---|---|
| T1 | Copies vault files from disk without the credential | Reads the vault directory (lost laptop, backup copy, another user on the machine) | Every object is encrypted with its own DEK; the DEK is wrapped by the VMK; the VMK is wrapped by a KEK the attacker does not have. No plaintext is stored. |
| T2 | Another Android app reads the vault | Ordinary app without root | Vault lives in internal app-private storage (`filesDir`), which the platform sandbox restricts to the owning app. The Keystore key is bound to the app's UID. Backup and device transfer are disabled so copies do not leave through those paths. |
| T3 | Modifies ciphertext, headers, or envelopes | Write access to the files, or a storage fault | Every chunk carries a Poly1305 tag; the header is bound as additional data to the DEK wrap and to the first chunk; the envelope header is bound as additional data to the VMK wrap. Any change makes decryption fail and the core reports a distinct error. |
| T4 | Truncates a file, appends data, interrupts a write | Same as T3, or a crash mid-write | A missing `FINAL` chunk is a truncation error; bytes after `FINAL` are a trailing-data error; writers use `.partial` plus atomic rename so an interrupted write never leaves a half object under the final name; stale `.partial` files are removed on open. |
| T5 | Guesses the desktop password | Has `vault.key`, can run an offline guess loop | Argon2id with libsodium `MODERATE` parameters raises the per-guess cost. Strong passwords remain the user's responsibility. |
| T6 | Edits the envelope to force a huge or weak KDF | Can write `vault.key` | Stored `opslimit` and `memlimit` are checked against fixed bounds before the KDF runs; out of range values are rejected without allocating. |
| T7 | Learns secrets from logs, errors, crash files, shell history, or the repository | Reads logs or the repo | Error messages carry codes and file names only. Passwords are never command line arguments. Logcat output never contains keys or sample data. Test keys are synthetic and labelled. |
| T8 | Makes the app use unbounded memory with a large or malformed file | Supplies a large object or a header with a huge `chunk_size` | `chunk_size` is validated against a fixed range before any allocation. Encrypt and decrypt hold one chunk at a time. A test compares peak working set between 1 MB and 256 MB inputs. |
| T9 | Causes data loss through restart or reboot | Normal device behaviour | Objects and envelope persist in app storage; a Keystore key survives process death and reboot (Phase 1 does not bind the key to user authentication). T3 tier tests cover force-stop and reboot when a device is available. |

## 3. Threats out of scope and residual risks

- **Rooted or compromised devices.** A debugger, a malicious OS, or a rooted device can read
  process memory, including keys and plaintext, while the vault is open.
- **Malware on the desktop.** A keylogger captures the password before it reaches the prompt.
- **Screen capture and cameras.** Phase 1 has no viewer. Later phases cannot stop an
  authorized viewer from photographing the screen.
- **Memory hygiene limits.** The core zeroes key buffers with `sodium_memzero` and keeps
  long-lived keys in `sodium_malloc` memory. This does not cover copies made by the Kotlin side
  (`ByteArray` objects are managed by the garbage collector and may be copied or kept alive),
  swap and hibernation files on Windows, core dumps, or a compromised process.
- **Metadata.** The ciphertext size reveals the plaintext size to within one chunk. The object
  count and timestamps are visible to anyone who can read the directory. File names are random
  and carry no meaning. Hiding sizes and counts (padding, decoy objects) is not a Phase 1 goal.
- **Deletion.** Removing a `.partial` or temporary file deletes a directory entry. On flash
  storage the old blocks may remain until the controller reuses them. The prototype does not
  promise forensic erasure. Per-object DEKs make cryptographic erasure possible later: destroy
  the wrapped DEK and the ciphertext becomes unreadable.
- **Key loss.** Uninstalling the Android app, clearing its data, or a factory reset destroys the
  Keystore key and with it every object in that vault. Forgetting the desktop password has the
  same effect. There is no recovery path in Phase 1. Migration between devices is a future
  design task.
- **Coercion, shared passwords, physical access to an unlocked device.** Not addressed.
- **Android without a secure lock screen.** Keystore refuses `setUnlockedDeviceRequired(true)`
  when no PIN, pattern, or password is set, so the app then creates the key without that flag
  ("not lock-bound" mode, `docs/PHASE1_DESIGN.md` Section 5, D-010). Such a key is usable
  whenever the device is on: the vault still protects against copying the files and against
  other apps, but not against someone holding the phone. An in-app lock is a later-phase item.
  A key keeps the mode it was created with if the user later adds or removes a screen lock;
  existing keys are not migrated in Phase 1, and whether removing a lock invalidates a
  lock-bound key on real devices is unverified.
- **Side channels.** Timing or power analysis of libsodium primitives is outside the prototype's
  scope; libsodium's own design choices apply.
- **Audit.** Nothing here has been independently reviewed.

## 4. Trust boundaries

```
+---------------------------------------------------------------+
| Platform layer (trusted to supply the VMK)                    |
|   Desktop: password prompt -> Argon2id -> KEK -> unwrap VMK   |
|   Android: Keystore AES-GCM key -> unwrap VMK                 |
+------------------------------+--------------------------------+
                               | VMK bytes only (C ABI)
+------------------------------v--------------------------------+
| Portable core (vault_core)                                    |
|   object format, DEK wrap/unwrap under VMK, secretstream,     |
|   header validation, chunk rules, atomic finalize, errors     |
+------------------------------+--------------------------------+
                               | stream source/sink interface
+------------------------------v--------------------------------+
| Storage (untrusted bytes): vault.key, objects/*.pvo           |
+---------------------------------------------------------------+
```

- The core treats every byte read from storage as untrusted until a tag verifies it.
- The core never sees a password or a Keystore handle. If a platform layer leaks its KEK,
  the object format is unaffected, but every object in that vault is exposed, because the KEK
  unwraps the VMK and the VMK unwraps every DEK.
- The desktop and Android envelopes are different formats. An object file is identical on both
  platforms; only the envelope differs.

## 5. Engineering practices that follow from this model

- `sodium_init()` once per process through `pv_init()`. The library never aborts: a failed
  `sodium_init()` returns `PV_ERR_INIT`, and every other function returns `PV_ERR_INIT` until
  initialization succeeds.
- Fail closed on any authentication or format error. Output produced before a `FINAL` tag is
  provisional; file decryption writes to a temporary file and renames only after `FINAL`.
- Validate lengths and integer arithmetic before allocating or reading.
- Zero key buffers after use. Keep the VMK in `sodium_malloc` memory while a vault is open.
- No secrets in error messages, logs, test output, or the repository.
- Passwords only through the no-echo prompt or `--password-stdin`.
- Test-only key injection is compiled only with `PV_TEST_HOOKS=ON` on the desktop and only in
  the `androidTest` source set on Android.

## 6. Phase 2 additions: capture

What Phase 2 claims, and only this: **app code writes no plaintext media to storage, and
nothing in app-visible locations contains it** (checked by the `leak_scan` action and test:
app data directories, external app directories, MediaStore rows owned by the app, logcat).
Everything below the app is outside that claim.

### 6.1 New assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| Captured JPEG bytes | The `ImageReader` buffer behind the CameraX `ImageProxy` (native memory the camera stack owns); read in place by the core through the memory source | Until `ImageProxy.close()`; not zeroed by the app |
| The same frame before encoding | Camera HAL buffers, image signal processor, gralloc buffers, the preview `Surface`, and any internal CameraX copy (its software JPEG and effects paths use Java byte arrays; on the emulator the in-memory path delivered a direct buffer straight from the HAL stream) | Camera stack lifetime; not under app control |
| Item header (type, rotation, size, capture time) | Inside the encrypted plaintext of the object | As long as the object |
| Video segments and index (prototype only) | `FragmentedMp4Muxer` Java buffers, a Java `ByteArrayOutputStream` per segment, one native guarded copy for encryption; debug verification reads segments back into Java arrays | Until the segment is encrypted; the Java copies are subject to garbage collection timing |

### 6.2 New threats and the Phase 2 position

| # | Threat | Position |
|---|---|---|
| T10 | Screenshot, screen recording, or the recents thumbnail shows the viewfinder | `FLAG_SECURE` on the capture activity. Verified on the emulator: `screencap` of the capture screen and of the recents card are black. Not verified on the phone (not connected). |
| T11 | A capture leaves plaintext in app storage (temporary files, caches, crash files) | No file output path exists in the capture code (`OutputFileOptions`, `OnImageSavedCallback`, `MediaStore` output, `FileOutputStream` are absent from `src/main` except the read-only MediaStore query of the scan). `leak_scan` after captures and after both video probes found 0 markers and no new files besides `objects/*.pvo` on the emulator. |
| T12 | A capture leaves plaintext in the shared media collections | No MediaStore output is used; `leak_scan` queries images, video, and files for rows owned by the app: 0. |
| T13 | Image bytes copied into the Kotlin heap by app code | On the emulator every capture arrived in a direct buffer and was read in place (`buffer=DIRECT` in every log line). The heap-array fallback (one native copy into guarded memory from a CameraX-made array) and the last-resort Kotlin copy exist in `Vault.encryptItem` and are reported in the log line when taken; the Kotlin copy path never ran on the emulator. |
| T14 | Interrupted capture leaves a half object | The core's `.partial` plus rename rule from Phase 1. Verified: a kill during a slowed encrypt left one `.partial` which the next open removed; verify of all other objects passed. |
| T15 | Metadata: sizes and times | Object sizes still equal plaintext size plus 48 bytes of item header plus chunk overhead, so photos (hundreds of KB to several MB), video segments (about 1 MB each, several per clip), and the small index object are distinguishable by size; object mtimes equal capture times to within the encrypt time; a clip's length is the count of segments. Unchanged position: documented, not hidden. The item header itself (orientation, dimensions, capture time) is encrypted. |
| T16 | Camera permission misuse | Only `CAMERA` is requested, at runtime, from the capture screen. `ACCESS_NETWORK_STATE` declared by a media3 library is removed from the merged manifest (D-013). No location permission, so no GPS reaches any EXIF data. |

### 6.3 Outside app control, not verifiable without root

Camera HAL and vendor buffers (`/data/vendor` dumps, ISP memory), MIUI system services on
the phone, kernel and GPU buffers, swap and zram contents, the `ImageReader` buffer after
`close()`, and any copy CameraX makes internally. The prototype does not claim erasure of
any of these. The Kotlin `ByteArray` copy of the VMK from Phase 1 is unchanged.

## 7. Phase 3A additions: PIN lock (proposed 2026-10-14, to be confirmed at Milestone E)

What Stage 3A claims, and only this: **a provider 3 vault opens only with the correct PIN
on the device that holds its Keystore key, and the app shows no vault content while
locked.** The construction (Argon2id, then HMAC-SHA256 under a non-exportable Keystore
key, then XChaCha20-Poly1305 unwrap of the VMK) composes standard primitives and has not
been reviewed. Design: `docs/PHASE3A_DESIGN.md`.

### 7.1 New assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| PIN digits | A `ByteArray` filled by the in-app keypad, zeroed after the stretch call | Seconds |
| `k_pin` (stretched PIN) | Core output copied into a Kotlin `ByteArray` for the Keystore call, zeroed after | Milliseconds |
| KEK | Keystore `Mac` output in a Kotlin `ByteArray`, copied into the core for the unwrap, zeroed after | Milliseconds |
| Keystore HMAC key | Android Keystore, alias named in the envelope | Until rewrap, erase, Clear Data, uninstall, or factory reset |
| Attempt counter and clocks | App-private preferences | Until a successful unlock or erase |

### 7.2 Threats and the Stage 3A position

| # | Threat | Position |
|---|---|---|
| T17 | Someone holding the phone opens the vault | The PIN. On a device without a secure lock screen (the Xiaomi), the Keystore key is usable whenever the device is on, so the PIN and its guessing cost are the whole defence. |
| T18 | Copies `vault.key` and guesses offline | Each guess needs the Keystore key, which does not leave the device. Off the device the copy is useless. |
| T19 | Guesses on the device | Each guess costs one Argon2id run (target 0.5 to 1.0 s in the optimised build) plus one Keystore call. Six digits are 6 to 12 days of single-threaded work at that cost; each extra digit multiplies it by ten. The app adds delays after five wrong attempts (30 s doubling, cap 1 h), persistent across restarts and clock changes. No hardware attempt counter exists for app Keystore keys; an attacker with root can reset the delays and is limited by the KDF cost alone. |
| T20 | Old envelope copy after a PIN change | The Keystore key is replaced at every rewrap and the old alias deleted after the commit (D-017), so an old copy has no key to run with. Key deletion is as strong as the Keystore implementation. |
| T21 | App left open, screen off, backgrounded, or killed | Lock on background, screen off, 5 minutes idle, manual lock; the process never starts unlocked. While locking, queued captures are dropped and an in-flight encrypt is cancelled, which makes the core delete its `.partial`. |
| T22 | Screenshot or recents thumbnail of the lock screen or a dialog | `FLAG_SECURE` on every activity; confirmations are in-activity views, not dialogs. |
| T23 | Interrupted migration, PIN change, or erase | Rewrap commits by a rename over `vault.key`; the old key is deleted only after it. Erase sets a pending flag first and the next start finishes it. |
| T24 | Secrets in logs | No PIN, `k_pin`, `kek`, or PIN length is logged; T2 scans logcat for them. Test PINs are throwaway. |

### 7.3 Residual risks

- Kotlin copies: the PIN digits, `k_pin`, and `kek` exist as managed `ByteArray` objects
  for a short time; the garbage collector may copy them before they are zeroed. The VMK
  itself no longer crosses JNI for a provider 3 vault (setup and rewrap happen inside the
  core); the provider 2 migration is the one remaining crossing.
- Delays are app-enforced state in a preferences file; root or Clear Data removes them
  (Clear Data also removes the Keystore keys and so the vault).
- Argon2id memory: the unlock allocates `memlimit` bytes once; on a low-memory device the
  allocation may fail and the unlock reports it instead of weakening the parameters.
- Erased files are directory-entry removals; flash blocks may persist until reuse.
- Nothing here has been independently reviewed.

## 8. Phase 3B additions: photo viewer and delete (approved 2026-10-14 at the Milestone B checkpoint, to be confirmed at Milestone E)

What Stage 3B claims, and only this: **a photo is decrypted for display only into memory
the app controls, that memory is wiped when the decode is done, the decoded bitmap is erased
when the viewer stops or the vault locks, and nothing about a photo is written to storage.**
What the platform does with the pixels after the app hands them to a view is outside that
claim. Design: `docs/PHASE3B_DESIGN.md`.

### 8.1 New assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| Decrypted object plaintext (item header plus JPEG) | One `sodium_malloc` block per load (guard pages, canary, wiped on free; not locked, see 8.3) | From decrypt to the end of the decode, tens of milliseconds |
| Decoded pixels | A mutable software `Bitmap` in the viewer, and up to 32 thumbnails of 256 px in a cache | Until the activity stops, the vault locks, or the cache evicts; erased with `eraseColor(0)` before `recycle()` |
| Decoder, render, and compositor copies | `ImageDecoder` scratch rows, the view render node and its GPU texture, SurfaceFlinger buffers | Platform lifetime; not under app control |
| Object list metadata | Object IDs, file lengths, modification times read from the directory for the gallery | Shown while the gallery is open; already visible on disk (Phase 1 position) |

### 8.2 Threats and the Stage 3B position

| # | Threat | Position |
|---|---|---|
| T25 | Screenshot, screen recording, or recents card of the gallery or viewer | `FLAG_SECURE` on both activities; the recents card is checked on the Xiaomi in T3. No `Dialog`, popup, or toast carries content (P3-14). |
| T26 | Plaintext left in memory after viewing | The guarded block is wiped right after the decode on every path (success, failure, cancel); the bitmap is erased and recycled on stop, lock, eviction, and replacement; a load whose result arrives after a stop is erased at once. Decoder scratch, render node, GPU texture, and compositor buffers are not erased by the app. |
| T27 | Plaintext in zram | Decrypted buffers are guarded and wiped; whether they are locked depends on the device. Measured in the app process (`alloc_probe`): on the Xiaomi 2201116SG the limit is 64 MiB and `mlock` succeeds up to 64 MiB, so the viewer buffer (at most 32 MiB) is locked and cannot reach zram; on the emulator the limit is 64 KiB, the lock is refused, `sodium_malloc` ignores the refusal, and the pages can reach zram (compressed swap in RAM) while the buffer exists. The limit is a per-device property the app cannot raise. Bitmaps are ordinary heap memory and can reach zram on any device. |
| T28 | A damaged, truncated, or wrong-key object shows a partial image | The buffer is filled by the Phase 1 decrypt and used only after the FINAL chunk verified; on any failure the core wipes the whole buffer before returning. A damaged object is a labelled tile. |
| T29 | An oversized object exhausts memory | Objects above 32 MiB of plaintext are never decrypted for display; the size comes from the header and file length without decrypting. |
| T30 | Lock while a photo is being decrypted or decoded | The decrypt stops at the next chunk with `PV_ERR_CANCELLED` and the buffer is wiped; a decode in flight ends within its bound and its bitmap is erased; the activities finished on `LOCKED_UI`. |
| T31 | Delete does not remove the content | Delete removes the directory entry of the object (and a stale partial). The ciphertext blocks may persist on flash until reuse; the DEK that would decrypt them is inside that same ciphertext, wrapped by the VMK. No erasure beyond the directory entry is claimed; cryptographic erasure is a Phase 6 item. |
| T32 | Thumbnails or decoded images reach storage | No thumbnail store, no cache files, no `MediaStore` output; `leak_scan` after a viewer session that opens every photo and scrolls the gallery is a T2 and T3 step. |

### 8.3 Residual risks

- Decoder and GPU copies (8.1, T26) and, on devices with a small memory lock limit, the
  unlocked guarded block (T27) are outside the app; the app does not claim erasure of them.
- EXIF inside the JPEG payload: the Xiaomi writes make, model, and an embedded thumbnail
  into the capture; the emulator writes make, model, and the orientation tag. All of it is
  inside the encrypted object and is shown nowhere by the viewer, but it travels with the
  payload if a photo is ever shared (Phase 5 item in `docs/ROADMAP.md`). Which tags are
  present is recorded in `docs/PHASE3B_TEST_REPORT.md`.
- The heap finding of the capture burst (brief 4.7): on the emulator (Stage 3B, Milestone
  D) the Java heap peak rises by about 1 MB per 571 KB capture until a collection and
  drops back after it, the same shape as on the Xiaomi in Phase 2; the allocating class and
  whether the array holds image data are not yet measured (the Studio profiler step of the
  phone run, design Section 10). Until then the position is: CameraX may hold one
  JPEG-sized copy of each capture in the Java heap until the next collection.
- An authorized viewer can photograph the screen (Phase 1 position); nothing in 3B changes
  that. The Phase 4 experiment is the first attempt to make such copies less useful and
  promises nothing.
- Nothing here has been independently reviewed.

## 9. Phase 3C additions: video groundwork (approved 2026-10-19 at the Milestone B checkpoint, to be confirmed at Milestone E)

What Stage 3C claims, and only this: **a video clip stays encrypted on disk as segment
objects plus one index object, is decrypted for playback one or two segments at a time
into memory the app controls and wipes, and nothing of it is written to storage.** The
playback probe exists in the debug variant only. Design: `docs/PHASE3C_DESIGN.md`.

### 9.1 New assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| Decrypted segment (fragmented MP4, 0.5 to 2 MB) | One guarded block per segment, at most two at once | Until the player moves past the segment, stops, or locks; wiped on free |
| Sample copies inside the player | media3 allocator arrays and extractor scratch in the Java heap; `MediaCodec` input buffers | Until the player is released and the collector runs; outside app control |
| Decoded frames | Codec output and surface buffers, GPU, compositor | Per frame; outside app control; `FLAG_SECURE` and a secure surface keep them out of captures and recents |
| Index content | Segment list, durations, key-frame grid, codec and size, creation time | Inside one encrypted object; decrypted into a Kotlin structure while a clip is open |

### 9.2 Threats and the Stage 3C position

| # | Threat | Position |
|---|---|---|
| T33 | Screenshot, recording, or recents card of playback | `FLAG_SECURE` on the probe window and `SurfaceView.setSecure(true)`; checked on both devices. |
| T34 | Plaintext left in memory after playback | Guarded buffers wiped on close, transition, stop, and lock (counter checked in T2). media3 and codec copies are not wiped by the app; releasing the player drops the references. |
| T35 | Lock while a segment is decrypting or playing | Decrypt cancelled through the 3B flag and the buffer wiped; player released; activity finished. |
| T36 | Clip structure visible on disk | Segment objects of one clip share sizes and adjacent modification times, and the index is a small object beside them (Phase 2 position: documented, not hidden). The structure itself (durations, key grid) is inside the encrypted index. |
| T37 | A damaged or foreign index | Every field is validated in the core before any segment is touched; a segment that fails to decrypt stops playback with the code name. |

### 9.3 Residual risks

- Java-heap copies of segment data inside media3 and native copies inside the codec are
  outside the app on every device (9.1).
- The probe writes recordings as test objects into the vault; they are deleted only with
  the developer's agreement.
- Nothing here has been independently reviewed; media3 is an external library processing
  plaintext in the debug build.

## 10. Phase 3D additions: video playback in the viewer (approved 2026-10-20 at the Milestone B checkpoint, confirmed at Milestone E on both devices)

What Stage 3D claims, and only this: **a clip plays from its encrypted segments through a
player library over memory the app controls and wipes one segment at a time, its thumbnail
is decoded from the first segment into a bitmap the app erases, nothing of a clip is written
to storage, and a lock releases the player, the codec, and every app-owned buffer.** What
the player library and the codec hold between extraction and display is listed, not
claimed. Design: `docs/PHASE3D_DESIGN.md`.

### 10.1 New assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| Extracted samples of the read-ahead | ExoPlayer sample queue (Java heap), in every variant now | Until played or the player is released; collected, not wiped |
| First-segment sample for the thumbnail | Codec input buffer (platform) | Until the codec consumes it |
| Thumbnail frame | Codec YUV output (platform) and a 256 px software bitmap (app) | The output until released inside the conversion; the bitmap until the gallery stops, the vault locks, or the cache evicts; erased |
| Header-peek chunk | One 64 KiB buffer in the core per classification | One call; wiped |
| Orphan segments | Objects on disk after an interrupted delete | Until the next unlock's sweep |

### 10.2 Threats and the Stage 3D position

| # | Threat | Position |
|---|---|---|
| T38 | A media library processes plaintext in release | media3 1.11.1 `exoplayer` and what it brings, pinned, no `media3-ui`; its manifest permission removed; its sample queue is the one plaintext copy the app does not wipe (10.1); nothing independently reviewed. |
| T39 | Playback keeps the vault unlocked | A playing clip counts as activity for the idle lock; paused or ended does not; the screen-off and background locks are unchanged. A phone left playing stays unlocked until the clip ends plus the idle timeout. |
| T40 | Thumbnail or player output from unverified data | Every segment and the index are decrypted whole and used only after their final chunk verified; the header peek is classification only and never shows content; a segment that fails to authenticate stops playback with no frame from it. |
| T41 | Lock during the thumbnail decode | The segment decrypt is cancelled through the 3B flag; a codec decode in flight ends within its bound and the bitmap is erased because the gallery is stopped. |
| T42 | An interrupted delete leaves content | Orphan segments stay on disk, hidden in the gallery, until the sweep after the next unlock removes them; the ciphertext blocks persist on flash as in T31. |
| T43 | The index rotation is applied in software | The codec renders the rotation on the secure surface; no app-side frame copy is made for it. |

### 10.3 Residual risks

- The sample queue, codec buffers, surface buffers, and compositor (10.1, T38) are outside
  the app on every device; `FLAG_SECURE` and the secure surface keep frames out of captures
  and recents on both devices tested.
- The read-ahead of a short clip is the whole clip in the Java heap; on a 30 s clip the
  emulator held about 20 s of samples (Milestone D measurement, `docs/PHASE3D_DESIGN.md`
  Section 4.3), more than the load control's 4 s; the bound is measured, not set by the
  app, and a guarded segment buffer can stay live while the loader pauses.
- A damaged index keeps its segments on disk until the user deletes the damaged tile.

## 11. Phase 3E additions: video capture (approved 2026-10-21 at the Milestone B checkpoint, confirmed at Milestone E on both devices)

What Stage 3E claims, and only this: **a clip is recorded from the camera into encrypted
segment objects without any sample or segment passing through the Java heap, the
segment plaintext lives in guarded native memory the app wipes after encryption, the
viewfinder is a secure window, and every way a recording ends leaves the segments
encrypted so far indexed.** What the camera, the GL driver, and the encoder hold is
listed, not claimed. Design: `docs/PHASE3E_DESIGN.md`.

### 11.1 New assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| Camera frames for two outputs | the `SurfaceTexture` image, the viewfinder and encoder surface buffers (platform, vendor, GPU) | per frame |
| Encoded samples before encryption | one guarded segment buffer in the core (open), up to two more finished and waiting | from the first sample of a segment to the end of its encrypt, about 3 s of video each, 3.6 MB at the chosen settings; wiped |
| Encoder input and output buffers | platform codec | per frame |
| Index bytes | a Java array | the encode and encrypt; wiped |
| Orphan segments after a process kill | objects on disk without an index | until the sweep of the next unlock |

### 11.2 Threats and the Stage 3E position

| # | Threat | Position |
|---|---|---|
| T44 | Plaintext media in the Java heap during a recording | none by construction: the encoder output buffer is copied once into the guarded segment buffer by the core; the index is the only Java array and is wiped |
| T45 | The viewfinder reveals the scene to captures or the recents card | `FLAG_SECURE` on the capture screen as today; the viewfinder output is the `PreviewView` surface inside that window |
| T46 | A lock during a recording leaves unencrypted samples | the recorder stops within 4 s with the open segment encrypted, or the open buffer wiped past the bound; the index covers what was encrypted |
| T47 | A process kill mid-recording | segment objects without an index stay on disk encrypted, hidden in the gallery, removed by the sweep after the next unlock; no plaintext is left |
| T48 | A GL copy of every frame in app code | the splitter reads nothing back; frames go from the camera texture to the two surfaces inside the GPU; the app holds no pixel |
| T49 | Container metadata in plaintext | rotation and fragment times are inside the encrypted object, as the index is; nothing new on disk |

### 11.3 Residual risks

- Camera, GL, and encoder buffers are outside the app on every device; three outputs
  (viewfinder, encoder, codec) hold a frame at once instead of one.
- A busy scene can push a 3 s segment toward the 8 MiB cap; a cap hit stops the
  recording with the segments so far.
- The encrypt queue bound of two finished segments means a slow encrypt stops a
  recording; measured headroom on the phone is 280 to 356 ms per 3.4 MB segment in the
  debug build.

## 12. Phase 3F additions: audio (approved 2026-10-21 at the Milestone B checkpoint)

What Stage 3F claims, and only this: **a recording captures the microphone only while
audio is on and the permission is granted, encoded audio reaches the segment through
guarded memory the app wipes, the Java heap holds no audio, and every interruption
leaves the audio recorded so far inside the encrypted segments.** What the audio HAL,
the codec, and the player hold is listed, not claimed. Design: `docs/PHASE3F_DESIGN.md`.

### 12.1 New assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| PCM from the microphone | the `AudioRecord` buffer of one second (audio HAL, audioserver) and one direct read buffer of the app (4 KiB) | per chunk; the read buffer is zeroed when the audio thread ends |
| AAC encoder input and output buffers | platform codec | per frame |
| Encoded audio waiting for the video | `pv_audio_queue` in guarded native memory | the video encoder lag (about 0.5 s on the phone), bounded at 2 MiB; wiped |
| The audio of the open fragment | the writer's guarded stage | one fragment; wiped |
| The audio track inside a segment | the guarded segment buffer, then the encrypted object | as 3E |
| Decoded audio during playback | the media3 sample queue, the decoder buffers, the `AudioTrack` | playback |

### 12.2 Threats and the Stage 3F position

| # | Threat | Position |
|---|---|---|
| T50 | The microphone records when the user does not expect it | audio is captured only during a recording with audio on; the mute toggle opens no `AudioRecord`; the system indicator shows the capture; a denied permission is respected without repeated prompts |
| T51 | Plaintext audio in the Java heap | none by construction: PCM goes from one direct buffer to the codec, encoded frames from the codec buffer to the guarded queue |
| T52 | A lock during a recording leaves audio unencrypted | the drain finishes the last segment with its audio inside the 4 s bound; past it the queue and the open segment are wiped |
| T53 | Another app takes the microphone | the recording stops with the audio so far; nothing is recorded as silence without the user knowing (API 29 and later) |
| T54 | Audio metadata in plaintext | the codec config and the per-fragment audio times are inside the encrypted object, as the video's |
| T55 | Playback audio reaches other apps | the player hands decoded audio to the platform `AudioTrack`, as any media app; focus loss pauses |

### 12.3 Residual risks

- The audio HAL, the codec, and the `AudioTrack` are outside the app on every device.
- On API 28 a silenced microphone delivers zeros and the recording continues.
- The queue holds up to the video encoder lag of audio in guarded memory; a stalled
  encoder stops the recording at 2 MiB.

## 13. Phase 5A additions: accounts, handles, device identity keys (approved 2026-12-29 at the Milestone B checkpoint, confirmed at Milestone E on both devices 2026-12-30)

What Stage 5A claims, and only this: **the app can sign a user in with Google through
Supabase, give them a unique handle, hold one Ed25519 key pair per installation inside
the vault with its public half on the profile, and let one user find another by exact
handle. The server sees sign-in events, profile rows and lookups, never media, vault
metadata, or the vault keys.** Nothing here changes the vault format, the envelope
providers, the item header, or the capture and viewer paths. Design:
`docs/PHASE5A_DESIGN.md`, Section 11 of which lists the same threats.

### 13.1 New assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| Google ID token and the nonce | the Credential Manager result and one request body to `/auth/v1/token`; never logged | one sign-in |
| Supabase access token (JWT, about an hour) and refresh token | `AccountManager` in memory; `files/account/session.bin`, AES-GCM under the Keystore key `pv_account_session` | until sign-out, a refused refresh, or an erase |
| Identity secret key (64 bytes) | `identity.pvo` beside `vault.key`, a version 1 object under the VMK; when loaded, guarded native memory behind a JNI handle | the installation; the loaded copy is wiped at every lock |
| Identity public key (32 bytes) and its fingerprint | the profile row, the lookup results, the Account panel | the installation; replaced by a new install |
| Handle, display name, plan | the `profiles` row; cached in `ProfileRepository` while the process lives | the account |
| The email address | `auth.users` only; the app receives it inside the Google credential and does not keep it | the account |

### 13.2 Threats and the Stage 5A position

| # | Threat | Position |
|---|---|---|
| T60 | Session tokens copied from app storage | usable for account calls until revoked (sign-out calls logout; the dashboard revokes); they do not open the vault; the Keystore wrap stops a plain file copy from being enough, not a rooted device |
| T61 | A forged or replayed ID token | Google signs it; Supabase checks the signature, audience, expiry and the nonce (measured: a mismatched nonce is refused with "Nonces mismatch") |
| T62 | Another user writes my profile or reads my email | own-row policies and column grants (T2 `otherUsersRowCannotBeWritten`, `directSelectReturnsOnlyTheOwnRow`); the email has no path out of `auth` |
| T63 | Enumeration of users | no listing and no prefix search; a lookup needs the exact handle, one per call (T2 `lookupReturnsPublicFieldsOnly`, `anonGetsNothing`); the server's rate limits are the only brake |
| T64 | The server lies about a public key | 5A has no second channel; users compare fingerprints by eye (T3 did, both ways); a trust-on-first-use record is a 5C item |
| T65 | Tracking by the server | the server sees sign-in times, profile reads, lookups and IP addresses; no media, no vault metadata, no vault keys |
| T66 | A new install replaces a key | the profile shows the new key with a new `key_updated_at`; how peers are warned is 5C |
| T67 | Network code reaching the vault | the account layer has no vault reference; the vault, capture and viewer code has no network class (checked by grep at Milestone E: `HttpsURLConnection` appears in `SupabaseHttpAccountService.kt` only, Credential Manager in `AccountManager.kt` only) |
| T68 | Uncontrolled account creation | "Allow new users to sign up" is on, and the Before User Created hook refuses every provider but Google (T2 `emailSignUpIsRefusedByTheHook`); the publishable key alone creates no account |

### 13.3 Residual risks

- A rooted device, or a Keystore bug, exposes the session file; the tokens expire or
  are revoked, the vault stays closed.
- The access token lives about an hour after a sign-out on another path (Supabase's
  logout revokes the refresh token; the bearer is not revoked, measured in T2).
- Play services and the Credential Manager UI are outside the app; they see the Google
  account, as they do for every app that signs in with Google.
- Fingerprints are compared by eye; a user who skips the comparison trusts the server.
- Supabase's rate limits, logging and retention are the provider's, not the app's.

## 14. Phase 5B additions: signaling, relay, push wake-up (approved 2026-12-30 at the Milestone B checkpoint, measured at Milestone E on the Xiaomi and the emulator 2026-12-30 and 2026-12-31)

What Stage 5B claims, and only this: **two signed-in users can be connected by one
WebRTC data channel whose signaling is signed by their identity keys and authorized to
the pair; the signaling server, the relay and the push service carry opaque or signed
data and never the payload in clear; the test payload is random bytes.** No claim about
media (none moves in 5B), about the servers' own security, or about Google's. Design:
`docs/PHASE5B_DESIGN.md`, Section 15 of which lists the same threats.

### 14.1 New assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| FCM registration token | the `devices` row (the token column has no client grant; read by the `wake` function only through `wake_claim`); Firebase's own storage in the app | until sign-out, erase, or FCM reports it unregistered |
| TURN credentials (one hour, derived from a function secret) | memory of the session; never written | one session |
| Serving key and its certificate (debug build only) | `files/debug/serving_key.bin` AES-GCM under the Keystore alias `pv_debug_serving`; the certificate beside it in clear (public) | 24 hours or `serve_key_clear` |
| Session id, per-sender counters | memory | one session |
| The payload | random bytes in memory on both sides | one session |

### 14.2 Threats and the Stage 5B position

| # | Threat | Position |
|---|---|---|
| T70 | The signaling server alters an offer, answer or candidate | every message is signed over its fields and body; the SDP, and so the DTLS fingerprint, is inside the signed bytes; an altered message is dropped and ends the session (T2 `SignedMessageTest`) |
| T71 | The signaling server or another member reads the signaling | the server sees both user ids, times, the SDP (data channel only), candidate addresses and DTLS fingerprints; the payload never passes through it |
| T72 | A third user joins the pair's channel | `realtime.messages` policies admit only the two ids named in the topic, broadcast only (T2 `SignalingAuthTest`); a message from anyone else fails the `from` and signature checks |
| T73 | Replay of a captured message or session | `sid`, strictly increasing `n` and a 60 s `ts` window (T2); a replayed offer carries a DTLS fingerprint no running peer holds |
| T74 | The relay reads or alters the data | TURN carries DTLS-protected SCTP; the relay sees both peers' addresses, volumes and timing; keys never leave the peers; in R&D the relay is a Pion TURN server on the developer's PC, later the developer's coturn server |
| T75 | TURN credential abuse | any signed-in user can fetch one-hour credentials and relay arbitrary traffic through the developer's server; bounded by the TTL, the JWT requirement and the server's quotas; a per-share grant is 5C |
| T76 | Push service knowledge | Google sees that the owner's device received a message carrying the viewer's user id and a session id; not the handle, the outcome or the payload |
| T77 | Unsolicited wakes | `wake` needs a valid session and allows one per caller and target per 10 s (T2 `ServerFunctionTest`); a stranger with the target's id can still wake the device six times a minute; in 5C a share is required too |
| T78 | Forged `owner_locked` status | an unsigned status ends the viewer's wait early; the pair's other member or the signaling server can forge it; a denial of one attempt, never a wrong connection |
| T79 | Serving key exposure (debug build) | the file is useless without the Keystore key; on a rooted device the serving key signs signaling for up to 24 h; it cannot open the vault or read any object |
| T80 | The second exported component | `FirebaseInstanceIdReceiver` accepts intents only from holders of `com.google.android.c2dm.permission.SEND`; the app's handler validates `type`, `viewer`, `owner` and `sid`, drops a message for another account, and needs a session |
| T81 | Network code reaching the vault | the connection layer holds no `Vault` reference; it calls `IdentityKeys.sign` or the serving key and reads a random buffer (grep at Milestone E: `Vault` is not referenced from `Signaling.kt`, `PeerSession.kt`, `Sessions.kt`, `Serving.kt`, `DeviceRegistry.kt`) |
| T82 | The relay address as a target | the TURN URLs carry the relay host; anyone signed in learns it; the address appears in no log, document or report of this repository |
| T83 | An expired access token at the join | measured at Milestone E: the first wake after a 14 hour pause failed because the join reused the stale session; fixed so every join refreshes first; a refused refresh ends the session and signs the user out as in 5A |

### 14.3 Residual risks

- Candidate addresses and timing are visible to Supabase and, on relayed paths, to
  the relay server; the owner's phone is reachable by anyone who knows the user id,
  within the rate limit.
- FCM priority is Google's decision and is logged, not controlled; a downgrade means a
  late wake in Doze (not seen in the 156 wakes that reached the phone in Milestone E, all delivered at high priority).
- The libwebrtc build is a third party's packaging of a BSD project and is trusted as
  such.
- The wake `502` body carries FCM's error sentence in the R&D builds; it goes back to a
  status code before release (design Section 8.2).


## 15. Stage 5C1 additions: photo sharing with approval (approved 2026-12-31 at the Milestone B checkpoint; server checked by the Milestone C script 2026-12-31; phones at Milestone D 2027-01-01)

What 5C1 claims, and only this: **a photo leaves the owner's phone only as a watermarked
copy, made in memory after the owner approved one request on that phone, over the 5B
channel to the recipient the owner named; the recipient's phone holds it in memory for at
most 5 minutes; the server holds who shared with whom, who asked when, and what happened,
never the photo; a revoke stops future views and closes the open one.** No claim about
the recipient filming the screen, about the server's or Google's own security, or about
a modified recipient app's reports. Design: `docs/PHASE5C1_DESIGN.md`, Section 15 of
which lists the same threats.

### 15.1 New assets

| Asset | Where it lives | Lifetime |
|---|---|---|
| The scaled bitmap | memory on the owner's phone, from the approval screen to the encoding | until Allow encodes it, or a wipe on Deny, cancel, `missed`, a lock before Allow |
| The copy | memory on both phones | at most 10 minutes on the owner's, 5 on the recipient's; erased at close, stop, lock, leaving the app |
| Session key and certificate (`pv-cert-2`, names one request) | guarded memory on the owner's phone | at most 10 minutes from the approval screen |
| View code | the row; drawn into the copy | the life of the record |
| Share record `shares.pvo` (share to object links, contact keys, pending revokes, notice flag) | beside `vault.key`, under the VMK | until erase |
| Request record (`contacts`, `shares`, `view_requests`) | the server; readable through functions with fixed columns | until the project deletes rows |

### 15.2 Threats and the Stage 5C1 position

| # | Threat | Position |
|---|---|---|
| T90 | The server learns photo content or identity | it stores a random share id, user ids, handles, times, outcomes, codes, `sid` and signatures; no object id, name, thumbnail or pixel reaches it (grep in review: no vault read in the account or signaling layers; T2 `ShareAccessTest` lists the function columns) |
| T91 | The recipient keeps or passes on the photo | a second phone filming the screen is not preventable (brief Section 6); `FLAG_SECURE` and hidden overlays (`HIDE_OVERLAY_WINDOWS`) stop screenshots, screen recording and overlay capture on the device itself (T3); the watermark names the recipient and a code that identifies the viewing, and through it the date, in the owner's record |
| T92 | A stolen recipient session token asks for a view, or a captured request is shown again | the owner's app shows only requests whose `pv-req-1` signature (share, requester, `sid`, `ts`) verifies under the recipient's recorded identity key and was not seen before (D-077); the token alone cannot sign |
| T93 | A forged approval or a forged owner | the server accepts Allow from the owner's session only; the recipient connects only after a `ready` signed by a key certified by the owner's identity key for this request id; the signaling policy admits the two members of the request only |
| T94 | Replay of a session key or certificate | the certificate names one request id and expires after 10 minutes; `sid` and counters as in 5B (T2 `SignedMessageTest`) |
| T95 | A modified recipient app lies about `opened` and `closed` or keeps the photo open | not preventable; the opened and closed times come from reports; the owner's own `sent_at`, `opened` and `closed` reports bound what the recipient can claim ("sent, opening not confirmed", the owner's `closed_at` wins); the owner's 5 minute `stop` and the revoke `stop` are sent, not enforced (brief Section 6); a close reported after the 5 minute limit is recorded at `opened_at` plus 5 minutes, and an end the owner did not report is marked in the record (D-101, migration 0006) |
| T96 | A third user on the channel | the `view:` policies call `view_topic_allowed`, which admits the owner and the requester of a `pending`, `allowed` or `viewed` request and answers false for any other topic (T2 `SignalingAuthTest`, `ShareAccessTest`) |
| T97 | Unsolicited pushes to a phone | `wake` is gone; a push needs an active share, an accepted contact and the recipient's session, one per minute per share (T2); a blocked or unknown person reaches the phone through one contact request only, with one share and one push while it is pending, and at most 20 contact requests a day (brief acceptance 9) |
| T98 | A changed profile key | compared with the recorded key before sharing (the `find_profile` call), before showing a request and before asking; the user must confirm a change (P5C-21); the first contact trusts the server once (T64 stays) |
| T99 | Learning that one was blocked | the sharer sees `declined` and `not_available` in both cases (D-085) |
| T100 | The owner's phone after the approval screen opens | the scaled bitmap and the session key live in the process from the approval screen on, the copy after Allow, all for at most 10 minutes, also after a lock once Allow was tapped; before Allow a lock wipes them; a compromise of the device in that window exposes that one photo, not the vault |
| T101 | Request record as a tracking surface | the server operator sees who asks whom and when; the same as T65 with more rows; nothing is added about content |
| T102 | A revoke that the server never receives | the phone refuses first; the server rows stay `pending` until `missed`; the recipient sees the share until the server learns; retried at every unlock; erase and a sign-in without a record call `revoke_all_shares` so a lost record cannot leave a share active |
| T103 | Two requests at once on one share | `request_claim` locks the share row; the second waits and meets the one-minute rule (T2 cannot provoke the race; reasoned from the SQL) |
| T104 | Reading the tables around the functions | no grant of any kind for `anon` or `authenticated` on the three tables and row-level security on with no policy; every read is a function with a fixed column list (T2 `ShareAccessTest`, Milestone C script, 190 checks) |

### 15.3 Residual risks

- The limits of brief Section 6: a camera pointed at the screen, a modified recipient
  app, the recipient describing the photo.
- Supabase and Google see metadata and timing; polling every 5 s while waiting is
  visible to the server as such.
- The alphabet of the view code gives 887 million codes, fine for one owner's record,
  not a secret.
- `view_topic_allowed` tells a caller who holds a request id whether that id is one of
  theirs and live.
- The 5B residuals (Section 14.3) stand; the `502` body of `request-view` carries the
  FCM error sentence in the R&D builds, as `wake` did.
