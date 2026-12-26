package com.localimage.workbench

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

/** Livello del profilo hardware: Top (>=16 GB), Medio (>=12 GB), Entry (>=8 GB), Non supportato. */
enum class Tier(val label: String) {
    TOP("Top"),
    MID("Medio"),
    ENTRY("Entry"),
    UNSUPPORTED("Non supportato");

    companion object {
        fun fromLabel(label: String?): Tier? = entries.firstOrNull { it.label == label }
    }
}

data class HardwareProfile(
    val tier: Tier,
    val ramGb: Int,
    val vulkan: Boolean,
    val vulkan12: Boolean = vulkan,
    val hexagon: Boolean,
    val ditFile: String,
    val ditStandardFile: String,
    val textEncoderFile: String,
    val visionEncoderFile: String,
    val vaeFile: String,
    val taeFile: String,
    val resolution: Int,
    val steps: Int,
    val vaeTiling: Boolean,
    val lowMem: Boolean,
    val threads: Int,
    val prefixCacheMode: String = "q8_0",
    val warning: String? = null,
) {
    val name: String get() = tier.label

    /** Etichetta dell'override da persistere dopo un downgrade (null per il profilo Top). */
    val overrideLabel: String?
        get() = when {
            tier == Tier.TOP -> null
            tier == Tier.UNSUPPORTED -> Tier.UNSUPPORTED.label
            tier == Tier.ENTRY && resolution <= ENTRY_MIN_RESOLUTION -> OVERRIDE_ENTRY_256
            else -> tier.label
        }

    companion object {
        const val OVERRIDE_ENTRY_256 = "Entry256"
        const val ENTRY_MIN_RESOLUTION = 256
    }
}

object HardwareProfiler {
    const val TURBO_DIT = "qwen-image-2.1-turbo-Q4_K_M.gguf"
    const val STANDARD_DIT = "qwen_image_2.1_Q4_K_M.gguf"
    const val TEXT_ENCODER_Q4 = "Qwen3VL-8B-Instruct-Q4_K_M.gguf"
    const val TEXT_ENCODER_Q3 = "Qwen3-VL-8B-Instruct-Q3_K_M.gguf"
    const val TEXT_ENCODER_W4A8 = "qwen3vl_8b_w4a8.safetensors"
    const val TEXT_ENCODER_VISION = "mmproj-Qwen3VL-8B-Instruct-F16.gguf"
    const val TEXT_ENCODER = TEXT_ENCODER_Q4
    const val FULL_VAE = "qwen_image_2.1_vae_bf16.safetensors"
    const val TAE = "taeqi2_1.safetensors"

    private const val GB = 1024L * 1024L * 1024L
    private const val VULKAN_VERSION_1_2 = 0x00402000 // VK_MAKE_VERSION(1, 2, 0)

    /**
     * Converte `totalMem` (che su Android esclude ~0.7-1.2 GB riservati a modem/GPU/TrustZone)
     * nella classe nominale di RAM del dispositivo (es. 11.1 GB -> 12 GB, 7.3 GB -> 8 GB).
     */
    fun nominalRamGb(totalBytes: Long): Int {
        val gib = totalBytes.toDouble() / GB.toDouble()
        return when {
            gib >= 21.0 -> 24
            gib >= 14.2 -> 16
            gib >= 10.2 -> 12
            gib >= 6.5 -> 8
            else -> gib.toInt().coerceAtLeast(0)
        }
    }

    /**
     * Calcola budget conservativi `(maxVramGib, maxRamGib)` in GiB per dispositivi Android UMA.
     * Lascia sempre ~2.4 GiB liberi al sistema operativo per prevenire kill di lmkd.
     */
    fun memoryBudgetsGib(availMb: Long): Pair<Float, Float> {
        val availGib = (availMb / 1024f).coerceAtLeast(0f)
        val usable = (availGib - 2.4f).coerceAtLeast(1.2f)
        val maxVramGib = (usable * 0.35f).coerceIn(0.85f, 2.50f)
        val maxRamGib = (usable * 0.55f).coerceIn(1.10f, 4.00f)
        return maxVramGib to maxRamGib
    }

    /**
     * Determina il numero ottimale di thread CPU evitando i core LITTLE (es. Cortex-A55)
     * che rallentano le barriere OpenMP sui SoC big.LITTLE (es. Dimensity 8200: 4xA78 + 4xA55 -> 4 thread).
     */
    fun performanceCoreCount(maxFreqsKhz: List<Long>, totalCores: Int): Int {
        val valid = maxFreqsKhz.filter { it > 0L }
        if (valid.size >= 2) {
            val maxFreq = valid.max()
            val minFreq = valid.min()
            if (minFreq < (maxFreq * 0.85).toLong()) {
                val threshold = (maxFreq * 0.72).toLong()
                val bigCount = valid.count { it >= threshold }
                if (bigCount in 1..6) {
                    return bigCount.coerceIn(2, 6)
                }
            }
        }
        return (totalCores / 2).coerceIn(2, 4)
    }

    private fun detectPerformanceThreads(): Int {
        val total = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val freqs = (0 until total).mapNotNull { idx ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$idx/cpufreq/cpuinfo_max_freq")
                    .takeIf { it.isFile }
                    ?.readText()
                    ?.trim()
                    ?.toLongOrNull()
            }.getOrNull()
        }
        return performanceCoreCount(freqs, total)
    }

    /** Rilevamento reale del dispositivo. Applica l'eventuale override salvato dopo un OOM/lmkd. */
    fun detect(context: Context): HardwareProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mem)
        val ramGb = nominalRamGb(mem.totalMem)
        val pm = context.packageManager
        val vulkan = pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
        val vulkan12 = vulkan && pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, VULKAN_VERSION_1_2)
        val hexagon = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MANUFACTURER.equals("Qualcomm", ignoreCase = true) ||
                Build.SOC_MODEL.startsWith("SM", ignoreCase = true)
        } else {
            Build.HARDWARE.equals("qcom", ignoreCase = true) ||
                Build.BOARD.startsWith("sm8", ignoreCase = true) ||
                Build.BOARD.startsWith("kona", ignoreCase = true) ||
                Build.BOARD.startsWith("lahaina", ignoreCase = true)
        }
        val threads = detectPerformanceThreads()
        val base = profileFor(ramGb, vulkan, hexagon, threads, vulkan12)
        val override = Settings(context).profileOverride
        return applyOverrideChain(base, override)
    }

    /** Profilo consigliato in base a RAM, Vulkan e Hexagon (funzione pura, testabile su JVM). */
    fun profileFor(
        ramGb: Int,
        vulkan: Boolean,
        hexagon: Boolean,
        threads: Int = 4,
        vulkan12: Boolean = vulkan,
    ): HardwareProfile {
        val t = threads.coerceAtLeast(1)
        return when {
            ramGb >= 16 -> HardwareProfile(
                tier = Tier.TOP, ramGb = ramGb, vulkan = vulkan, vulkan12 = vulkan12, hexagon = hexagon,
                ditFile = TURBO_DIT, ditStandardFile = STANDARD_DIT,
                textEncoderFile = TEXT_ENCODER_Q4, visionEncoderFile = TEXT_ENCODER_VISION,
                vaeFile = FULL_VAE, taeFile = TAE,
                resolution = 384, steps = 4, vaeTiling = true, lowMem = false, threads = t,
                prefixCacheMode = "q8_0",
            )
            ramGb >= 12 -> HardwareProfile(
                tier = Tier.MID, ramGb = ramGb, vulkan = vulkan, vulkan12 = vulkan12, hexagon = hexagon,
                ditFile = TURBO_DIT, ditStandardFile = STANDARD_DIT,
                textEncoderFile = TEXT_ENCODER_Q4, visionEncoderFile = TEXT_ENCODER_VISION,
                vaeFile = FULL_VAE, taeFile = TAE,
                resolution = 320, steps = 4, vaeTiling = true, lowMem = true, threads = t,
                prefixCacheMode = "q4_0",
            )
            ramGb >= 8 -> HardwareProfile(
                tier = Tier.ENTRY, ramGb = ramGb, vulkan = vulkan, vulkan12 = vulkan12, hexagon = hexagon,
                ditFile = TURBO_DIT, ditStandardFile = STANDARD_DIT,
                textEncoderFile = TEXT_ENCODER_Q3, visionEncoderFile = TEXT_ENCODER_VISION,
                vaeFile = TAE, taeFile = TAE,
                resolution = 256, steps = 4, vaeTiling = true, lowMem = true, threads = t,
                prefixCacheMode = "off",
                warning = "Profilo Entry (8 GB): usa Qwen3-VL-8B Q3_K_M + TAEQI2.1 + mmap (prefix cache disattivato). Per l'Editor immagini serve anche mmproj.",
            )
            else -> HardwareProfile(
                tier = Tier.UNSUPPORTED, ramGb = ramGb, vulkan = vulkan, vulkan12 = vulkan12, hexagon = hexagon,
                ditFile = "", ditStandardFile = "",
                textEncoderFile = "", visionEncoderFile = "",
                vaeFile = "", taeFile = "",
                resolution = 256, steps = 4, vaeTiling = true, lowMem = true, threads = t,
                prefixCacheMode = "off",
                warning = "Meno di 8 GB di RAM: richiesto fallback a modello 2B-3B o dispositivo diverso.",
            )
        }
    }

    /** Applica un override salvato ("Medio", "Entry", "Entry256", "Non supportato") al profilo rilevato. */
    fun applyOverride(base: HardwareProfile, override: String?): HardwareProfile {
        if (override == null) return base
        val threads = base.threads
        val forced = when (override) {
            HardwareProfile.OVERRIDE_ENTRY_256 -> profileFor(8, base.vulkan, base.hexagon, threads, base.vulkan12)
                .copy(resolution = HardwareProfile.ENTRY_MIN_RESOLUTION, steps = 4, vaeTiling = true, lowMem = true)
            else -> {
                val tier = Tier.fromLabel(override) ?: return base
                if (tier == Tier.UNSUPPORTED) return profileFor(0, base.vulkan, base.hexagon, threads, base.vulkan12)
                // Costruisce il profilo del tier richiesto mantenendo i dati reali del dispositivo.
                val syntheticRam = when (tier) {
                    Tier.TOP -> 16
                    Tier.MID -> 12
                    Tier.ENTRY -> 8
                    Tier.UNSUPPORTED -> 0
                }
                profileFor(syntheticRam, base.vulkan, base.hexagon, threads, base.vulkan12).copy(ramGb = base.ramGb)
            }
        }
        // Non si torna mai a un profilo migliore di quello rilevato dal dispositivo.
        return if (rank(forced) <= rank(base)) forced else base
    }

    /** Applica la catena di downgrade Top -> Medio -> Entry -> Entry 256. */
    fun applyOverrideChain(base: HardwareProfile, override: String?): HardwareProfile {
        var p = base
        when (override) {
            HardwareProfile.OVERRIDE_ENTRY_256 -> {
                p = applyOverride(base, Tier.ENTRY.label)
                p = applyOverride(p, HardwareProfile.OVERRIDE_ENTRY_256)
            }
            "Entry" -> p = applyOverride(base, Tier.ENTRY.label)
            "Medio" -> p = applyOverride(base, Tier.MID.label)
        }
        return p
    }

    private fun rank(p: HardwareProfile): Int = when (p.tier) {
        Tier.TOP -> 30
        Tier.MID -> 20
        Tier.ENTRY -> if (p.resolution <= HardwareProfile.ENTRY_MIN_RESOLUTION) 5 else 10
        Tier.UNSUPPORTED -> 0
    }

    /**
     * Downgrade automatico dopo OOM/lmkd:
     * Top -> Medio, Medio -> Entry (TAEQI2.1 + tiling + lowMem), Entry -> Entry a 256 px, poi null.
     */
    fun downgrade(profile: HardwareProfile): HardwareProfile? {
        val t = profile.threads
        return when {
            profile.tier == Tier.TOP ->
                profileFor(12, profile.vulkan, profile.hexagon, t, profile.vulkan12).copy(ramGb = profile.ramGb)
            profile.tier == Tier.MID ->
                profileFor(8, profile.vulkan, profile.hexagon, t, profile.vulkan12).copy(ramGb = profile.ramGb)
            profile.tier == Tier.ENTRY && profile.resolution > HardwareProfile.ENTRY_MIN_RESOLUTION ->
                profile.copy(
                    resolution = HardwareProfile.ENTRY_MIN_RESOLUTION,
                    steps = 4,
                    vaeTiling = true,
                    lowMem = true,
                )
            else -> null
        }
    }

    /** Applica `times` downgrade consecutivi (usato al riavvio dopo exit reason REASON_LOW_MEMORY). */
    fun downgraded(profile: HardwareProfile, times: Int): HardwareProfile {
        var p = profile
        repeat(times) { p = downgrade(p) ?: return p }
        return p
    }

    /** Riduce i thread di calcolo (gestione termica SEVERE/CRITICAL). */
    fun withThreads(profile: HardwareProfile, threads: Int): HardwareProfile =
        profile.copy(threads = threads.coerceIn(1, profile.threads))

    /** Thread effettivi in base allo stato termico: >= SEVERE dimezza, CRITICAL usa 1 thread. */
    fun threadsForThermal(profile: HardwareProfile, thermalStatus: Int): Int = when {
        thermalStatus >= 4 -> 1          // PowerManager.THERMAL_STATUS_CRITICAL
        thermalStatus >= 3 -> (profile.threads / 2).coerceAtLeast(1)  // THERMAL_STATUS_SEVERE
        else -> profile.threads
    }

    /** Lettura istantanea della RAM libera e totale del dispositivo. */
    fun currentRam(context: Context): RamSnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mem)
        val mb = 1024L * 1024L
        return RamSnapshot(
            availMb = (mem.availMem / mb).coerceAtLeast(0L),
            totalMb = (mem.totalMem / mb).coerceAtLeast(1L),
            lowMemory = mem.lowMemory,
        )
    }

    /** Stima dei secondi rimanenti durante il campionamento (null se non calcolabile). */
    fun estimateRemainingSeconds(elapsedMs: Long, completed: Long, total: Long): Long? {
        if (elapsedMs <= 0L || completed <= 0L || total <= 0L || completed >= total) return null
        val msPerStep = elapsedMs.toDouble() / completed.toDouble()
        return ((msPerStep * (total - completed)) / 1000.0).toLong().coerceAtLeast(1L)
    }
}

data class RamSnapshot(val availMb: Long, val totalMb: Long, val lowMemory: Boolean)

data class BackendCandidate(val id: String, val badge: String, val detail: String)

/** Pianificatore puro della catena di acceleratori: NPU Hexagon HTP0 -> GPU Vulkan -> CPU. */
object BackendChain {
    fun plan(
        hexagonProbe: String,
        vulkanProbe: String,
        threads: Int,
        forceCpu: Boolean = false,
    ): Pair<List<BackendCandidate>, List<String>> {
        val candidates = ArrayList<BackendCandidate>(3)
        val notes = ArrayList<String>(2)

        if (forceCpu) {
            notes += "CPU safe mode"
            candidates += BackendCandidate("cpu", "CPU · ${threads}T", "CPU ($threads threads)")
            return candidates to notes
        }

        if (hexagonProbe.startsWith("hexagon_ok|")) {
            val parts = hexagonProbe.split('|')
            val name = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "HTP0"
            val desc = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: name
            candidates += BackendCandidate("hexagon", "NPU · Hexagon $name", desc)
        } else {
            val reason = hexagonProbe.substringAfter("hexagon_fallback|", "non disponibile")
            notes += "NPU: $reason"
        }

        if (vulkanProbe.startsWith("vulkan_ok|")) {
            val parts = vulkanProbe.split('|')
            val gpuName = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "Vulkan"
            val budgetMb = parts.getOrNull(3)?.takeIf { it.isNotBlank() } ?: "?"
            candidates += BackendCandidate("vulkan", "GPU · Vulkan", "$gpuName ($budgetMb MB)")
        } else {
            val reason = vulkanProbe.substringAfter("vulkan_fallback|", "non disponibile")
            notes += "Vulkan: $reason"
        }

        candidates += BackendCandidate("cpu", "CPU · ${threads}T", "CPU ($threads threads)")
        return candidates to notes
    }
}
