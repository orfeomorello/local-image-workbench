# Local Image Workbench · Android

Runner locale e offline per Qwen-Image-2.1 su Android (arm64-v8a), con UI Jetpack Compose a 4 tab.
Nessun peso di modello è incluso nel repository o nell'APK: i pesi vengono scaricati o importati
dall'utente e verificati con SHA-256.

## Moduli

| Componente | File | Dettaglio |
|---|---|---|
| UI Compose | `MainActivity.kt`, `UiTextToImage.kt`, `UiEditor.kt`, `UiModels.kt`, `UiVault.kt`, `UiCommon.kt` | 4 tab: Testo→Immagine, Editor immagini, Modelli & Download, Vault & Privacy; selettore lingua |
| Profilazione | `HardwareProfiler.kt` | Tier Top / Medio / Entry da RAM, Vulkan, memoria; catena di downgrade; thread ridotti con calore elevato |
| Resilienza | `ProcessHealth.kt`, `MainActivity.kt` | `getHistoricalProcessExitReasons` (`REASON_LOW_MEMORY`) + `onServiceDisconnected` → downgrade automatico del profilo; `addThermalStatusListener` |
| Motore isolato | `InferenceService.kt`, `InferenceClient.kt`, `RefImages.kt` | processo `:inference` senza rete (filtro seccomp-BPF su `socket` AF_INET/AF_INET6), Foreground Service con notifica di avanzamento + azione **Annulla** (`ACTION_CANCEL`), `WakeLock`, immagini di riferimento via `SharedMemory` |
| Ponte nativo | `cpp/sd_jni.cpp`, `cpp/CMakeLists.txt`, `cpp/host-toolchain.cmake` | C API `stable-diffusion.cpp` (`sd_ctx_opt_*`, `sd_img_gen_opt_*`, `sd_generate_image`, `sd_result_get_image`), `run_once=true`, callback di progresso, `sd_cancel_generation`, catena automatica **Hexagon NPU (`HTP0`, se compilato con `HEXAGON_SDK_ROOT`) → Vulkan GPU → CPU** con badge live in UI |
| Pesi | `ModelManager.kt` | catalogo (DiT Turbo/Standard, Text Encoder `Qwen3-VL-8B` GGUF `Q4_K_M`/`Q3_K_M` + `mmproj` on-demand + `w4a8`, VAE, TAE), WorkManager (solo Wi-Fi di default), HTTP Range, SHA-256, import offline SAF |
| Vault | `Vault.kt`, `VaultSweep.kt` | Android Keystore (AES-256-GCM, chiave per file), indice cifrato persistente, stripping metadati PNG, TTL con crypto-shredding, job WorkManager periodico, blocco opzionale con `BiometricPrompt`/credenziali dispositivo |
| Lingue | `LocaleHelper.kt`, `res/values/strings.xml` (EN default), `res/values-it/strings.xml` (IT) | asset `languages.txt` generato in build dalle cartelle `res/values-<codice>/` |

Sicurezza: `FLAG_SECURE`, `android:allowBackup="false"`, `dataExtractionRules` che escludono tutti i dati,
`useLegacyPackaging = false`, ELF allineati a 16 KB (`-Wl,-z,max-page-size=16384`).
Zero-Trace: prompt, immagini generate e immagini di riferimento restano in RAM; nessun file temporaneo
in cache, `MediaStore` o storage pubblico. L'unico export è esplicito via SAF (`CreateDocument`) con
avviso che il PNG esportato non è cifrato.

## Prerequisiti di build

1. **JDK 17+** (testato con JDK 21).
2. **Android SDK** con:
   - Platform `android-36`, Build-Tools `36.x`
   - **NDK 27.2.12479018**
   - **CMake 3.22.1**
   ```bash
   sdkmanager "platforms;android-36" "build-tools;36.0.0" "ndk;27.2.12479018" "cmake;3.22.1"
   ```
   Impostare `ANDROID_HOME` oppure creare `android/local.properties` con `sdk.dir=C:/percorso/Android/Sdk`.
3. **Vulkan SDK 1.4.x** (header `vulkan/vulkan.h`, `glslc`, `SPIRV-Headers`): su Windows viene cercato in
   `%VULKAN_SDK%`, `C:/VulkanSDK/*`, `%LOCALAPPDATA%/VulkanSDK/*`; su Linux/macOS si usa `VULKAN_SDK` o
   `glslc` di sistema. Serve perché l'NDK non contiene header Vulkan né `glslc`.
4. **Windows**: MSVC Build Tools 2022 (componente C++ x64 + Windows SDK) con `vswhere.exe`: servono per
   compilare `vulkan-shaders-gen`, il tool host di ggml che genera gli shader. Su Linux/macOS si usa il
   compilatore C++ di sistema.
5. **Gradle wrapper 8.14.3** (già incluso in `android/`).
6. **Sorgenti C++ vendor** (non versionati, in `android/app/src/main/cpp/vendor/`):
   ```bash
   cd android/app/src/main/cpp
   mkdir -p vendor && cd vendor
   curl -L -o sdcpp.tar.gz https://github.com/leejet/stable-diffusion.cpp/archive/refs/heads/master.tar.gz
   tar -xzf sdcpp.tar.gz && mv stable-diffusion.cpp-master stable-diffusion.cpp && rm sdcpp.tar.gz
   mkdir -p stable-diffusion.cpp/ggml
   curl -L -o ggml.tar.gz https://github.com/leejet/ggml/archive/26f3353cd91d165d3668419079b8e79e33454747.tar.gz
   tar -xzf ggml.tar.gz --strip-components=1 -C stable-diffusion.cpp/ggml && rm ggml.tar.gz
   ```

## Build e test

```bash
cd android
./gradlew assembleDebug        # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest    # test JVM (JUnit4)
```

- `assembleDebug` compila `libstable-diffusion.so` e `libqwen21_sd.so` solo per `arm64-v8a`
  (Vulkan abilitato + fallback CPU a runtime). La prima compilazione nativa richiede alcuni minuti.
- `testDebugUnitTest` esegue 38 test: `HardwareProfilerTest` (10), `ModelManagerTest` (12),
  `VaultTest` (16).

## Stato della verifica

Verificato in questo ambiente (Windows, Git Bash, JDK 21, NDK 27.2.12479018, CMake 3.22.1, Vulkan SDK 1.4.357.0):

- `./gradlew assembleDebug` → **BUILD SUCCESSFUL**, APK `arm64-v8a` generato.
- `./gradlew testDebugUnitTest` → **BUILD SUCCESSFUL**, 38 test, 0 falliti.
- Librerie native `libstable-diffusion.so` e `libqwen21_sd.so` collegate senza errori (allineamento 16 KB).

Non verificato (nessun dispositivo o emulatore collegato):

- Esecuzione reale su dispositivo: probe Vulkan, generazione immagini (Turbo/Standard), annullamento,
  callback di progresso, notifica Foreground.
- Downgrade su `lmkd`/OOM, riduzione thread termica, download WorkManager reali, import SAF,
  `BiometricPrompt`, export SAF, cambio lingua a runtime.
