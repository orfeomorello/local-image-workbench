package com.localimage.workbench

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Job WorkManager per lo sweep TTL del Vault: elimina chiavi e ciphertext delle immagini
 * scadute anche se l'app e' chiusa (il job e' persistito dal sistema).
 */
class VaultTtlWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val vault = Vault(applicationContext)
            vault.sweepExpired()
            if (!vault.hasExpiringEntries()) {
                VaultSweeper.cancelPeriodic(applicationContext)
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

object VaultSweeper {
    const val PERIODIC_WORK = "vault_ttl_sweep_periodic"

    /** Sweep periodico (minimo WorkManager: 15 minuti) attivo solo se esistono immagini con TTL. */
    fun schedulePeriodic(context: Context) {
        val req = PeriodicWorkRequestBuilder<VaultTtlWorker>(15, TimeUnit.MINUTES).build()
        runCatching {
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC_WORK, ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }

    /** Disattiva lo sweep periodico quando non ci sono voci con scadenza (0 wakeup a riposo). */
    fun cancelPeriodic(context: Context) {
        runCatching {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK)
        }
    }

    /** Sincronizza lo sweep periodico con la presenza effettiva di voci con TTL nel Vault. */
    fun syncPeriodic(context: Context, hasExpiring: Boolean) {
        if (hasExpiring) schedulePeriodic(context) else cancelPeriodic(context)
    }

    /** Sweep puntuale alla scadenza di una singola immagine salvata con TTL. */
    fun scheduleOneShot(context: Context, id: String, delaySeconds: Long) {
        if (delaySeconds <= 0) return
        val req = OneTimeWorkRequestBuilder<VaultTtlWorker>()
            .setInitialDelay(delaySeconds + 1, TimeUnit.SECONDS)
            .build()
        runCatching {
            WorkManager.getInstance(context)
                .enqueueUniqueWork("vault_ttl_$id", ExistingWorkPolicy.REPLACE, req)
        }
    }
}
