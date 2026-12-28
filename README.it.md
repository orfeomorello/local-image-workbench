# Local Image Workbench

[English](README.md) · [Release APK Android](https://github.com/orfeomorello/local-image-workbench/releases)

Applicazione **100% locale, offline e Zero-Trace** per generazione text-to-image, editing multi-immagine e inpainting con **Qwen-Image-2.1** — per **PC (GPU Vulkan)** e **Android (`arm64-v8a`)**, basata su `stable-diffusion.cpp`.

> **Nessun peso di modello è incluso** in questo repository o nell'APK Android. I pesi vengono importati localmente o scaricati su richiesta dall'app (download riprendibile HTTP Range + verifica SHA-256) dopo l'accettazione della licenza del modello.

---

## Funzionalità principali

- **Text-to-Image & Editor multi-immagine iterativo:** generazione da prompt, editing con **1–3 immagini di riferimento RGBA**, **Pennello Maschera (Inpainting)** per modificare zone precise (mouse su PC, dito su Android), modifiche a catena solo in RAM (**Modifica questa** / **Continua modifica**) e **visualizzatore Zoom** solo RAM su Android.
- **Accelerazione Hardware (Vulkan-first):**
  - **PC:** gira su qualsiasi **GPU Vulkan 1.1+** (Intel Arc, AMD Radeon, NVIDIA GeForce) con pipeline sequenziale a 3 stadi (`--offload-to-cpu`, `--vae-tiling`, Flash Attention Diffusion, prefix cache `q8_0`) per funzionare anche su GPU con 12–16 GB di VRAM.
  - **Android:** pipeline mobile **solo Turbo (4–8 step)** con catena di fallback automatica a 3 livelli (**Qualcomm Hexagon NPU `HTP0`** se compilato con Hexagon SDK → **GPU Vulkan ≥ 1.2** → **CPU ARMv8.2 DOTPROD+FP16 + KleidiAI** con rilevamento core big.LITTLE), limiti memoria Android UMA, badge del backend attivo in tempo reale, ETA e gestione termica/OOM automatica.
- **Privacy Zero-Trace di default:**
  - Prompt, latenti e immagini generate restano **solo in RAM** — nulla viene salvato su disco o in Galleria Android a meno di un salvataggio esplicito.
  - **Cancellazione immediata del prompt** su Android (attiva di default): svuota il testo del prompt dallo schermo e dalla RAM appena premi Genera / Applica modifica.
  - Rimozione automatica dei metadati PNG (`EXIF`/`tEXt`/`iTXt`/`zTXt`/`tIME`) e azzeramento dei buffer in memoria.
  - **Pulizia RAM istantanea** (icona cestino rosso in alto su Android / Azzera sessione su PC) e distruzione chiavi del **Vault cifrato** (**Crypto-shred** / **Distruggi tutto il Vault**).
  - **Vault cifrato:** AES-256-GCM con chiave univoca per immagine (Windows DPAPI / Linux PBKDF2 / Android Keystore StrongBox e TEE), miniature cifrate, timer di auto-distruzione e crypto-shredding.
  - **Sicurezza Android e persistenza a schermo spento:** `FLAG_SECURE` (blocca screenshot e anteprima app recenti), **Tastiera Privacy integrata** (zero `InputConnection` + tasti mescolabili), Foreground Service `:inference` isolato senza rete (seccomp-BPF), riaggancio automatico e recupero del risultato in RAM dopo blocco schermo, opzione *Mantieni lo schermo acceso durante la generazione* e schermata dedicata **⚙️ Impostazioni** (Privacy, App e Rete, Sistema e Hardware).
- **Interfaccia multilingua:** Italiano e Inglese inclusi, estendibile aggiungendo file di lingua.

---

## Avvio rapido — PC (Windows / Linux)

### 1. Setup (clone pulito, senza pesi)

```powershell
.\setup.bat --all --optional --yes
```

Oppure passo passo:

```powershell
python setup.py --check             # rileva RAM, GPU Vulkan, runtime e checksum
python setup.py --core              # scarica/verifica il binario Vulkan di stable-diffusion.cpp
python setup.py --models            # scarica i 3 file core (DiT Turbo, Text Encoder, VAE)
python setup.py --models --optional # include anche TAEQI2.1, LoRA Turbo e DiT Standard
python setup.py --airgap            # modalità offline: verifica solo i file locali
```

### 2. Avvio

```powershell
.\run.bat
```

`run.bat` chiude automaticamente eventuali istanze residue di Local Image Workbench, apre **http://127.0.0.1:8369/** in una **finestra del browser in incognito / navigazione privata** (solo loopback locale con token di sessione in RAM), invia header rigidi `Cache-Control: no-store` / `Pragma: no-cache` + `Clear-Site-Data` su Azzera sessione / Panic Wipe, disabilita completamento automatico e spellcheck sui prompt e termina pulito `sd-server` azzerando il DOM alla chiusura della scheda (`pagehide`) o con `Ctrl+C`.

Flag e variabili d'ambiente opzionali: `.\run.bat --no-browser` oppure `QWEN21_NO_BROWSER=1` (disabilita l'apertura automatica), `.\run.bat --no-replace` (non sostituisce un'istanza già attiva), `QWEN21_AIRGAP=1` (blocca ogni download), `QWEN21_PORT`, `QWEN21_SDCPP_PORT`.

---

## Avvio rapido — Android (`arm64-v8a`)

1. Scarica l'APK Release firmato (`LocalImageWorkbench-v*.apk`) dalla [pagina Releases](https://github.com/orfeomorello/local-image-workbench/releases).
2. Installalo su un dispositivo Android `arm64-v8a` (minimo 8 GB di RAM; consigliati 12–16 GB).
3. Segui l'**Onboarding guidato** in 3 passi e scarica (o importa offline via SAF) i pesi dalla scheda **Modelli**.

Per compilare l'app Android dai sorgenti (NDK + Vulkan SDK + `stable-diffusion.cpp`), vedi [android/README.md](android/README.md).

---

## Pesi supportati

L'app supporta due checkpoint DiT — **non sono duplicati**:
- **Turbo** (`qwen-image-2.1-turbo-Q4_K_M.gguf`) — **predefinito / veloce** (4–8 step, CFG 1.0).
- **Standard** (`qwen_image_2.1_Q4_K_M.gguf`) — **opzionale / maggior dettaglio** (20 step, CFG 6.0).

| File | Ruolo | Dimensione | SHA-256 |
|---|---|---|---|
| `qwen-image-2.1-turbo-Q4_K_M.gguf` | DiT **Turbo** (predefinito, 4–8 step) | 4,20 GB | `8940E8B522AF886E0C0F5AFDDF720E82DD223CB9A43580B5F61C4D740452AC20` |
| `qwen_image_2.1_Q4_K_M.gguf` | DiT **Standard** (opzionale, 20 step) | 4,19 GB | `DC956C958FBFA1D5C64EC316D7E865283D17D97A9EB332A4A74A4D63AFAAE9A5` |
| `qwen3vl_8b_w4a8.safetensors` | Text Encoder (PC) | 6,31 GB | `7754425E55E7BEA2BFDE4DDE59A4CC236CB44E5EE9C215EA66EF8D47012824EB` |
| `qwen_image_2.1_vae_bf16.safetensors` | VAE completo BF16 (alta fedeltà / RGBA) | 675 MB | `BB21F7473051E1AC368515DD3F2E15CD44D7A11748EE8823E1DDCA3E4876B7C9` |
| `taeqi2_1.safetensors` | Decoder veloce TAE (opzionale, predefinito su preset velocità) | 30,6 MB | `6578B31CC5E336233A2C842EBA61B56425BBCAC97C7088705F7C7DB93291887E` |
| `qwen_image_2.1_turbo_lora_avg_rank_178_bf16.safetensors` | Turbo LoRA (opzionale) | 913 MB | `208DD43250E1E01467BA190572AE2E7107A7870EC1FF026BC65F791FA1E80E95` |

Su Android l'app è **solo Turbo** (4–8 step veloci) con Text Encoder GGUF (`Qwen3VL-8B-Instruct-Q4_K_M.gguf` / `Q3_K_M.gguf`) + `TAEQI2.1`, più estensioni opzionali per l'Editor foto (`mmproj`) e la decodifica RGBA / alta nitidezza (`VAE BF16`).

---

## Struttura del repository

| Percorso | Contenuto |
|---|---|
| `setup.py`, `setup.bat` | Setup automatico runtime Vulkan + pesi con verifica SHA-256 |
| `run.bat`, `app/server.py` | Server Web locale, API, download manager, Vault, salvataggio disco, Azzera sessione / Panic Wipe |
| `app/config.py`, `app/model_manager.py` | Catalogo modelli, inspector header GGUF, hardlink, download riprendibili |
| `app/hardware_profiler.py` | Rilevamento RAM, GPU Vulkan, disco e profilo consigliato |
| `app/inference_backend.py` | Astrazione `InferenceBackend` + `SdServerBackend` (`/sdcpp/v1/img_gen`) |
| `app/vault.py` | Vault AES-256-GCM, DPAPI/PBKDF2, crypto-shredding, rimozione metadati PNG |
| `app/isolation.py`, `isolation/compose.yml` | AppContainer Windows e container effimero Linux (`--network=none`) |
| `app/web/` | UI Web multilingua (T2I, Editor + Pennello Maschera, Modelli, Vault & Privacy) |
| `android/` | App Android completa (Kotlin/Compose + JNI/C++ NDK + unit test) |
| `LICENSE`, `NOTICE` | Licenza Apache-2.0 e attribuzioni terze parti / modelli |

---

## Licenza e attribuzioni

### Codice sorgente dell'app
Rilasciato sotto **Apache License 2.0** ([LICENSE](LICENSE), [NOTICE](NOTICE)). È possibile usare, modificare e ridistribuire il codice (anche a fini commerciali), mantenendo i file `LICENSE` e `NOTICE`.

### Componenti di terze parti
- `stable-diffusion.cpp` + `ggml` (core C++ e binari Vulkan): **MIT**
- `cryptography` (Vault AES-GCM Python): **Apache-2.0 / BSD-3-Clause**
- AndroidX / Jetpack Compose: **Apache-2.0**
- TAEQI2.1: **MIT**

### Pesi dei modelli (non inclusi)
I pesi Qwen-Image-2.1, Qwen-Image-2.1-Turbo, Qwen3-VL-8B-Instruct e Turbo LoRA sono soggetti alla **Qwen Research License Agreement** (solo ricerca / valutazione / uso non commerciale; per uso commerciale è necessaria una licenza separata da Hangzhou Tongyi Laboratory Technology Co., Ltd.).

*Local Image Workbench* è un prodotto indipendente; «Qwen-Image-2.1» è citato esclusivamente in senso descrittivo per indicare l'architettura del modello supportato.
