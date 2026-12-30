# Rebuilds what the app ships from tinyasr (github.com/dkaraush/tinyasr, Apache-2.0):
#   app/src/main/cpp/tinyasr/arm64-v8a/libtinyasr.a + include/tinyasr.h   (Rust, C API, Android arm64)
#   app/src/main/assets/hi-mr-ur.tzf + silero_vad.onnx                   (huggingface.co/TelegramMessenger/TinyASR models/)
#
# Needs git and rustup (https://rustup.rs) with:   rustup target add aarch64-linux-android
# A static lib needs no linker, so cargo needs no NDK setup: the NDK links it into libtgasr.so (app/src/main/cpp).
#
#   powershell -ExecutionPolicy Bypass -File scripts\build_tinyasr.ps1            # lib + models
#   powershell -ExecutionPolicy Bypass -File scripts\build_tinyasr.ps1 -SkipModels
param(
    [string]$Commit = "c2e03f26442ab2e4b9e14c3919a85eede2f86d84",
    [switch]$SkipModels
)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$native = Join-Path $root "app\src\main\cpp\tinyasr"
$assets = Join-Path $root "app\src\main\assets"
$work = Join-Path $env:TEMP "tinyasr-build"

function Invoke-Native([string]$exe, [string[]]$argv) {
    & $exe @argv
    if ($LASTEXITCODE -ne 0) { throw "$exe failed ($LASTEXITCODE)" }
}

# 1. source at a pinned commit (sparse: only the code, not the 1.3 GB of models in the repo)
if (-not (Test-Path (Join-Path $work ".git"))) {
    Invoke-Native git @("init", "--quiet", $work)
    Invoke-Native git @("-C", $work, "remote", "add", "origin", "https://github.com/dkaraush/tinyasr.git")
}
Invoke-Native git @("-C", $work, "sparse-checkout", "set", "--no-cone", "/src/", "/include/", "/Cargo.toml", "/README.md", "/LICENSE")
Invoke-Native git @("-C", $work, "fetch", "--quiet", "--depth", "1", "--filter=blob:none", "origin", $Commit)
Invoke-Native git @("-C", $work, "checkout", "--quiet", "--force", "FETCH_HEAD")

# 1b. this app's additions on top (scripts/patches): 0001 adds tinyasr_session_set_vad (per-session VAD thresholds)
foreach ($p in Get-ChildItem (Join-Path $PSScriptRoot "patches\*.patch") | Sort-Object Name) {
    Invoke-Native git @("-C", $work, "apply", "--whitespace=nowarn", $p.FullName)
    Write-Host "applied $($p.Name)"
}

# 2. build: release, C API, arm64 Android. NEON / dotprod / i8mm kernels are picked at runtime on the phone.
#    remap-path-prefix keeps this PC's paths out of the binary; strip=debuginfo keeps the .a small.
$env:RUSTFLAGS = "--remap-path-prefix=$work=tinyasr"
$env:CARGO_PROFILE_RELEASE_STRIP = "debuginfo"
Invoke-Native cargo @("build", "--manifest-path", (Join-Path $work "Cargo.toml"), "--release", "--features", "c-api",
    "--target", "aarch64-linux-android", "--target-dir", (Join-Path $work "target"))
Remove-Item Env:RUSTFLAGS, Env:CARGO_PROFILE_RELEASE_STRIP

New-Item -ItemType Directory -Force (Join-Path $native "arm64-v8a"), (Join-Path $native "include") | Out-Null
Copy-Item (Join-Path $work "target\aarch64-linux-android\release\libtinyasr.a") (Join-Path $native "arm64-v8a") -Force
Copy-Item (Join-Path $work "include\tinyasr.h") (Join-Path $native "include") -Force
Copy-Item (Join-Path $work "LICENSE") $native -Force
Write-Host "libtinyasr.a -> $native\arm64-v8a"

# 3. models: gzipped on Hugging Face, the app reads them unpacked
if (-not $SkipModels) {
    New-Item -ItemType Directory -Force $assets | Out-Null
    foreach ($name in @("hi-mr-ur.tzf", "silero_vad.onnx")) {
        $gz = Join-Path $work "$name.gz"
        # Hugging Face first; the tinyasr repo carries the same files (models/) if HF is unreachable
        & curl.exe -sSfL --retry 2 -o $gz "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/$name.gz"
        if ($LASTEXITCODE -ne 0) {
            Write-Host "Hugging Face failed, using github.com/dkaraush/tinyasr@$Commit"
            Invoke-Native curl.exe @("-sSfL", "--retry", "2", "-o", $gz, "https://raw.githubusercontent.com/dkaraush/tinyasr/$Commit/models/$name.gz")
        }
        $in = [System.IO.File]::OpenRead($gz)
        $out = [System.IO.File]::Create((Join-Path $assets $name))
        try {
            $unzip = New-Object System.IO.Compression.GZipStream($in, [System.IO.Compression.CompressionMode]::Decompress)
            $unzip.CopyTo($out)
        } finally {
            $out.Dispose()
            $in.Dispose()
        }
        Write-Host "$name -> $assets"
    }
}
