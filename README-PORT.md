# Moonlight V+ — Razer Kishi Ultra port (Android)

GPL-3.0 fork of [Moonlight V+](https://github.com/qiin2333/moonlight-vplus)
(synced to `v12.15.39-rc1`) adding a full **Razer Kishi Ultra** support layer ported from
the HarmonyOS client [AlkaidLab/moonlight-harmony](https://github.com/AlkaidLab/moonlight-harmony).

Status: **verified on real hardware** — Razer Kishi Ultra (`1532:071a`) connected
to an Android tablet (OPPO Pad, Android 17 / API 37) streaming from Sunshine.

## Features added by this fork

1. **0x0E HD haptics (PCM path) + rumble passthrough**
   - `Razer HD Haptics` interface (`id4`, IN `0x85` / OUT `0x05`, 64 B) is located
     by endpoint signature; a 20-byte envelope report `[02][13][00][01][0E][15B]`
     is streamed every 20 ms.
   - DS5 PCM frames are analysed by an **open-source, clean-room reimplementation
     of the official Kishi encoder math** (`RazerKishiOpenHapticsEncoder.kt`):
     2nd-order Butterworth band-pass 30–400 Hz → 20 ms `(max−min)/2` amplitude
     window → threshold/normalise → official compressor knee → ±50 Hz edge weight →
     46.875 Hz frequency grid, then `amp=round(63·v)`, `freq=trunc(127·(f−30)/370)`
     into the 6-bit amplitude / 7-bit frequency bitstream used by the Kishi Sensa HD
     motors. Verified byte-exact against the official encoder's output (21,936 test
     frames) and against the on-device implementation.
   - Kishi frequency response is optionally compensated with a DS5-referenced gain
     table (calibrated with tablet-accelerometer sine sweeps; default `ct1` = flat
     v64 table). See [`docs/DS5-HAPTICS-CAPTURE-CALIBRATION.md`](docs/DS5-HAPTICS-CAPTURE-CALIBRATION.md).
   - Host rumble (legacy rumble from Sunshine) is rendered through the same path
     with a perceptual amplitude curve, so vibration works even when the host
     does not send raw PCM.
   - USB handling: permission request, one-shot interface claim, interrupt OUT
     only (no `SET_REPORT` spam — it makes the device stop playing frames),
     900 ms attach settle window, self-healing re-attach.
2. **Chroma lighting sync**
   - Host `0x5502` DS5 lightbar colour → Razer Protocol 2.5 `0x0F/0x03`
     SetChromaFrame (90-byte feature report via `SET_REPORT(0x300)`), addressed to
     the correct Protocol 2.5 interface (`id3`, OUT `0x02`/16 B).
   - Placeholder `(0,0,0)` heartbeats are ignored; brightness normalised;
     1 s keepalive so the device firmware does not take the LED back.
3. **DS5 touchpad-press key mapping (two independent slots)**
   - The old hard binding "L4/R4 → touchpad click" is removed; neither paddle sends
     `TOUCHPAD_FLAG` unless the user maps it.
   - `Settings → Controller` ends with a **DS5 touchpad-press mapping** row: tap a
     slot chips, press any controller button (including Kishi `BTN_Z`/`BTN_C` = L4/R4
     and the 0x2c4–0x2c7 back paddles) to bind it to a DualSense touchpad press;
     long-press a slot to clear it. Either slot works alone.
   - The arrival metadata still advertises `LI_CCAP_TOUCHPAD` when a mapping exists,
     so the host's virtual DualSense keeps the touchpad capability.
4. **Mid-session controller replug fix**
   - `ControllerHandler.sendControllerArrivalMetadataLocked()` no longer removes
     and re-announces controller slot 0 when only the metadata changed. The host
     used to destroy the virtual pad (and with it the haptics device) until the
     stream was restarted.
5. **Preferences** (`Settings → Controller`):
   - *Razer Kishi HD haptics (0x0E)* — on: full path with USB permission;
     off: the port stays completely out of the way (no takeover, no permission
     prompt, no haptics).
   - *DS5 LED sync* — mirror host lightbar colour to the Kishi Chroma LEDs.
   - *DS5 touchpad-press mapping* — two capture slots (see feature 3).

## Package name

Published debug builds use the application id `com.limelight.vplusr` (the upstream debug suffix `.vplus_debug` is gone). Because Android treats a different application id as a different app, switching from an older `com.limelight.vplus_debug` or `com.limelight.razer` install requires installing the new build once and re-pairing the host; the old package can then be uninstalled.

## Repository

The canonical public repository is
[`peterHPY/moonlight-vplus-r`](https://github.com/peterHPY/moonlight-vplus-r).
The predecessor `moonlight-vplus-razer` repository is archived; its git history
was rewritten to drop non-public reverse-engineering notes and personal data
before the code was moved here.

## Updates and releases

The fork ships its own update channel instead of the upstream one, so the
port's changelog/CI follow upstream tags while the APKs stay signed the same way
as the locally installed test builds.

- `.github/workflows/sync-upstream.yml` runs daily (and on demand): it finds the
  newest stable `qiin2333/moonlight-vplus` tag, merges it on a
  `sync/upstream-<tag>` branch, keeps this fork's own `.github/workflows/*`, and
  opens a pull request against `rebuilt` (the protected default branch). The
  merge only lands after the maintainer reviews it and the CI checks pass.
- `.github/workflows/android-ci.yml` builds `:app:assembleNonRootDebug` for
  `rebuilt`, stamps the version as `<upstream version>.<CI run number>`
  (e.g. `12.15.39-rc1.42`) and uploads the APK.
- `.github/workflows/publish-apk.yml` turns a successful `rebuilt` CI run into a
  GitHub release `v<version>` (the same version the APK reports) after a manual
  approval from the protected `production` environment, and mirrors the APK to
  the CNB release repository
  [`hpy-moonlight/moonlight-vplus-razer-release`](https://cnb.cool/hpy-moonlight/moonlight-vplus-razer-release/-/releases)
  when the `CNB_TOKEN` secret is configured.
- In the app, `UpdateMetadataClient.fetchForChinese()` reads the fork's CNB
  release page first (fast inside China) and falls back to the fork's GitHub
  releases; `UpdateManager` downloads from the CNB CDN with the GitHub release
  URL as the second candidate.

## Docs

- [`SECURITY.md`](SECURITY.md) — how to report issues, release/supply-chain
  hardening, signing key and licensing notes.
- [`docs/OPEN-HAPTICS-ENCODER.md`](docs/OPEN-HAPTICS-ENCODER.md) — 0x0E frame
  format (reverse-engineered), the open-source official-math encoder, and the
  byte-exact verification against the official encoder.
- [`docs/DS5-HAPTICS-CAPTURE-CALIBRATION.md`](docs/DS5-HAPTICS-CAPTURE-CALIBRATION.md) —
  PCM capture paths, tablet-accelerometer sine-sweep calibration, the `ct1…ct7`
  DS5 compensation tables and why `ct1` is the shipped default.
- [`docs/DS5-HAPTICS-RECONSTRUCTION.md`](docs/DS5-HAPTICS-RECONSTRUCTION.md) —
  DS5 vs Kishi signal-chain analysis and the physical limits.

## Build

Requirements: JDK 17, Android SDK with `platforms;android-36.1` and
`build-tools;36.1.0`, NDK `28.2.13676358`, CMake 3.22.1.

```bash
git submodule update --init --recursive
# point local.properties at your SDK and at the audio-haptics SDK checkout
cat > local.properties <<'EOF'
sdk.dir=/path/to/android-sdk
audioHapticsSdkDir=/path/to/moonlight-audio-haptics
EOF
./gradlew :app:assembleNonRootDebug
```

`audioHapticsSdkDir` must point to `AlkaidLab/moonlight-audio-haptics` at commit
`b3f97c3bb7500ea7b1985aea568e5c7b40308d3b` (older releases fail CMake configure).

## Known limits

- USB permission is per connection on Android: after every physical re-plug the
  system asks once for raw USB access. This cannot be avoided by an app.
- **Raw PCM haptics requires the host to send it.** Sunshine currently logs
  `DualSense audio haptics routes: mode=legacy rumble  raw-pcm-chunks=0`, i.e. it
  converts haptic audio to legacy rumble. When the host is switched to raw
  PCM/IR the client is ready (`LI_CCAP_DS5_HAPTICS_PCM` capable build).
- Upstream tag `v12.15.33` ships `versionName = 12.15.32` in `app/build.gradle`
  (upstream typo, kept as-is).

## License / attribution

GPL-3.0. Read [`NOTICE.md`](NOTICE.md) before redistributing — it lists the
GPL-3.0 upstreams, the MIT-licensed Rumblebridge protocol reference, and the
Apache-2.0 audio-haptics SDK, plus the compliance checklist.

No warranty. Not affiliated with Razer Inc. or Sony Interactive Entertainment.
