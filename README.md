# TinyASR Hindi

Live, fully on-device Hindi speech recognition for Android. It runs Telegram's open
[TinyASR](https://huggingface.co/TelegramMessenger/TinyASR) Hindi model through the
[tinyasr](https://github.com/dkaraush/tinyasr) Rust library, wired into a minimal XML app with a small C JNI bridge.
No Compose, no AppCompat, no cloud.

Speak Hindi, English or both mixed: Hindi comes out in Devanagari and English stays in Latin letters, in the same
sentence (`नमस्ते, कैसे हो? How are you?`).

> Unofficial: this app is not affiliated with Telegram or the tinyasr author. It packages their open model and library.

## What the app shows

- **Load model** button. After loading: load time and how much RAM the model took (PSS and native heap).
- Always on top: device RAM used / total and this app's PSS, refreshed every second.
- **Start / Stop listening**: live words appear in grey while you talk; about 0.6 s after you pause the sentence turns
  final, with a timing line under it:
  `⏱ 610 ms after you stopped · final pass 92 ms · 2.4 s speech · 350 ms compute`
- Every sentence and a per-session summary are also written to logcat (tag `TinyAsrHindi`).

## Results

Nothing Phone (2), Snapdragon 8+ Gen 1, **1 CPU thread** pinned to the prime core:

| Metric | Value |
|---|---|
| Model load (42.9 MB int4 model from the APK) | ~210 ms |
| RAM taken by the model | +55 MB native heap |
| App PSS | ~92 MiB idle, ~122 MiB while listening |
| Text final after you stop talking | **0.60 to 0.87 s** (was 1.6 to 1.7 s before the end-silence patch) |
| Final full-context pass | 54 to 101 ms |
| Real-time factor (whole session) | 0.167 (about 6x faster than real time) |
| APK | ~49 MB (almost all of it the model) |

## How it works

```
MainActivity.kt   mic (16 kHz, 40 ms blocks), UI, RAM stats, timing
      |  every block is posted to ONE "tinyasr" thread
TinyAsr.kt        external funs + JSON event parsing
      |  JNI
tgasr_jni.c       -> libtgasr.so (CMake, NDK 28.2)
      |  C API (tinyasr.h)
libtinyasr.a      Rust: log-mel fbank -> streaming Zipformer encoder -> transducer decoder,
                  Silero VAD, full-context second pass at each pause, text rules
```

tinyasr answers every push with JSON events: `partial` (live words, shown grey), `commit` (final words) and `eou`
(end-of-turn, only for models that have that head). Language code `hi` is Hindi with inline English in Latin script;
`hi-Deva` would force pure Devanagari.

### The native bridge

1. **Rust to a C library.** tinyasr has zero dependencies and a C API. It is cross-compiled for
   `aarch64-linux-android` as a static library (`cargo build --release --features c-api`). A static lib needs no
   linker, so cargo needs no NDK setup; the NDK does the final link.
2. **Small .so.** The 30 MB `.a` (it carries Rust's std) links into a ~0.9 MB `libtgasr.so`: `--gc-sections` drops
   unused code, `--exclude-libs,ALL` keeps only the 7 JNI functions exported. 16 KB page aligned for Android 15+.
3. **CPU pinning.** `nativePinBigCores` pins the engine thread to the fastest core(s) (`cpu_capacity`), as tinyasr's
   header recommends. Threads are fixed at 1.
4. **Zero-copy load.** Models are stored uncompressed in the APK (`noCompress`), so `AAsset_getBuffer` maps them in
   place; `tinyasr_load` packs the int4 weights into its own memory and the mapping is closed.
5. **Sessions.** One session per Start, with a monotonic clock (tinyasr spaces its re-decodes by measured time) and
   beam 4 for the final pass.
6. **UTF-8 safe.** JSON comes back as `byte[]` and is decoded in Kotlin, because JNI's `NewStringUTF` expects
   modified UTF-8.
7. **One thread.** tinyasr objects are not thread-safe: the mic thread only reads audio and hands blocks to the
   engine thread. No ONNX Runtime: tinyasr reads `silero_vad.onnx` itself, and picks NEON / dotprod / i8mm kernels
   at runtime.

### Changes to tinyasr

Two small, additive patches (defaults unchanged unless called), applied by the build script:

| Patch | Adds | Why |
|---|---|---|
| `0001-session-vad-thresholds` | `tinyasr_session_set_vad(s, on, off)` | Per-session Silero VAD thresholds |
| `0002-session-end-silence` | `tinyasr_session_set_end_silence(s, ms)` | `hi-mr-ur.tzf` has no end-of-turn head, so tinyasr waited a fixed 1.6 s of silence before finalizing a sentence. The app sets 600 ms |

Tuning story, from the logs: the first builds showed text 1.6 to 2.0 s after speech ended, while decoding itself took
only ~100 ms. Raising the VAD off-threshold changed nothing; the logs showed no `eou` events at all, which pointed to
the fixed no-head timeout. Patch 0002 brought it to 0.6 to 0.9 s.

## Build and run

Requirements: Android Studio with AGP 9.5 / Gradle 9.6, JDK 21, NDK `28.2.13676358`, CMake `3.22.1`, and an arm64
Android 9+ device.

```bash
./gradlew assembleDebug      # or Run from Android Studio
```

The prebuilt `libtinyasr.a` and the models are in the repo, so Rust is not needed to build the app.

### Rebuilding the native library and models

Needs git and Rust (`rustup`) with the Android target:

```powershell
rustup target add aarch64-linux-android
powershell -ExecutionPolicy Bypass -File scripts\build_tinyasr.ps1            # lib + models
powershell -ExecutionPolicy Bypass -File scripts\build_tinyasr.ps1 -SkipModels
```

It fetches tinyasr at the pinned commit (sparse, source only), applies `scripts/patches/*.patch`, builds, and copies
`libtinyasr.a` + `tinyasr.h` into `app/src/main/cpp/tinyasr/`. Models come from Hugging Face, with the tinyasr GitHub
repo as a fallback (byte-identical files).

## Tuning

All in [`TinyAsr.kt`](app/src/main/java/com/example/tg_asr/TinyAsr.kt):

| Constant | Default | Effect |
|---|---|---|
| `LANG` | `hi` | `hi` = Hindi + inline English, `hi-Deva` = pure Devanagari; the model also has `mr`, `mr-Deva`, `ur` |
| `END_SILENCE_MS` | `600` | Pause that ends a sentence. Lower = faster, but long mid-sentence pauses split it |
| `VAD_ON` / `VAD_OFF` | `0.5` / `0.35` | Silero speech start / end thresholds (the model's defaults) |

## Logs

```bash
adb logcat -s TinyAsrHindi:* tgasr:*
```

```
loaded in 212 ms, PSS +58 MB, native heap +55 MB, 1 threads
session start: lang=hi vad_on=0.5 vad_off=0.35 end_silence=600ms
sentence: after_stop=596ms final_pass=75ms speech=2.12s compute=580ms rtf=0.274 eou=[] text="और ठीक है, इसको पूरा करते हैं."
session: audio=18.8s pushes=469 compute=3135ms avg_push=6.7ms max_push=101ms rtf=0.167 finish=50ms
```

## Project layout

```
app/src/main/
  java/com/example/tg_asr/   MainActivity.kt (UI, mic, stats, timing), TinyAsr.kt (JNI bindings, events, knobs)
  cpp/                       tgasr_jni.c, CMakeLists.txt, tinyasr/ (header, arm64 static lib, LICENSE)
  assets/                    hi-mr-ur.tzf, silero_vad.onnx
  res/layout/                activity_main.xml
scripts/
  build_tinyasr.ps1          rebuild libtinyasr.a (+ models)
  patches/                   tinyasr patches 0001, 0002
  probe_npu.sh               read-only device probe (CPU, SoC, Hexagon NPU access)
for_npu.md                   plan for moving the encoder to the Qualcomm NPU
```

## Next: NPU

tinyasr is a CPU engine, so the NPU path is a re-export of the network (float32 checkpoint + PyTorch code from the
TinyASR Hugging Face repo) to ONNX and Qualcomm QNN, with tinyasr kept as the orchestrator and only the streaming
encoder offloaded. Target devices: Snapdragon 8+ Gen 1 (Hexagon v69) and AR1 Gen 1 smart glasses. Full plan, facts
and steps: [`for_npu.md`](for_npu.md).

## Credits and licenses

- [tinyasr](https://github.com/dkaraush/tinyasr) (Apache-2.0): the recognizer library, built here with two patches.
- [TinyASR models](https://huggingface.co/TelegramMessenger/TinyASR) (Apache-2.0) by Telegram.
- [Silero VAD](https://github.com/snakers4/silero-vad) (MIT).

Details and license texts: [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).
