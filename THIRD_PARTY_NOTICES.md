# Third-party notices

## tinyasr (library)

- Source: https://github.com/dkaraush/tinyasr, commit `c2e03f26442ab2e4b9e14c3919a85eede2f86d84`
- License: Apache License 2.0, full text in [`app/src/main/cpp/tinyasr/LICENSE`](app/src/main/cpp/tinyasr/LICENSE)
- Files here: `app/src/main/cpp/tinyasr/include/tinyasr.h` and `app/src/main/cpp/tinyasr/arm64-v8a/libtinyasr.a`
- Modified: both are built from that commit with the two patches in [`scripts/patches/`](scripts/patches/), which add
  `tinyasr_session_set_vad` and `tinyasr_session_set_end_silence` to the C API. Build script:
  [`scripts/build_tinyasr.ps1`](scripts/build_tinyasr.ps1).

## TinyASR models

- `app/src/main/assets/hi-mr-ur.tzf` (Hindi, Marathi, Urdu), unpacked from `models/hi-mr-ur.tzf.gz`
- Source: https://huggingface.co/TelegramMessenger/TinyASR (same files in the tinyasr GitHub repo)
- License: Apache License 2.0
- Upstream notes the models were trained primarily on YODAS v3 (ESPnet, CC BY 3.0):
  https://huggingface.co/datasets/espnet/yodas3

## Silero VAD

- `app/src/main/assets/silero_vad.onnx`, unpacked from tinyasr's `models/silero_vad.onnx.gz`
- Source: https://github.com/snakers4/silero-vad

```
MIT License

Copyright (c) 2020-present Silero Team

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
