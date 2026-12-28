package com.localimage.workbench

import android.content.Context
import android.content.SharedPreferences

/** Preferenze persistenti dell'app (licenza, rete, airgap, lingua, Vault, override profilo). */
class Settings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Accettazione esplicita e persistita della Qwen Research License. */
    var licenseAccepted: Boolean
        get() = prefs.getBoolean(KEY_LICENSE, false)
        set(v) = prefs.edit().putBoolean(KEY_LICENSE, v).apply()

    /** true = download solo su rete non a consumo (Wi-Fi); false = consente anche la rete mobile. */
    var wifiOnly: Boolean
        get() = prefs.getBoolean(KEY_WIFI_ONLY, true)
        set(v) = prefs.edit().putBoolean(KEY_WIFI_ONLY, v).apply()

    /** Modalita' airgap: blocca ogni download (import solo offline via SAF). */
    var airgap: Boolean
        get() = prefs.getBoolean(KEY_AIRGAP, false)
        set(v) = prefs.edit().putBoolean(KEY_AIRGAP, v).apply()

    /** Codice lingua ("system" o tag BCP-47, es. "en", "it"). */
    var language: String
        get() = prefs.getString(KEY_LANGUAGE, LOCALE_SYSTEM) ?: LOCALE_SYSTEM
        set(v) = prefs.edit().putString(KEY_LANGUAGE, v).apply()

    /** Protezione opzionale del Vault con BiometricPrompt / credenziali dispositivo. */
    var vaultBiometric: Boolean
        get() = prefs.getBoolean(KEY_VAULT_BIOMETRIC, false)
        set(v) = prefs.edit().putBoolean(KEY_VAULT_BIOMETRIC, v).apply()

    /** TTL predefinito (secondi) proposto nel salvataggio del Vault; 0 = nessuna auto-distruzione. */
    var vaultDefaultTtl: Long
        get() = prefs.getLong(KEY_VAULT_TTL, 0L)
        set(v) = prefs.edit().putLong(KEY_VAULT_TTL, v).apply()

    /** Override del profilo dopo un downgrade automatico (null = profilo rilevato). */
    var profileOverride: String?
        get() = prefs.getString(KEY_PROFILE_OVERRIDE, null)
        set(v) = prefs.edit().putString(KEY_PROFILE_OVERRIDE, v).apply()

    /** Timestamp dell'ultimo controllo degli exit reason (rilevamento lmkd). */
    var lastLmkdCheck: Long
        get() = prefs.getLong(KEY_LAST_LMKD_CHECK, 0L)
        set(v) = prefs.edit().putLong(KEY_LAST_LMKD_CHECK, v).apply()

    /** Modalita' sicura CPU: salta GPU Vulkan/Hexagon (meno picchi RAM e massima stabilita'). */
    var forceCpuFallback: Boolean
        get() = prefs.getBoolean(KEY_FORCE_CPU, false)
        set(v) = prefs.edit().putBoolean(KEY_FORCE_CPU, v).apply()

    /** Versione schema del profilo hardware salvato (per pulire override obsoleti). */
    var profileSchemaVersion: Int
        get() = prefs.getInt(KEY_PROFILE_SCHEMA, 0)
        set(v) = prefs.edit().putInt(KEY_PROFILE_SCHEMA, v).apply()

    /**
     * Aggiorna lo schema del profilo hardware al primo avvio dopo un upgrade:
     * pulisce eventuali override bloccati da versioni precedenti e azzera lo storico lmkd pregresso.
     */
    fun migrateIfNeeded(now: Long = System.currentTimeMillis()): Boolean {
        if (profileSchemaVersion < CURRENT_PROFILE_SCHEMA) {
            val hadOverride = profileOverride != null
            profileOverride = null
            forceCpuFallback = false
            lastLmkdCheck = now
            profileSchemaVersion = CURRENT_PROFILE_SCHEMA
            return hadOverride
        }
        return false
    }

    /** Tastiera privata integrata: bypassa completamente la tastiera di sistema/terze parti. */
    var privacyKeyboard: Boolean
        get() = prefs.getBoolean(KEY_PRIVACY_KEYBOARD, false)
        set(v) = prefs.edit().putBoolean(KEY_PRIVACY_KEYBOARD, v).apply()

    /** Azzeramento automatico di immagini e prompt in RAM quando l'app va in background. */
    var autoWipeBackground: Boolean
        get() = prefs.getBoolean(KEY_AUTO_WIPE_BG, false)
        set(v) = prefs.edit().putBoolean(KEY_AUTO_WIPE_BG, v).apply()

    /** Mantiene lo schermo acceso solo mentre una generazione e' in corso (evita freeze OEM). */
    var keepScreenOn: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_ON, false)
        set(v) = prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, v).apply()

    /** Cancella subito il prompt dallo schermo/RAM appena si preme Genera o Applica modifica. */
    var clearPromptOnGenerate: Boolean
        get() = prefs.getBoolean(KEY_CLEAR_PROMPT_ON_GENERATE, true)
        set(v) = prefs.edit().putBoolean(KEY_CLEAR_PROMPT_ON_GENERATE, v).apply()

    /** Onboarding iniziale completato dall'utente. */
    var onboardingDone: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        set(v) = prefs.edit().putBoolean(KEY_ONBOARDING_DONE, v).apply()

    companion object {
        const val PREFS = "qwen21_settings"
        const val LOCALE_SYSTEM = "system"
        const val KEY_LICENSE = "license_accepted"
        const val KEY_WIFI_ONLY = "wifi_only"
        const val KEY_AIRGAP = "airgap"
        const val KEY_LANGUAGE = "language"
        const val KEY_VAULT_BIOMETRIC = "vault_biometric"
        const val KEY_VAULT_TTL = "vault_default_ttl"
        const val KEY_PROFILE_OVERRIDE = "profile_override"
        const val KEY_LAST_LMKD_CHECK = "last_lmkd_check"
        const val KEY_FORCE_CPU = "force_cpu_fallback"
        const val KEY_PROFILE_SCHEMA = "profile_schema_version"
        const val CURRENT_PROFILE_SCHEMA = 3
        const val KEY_PRIVACY_KEYBOARD = "privacy_keyboard"
        const val KEY_AUTO_WIPE_BG = "auto_wipe_bg"
        const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        const val KEY_CLEAR_PROMPT_ON_GENERATE = "clear_prompt_on_generate"
        const val KEY_ONBOARDING_DONE = "onboarding_done"
    }
}
