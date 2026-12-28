# Local Image Workbench

[Italiano](README.it.md) · [Android APK Releases](https://github.com/orfeomorello/local-image-workbench/releases)

A **100% local, offline, Zero-Trace** application for AI text-to-image generation, multi-reference image editing, and inpainting with **Qwen-Image-2.1** — built for **PC (Vulkan GPU)** and **Android (`arm64-v8a`)** on top of `stable-diffusion.cpp`.

> **No model weights are bundled** in this repository or in the Android APK. Weights are imported locally or downloaded on demand inside the app (resumable HTTP Range + SHA-256 verification) after accepting the model license.

---

## Highlights

- **Text-to-Image & Iterative Multi-Image Editor:** Generate from prompts, edit using **1–3 RGBA reference images**, paint precise regions with the **Inpainting Mask Brush** (mouse on PC, finger on Android), chain edits in RAM (**Edit this image** / **Continue editing**), and inspect results with a RAM-only **pinch-to-zoom viewer** on Android.
- **Hardware Acceleration (Vulkan-first):**
  - **PC:** Runs on any **Vulkan 1.1+ GPU** (Intel Arc, AMD Radeon, NVIDIA GeForce) with 3-stage sequential offloading (`--offload-to-cpu`, `--vae-tiling`, Flash Attention Diffusion, `q8_0` prefix cache) so it fits comfortably even on 12–16 GB VRAM GPUs.
  - **Android:** **Turbo-only (4–8 steps)** mobile pipeline with automatic 3-tier fallback (**Qualcomm Hexagon NPU `HTP0`** when built with Hexagon SDK → **Vulkan ≥ 1.2 GPU** → **ARMv8.2 DOTPROD+FP16 + KleidiAI CPU** with big.LITTLE performance-core detection), Android UMA memory caps, live backend badge, ETA, and adaptive thermal/OOM profiling.
- **Zero-Trace Privacy by Default:**
  - Prompts, latents, and generated images stay **in RAM only** — nothing is written to disk or Android Gallery unless explicitly exported.
  - **Instant prompt clearing** on Android (ON by default): wipes prompt text from screen and RAM the moment you tap Generate / Apply edit.
  - Automatic PNG metadata stripping (`EXIF`/`tEXt`/`iTXt`/`zTXt`/`tIME`) and in-memory buffer wiping.
  - **One-tap RAM Wipe** (trash icon in Android top bar / Session Wipe on PC) and **Encrypted Vault** key destruction (**Crypto-shred** / **Destroy entire Vault**).
  - **Encrypted Vault:** AES-256-GCM with a unique key per image (Windows DPAPI / Linux PBKDF2 / Android Keystore StrongBox & TEE), encrypted thumbnails, auto-destroy timers, and crypto-shredding.
  - **Android Hardening & Screen-Lock Persistence:** `FLAG_SECURE` (blocks screenshots & recents preview), built-in **Privacy Keyboard** (zero `InputConnection` + optional key shuffle), isolated `:inference` Foreground Service with seccomp-BPF network block, automatic re-attach & RAM-only result recovery across screen lock, optional *Keep screen awake while generating* toggle, and a dedicated **⚙️ Settings** screen (Privacy, App & Network, System & Hardware).
- **Multilingual UI:** English and Italian built-in, with extensible locale files.

---

## Quick Start — PC (Windows / Linux)

### 1. Setup (clean clone, no weights)

```powershell
.\setup.bat --all --optional --yes
```

Or step by step:

```powershell
python setup.py --check             # inspect RAM, Vulkan GPU, runtime and checksums
python setup.py --core              # download/verify stable-diffusion.cpp Vulkan binary
python setup.py --models            # download the 3 core files (DiT Turbo, Text Encoder, VAE)
python setup.py --models --optional # also include TAEQI2.1, Turbo LoRA, and Standard DiT
python setup.py --airgap            # offline mode: verify local files only
```

### 2. Run

```powershell
.\run.bat
```

`run.bat` automatically replaces any leftover Local Image Workbench instance, opens **http://127.0.0.1:8369/** in an **incognito / private browser window** (loopback-only with an in-memory session token), sends strict `Cache-Control: no-store` / `Pragma: no-cache` headers + `Clear-Site-Data` on Session/Panic Wipe, disables prompt autocomplete/spellcheck, and cleanly terminates `sd-server` & wipes client DOM memory on `Ctrl+C` or tab close (`pagehide`).

Optional flags & environment variables: `.\run.bat --no-browser` or `QWEN21_NO_BROWSER=1` (disables auto-open), `.\run.bat --no-replace` (keeps an already-running instance), `QWEN21_AIRGAP=1` (disables all downloads), `QWEN21_PORT`, `QWEN21_SDCPP_PORT`.

---

## Quick Start — Android (`arm64-v8a`)

1. Download the signed Release APK (`LocalImageWorkbench-v*.apk`) from the [Releases page](https://github.com/orfeomorello/local-image-workbench/releases).
2. Install on an `arm64-v8a` Android device (8 GB RAM minimum; 12–16 GB recommended).
3. Follow the 3-step **Onboarding** and download (or import offline via SAF) the model weights from the **Models** tab.

To compile the Android app from source (NDK + Vulkan SDK + `stable-diffusion.cpp`), see [android/README.md](android/README.md).

---

## Supported Model Weights

The app supports two DiT checkpoints — they are **not duplicates**:
- **Turbo** (`qwen-image-2.1-turbo-Q4_K_M.gguf`) — **default / fast** (4–8 steps, CFG 1.0).
- **Standard** (`qwen_image_2.1_Q4_K_M.gguf`) — **optional / higher detail** (20 steps, CFG 6.0).

| File | Role | Size | SHA-256 |
|---|---|---|---|
| `qwen-image-2.1-turbo-Q4_K_M.gguf` | DiT **Turbo** (default, 4–8 steps) | 4.20 GB | `8940E8B522AF886E0C0F5AFDDF720E82DD223CB9A43580B5F61C4D740452AC20` |
| `qwen_image_2.1_Q4_K_M.gguf` | DiT **Standard** (optional, 20 steps) | 4.19 GB | `DC956C958FBFA1D5C64EC316D7E865283D17D97A9EB332A4A74A4D63AFAAE9A5` |
| `qwen3vl_8b_w4a8.safetensors` | Text Encoder (PC) | 6.31 GB | `7754425E55E7BEA2BFDE4DDE59A4CC236CB44E5EE9C215EA66EF8D47012824EB` |
| `qwen_image_2.1_vae_bf16.safetensors` | Full BF16 VAE (high fidelity / RGBA) | 675 MB | `BB21F7473051E1AC368515DD3F2E15CD44D7A11748EE8823E1DDCA3E4876B7C9` |
| `taeqi2_1.safetensors` | Fast TAE decoder (optional, default on speed preset) | 30.6 MB | `6578B31CC5E336233A2C842EBA61B56425BBCAC97C7088705F7C7DB93291887E` |
| `qwen_image_2.1_turbo_lora_avg_rank_178_bf16.safetensors` | Turbo LoRA (optional) | 913 MB | `208DD43250E1E01467BA190572AE2E7107A7870EC1FF026BC65F791FA1E80E95` |

On Android, the app runs **Turbo-only** (fast 4–8 steps) using GGUF Text Encoders (`Qwen3VL-8B-Instruct-Q4_K_M.gguf` / `Q3_K_M.gguf`) + `TAEQI2.1`, with optional add-ons for Photo Editing (`mmproj`) and high-detail/RGBA decoding (`VAE BF16`).

---

## Repository Layout

| Path | Purpose |
|---|---|
| `setup.py`, `setup.bat` | Automated Vulkan runtime + weights setup with SHA-256 verification |
| `run.bat`, `app/server.py` | Local Web server, API, download manager, Vault, disk save, Session/Panic Wipe |
| `app/config.py`, `app/model_manager.py` | Model catalog, GGUF header inspector, hardlinks, resumable downloads |
| `app/hardware_profiler.py` | RAM, Vulkan GPU, disk detection, and recommended profile |
| `app/inference_backend.py` | `InferenceBackend` abstraction + `SdServerBackend` (`/sdcpp/v1/img_gen`) |
| `app/vault.py` | AES-256-GCM Vault, DPAPI/PBKDF2, crypto-shredding, PNG metadata stripping |
| `app/isolation.py`, `isolation/compose.yml` | Windows AppContainer & Linux ephemeral container (`--network=none`) |
| `app/web/` | Multilingual Web UI (T2I, Editor + Mask Brush, Models, Vault & Privacy) |
| `android/` | Full Android app (Kotlin/Compose + JNI/C++ NDK + unit tests) |
| `LICENSE`, `NOTICE` | Apache-2.0 license and third-party/model attributions |

---

## License & Attributions

### Application Source Code
Released under the **Apache License 2.0** ([LICENSE](LICENSE), [NOTICE](NOTICE)). You may use, modify, and redistribute the code (including commercially), provided you keep the license and NOTICE files.

### Third-Party Components
- `stable-diffusion.cpp` + `ggml` (C++ core and Vulkan binaries): **MIT**
- `cryptography` (Python Vault AES-GCM): **Apache-2.0 / BSD-3-Clause**
- AndroidX / Jetpack Compose: **Apache-2.0**
- TAEQI2.1: **MIT**

### Model Weights (Not Bundled)
The Qwen-Image-2.1, Qwen-Image-2.1-Turbo, Qwen3-VL-8B-Instruct, and Turbo LoRA weights are governed by the **Qwen Research License Agreement** (research / evaluation / non-commercial use only; commercial use requires a separate license from Hangzhou Tongyi Laboratory Technology Co., Ltd.).

*Local Image Workbench* is an independent product; "Qwen-Image-2.1" is referenced strictly descriptively to identify the supported model architecture.
