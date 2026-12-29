// Ponte JNI verso stable-diffusion.cpp (C API: sd_ctx_opt / sd_img_gen_opt / sd_generate_image).
//
// - Pipeline sequenziale a 3 stadi (text encoder -> DiT -> VAE/TAE) tramite run_once=true:
//   il core rilascia i componenti al termine di ogni esecuzione.
// - Callback di progresso verso Kotlin (InferenceService.onNativeProgress) con stage/step/totale.
// - Cancellazione cooperativa reale tramite sd_cancel_generation(ctx, SD_CANCEL_ALL).
// - Immagini di riferimento passate in RAM (RGBA interleaved U8 [4,W,H]), mai su disco.
// - Probe Vulkan reale (device, memoria allocabile, FP16/INT8 storage) con fallback a CPU.
// - Seccomp-BPF: il processo :inference non puo' creare socket AF_INET/AF_INET6.
#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include <errno.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>

#if defined(QWEN_ENABLE_VULKAN)
#include <vulkan/vulkan.h>
#endif

#if defined(QWEN_ENABLE_HEXAGON)
#include "ggml-backend.h"
#endif

#include "stable-diffusion.h"

#define LOG_TAG "qwen21_sd"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex g_ctx_mutex;
sd_ctx_t* g_ctx = nullptr;
bool g_vae_tiling = true;
bool g_use_tae = false;
std::string g_last_error;
std::atomic<bool> g_cancel{false};
std::atomic<bool> g_generating{false};
std::atomic<bool> g_pending_wipe{false};

JavaVM* g_vm = nullptr;
jclass g_service_cls = nullptr;
jmethodID g_progress_mid = nullptr;

std::string last_error() {
    const char* e = sd_get_last_error();
    return e ? std::string(e) : std::string("errore sconosciuto");
}

// Wipe dei buffer sensibili prima del rilascio.
void wipe(void* data, size_t size) {
    if (data && size) {
        volatile uint8_t* p = static_cast<volatile uint8_t*>(data);
        while (size--) *p++ = 0;
    }
}

void progress_cb(const sd_generation_progress_t* progress, void*) {
    if (!progress || g_cancel.load(std::memory_order_relaxed)) return;
    if (!g_vm || !g_service_cls || !g_progress_mid) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    jstring stage = env->NewStringUTF(progress->stage ? progress->stage : "");
    jstring detail = env->NewStringUTF(progress->detail ? progress->detail : "");
    if (stage && detail) {
        env->CallStaticVoidMethod(g_service_cls, g_progress_mid, stage, detail,
                                  static_cast<jlong>(progress->completed),
                                  static_cast<jlong>(progress->total));
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (stage) env->DeleteLocalRef(stage);
    if (detail) env->DeleteLocalRef(detail);
    if (attached) g_vm->DetachCurrentThread();
}

// ------------------------------------------------------------------ Vulkan probe
#if defined(QWEN_ENABLE_VULKAN)
std::string probe_vulkan(int min_memory_mb) {
    // Verifica versione istanza Vulkan >= 1.2 (requisito obbligatorio di ggml-vulkan).
    auto pfn_enum_ver = reinterpret_cast<PFN_vkEnumerateInstanceVersion>(
        vkGetInstanceProcAddr(VK_NULL_HANDLE, "vkEnumerateInstanceVersion"));
    uint32_t inst_ver = VK_API_VERSION_1_0;
    if (!pfn_enum_ver || pfn_enum_ver(&inst_ver) != VK_SUCCESS || inst_ver < VK_API_VERSION_1_2) {
        return "vulkan_fallback|loader Vulkan < 1.2";
    }

    VkApplicationInfo app{};
    app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app.pApplicationName = "LocalImageWorkbench";
    app.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    app.pEngineName = "stable-diffusion.cpp";
    app.engineVersion = VK_MAKE_VERSION(1, 0, 0);
    app.apiVersion = VK_API_VERSION_1_2;

    VkInstanceCreateInfo ici{};
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &app;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult vr = vkCreateInstance(&ici, nullptr, &instance);
    if (vr != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        return "vulkan_fallback|vkCreateInstance=" + std::to_string(static_cast<int>(vr));
    }

    // Le funzioni Vulkan 1.1 sono risolte a runtime: il loader Android potrebbe non esportarle come stub.
    auto pfn_features2 = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceFeatures2"));
    auto pfn_mem2 = reinterpret_cast<PFN_vkGetPhysicalDeviceMemoryProperties2>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceMemoryProperties2"));
    if (!pfn_features2 || !pfn_mem2) {
        vkDestroyInstance(instance, nullptr);
        return "vulkan_fallback|loader Vulkan 1.1 non disponibile";
    }

    uint32_t count = 0;
    vkEnumeratePhysicalDevices(instance, &count, nullptr);
    if (count == 0) {
        vkDestroyInstance(instance, nullptr);
        return "vulkan_fallback|nessun dispositivo Vulkan";
    }
    std::vector<VkPhysicalDevice> devices(count);
    vkEnumeratePhysicalDevices(instance, &count, devices.data());

    // Preferisci una GPU discreta, altrimenti la prima disponibile.
    VkPhysicalDevice chosen = devices[0];
    for (VkPhysicalDevice dev : devices) {
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties(dev, &props);
        if (props.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU) {
            chosen = dev;
            break;
        }
    }

    VkPhysicalDeviceProperties props{};
    vkGetPhysicalDeviceProperties(chosen, &props);
    const std::string name = props.deviceName;

    if (props.apiVersion < VK_API_VERSION_1_2) {
        char ver[48];
        std::snprintf(ver, sizeof(ver), "v%u.%u.%u",
                      VK_VERSION_MAJOR(props.apiVersion),
                      VK_VERSION_MINOR(props.apiVersion),
                      VK_VERSION_PATCH(props.apiVersion));
        vkDestroyInstance(instance, nullptr);
        return "vulkan_fallback|api<1.2 (" + name + ", " + ver + ")";
    }

    // Requisito obbligatorio ggml-vulkan: storageBuffer16BitAccess (Vulkan 1.1).
    // shaderFloat16 e' opzionale (fallback FP32 su GPU); shaderInt8 non e' bloccante.
    VkPhysicalDeviceVulkan12Features f12{};
    f12.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES;
    VkPhysicalDevice16BitStorageFeatures f16s{};
    f16s.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES;
    if (props.apiVersion >= VK_API_VERSION_1_2) f16s.pNext = &f12;
    VkPhysicalDeviceFeatures2 features2{};
    features2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
    features2.pNext = &f16s;
    pfn_features2(chosen, &features2);
    const bool storage16 = f16s.storageBuffer16BitAccess;
    const bool fp16 = storage16 && (props.apiVersion >= VK_API_VERSION_1_2) && f12.shaderFloat16;

    // Memoria: heaps device-local; se disponibile VK_EXT_memory_budget usa il budget reale.
    uint32_t ext_count = 0;
    vkEnumerateDeviceExtensionProperties(chosen, nullptr, &ext_count, nullptr);
    std::vector<VkExtensionProperties> exts(ext_count);
    vkEnumerateDeviceExtensionProperties(chosen, nullptr, &ext_count, exts.data());
    bool has_budget = false;
    for (const auto& e : exts) {
        if (std::strcmp(e.extensionName, VK_EXT_MEMORY_BUDGET_EXTENSION_NAME) == 0) has_budget = true;
    }

    uint64_t total_device_local = 0;
    uint64_t budget_device_local = 0;
    VkPhysicalDeviceMemoryBudgetPropertiesEXT budget{};
    budget.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_BUDGET_PROPERTIES_EXT;
    VkPhysicalDeviceMemoryProperties2 mem2{};
    mem2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MEMORY_PROPERTIES_2;
    if (has_budget) mem2.pNext = &budget;
    pfn_mem2(chosen, &mem2);
    const auto& mp = mem2.memoryProperties;
    for (uint32_t i = 0; i < mp.memoryHeapCount; ++i) {
        if (mp.memoryHeaps[i].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) {
            total_device_local += mp.memoryHeaps[i].size;
            budget_device_local += has_budget ? budget.heapBudget[i] : mp.memoryHeaps[i].size;
        }
    }

    vkDestroyInstance(instance, nullptr);

    const uint64_t total_mb = total_device_local / (1024ULL * 1024ULL);
    const uint64_t budget_mb = budget_device_local / (1024ULL * 1024ULL);
    if (!storage16) return "vulkan_fallback|16-bit storage non supportato (" + name + ")";
    if (budget_mb < static_cast<uint64_t>(min_memory_mb)) {
        return "vulkan_fallback|memoria insufficiente (" + std::to_string(budget_mb) + " MB, richiesti " +
               std::to_string(min_memory_mb) + " MB)";
    }
    char out[512];
    std::snprintf(out, sizeof(out), "vulkan_ok|%.200s|%llu|%llu|fp16=%d", name.c_str(),
                  static_cast<unsigned long long>(total_mb),
                  static_cast<unsigned long long>(budget_mb),
                  fp16 ? 1 : 0);
    return std::string(out);
}
#endif

// ------------------------------------------------------------------ Seccomp (nessuna rete)
#if defined(__aarch64__)
#define QWEN_AUDIT_ARCH AUDIT_ARCH_AARCH64
#elif defined(__x86_64__)
#define QWEN_AUDIT_ARCH AUDIT_ARCH_X86_64
#elif defined(__arm__)
#define QWEN_AUDIT_ARCH AUDIT_ARCH_ARM
#else
#error "Architettura non supportata"
#endif

// Nega socket(AF_INET|AF_INET6, ...) con EPERM; tutto il resto (binder, ashmem, AF_UNIX) resta permesso.
bool install_no_network_filter() {
    struct sock_filter filter[] = {
        // 0: arch
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        // 1: se arch diversa -> allow (2)
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, QWEN_AUDIT_ARCH, 1, 0),
        // 2: allow
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        // 3: syscall number
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        // 4: se != socket -> allow (9)
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_socket, 0, 4),
        // 5: domain
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])),
        // 6: se AF_INET -> deny (8)
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AF_INET, 1, 0),
        // 7: se AF_INET6 -> deny (8), altrimenti allow (9)
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AF_INET6, 0, 1),
        // 8: deny EPERM
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA)),
        // 9: allow
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog{};
    prog.len = static_cast<unsigned short>(sizeof(filter) / sizeof(filter[0]));
    prog.filter = filter;
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) return false;
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0) return false;
    return true;
}

void free_ctx_locked() {
    if (g_ctx) {
        sd_cancel_generation(g_ctx, SD_CANCEL_ALL);
        sd_ctx_free(g_ctx);
        g_ctx = nullptr;
    }
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    // Android UMA + driver stability hardening:
    // - evita blocchi Vulkan da 1 GiB e pool idle fino a 1 GiB (previene lmkd);
    // - disabilita shader sperimentali coopmat/bf16 che causano SIGSEGV su molti driver mobili
    //   (Adreno/Mali/Xclipse), mantenendo piena accelerazione GPU Vulkan FP16/FP32.
    setenv("GGML_VK_REUSE_BUFFERS", "0", 1);
    setenv("GGML_VK_SUBALLOCATION_BLOCK_SIZE", "134217728", 1);  // 128 MiB
    setenv("GGML_VK_DISABLE_COOPMAT", "1", 1);
    setenv("GGML_VK_DISABLE_BFLOAT16", "1", 1);
    setenv("OMP_WAIT_POLICY", "PASSIVE", 1);
    setenv("KMP_BLOCKTIME", "0", 1);
    return JNI_VERSION_1_6;
}

// ---------------------------------------------------------------- init / wipe / cancel
extern "C" JNIEXPORT jboolean JNICALL
Java_com_localimage_workbench_InferenceService_nativeInit(
    JNIEnv* env, jclass cls,
    jstring jModelsDir, jstring jDitFile, jstring jTextEncoderFile,
    jstring jVisionFile, jstring jVaeFile, jboolean useTae,
    jstring jBackend, jboolean lowMem, jboolean vaeTiling, jint threads,
    jstring jPrefixCache, jfloat maxVramGib, jfloat maxRamGib) {
    std::lock_guard<std::mutex> lock(g_ctx_mutex);
    if (g_generating.load()) return JNI_FALSE;
    free_ctx_locked();
    g_cancel.store(false);
    g_pending_wipe.store(false);
    g_last_error.clear();
    g_vae_tiling = vaeTiling == JNI_TRUE;
    g_use_tae = (useTae == JNI_TRUE);

    // Cache della classe per il callback di progresso (chiamato dal thread nativo).
    if (g_service_cls) env->DeleteGlobalRef(g_service_cls);
    g_service_cls = static_cast<jclass>(env->NewGlobalRef(cls));
    g_progress_mid = env->GetStaticMethodID(cls, "onNativeProgress",
                                            "(Ljava/lang/String;Ljava/lang/String;JJ)V");
    if (!g_progress_mid) {
        env->ExceptionClear();
        return JNI_FALSE;
    }

    const char* dir = env->GetStringUTFChars(jModelsDir, nullptr);
    const char* dit = env->GetStringUTFChars(jDitFile, nullptr);
    const char* te = env->GetStringUTFChars(jTextEncoderFile, nullptr);
    const char* vision = jVisionFile ? env->GetStringUTFChars(jVisionFile, nullptr) : nullptr;
    const char* vae = env->GetStringUTFChars(jVaeFile, nullptr);
    const char* backend = env->GetStringUTFChars(jBackend, nullptr);
    const char* prefixCache = jPrefixCache ? env->GetStringUTFChars(jPrefixCache, nullptr) : nullptr;

    std::string base = dir ? dir : "";
    std::string ditName = (dit && *dit) ? dit : "qwen-image-2.1-turbo-Q4_K_M.gguf";
    std::string teName = (te && *te) ? te : "Qwen3VL-8B-Instruct-Q4_K_M.gguf";
    std::string visionName = (vision && *vision) ? vision : "";
    std::string vaeName = (vae && *vae) ? vae : "taeqi2_1.safetensors";
    std::string bk = (backend && *backend) ? backend : "cpu";
    std::string pcMode = (prefixCache && *prefixCache) ? prefixCache : "q8_0";

    sd_ctx_opt_t* opt = sd_ctx_opt_create();
    bool ok = opt != nullptr;
    std::string err;
    auto set_s = [&](const char* k, const std::string& v) {
        if (!ok) return;
        sd_status_t st = sd_opt_set_string(opt, k, v.c_str());
        if (st != SD_STATUS_OK) { ok = false; err = std::string("set ") + k + ": " + last_error(); }
    };
    auto set_i = [&](const char* k, int64_t v) {
        if (!ok) return;
        sd_status_t st = sd_opt_set_int(opt, k, v);
        if (st != SD_STATUS_OK) { ok = false; err = std::string("set ") + k + ": " + last_error(); }
    };
    auto set_b = [&](const char* k, bool v) {
        if (!ok) return;
        sd_status_t st = sd_opt_set_bool(opt, k, v);
        if (st != SD_STATUS_OK) { ok = false; err = std::string("set ") + k + ": " + last_error(); }
    };

    set_s("diffusion_model_path", base + "/" + ditName);
    set_s("llm_path", base + "/" + teName);
    if (!visionName.empty()) {
        set_s("llm_vision_path", base + "/" + visionName);
    }
    if (useTae == JNI_TRUE) {
        set_s("taesd_path", base + "/" + vaeName);
        set_b("tae_preview_only", false);
    } else {
        set_s("vae_path", base + "/" + vaeName);
    }
    if (bk == "hexagon" || bk == "HTP0") {
        set_s("backend", "diffusion=HTP0,te=HTP0,vae=HTP0");
    } else {
        set_s("backend", bk);
    }
    set_s("attn_type", "off,diffusion=flash");
    if (pcMode == "off") {
        set_s("model_args", "qwen_image_2_1_prefix_cache=false");
    } else if (pcMode == "q4_0") {
        set_s("model_args", "qwen_image_2_1_prefix_cache_type=q4_0");
    } else {
        set_s("model_args", "qwen_image_2_1_prefix_cache_type=q8_0");
    }
    set_s("segmented_compute", "on");  // Streaming layer-by-layer su GPU mobile (evita picchi monolitici)
    set_b("enable_mmap", true);        // Pesi GGUF in page cache pulita read-only (0 RSS anonima)
    set_b("eager_load", false);        // Carica ogni componente solo nel proprio stadio
    set_b("disable_prefetch", true);   // Non pre-caricare il DiT (4.2 GB) mentre gira il Text Encoder (5 GB)
    if (bk != "cpu" && bk != "hexagon" && bk != "HTP0") {
        // Su Android UMA la VRAM coincide con la RAM: mai duplicare 5 GB in Vulkan DMA-BUF.
        set_s("params_backend", "cpu");
    } else if (lowMem) {
        set_s("params_backend", "cpu");
    }
    char vram_buf[32] = {};
    char ram_buf[32] = {};
    if (maxVramGib > 0.0f && bk != "cpu") {
        std::snprintf(vram_buf, sizeof(vram_buf), "%.2f", static_cast<double>(maxVramGib));
        set_s("max_vram", vram_buf);
    }
    if (maxRamGib > 0.0f) {
        std::snprintf(ram_buf, sizeof(ram_buf), "%.2f", static_cast<double>(maxRamGib));
        set_s("max_ram", ram_buf);
    }
    if (threads > 0) set_i("n_threads", static_cast<int64_t>(threads));
    set_b("run_once", true);  // 3 stadi sequenziali: un componente alla volta in memoria

    LOGI("nativeInit: backend=%s lowMem=%d threads=%d max_vram=%s max_ram=%s segmented=on prefetch=off",
         bk.c_str(), lowMem == JNI_TRUE ? 1 : 0, static_cast<int>(threads),
         vram_buf[0] ? vram_buf : "auto", ram_buf[0] ? ram_buf : "auto");

    if (ok) {
        sd_status_t st = sd_ctx_create(opt, &g_ctx);
        if (st != SD_STATUS_OK || !g_ctx) {
            ok = false;
            err = "sd_ctx_create: " + last_error();
            g_ctx = nullptr;
        }
    }
    if (opt) sd_opt_free(opt);

    if (ok) {
        sd_progress_options_t popts{};
        popts.console_progress = false;
        popts.preview.mode = "none";
        popts.preview.interval = 0;
        popts.preview.denoised = false;
        popts.preview.noisy = false;
        sd_status_t st = sd_ctx_set_progress_callback(g_ctx, progress_cb, nullptr, &popts);
        if (st != SD_STATUS_OK) LOGW("sd_ctx_set_progress_callback: %s", last_error().c_str());
    }
    if (!ok) {
        g_last_error = err;
        LOGE("nativeInit fallito (backend=%s): %s", bk.c_str(), err.c_str());
    }

    env->ReleaseStringUTFChars(jModelsDir, dir);
    env->ReleaseStringUTFChars(jDitFile, dit);
    env->ReleaseStringUTFChars(jTextEncoderFile, te);
    if (vision) env->ReleaseStringUTFChars(jVisionFile, vision);
    env->ReleaseStringUTFChars(jVaeFile, vae);
    env->ReleaseStringUTFChars(jBackend, backend);
    if (prefixCache) env->ReleaseStringUTFChars(jPrefixCache, prefixCache);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localimage_workbench_InferenceService_nativeLastError(JNIEnv* env, jclass) {
    std::string copy;
    {
        std::lock_guard<std::mutex> lock(g_ctx_mutex);
        copy = g_last_error;
    }
    return env->NewStringUTF(copy.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_localimage_workbench_InferenceService_nativeCancel(JNIEnv*, jclass) {
    g_cancel.store(true);
    // Cancellazione cooperativa reale: interrompe la generazione in corso.
    sd_ctx_t* ctx = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_ctx_mutex);
        ctx = g_ctx;
    }
    if (ctx && g_generating.load()) {
        sd_cancel_generation(ctx, SD_CANCEL_ALL);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_localimage_workbench_InferenceService_nativePanicWipe(JNIEnv*, jclass) {
    g_cancel.store(true);
    std::lock_guard<std::mutex> lock(g_ctx_mutex);
    if (g_ctx && g_generating.load()) {
        g_pending_wipe.store(true);
        sd_cancel_generation(g_ctx, SD_CANCEL_ALL);
        return;  // il thread di generazione libera il contesto appena termina
    }
    g_pending_wipe.store(false);
    free_ctx_locked();
}

// ---------------------------------------------------------------- Hexagon / Vulkan probe / seccomp
extern "C" JNIEXPORT void JNICALL
Java_com_localimage_workbench_InferenceService_nativeConfigureAdspPath(JNIEnv* env, jclass, jstring jNativeLibDir) {
    const char* libDir = jNativeLibDir ? env->GetStringUTFChars(jNativeLibDir, nullptr) : nullptr;
    if (libDir && *libDir) {
        std::string path = std::string(libDir) + ";/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp";
        setenv("ADSP_LIBRARY_PATH", path.c_str(), 1);
        LOGI("ADSP_LIBRARY_PATH=%s", path.c_str());
    }
    if (libDir) env->ReleaseStringUTFChars(jNativeLibDir, libDir);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localimage_workbench_InferenceService_nativeProbeHexagon(JNIEnv* env, jclass) {
    std::string result;
#if defined(QWEN_ENABLE_HEXAGON)
    const bool has_fastrpc = (access("/dev/fastrpc-cdsp", F_OK) == 0) || (access("/dev/adsprpc-smd", F_OK) == 0);
    if (!has_fastrpc) {
        result = "hexagon_fallback|FastRPC CDSP non disponibile";
    } else {
        ggml_backend_load_all_once();
        ggml_backend_dev_t dev = ggml_backend_dev_by_name("HTP0");
        if (dev) {
            const char* desc = ggml_backend_dev_description(dev);
            result = std::string("hexagon_ok|HTP0|") + (desc && *desc ? desc : "Qualcomm Hexagon HTP0");
        } else {
            result = "hexagon_fallback|device HTP0 non registrato";
        }
    }
#else
    result = "hexagon_fallback|Hexagon SDK non incluso nella build";
#endif
    LOGI("Hexagon probe: %s", result.c_str());
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_localimage_workbench_InferenceService_nativeProbeVulkan(JNIEnv* env, jclass, jint minMemoryMb) {
    std::string result;
#if defined(QWEN_ENABLE_VULKAN)
    result = probe_vulkan(static_cast<int>(minMemoryMb));
#else
    result = "vulkan_fallback|compilato senza Vulkan";
#endif
    LOGI("Vulkan probe: %s", result.c_str());
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_localimage_workbench_InferenceService_nativeBlockNetwork(JNIEnv*, jclass) {
    bool ok = install_no_network_filter();
    if (ok) LOGI("Seccomp attivo: socket AF_INET/AF_INET6 bloccati nel processo :inference");
    else LOGW("Seccomp non applicato (errno=%d)", errno);
    return ok ? JNI_TRUE : JNI_FALSE;
}

// ---------------------------------------------------------------- generazione
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_localimage_workbench_InferenceService_nativeGenerate(
    JNIEnv* env, jclass,
    jstring jPrompt, jstring jNegative, jint width, jint height, jint steps,
    jlong seed, jfloat cfg, jobjectArray jRefPixels, jintArray jRefDims,
    jbyteArray jMaskPixels, jint maskW, jint maskH, jfloat strength) {
    sd_ctx_t* ctx = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_ctx_mutex);
        if (!g_ctx || g_generating.load()) return nullptr;
        ctx = g_ctx;
        g_generating.store(true);
        g_cancel.store(false);
        g_last_error.clear();
        sd_cancel_generation(ctx, SD_CANCEL_RESET);
    }

    const char* prompt = env->GetStringUTFChars(jPrompt, nullptr);
    const char* negative = jNegative ? env->GetStringUTFChars(jNegative, nullptr) : nullptr;

    sd_img_gen_opt_t* opt = sd_img_gen_opt_create();
    bool ok = opt != nullptr;
    std::string err;
    auto set_s = [&](const char* k, const std::string& v) {
        if (!ok) return;
        if (sd_opt_set_string(opt, k, v.c_str()) != SD_STATUS_OK) {
            ok = false; err = std::string("set ") + k + ": " + last_error();
        }
    };
    auto set_i = [&](const char* k, int64_t v) {
        if (!ok) return;
        if (sd_opt_set_int(opt, k, v) != SD_STATUS_OK) {
            ok = false; err = std::string("set ") + k + ": " + last_error();
        }
    };
    auto set_f = [&](const char* k, double v) {
        if (!ok) return;
        if (sd_opt_set_float(opt, k, v) != SD_STATUS_OK) {
            ok = false; err = std::string("set ") + k + ": " + last_error();
        }
    };
    auto set_b = [&](const char* k, bool v) {
        if (!ok) return;
        if (sd_opt_set_bool(opt, k, v) != SD_STATUS_OK) {
            ok = false; err = std::string("set ") + k + ": " + last_error();
        }
    };

    set_s("prompt", prompt ? prompt : "");
    if (negative && *negative) set_s("negative_prompt", negative);
    set_i("width", width);
    set_i("height", height);
    set_i("seed", static_cast<int64_t>(seed));
    set_i("sample.steps", steps);
    set_s("sample.method", "euler");
    set_f("sample.guidance.txt_cfg", static_cast<double>(cfg));
    if (steps == 8) {
        const float sigmas[] = {1.0f, 0.978453f, 0.95418f, 0.926626f, 0.89508f,
                                0.845148f, 0.704534f, 0.414568f, 0.0f};
        if (ok && sd_opt_set_floats(opt, "sample.sigmas", sigmas, 9) != SD_STATUS_OK) {
            ok = false; err = "set sample.sigmas: " + last_error();
        }
    }
    const bool enable_tiling = g_vae_tiling && !g_use_tae && (width > 384 || height > 384);
    set_b("vae_tiling.enabled", enable_tiling);
    if (ok && enable_tiling) {
        set_i("vae_tiling.tile_size_w", 256);
        set_i("vae_tiling.tile_size_h", 256);
    }
    if (prompt) env->ReleaseStringUTFChars(jPrompt, prompt);
    if (negative) env->ReleaseStringUTFChars(jNegative, negative);

    // Riferimenti per l'editor (1-3 immagini): RGBA interleaved in RAM, U8 [4,W,H].
    const bool has_mask = (jMaskPixels != nullptr && maskW > 0 && maskH > 0);
    std::vector<uint8_t> init_rgb;
    int init_w = 0, init_h = 0;

    std::vector<const sd_tensor_t*> ref_handles;
    if (ok && jRefPixels && jRefDims) {
        const jsize n = env->GetArrayLength(jRefPixels);
        const jsize dims_n = env->GetArrayLength(jRefDims);
        std::vector<jint> dims;
        if (dims_n >= n * 2 && dims_n > 0) {
            dims.resize(static_cast<size_t>(dims_n));
            env->GetIntArrayRegion(jRefDims, 0, dims_n, dims.data());
        }
        for (jsize i = 0; i < n && i < 3 && static_cast<size_t>(i * 2 + 1) < dims.size(); ++i) {
            jint rw = dims[static_cast<size_t>(i * 2)];
            jint rh = dims[static_cast<size_t>(i * 2 + 1)];
            if (rw <= 0 || rh <= 0) continue;
            jobject jbytes = env->GetObjectArrayElement(jRefPixels, i);
            if (!jbytes) continue;
            auto* arr = static_cast<jbyteArray>(jbytes);
            const jsize len = env->GetArrayLength(arr);
            const size_t expected = static_cast<size_t>(rw) * static_cast<size_t>(rh) * 4;
            if (static_cast<size_t>(len) == expected) {
                std::vector<uint8_t> rgba(expected);
                env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte*>(rgba.data()));
                if (i == 0 && has_mask) {
                    const size_t px = static_cast<size_t>(rw) * static_cast<size_t>(rh);
                    init_rgb.resize(px * 3);
                    for (size_t k = 0; k < px; ++k) {
                        init_rgb[3 * k + 0] = rgba[4 * k + 0];
                        init_rgb[3 * k + 1] = rgba[4 * k + 1];
                        init_rgb[3 * k + 2] = rgba[4 * k + 2];
                    }
                    init_w = rw;
                    init_h = rh;
                }
                int64_t shape[3] = {4, rw, rh};
                sd_tensor_t* t = sd_tensor_create(SD_TENSOR_U8, 3, shape, rgba.data(), rgba.size());
                wipe(rgba.data(), rgba.size());
                if (t) ref_handles.push_back(t);
                else err = "sd_tensor_create ref: " + last_error();
            } else {
                LOGW("ref image %d: dimensione buffer errata (%d != %zu)", i, len, expected);
            }
            env->DeleteLocalRef(jbytes);
        }
        if (ok && !ref_handles.empty()) {
            if (sd_opt_set_tensors(opt, "ref_images", ref_handles.data(), ref_handles.size()) != SD_STATUS_OK) {
                ok = false; err = "set ref_images: " + last_error();
            }
        }
    }
    for (const sd_tensor_t* t : ref_handles) sd_tensor_free(const_cast<sd_tensor_t*>(t));
    ref_handles.clear();

    // Inpainting con maschera disegnata in RAM: init_image (RGB [3,W,H]) + mask_image (L [1,W,H]).
    if (ok && has_mask && !init_rgb.empty() && init_w > 0 && init_h > 0) {
        const size_t expected_mask = static_cast<size_t>(maskW) * static_cast<size_t>(maskH);
        const jsize mask_len = env->GetArrayLength(jMaskPixels);
        if (static_cast<size_t>(mask_len) == expected_mask) {
            int64_t init_shape[3] = {3, init_w, init_h};
            sd_tensor_t* init_t = sd_tensor_create(SD_TENSOR_U8, 3, init_shape, init_rgb.data(), init_rgb.size());
            if (init_t) {
                if (sd_opt_set_tensor(opt, "init_image", init_t) != SD_STATUS_OK) {
                    ok = false; err = "set init_image: " + last_error();
                }
                sd_tensor_free(init_t);
            }
            std::vector<uint8_t> mask_buf(expected_mask);
            env->GetByteArrayRegion(jMaskPixels, 0, mask_len, reinterpret_cast<jbyte*>(mask_buf.data()));
            int64_t mask_shape[3] = {1, maskW, maskH};
            sd_tensor_t* mask_t = sd_tensor_create(SD_TENSOR_U8, 3, mask_shape, mask_buf.data(), mask_buf.size());
            wipe(mask_buf.data(), mask_buf.size());
            if (mask_t) {
                if (ok && sd_opt_set_tensor(opt, "mask_image", mask_t) != SD_STATUS_OK) {
                    ok = false; err = "set mask_image: " + last_error();
                }
                sd_tensor_free(mask_t);
            }
            double s = static_cast<double>(strength);
            if (s < 0.05) s = 0.05;
            if (s > 1.0) s = 1.0;
            set_f("strength", s);
        } else {
            LOGW("mask_image: dimensione errata (%d != %zu)", mask_len, expected_mask);
        }
    }
    if (!init_rgb.empty()) wipe(init_rgb.data(), init_rgb.size());

    sd_result_t* result = nullptr;
    sd_status_t st = SD_STATUS_GENERATION_FAILED;
    if (ok && !g_cancel.load()) {
        st = sd_generate_image(ctx, opt, &result);
        if (st != SD_STATUS_OK) err = last_error();
    }
    if (opt) sd_opt_free(opt);

    jbyteArray out = nullptr;
    if (ok && st == SD_STATUS_OK && result && !g_cancel.load()) {
        const sd_tensor_t* img = sd_result_get_image(result, 0);
        if (img && sd_tensor_type(img) == SD_TENSOR_U8 && sd_tensor_rank(img) == 3) {
            const int64_t c = sd_tensor_dim(img, 0);
            const int64_t w = sd_tensor_dim(img, 1);
            const int64_t h = sd_tensor_dim(img, 2);
            const uint8_t* data = static_cast<const uint8_t*>(sd_tensor_data(img));
            const size_t px = static_cast<size_t>(w) * static_cast<size_t>(h);
            if (data && c >= 1 && c <= 4 && w > 0 && h > 0 &&
                px <= (static_cast<size_t>(INT32_MAX - 8) / 4)) {
                out = env->NewByteArray(static_cast<jsize>(8 + px * 4));
                if (out) {
                    const uint32_t uw = static_cast<uint32_t>(w);
                    const uint32_t uh = static_cast<uint32_t>(h);
                    const uint8_t hdr[8] = {
                        static_cast<uint8_t>((uw >> 24) & 0xff), static_cast<uint8_t>((uw >> 16) & 0xff),
                        static_cast<uint8_t>((uw >> 8) & 0xff), static_cast<uint8_t>(uw & 0xff),
                        static_cast<uint8_t>((uh >> 24) & 0xff), static_cast<uint8_t>((uh >> 16) & 0xff),
                        static_cast<uint8_t>((uh >> 8) & 0xff), static_cast<uint8_t>(uh & 0xff),
                    };
                    env->SetByteArrayRegion(out, 0, 8, reinterpret_cast<const jbyte*>(hdr));
                    // I tensori immagine sono packed U8 [C,W,H] con canali interleaved (RGBA per pixel).
                    std::vector<uint8_t> rgba(px * 4);
                    for (size_t i = 0; i < px; ++i) {
                        if (c == 4) {
                            rgba[4 * i + 0] = data[4 * i + 0];
                            rgba[4 * i + 1] = data[4 * i + 1];
                            rgba[4 * i + 2] = data[4 * i + 2];
                            rgba[4 * i + 3] = data[4 * i + 3];
                        } else if (c == 3) {
                            rgba[4 * i + 0] = data[3 * i + 0];
                            rgba[4 * i + 1] = data[3 * i + 1];
                            rgba[4 * i + 2] = data[3 * i + 2];
                            rgba[4 * i + 3] = 255;
                        } else {
                            const uint8_t g = data[i * static_cast<size_t>(c)];
                            rgba[4 * i + 0] = g;
                            rgba[4 * i + 1] = g;
                            rgba[4 * i + 2] = g;
                            rgba[4 * i + 3] = 255;
                        }
                    }
                    env->SetByteArrayRegion(out, 8, static_cast<jsize>(rgba.size()),
                                            reinterpret_cast<const jbyte*>(rgba.data()));
                    wipe(rgba.data(), rgba.size());
                }
            }
        }
    } else if (!g_cancel.load() && st != SD_STATUS_CANCELLED) {
        {
            std::lock_guard<std::mutex> lock(g_ctx_mutex);
            g_last_error = err;
        }
        LOGE("nativeGenerate fallito: status=%d %s", static_cast<int>(st), err.c_str());
    }

    if (result) sd_result_free(result);
    {
        std::lock_guard<std::mutex> lock(g_ctx_mutex);
        g_generating.store(false);
        if (g_pending_wipe.exchange(false)) {
            free_ctx_locked();
        }
    }
    return out;
}
