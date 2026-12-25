# Local Image Workbench · Runner offline per Qwen-Image-2.1 (PC + Android)

[English](README.md)

Applicazione **100% locale/offline** per text-to-image ed editing multi-immagine con **Qwen-Image-2.1**, basata su `stable-diffusion.cpp` (core C++, Vulkan) su **Intel Arc A770 16 GB** e con scheletro sorgente Android. *Local Image Workbench* è il nome del prodotto; «Qwen-Image-2.1» è citato solo come modello supportato.

> **I pesi del modello NON sono inclusi nel repository.** Vengono forniti dall'utente oppure scaricati automaticamente dall'app dopo accettazione della Qwen Research License, con download riprendibile (HTTP Range) e verifica SHA-256.

## Licenza

- **Codice dell'app**: **Apache License 2.0** ([LICENSE](LICENSE), [NOTICE](NOTICE)) — uso anche commerciale del codice, con grant esplicita sui brevetti.
- **Componenti terze**: `stable-diffusion.cpp` + `ggml` e binari Vulkan precompilati **MIT**; `cryptography` Apache-2.0 / BSD-3-Clause; AndroidX / Compose **Apache-2.0**; TAEQI2.1 **MIT** (built with Qwen).
- **Pesi Qwen** (non inclusi): **Qwen Research License Agreement** — solo ricerca/valutazione non commerciale; per uso commerciale serve una licenza separata da Hangzhou Tongyi Laboratory Technology Co., Ltd.
- In caso di redistribuzione dei pesi o di derivati, la licenza Qwen richiede: copia dell'accordo, attribuzione *"Qwen is licensed under the Qwen RESEARCH LICENSE AGREEMENT, Copyright (c) 2026 Hangzhou Tongyi Laboratory Technology Co., Ltd. All Rights Reserved."*, indicazione dei file modificati e **divieto di usare «Qwen» come nome primario del prodotto** (ammesso l'uso descrittivo). Per questo il prodotto si chiama *Local Image Workbench*; «Qwen» è un marchio di Hangzhou Tongyi Laboratory Technology Co., Ltd.

## Setup rapido (repository pulito, senza modelli)

```powershell
.\setup.bat --all --optional --yes
```

Oppure, passo passo:

```powershell
python setup.py --check            # verifica hardware, runtime e checksum dei file presenti
python setup.py --core             # scarica/verifica sd.cpp Vulkan (master-1307-0a45f1e)
python setup.py --models           # scarica i 3 file core (DiT Turbo, Qwen3-VL-8B, VAE)
python setup.py --models --optional# include anche TAEQI2.1, LoRA Turbo e DiT standard
python setup.py --airgap           # nessuna rete: verifica solo i file già presenti
```

Lo script:
- rileva RAM/GPU/disco e mostra il profilo consigliato (`HardwareProfiler`);
- verifica SHA-256 di ogni file e scarica solo i mancanti, riprendendo da `bytes=<offset>-`;
- crea hardlink da `UNET/`, `VAE/`, `Text-encoder/`, `TAE/`, `LoRA/` verso le cartelle di categoria di `sd-server` (`models/`) **senza duplicare i GB su disco**;
- installa `cryptography` (Vault AES-256-GCM) se assente;
- registra l'accettazione della licenza in `settings.json` (escluso dal repository).

## Avvio

```powershell
.\run.bat
```

UI web locale su **http://127.0.0.1:8369/** (loopback + token di sessione in RAM). Il core `sd-server.exe` gira su `127.0.0.1:8368` con chiave API casuale e viene riavviato da *Azzera sessione* / chiusura.

Variabili: `QWEN21_AIRGAP=1` blocca ogni download; `QWEN21_PORT`, `QWEN21_SDCPP_PORT` per porte custom.

## Funzionalità implementate

**Generazione (§2, §3, §5)**
- Text-to-Image e **Editor multi-immagine (1–3 riferimenti RGBA)**, prompt RGBA con prefisso/suffisso ufficiale Qwen.
- Turbo 8 step (sigmas fissi, CFG 1.0) o Standard 20 step (CFG 6.0), risoluzioni multiple di 32, seed, CFG, anteprima live, cancellazione job.
- Pipeline sequenziale 3 stadi: `run_once`/`--weight-residency-ttl 0`, `--offload-to-cpu`, `--vae-tiling`, prefix cache `q8_0`, Flash Attention Diffusion su Vulkan.
- Decoder selezionabile: VAE completo BF16 (RGBA alta fedeltà) o **TAEQI2.1**; **LoRA Turbo** opzionale; backend `auto (Vulkan)` / `sycl` / profilo `openvino`.

**Model Manager (§2, §7)**
- Catalogo modulare con URL, dimensione, SHA-256 e licenza; rilevamento automatico del layout GGUF (**265 fused `gate_up`** vs **297 split**, con/senza prefisso `model.diffusion_model.`), gestito dalla `name_conversion` di sd.cpp.
- Download automatico dei file mancanti all'avvio o alla generazione (se licenza accettata), con UI per **Avvia / Pausa / Riprendi / Annulla**, progresso, velocità, verifica SHA-256 e controllo spazio disco.
- File opzionali: `taeqi2_1.safetensors` (30,6 MB), `qwen_image_2.1_turbo_lora_avg_rank_178_bf16.safetensors` (913 MB). `zen-image-edit` (Qwen3.5-0.8B + `text_fusion`) resta monitorato come integrazione futura.

**Privacy, Vault e Isolamento (§6)**
- **Zero-Trace**: nessuna immagine, prompt o latente scritto su disco di default (`embed_image_metadata: false`, `--disable-image-metadata`, `--no-media-view`); stripping completo dei chunk PNG (EXIF/tEXt/iTXt/zTXt/tIME).
- **Azzera sessione** (ex *Panic Wipe*): azzeramento esplicito dei buffer host (`ctypes.memset`), riavvio del core C++ con rilascio VRAM e rotazione del token di sessione. **Cancella solo le immagini in RAM**: non tocca il Vault né i PNG salvati su disco; nella scheda *Vault & Privacy* si può spuntare «Includi distruzione Vault» per cancellare anche le chiavi cifrate.
- **Vault cifrato**: AES-256-GCM con **chiave univoca per file** protetta da **Windows DPAPI** (PBKDF2 + password su Linux); *crypto-shredding* di chiave + ciphertext (anche per singola immagine), timer di auto-distruzione, nessun metadato salvato.
- **Salvataggio fuori dal Vault**: «Scarica PNG» (Download del browser) oppure «Salva su disco» con cartella e nome file a scelta (predefinita `C:\QwenImage21\output\`), PNG senza EXIF/prompt ma **non cifrato**; dalla scheda *Vault & Privacy* è possibile eliminare anche un singolo file salvato.
- **Isolamento**: `AppContainer` Windows senza capability di rete (richiede privilegio `SeImpersonatePrivilege` → esecuzione elevata; con fallback esplicito su loopback se non elevato), container effimero Linux (`isolation/compose.yml`: `--network=none --read-only --tmpfs`, `/dev/dri`), **Airgap Mode**.

**Android (§4)** — `android/`: sorgenti Kotlin/Compose, `HardwareProfiler` (profili 8/12/16+ GB), `InferenceService` in `android:process=":inference"` + Foreground Service, ponte JNI `sd_jni.cpp` su C API sd.cpp con `run_once=true` e `ref_images` RGBA, `ModelManager` WorkManager (HTTP Range + SHA-256 in `getExternalFilesDir()`), `Vault` Android Keystore + crypto-shredding, `FLAG_SECURE`, `allowBackup="false"`. Vedi `android/README.md` per NDK/submodule (non compilato qui: NDK assente).

## Struttura

| Percorso | Contenuto |
|---|---|
| `setup.py` / `setup.bat` | Setup automatico runtime + pesi, verifica SHA-256 |
| `run.bat`, `app/server.py` | Host Web locale, API, download manager, Vault, salvataggio disco, Azzera sessione |
| `app/config.py` | Manifest modelli con SHA-256, varianti, impostazioni |
| `app/hardware_profiler.py` | RAM, Vulkan, GPU, disco, profilo consigliato |
| `app/model_manager.py` | Inspector GGUF, hardlink, download riprendibile con pausa/ripresa |
| `app/inference_backend.py` | `InferenceBackend` + `SdServerBackend` (/sdcpp/v1/img_gen) |
| `app/vault.py` | AES-256-GCM, DPAPI, crypto-shredding, strip PNG |
| `app/isolation.py`, `isolation/compose.yml` | AppContainer / container effimero |
| `app/web/` | UI: T2I, Editor, Modelli & Download, Vault & Privacy |
| `android/` | Sorgenti app Android (scheletro completo) |

## Modelli verificati

| File | Dimensione | SHA-256 |
|---|---|---|
| `qwen-image-2.1-turbo-Q4_K_M.gguf` | 4,20 GB | `8940E8B522AF886E0C0F5AFDDF720E82DD223CB9A43580B5F61C4D740452AC20` |
| `qwen_image_2.1_Q4_K_M.gguf` | 4,19 GB | `DC956C958FBFA1D5C64EC316D7E865283D17D97A9EB332A4A74A4D63AFAAE9A5` |
| `qwen3vl_8b_w4a8.safetensors` | 6,31 GB | `7754425E55E7BEA2BFDE4DDE59A4CC236CB44E5EE9C215EA66EF8D47012824EB` |
| `qwen_image_2.1_vae_bf16.safetensors` | 675 MB | `BB21F7473051E1AC368515DD3F2E15CD44D7A11748EE8823E1DDCA3E4876B7C9` |
| `taeqi2_1.safetensors` (opz.) | 30,6 MB | `6578B31CC5E336233A2C842EBA61B56425BBCAC97C7088705F7C7DB93291887E` |
| `qwen_image_2.1_turbo_lora_avg_rank_178_bf16.safetensors` (opz.) | 913 MB | `208DD43250E1E01467BA190572AE2E7107A7870EC1FF026BC65F791FA1E80E95` |

Pesi sotto **Qwen Research License** (ricerca / uso non commerciale); TAEQI2.1 sotto licenza MIT / pesi derivati.

## Verifiche eseguite su Intel Arc A770 16 GB
- `setup.py --check`: tutti i file core verificati, layout GGUF 265 fused rilevato per entrambi i DiT.
- T2I Turbo e **Editor con 1 reference**: completati con VAE bf16 e con **TAEQI2.1** in modalità sequenziale/offload.
- Download manager: TAEQI2.1 scaricato con **pausa → ripresa** e SHA-256 verificato.
- Vault: chunk `tEXt`/prompt rimosso, AES-256-GCM decrittato, crypto-shredding verificato.
- Salvataggio fuori Vault con strip dei metadati + eliminazione singolo file; *Azzera sessione* (con/senza shred del Vault) e rotazione token; UI con 4 tab e zero errori in console.
- AppContainer: rilevata correttamente l'esigenza di elevazione (`SeImpersonatePrivilege`) con fallback esplicito e core operativo.
