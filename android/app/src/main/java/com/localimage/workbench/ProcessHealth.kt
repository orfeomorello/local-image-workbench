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
)

/** Rilevamento e diagnostica reale delle terminazioni del processo :inference (lmkd vs crash nativo). */
object ProcessHealth {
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
