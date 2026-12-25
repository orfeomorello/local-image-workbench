# Local Image Workbench — Offline Qwen-Image-2.1 Runner (PC + Android)

[Italiano](README.it.md)

A **100% local, offline** application for text-to-image generation and multi-image editing with **Qwen-Image-2.1**, built on `stable-diffusion.cpp` (C++ core, Vulkan) for **Intel Arc A770 16 GB**, plus a complete Android source scaffold.

> **Model weights are NOT included in this repository.** They are supplied by the user or downloaded on demand after explicit acceptance of the **Qwen Research License**, with resumable HTTP Range downloads and SHA-256 verification.

---

## License

### Application source code
This project's own source code is released under the **Apache License 2.0** ([LICENSE](LICENSE), [NOTICE](NOTICE)). Apache-2.0 was chosen over MIT for its explicit patent grant while remaining permissive and compatible with the MIT-licensed `stable-diffusion.cpp` core. You can use, modify and redistribute the code (including commercially), provided you keep the license/NOTICE and attribution notices.

### Third-party components (own licenses)
| Component | License |
|---|---|
| `stable-diffusion.cpp` + `ggml` (core C++ and prebuilt Vulkan binaries) | MIT |
| `cryptography` (Python Vault AES-GCM) | Apache-2.0 / BSD-3-Clause |
| AndroidX / Jetpack Compose (Android client) | Apache-2.0 |
| TAEQI2.1 weights | MIT (built with Qwen; check Qwen terms for commercial use) |

### Model weights (not bundled)
| Weights | License |
|---|---|
| Qwen-Image-2.1, Qwen-Image-2.1-Turbo, Qwen3-VL-8B-Instruct, Comfy-Org Turbo LoRA | **Qwen Research License Agreement** (Sept 20, 2026) — **research / evaluation / non-commercial only**. Commercial use requires a separate license from Hangzhou Tongyi Laboratory Technology Co., Ltd. (`model-business@notice.qwencloud.com`). |
| TAEQI2.1 | MIT |

If you redistribute the Qwen weights or derivatives, the Qwen Research License requires you to:
1. include a copy of the agreement and retain the notice: *"Qwen is licensed under the Qwen RESEARCH LICENSE AGREEMENT, Copyright (c) 2026 Hangzhou Tongyi Laboratory Technology Co., Ltd. All Rights Reserved."*;
2. mark modified files;
3. **not use "Qwen" as the primary name or identifier of a derivative product** (descriptive reference such as "runner for Qwen-Image-2.1" is permitted) — consider giving your public fork its own product name.

This product is therefore named **Local Image Workbench** (package `com.localimage.workbench`, UI title and NOTICE aligned), with "Qwen-Image-2.1" used only descriptively to identify the supported model.

---

## Quick setup (clean clone, no weights)

```powershell
.\setup.bat --all --optional --yes
```

Or step by step:

```powershell
python setup.py --check             # inspect hardware, runtime and checksums
python setup.py --core              # download/verify sd.cpp Vulkan (master-1307-0a45f1e)
python setup.py --models            # download the 3 core files (DiT Turbo, Qwen3-VL-8B, VAE)
python setup.py --models --optional # include TAEQI2.1, Turbo LoRA and standard DiT
python setup.py --airgap            # no network: verify local files only
```

`setup.py`:
- detects RAM / Vulkan GPU / free disk and prints the recommended profile (`HardwareProfiler`);
- verifies SHA-256 of every file and downloads only what is missing, resuming from `bytes=<offset>-`;
- hardlinks weights found in `UNET/`, `VAE/`, `Text-encoder/`, `TAE/`, `LoRA/` into the category folders expected by `sd-server` (`models/`) **without duplicating gigabytes on disk**;
- installs `cryptography` (Vault AES-256-GCM) when missing;
- stores license acceptance in `settings.json` (git-ignored).

## Run

```powershell
.\run.bat
```

Open **http://127.0.0.1:8369/** (loopback + in-memory session token). `sd-server.exe` runs on `127.0.0.1:8368` with a random API key and is restarted by *Clear Session* or on shutdown.

Environment variables: `QWEN21_AIRGAP=1` disables all downloads; `QWEN21_PORT`, `QWEN21_SDCPP_PORT` override ports.

## Features

**Generation & editing (spec §2, §3, §5)**
- Text-to-image and **multi-image editor (1–3 RGBA references)**, with official RGBA prompt helper.
- **Turbo** 8 steps (fixed sigmas, CFG 1.0) or **Standard** 20 steps (CFG 6.0), multiples of 32 up to 2048², seed, CFG, live step previews, job cancellation.
- Strict 3-stage sequential pipeline (text/vision encoding → DiT denoising → VAE/TAE decoding) via `run_once` / `--weight-residency-ttl 0`, `--offload-to-cpu`, `--vae-tiling`, `q8_0` prefix cache, Flash Attention Diffusion on Vulkan.
- Selectable decoder: full **BF16 VAE** (high fidelity / RGBA) or **TAEQI2.1**; optional **Turbo LoRA**; backend profiles `auto (Vulkan)` / `sycl` / `openvino`.

**Model Manager (spec §2, §7)**
- Modular catalog with URLs, sizes, SHA-256 and licenses; automatic GGUF header inspection (**265 fused `gate_up`** vs **297 split**, with/without `model.diffusion_model.` prefix), handled by sd.cpp name conversion.
- Automatic download of missing files on startup or before generation (when license accepted and not in Airgap mode), with UI controls **Start / Pause / Resume / Cancel**, progress, speed, SHA-256 verification and free-space guard.
- Optional files: `taeqi2_1.safetensors` (30.6 MB), `qwen_image_2.1_turbo_lora_avg_rank_178_bf16.safetensors` (913 MB). `zen-image-edit` (Qwen3.5-0.8B + `text_fusion`) remains monitored as a future integration.

**Privacy, Vault & isolation (spec §6)**
- **Zero-Trace by default**: no generated image, prompt or latent is written to disk (`embed_image_metadata: false`, `--disable-image-metadata`, `--no-media-view`); complete PNG chunk stripping (EXIF/tEXt/iTXt/zTXt/tIME).
- **Clear Session** (formerly *Panic Wipe*): explicitly zeros host buffers (`ctypes.memset`), restarts the C++ core to release VRAM and rotates the session token. It **clears only in-RAM images** — it does **not** delete Vault entries or PNGs saved to disk. A checkbox in *Vault & Privacy* optionally shreds the entire encrypted Vault too.
- **Encrypted Vault**: **AES-256-GCM** with a **unique key per image** protected by **Windows DPAPI** (PBKDF2 + password on Linux); *crypto-shredding* of key + ciphertext (per image or all), auto-destroy timer, no saved metadata.
- **Save outside the Vault**: *Download PNG* (browser Downloads) or *Save to disk* with custom folder and filename (default `C:\QwenImage21\output\`), metadata-stripped but **unencrypted**; single saved files can be deleted from *Vault & Privacy*.
- **Isolation**: Windows **AppContainer** without network capabilities (requires `SeImpersonatePrivilege`, i.e. elevated execution; falls back explicitly to loopback with a clear notice when not elevated), ephemeral Linux container (`isolation/compose.yml`: `--network=none --read-only --tmpfs`, `/dev/dri`), and **Airgap Mode**.

**Android (spec §4)** — `android/`: Kotlin/Compose sources, `HardwareProfiler` (8/12/16+ GB profiles), `InferenceService` in `android:process=":inference"` + Foreground Service, JNI bridge `sd_jni.cpp` to the sd.cpp C API (`run_once=true`, RGBA `ref_images`), `ModelManager` with WorkManager (HTTP Range + SHA-256 in `getExternalFilesDir()`), `Vault` with Android Keystore + crypto-shredding, `FLAG_SECURE`, `allowBackup="false"`. See `android/README.md` for NDK/submodule setup — this is a complete source scaffold, not compiled here (Android NDK is absent in this environment).

## Repository layout

| Path | Purpose |
|---|---|
| `LICENSE`, `NOTICE` | Apache-2.0 license and third-party/model attributions |
| `setup.py`, `setup.bat` | Automated runtime + weights setup with SHA-256 |
| `run.bat`, `app/server.py` | Local Web host, API, download manager, Vault, disk save, Clear Session |
| `app/config.py` | Model catalog with SHA-256, variants, settings |
| `app/hardware_profiler.py` | RAM, Vulkan GPU, disk, recommended profile |
| `app/model_manager.py` | GGUF header inspector, hardlinks, resumable downloads with pause/resume |
| `app/inference_backend.py` | `InferenceBackend` abstraction + `SdServerBackend` (`/sdcpp/v1/img_gen`) |
| `app/vault.py` | AES-256-GCM, DPAPI, crypto-shredding, PNG metadata stripping |
| `app/isolation.py`, `isolation/compose.yml` | AppContainer / ephemeral container |
| `app/web/` | UI: T2I, Editor, Models & Downloads, Vault & Privacy |
| `android/` | Android source scaffold |

## Verified weights (SHA-256)

| File | Size | SHA-256 |
|---|---|---|
| `qwen-image-2.1-turbo-Q4_K_M.gguf` | 4.20 GB | `8940E8B522AF886E0C0F5AFDDF720E82DD223CB9A43580B5F61C4D740452AC20` |
| `qwen_image_2.1_Q4_K_M.gguf` | 4.19 GB | `DC956C958FBFA1D5C64EC316D7E865283D17D97A9EB332A4A74A4D63AFAAE9A5` |
| `qwen3vl_8b_w4a8.safetensors` | 6.31 GB | `7754425E55E7BEA2BFDE4DDE59A4CC236CB44E5EE9C215EA66EF8D47012824EB` |
| `qwen_image_2.1_vae_bf16.safetensors` | 675 MB | `BB21F7473051E1AC368515DD3F2E15CD44D7A11748EE8823E1DDCA3E4876B7C9` |
| `taeqi2_1.safetensors` (optional) | 30.6 MB | `6578B31CC5E336233A2C842EBA61B56425BBCAC97C7088705F7C7DB93291887E` |
| `qwen_image_2.1_turbo_lora_avg_rank_178_bf16.safetensors` (optional) | 913 MB | `208DD43250E1E01467BA190572AE2E7107A7870EC1FF026BC65F791FA1E80E95` |

## Verified on Intel Arc A770 16 GB

- `setup.py --check`: all core weights verified; both DiT GGUFs detected as 265-tensor fused layout.
- T2I and **Editor with 1 reference** completed with both the full BF16 VAE and **TAEQI2.1** in sequential/offload mode.
- Download manager: TAEQI2.1 downloaded with **pause → resume** and SHA-256 verification.
- Vault: injected `tEXt` chunk stripped, AES-256-GCM decryption and crypto-shredding verified.
- Disk save: metadata-stripped PNG, single-file deletion, Clear Session (with/without Vault shred) and token rotation, 4-tab UI with no console errors.
- AppContainer: correctly detects the elevation requirement (`SeImpersonatePrivilege`) and falls back explicitly while keeping the core operational.
