# tg-ASR: CPU to NPU plan

Status (2026-12-31): the app runs TinyASR Hindi (`hi-mr-ur.tzf`) on the CPU, 1 thread, via Rust `libtinyasr.a` + C JNI.
Next: run it on the AR1 Gen 1 glasses (CPU), then move the heavy part to the Qualcomm NPU (Hexagon HTP).

## Can the Rust model run on the NPU?

Not as-is. tinyasr is a CPU engine (hand-written NEON / dotprod / i8mm kernels, int4 weights). An NPU only runs a
graph compiled for it with Qualcomm QNN (QAIRT SDK), per Hexagon version. So the path is:
float32 weights + PyTorch model code -> ONNX graph -> quantize -> QNN context binary per chip -> call it from the app.

Everything needed exists:
- Float32 weights: `huggingface.co/TelegramMessenger/TinyASR/checkpoints/float32/hi-mr-ur/model.dequantized.safetensors`
  (246 MB, expanded from the shipped INT4 g64 model, so it matches what the app runs today), plus `config.json`,
  `tokens.json`, `tokenizer/`.
- PyTorch model code: `train/zipformer_v9a/` in the same HF repo (needs stock icefall). No training needed to export.

## Current CPU baseline (Nothing Phone 2, SM8475, 1 thread on the X2 core)

| Metric | Value |
|---|---|
| Model load | ~210 ms, +55 MB native heap |
| App PSS | ~92 MiB idle, ~122 MiB while listening |
| Text shown after you stop | 0.60 to 0.87 s (600 ms of it is the end-silence wait) |
| Final pass (decode) | 54 to 101 ms |
| Session RTF | 0.167 |

## Hardware facts

| | Phone | Glasses (AR1 Gen 1) |
|---|---|---|
| NPU | Hexagon v69 (SM8475), 8 MB VTCM | "3rd gen Hexagon NPU" (Qualcomm). Maybe SXR1230P = v73, 2 MB VTCM: NOT confirmed |
| App can use NPU | Yes: `libcdsprpc.so`, `libQnnHtp.so`, `libQnnHtpV69Stub.so` are in `/vendor/etc/public.libraries.txt`, `libQnnHtpV69Skel.so` is on the DSP | Unknown: probe on the device |
| INT4 weights on NPU | No (v69: INT8 / INT16) | Likely if v73 |

## Model internals (hi-mr-ur, TZF6)

- Encoder: custom Zipformer v9a, 6 stacks, dims 192/256/384/512/384/256, ConvNeXt front end. Streaming chunk 32
  frames (640 ms), left context 128.
- Decoder: embedding + conv (context 2) + LSTM + gated projection (stateful).
- Joiner: TDT (has `duration_linear`), vocab 7712 = 32 shared + 5 languages x 1536 rows. Plus `lang_embed`.
- No end-of-turn head (so tinyasr waits a fixed silence; we patched it to 600 ms).
- Not stock icefall: sherpa-onnx's QNN streaming zipformer can't run this decoder/joiner as-is. Use its QNN code
  ([k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) `sherpa-onnx/csrc/qnn/`) as a reference for the NPU
  plumbing only.

## What goes where (target design: hybrid)

| Part | Cost | Runs on |
|---|---|---|
| Fbank features, Silero VAD | tiny | CPU (tinyasr) |
| Streaming encoder, every 640 ms chunk | heavy | NPU (static shapes, good fit) |
| Full-context second pass at pauses (50 to 130 ms spikes) | heavy | CPU first; NPU later with fixed-length buckets + masks |
| LSTM decoder + TDT joiner | small, per token | CPU (stateful; NPU call overhead not worth it) |
| Partial / commit, end silence, text rules | none | CPU (tinyasr, unchanged) |

tinyasr stays the orchestrator. One more patch (`scripts/patches/0003`) adds an "external encoder" hook; the JNI
layer runs that encoder on QNN.

## Expectations

- Latency: small gain. Decode is already ~100 ms of the ~0.7 s; the rest is the 600 ms end-silence wait.
- Main win: power, heat, free CPU. Matters most on the glasses.
- RAM can go UP on the phone: INT8 encoder on the NPU (~50 MB) plus the CPU INT4 copy for the second pass (~55 MB).
  INT4 on v73 helps.
- Accuracy: weights are already on an INT4 grid, so INT8 is near-lossless. Risk is activation quantization: use
  16-bit activations (A16W8), calibrate with real Hindi clips, compare text against the CPU build.

## Step 0: glasses test (CPU, do this first)

1. Connect the glasses over adb, then from the project folder (Git Bash):
   ```bash
   bash scripts/probe_npu.sh            # chip, Hexagon version, can apps load the NPU libs, CPU cores, RAM
   ```
2. Install and run the current APK (needs arm64 and Android 9+ / API 28), load the model, speak a few sentences, Stop.
3. Read the numbers:
   ```bash
   adb logcat -d -v time -s TinyAsrHindi:* tgasr:*
   adb shell dumpsys meminfo com.example.tg_asr | grep -E "Native Heap:|TOTAL PSS"
   ```
   Look at `after_stop`, `final_pass`, `rtf` per sentence and the `session:` summary. If session `rtf` is well under
   0.5, the CPU path already works on the glasses and the NPU is an optimization, not a blocker.

Things to note from the probe:
- `ro.soc.model` (confirms whether AR1 Gen 1 is SXR1230P) and the `libQnnHtpVxxSkel.so` name (the Hexagon arch).
- Whether `libcdsprpc.so` is in public.libraries. If not, apps can't reach the NPU on that firmware.
- CPU `cpu_capacity`: the app pins to the fastest core(s); on a weak CPU check the logged rtf.

## Quick CPU wins for the glasses (no NPU needed)

- tinyasr `low_cpu` mode (built in): fewer periodic re-decodes, greedy mid-sentence, cheaper end checks.
  It's the `low_cpu` argument of `tinyasr_session_new` in `tgasr_jni.c` (currently 0).
- Pause the streaming encoder during long silence: it currently runs every chunk even when nobody talks.

## NPU plan (after step 0)

1. Profile: small tinyasr patch to log time in streaming encoder vs second pass vs decoder/joiner. Offload what
   dominates.
2. Rebuild the PyTorch model: `train/zipformer_v9a` + `model.dequantized.safetensors`. Check parity against tinyasr
   on the same Hindi clips (text, and encoder output similarity).
3. Export the streaming encoder chunk to ONNX with static shapes: one chunk of fbank frames + all cache states in,
   encoder frames + new caches out.
4. Quantize and compile with QAIRT / QNN: A16W8 for v69 (phone); try W4A16 if the glasses are v73. Calibration set:
   a few hundred Hindi utterances. One context binary per Hexagon arch (v69 phone, glasses arch).
5. Benchmark on the phone: NPU ms per chunk, CPU %, battery / thermals, RAM.
6. Integrate: patch 0003 (encoder hook in tinyasr) + QNN runtime in JNI. Bundle QNN libs from the SDK, add
   `<uses-native-library android:name="libcdsprpc.so" android:required="false"/>` to the manifest.
   A/B against the CPU build: after_stop, rtf, CER, power.
7. Glasses: same APK, context binary compiled for the glasses' Hexagon arch.

## Prerequisites (later steps)

- WSL2 Ubuntu on this PC (export and QNN tools are Linux-first). This PC has no WSL distro yet.
- Qualcomm QAIRT (QNN) SDK: needs a Qualcomm account and license acceptance; download it yourself.
- Windows Python here already has torch, onnx, onnxruntime.

## Project pointers

- Native lib rebuild: `scripts/build_tinyasr.ps1` (pinned tinyasr commit, applies `scripts/patches/*.patch`).
- Patches: `0001` per-session VAD thresholds, `0002` end-of-sentence silence (app uses 600 ms).
- App knobs: `TinyAsr.kt` (`LANG`, `VAD_ON`, `VAD_OFF`, `END_SILENCE_MS`). Threads fixed at 1 in `MainActivity.kt`.
- Logs: tag `TinyAsrHindi` (per sentence + session summary), `tgasr` (load, CPU pinning).

## Sources

- Snapdragon AR1 Gen 1: https://www.qualcomm.com/products/mobile/snapdragon/xr-vr-ar/snapdragon-ar1-gen-1-platform
- Snapdragon AR1+ Gen 1: https://www.qualcomm.com/products/mobile/snapdragon/xr-vr-ar/snapdragon-ar1-plus-gen-1-platform
- tinyasr: https://github.com/dkaraush/tinyasr
- TinyASR models and checkpoints: https://huggingface.co/TelegramMessenger/TinyASR
- QNN SoC / Hexagon table: sherpa-onnx `scripts/qnn/device_info.py` (https://github.com/k2-fsa/sherpa-onnx)
