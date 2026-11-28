# Third-party notices and license attributions

This repository is a GPL-3.0 licensed fork of **Moonlight V+** with an added
Razer Kishi Ultra port. It contains code and knowledge derived from the
projects listed below. All obligations are satisfied by keeping the upstream
licenses, this notice, and the full corresponding source in this repository.

---

## 1. Moonlight V+ (base project)

- Project: Moonlight V+ (`qiin2333/moonlight-vplus`)
- License: **GNU General Public License v3.0**
- License text: [`LICENSE.txt`](LICENSE.txt)
- Base version: tag `v12.15.33`
- This fork keeps the original copyright notices and the GPL-3.0 license; all
  changes are documented in [`README-PORT.md`](README-PORT.md) and in the git
  history (GPLv3 §5a "marked as changed").

## 2. Moonlight / moonlight-common-c

- Projects: <https://github.com/moonlight-stream>
- License: **GNU General Public License v3.0**
- `app/src/main/jni/moonlight-core/moonlight-common-c` is a git submodule
  pinned to `qiin2333/moonlight-common-c` @ `61dcbc33165430637b8e5b9855e4c36c80898082`
  (branch `mic`), itself derived from moonlight-stream/moonlight-common-c (GPLv3).

## 3. Moonlight HarmonyOS port (`AlkaidLab/moonlight-harmony`)

- Project: <https://github.com/AlkaidLab/moonlight-harmony>
- License: **GNU General Public License v3.0**
- The Android Kotlin files below are ports/derivatives of the corresponding
  ArkTS/native implementations in that project:
  - `RazerKishiHaptics*.kt`, `Ds5HapticsAnalyzer.kt` ← `RazerKishiHaptics.ets`,
    `RazerKishiHapticsRenderer` logic, `HidReportDescriptor.ets`
  - `RazerKishiChroma.kt` ← `RazerKishiChroma.ets`
- Both projects are GPL-3.0, therefore the relicensing/derivation is compliant.
  The GPL-3.0 license of this repository covers these files as well.

## 4. Rumblebridge (`Mokomis/rumblebridge`) — MIT

- Project: <https://github.com/Mokomis/rumblebridge>
- License: **MIT License**
- The Razer Kishi 0x0E output-report frame encoding (output report 2, 7-bit
  duration + 4×(6-bit amplitude, 7-bit frequency) per channel, command 0x0E)
  and the observed idle/sleep behaviour are based on that project's
  `daemon/rumblebridged.c`. Only protocol knowledge and layout constants were
  used; no source file was copied verbatim.

Required MIT notice:

```
MIT License

Copyright (c) 2026 Mokomis

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## 5. Moonlight Audio Haptics SDK (`AlkaidLab/moonlight-audio-haptics`)

- Project: <https://github.com/AlkaidLab/moonlight-audio-haptics>
- License: **Apache License 2.0**
- Used as a build-time CMake dependency (`audioHapticsSdkDir`). Apache-2.0 is
  compatible with GPL-3.0 redistribution; its `LICENSE` and
  `THIRD_PARTY_NOTICES.md` ship with the dependency, and the app bundle already
  contains `assets/open_source_notices/audio-haptics-LICENSE.txt` from upstream.

## 6. Other submodules / bundled components

| Component | Path | License |
|---|---|---|
| lsfg-vk-android (`AlkaidLab/lsfg-vk-android-legacy`) | `framegen/src/main/cpp/lsfg-vk-android` | GPL-3.0 |
| pyrowave (`AlkaidLab/pyrowave`) | `third-party/pyrowave` | see submodule |
| ENet, Reed-Solomon, OpenSSL, SDL GameControllerDB, EasyTier, iperf3, … | bundled by upstream | see `app/src/main/assets/open_source_notices/` |

Submodule gitlinks are pinned; run `git submodule update --init --recursive`
to fetch them under their own licenses.

---

## Compliance checklist for redistributors

1. Keep `LICENSE.txt` (GPL-3.0) — the whole work is GPL-3.0.
2. Keep this `NOTICE.md` and the MIT notice above (Rumblebridge requires it).
3. Publish the complete corresponding source (this repository) when you
   distribute an APK.
4. Keep the `assets/open_source_notices/` directory from upstream in the APK.
5. State changes: see `README-PORT.md` and git history.

## Trademarks

"Razer", "Kishi" and "Chroma" are trademarks of Razer Inc. "DualSense" is a
trademark of Sony Interactive Entertainment. This project is not affiliated
with, endorsed by, or sponsored by Razer Inc. or Sony. The names are used only
to describe interoperability.
