package com.localimage.workbench

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

/** Dettaglio reale dell'ultima terminazione del processo isolato :inference. */
data class InferenceExitReport(
    val reasonCode: Int,
    val isLowMemory: Boolean,
    val isNativeCrash: Boolean,
    val signalName: String?,
    val rssMb: Long,
    val description: String,
    val timestamp: Long,
    val crashHint: String? = null,
)

/** Rilevamento e diagnostica reale delle terminazioni del processo :inference (lmkd vs crash nativo). */
object ProcessHealth {
    private const val MAX_TRACE_BYTES = 256 * 1024

    private val GENERIC_LIBS = setOf(
        "libc.so", "libart.so", "libandroid_runtime.so", "libbinder.so", "libutils.so",
        "libcutils.so", "libbase.so", "liblog.so", "libm.so", "libdl.so", "libz.so",
        "libhwui.so", "libgui.so", "libui.so", "libstdc++.so", "libc++.so", "libc++_shared.so",
    )

    /** Decodifica il numero di segnale POSIX in nome leggibile (funzione pura testabile). */
    fun decodeSignal(status: Int): String = when (status) {
        4 -> "SIGILL"
        6 -> "SIGABRT"
        7 -> "SIGBUS"
        9 -> "SIGKILL"
        11 -> "SIGSEGV"
        15 -> "SIGTERM"
        31 -> "SIGSYS"
        else -> if (status > 0) "SIG($status)" else "exit($status)"
    }

    /**
     * Estrae in RAM (senza scrivere su disco) il nome della libreria nativa (.so) e l'eventuale
     * simbolo principale dal tombstone Android (protobuf API 31+ o testo). Funzione pura testabile.
     */
    fun extractCrashHint(traceBytes: ByteArray): String? {
        if (traceBytes.isEmpty()) return null
        val tokens = ArrayList<String>(64)
        val sb = StringBuilder(64)
        for (b in traceBytes) {
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) {
                sb.append(c.toChar())
            } else if (sb.length >= 4) {
                tokens.add(sb.toString())
                sb.setLength(0)
            } else {
                sb.setLength(0)
            }
        }
        if (sb.length >= 4) tokens.add(sb.toString())

        val libRegex = Regex("""([A-Za-z0-9._+-]+\.so)""")
        val symRegex = Regex("""(ggml_[A-Za-z0-9_]+|vk[A-Z][A-Za-z0-9_]+|sd_[a-z][A-Za-z0-9_]+|Java_com_localimage_[A-Za-z0-9_]+)""")

        var bestLib: String? = null
        var bestLibPriority = -1
        var bestSym: String? = null

        for (tok in tokens) {
            if (bestSym == null) {
                symRegex.find(tok)?.let { bestSym = it.groupValues[1].take(40) }
            }
            val m = libRegex.find(tok) ?: continue
            val name = m.groupValues[1]
            if (name in GENERIC_LIBS) continue
            val lower = name.lowercase()
            val prio = when {
                "vulkan" in lower || "adreno" in lower || "mali" in lower || "xclipse" in lower || "powervr" in lower -> 30
                "qwen21_sd" in lower || "stable-diffusion" in lower || "ggml" in lower -> 20
                "libomp" in lower -> 15
                else -> 5
            }
            if (prio > bestLibPriority) {
                bestLibPriority = prio
                bestLib = name
            }
        }

        return when {
            bestLib != null && bestSym != null -> "$bestLib · $bestSym"
            bestLib != null -> bestLib
            bestSym != null -> bestSym
            else -> null
        }?.take(72)
    }

    /**
     * Recupera il motivo reale dell'ultima uscita del processo `:inference` successiva a [sinceMs].
     * Distingue un vero kill `REASON_LOW_MEMORY` (lmkd) da un crash nativo del driver/motore (`REASON_CRASH_NATIVE`).
     */
    fun latestInferenceExit(context: Context, sinceMs: Long): InferenceExitReport? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val reasons = try {
            am.getHistoricalProcessExitReasons(context.packageName, 0, 16)
        } catch (_: Exception) {
            return null
        }
        val inferenceProcess = context.packageName + ":inference"
        val match = reasons.firstOrNull {
            it.processName == inferenceProcess && it.timestamp >= sinceMs - 1000L
        } ?: return null

        val reason = match.reason
        val isLmk = reason == ApplicationExitInfo.REASON_LOW_MEMORY
        val isNative = reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            reason == ApplicationExitInfo.REASON_SIGNALED
        val sig = if (isNative || match.status > 0) decodeSignal(match.status) else null
        val rssMb = (match.rss / 1024L).coerceAtLeast(0L)
        val hint = if (isNative) {
            runCatching {
                match.traceInputStream?.use { input ->
                    val buf = ByteArray(MAX_TRACE_BYTES)
                    var offset = 0
                    while (offset < buf.size) {
                        val n = input.read(buf, offset, buf.size - offset)
                        if (n <= 0) break
                        offset += n
                    }
                    val slice = if (offset == buf.size) buf else buf.copyOf(offset)
                    val parsed = extractCrashHint(slice)
                    buf.fill(0)
                    slice.fill(0)
                    parsed
                }
            }.getOrNull()
        } else {
            null
        }
        val desc = match.description?.takeIf { it.isNotBlank() }
            ?: when (reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory (lmkd)"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash (${sig ?: match.status})"
                ApplicationExitInfo.REASON_SIGNALED -> "signaled (${sig ?: match.status})"
                ApplicationExitInfo.REASON_CRASH -> "runtime crash"
                ApplicationExitInfo.REASON_ANR -> "ANR"
                else -> "reason=$reason"
            }

        return InferenceExitReport(
            reasonCode = reason,
            isLowMemory = isLmk,
            isNativeCrash = isNative,
            signalName = sig,
            rssMb = rssMb,
            description = desc,
            timestamp = match.timestamp,
            crashHint = hint,
        )
    }

    /**
     * true se, dopo l'ultimo controllo salvato, il sistema ha terminato il processo :inference
     * per memoria esaurita (ApplicationExitInfo.REASON_LOW_MEMORY).
     */
    fun consumeLmkdExit(context: Context, now: Long = System.currentTimeMillis()): Boolean {
        val settings = Settings(context)
        val last = settings.lastLmkdCheck
        settings.lastLmkdCheck = now
        if (last == 0L) return false  // primo avvio: ignora lo storico precedente
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val reasons = try {
            am.getHistoricalProcessExitReasons(context.packageName, 0, 32)
        } catch (_: Exception) {
            return false
        }
        val inferenceProcess = context.packageName + ":inference"
        return reasons.any {
            it.processName == inferenceProcess &&
                it.reason == ApplicationExitInfo.REASON_LOW_MEMORY &&
                it.timestamp > last
        }
    }
}
