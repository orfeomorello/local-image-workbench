package com.localimage.workbench

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

/** Rilevamento dei termini del processo :inference da parte del sistema (lmkd / OOM). */
object ProcessHealth {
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
