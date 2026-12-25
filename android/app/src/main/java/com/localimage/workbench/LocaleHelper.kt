package com.localimage.workbench

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/**
 * Lingua in-app. Le lingue disponibili sono scoperte a runtime dall'asset `languages.txt`,
 * generato in build dalle cartelle `res/values-<codice>/strings.xml`: per aggiungere una lingua
 * basta creare `res/values-<codice>/strings.xml` con `<string name="language_native_name">...</string>`.
 */
object LocaleHelper {
    data class Language(val tag: String, val displayName: String)

    /** Avvolge il context base con la lingua scelta dall'utente (persistita in Settings). */
    fun wrap(base: Context): Context {
        val tag = try {
            Settings(base).language
        } catch (_: Exception) {
            Settings.LOCALE_SYSTEM
        }
        if (tag == Settings.LOCALE_SYSTEM || tag.isBlank()) {
            Locale.setDefault(Locale.getDefault())
            return base
        }
        return wrapWithTag(base, tag)
    }

    fun wrapWithTag(base: Context, tag: String): Context {
        val locale = Locale.forLanguageTag(tag)
        Locale.setDefault(locale)
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        return base.createConfigurationContext(config)
    }

    /** Lingue disponibili: legge l'asset generato (righe `tag=Nome nativo`). */
    fun availableLanguages(context: Context): List<Language> {
        val out = mutableListOf<Language>()
        try {
            context.assets.open("languages.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    val idx = line.indexOf('=')
                    if (idx > 0) {
                        val tag = line.substring(0, idx).trim()
                        val name = line.substring(idx + 1).trim()
                        if (tag.isNotEmpty()) out += Language(tag, name.ifEmpty { tag })
                    }
                }
            }
        } catch (_: Exception) {
            out += Language("en", "English")
        }
        if (out.none { it.tag == "en" }) out.add(0, Language("en", "English"))
        return out
    }

    /** Applica e persiste la lingua; ricrea l'Activity per applicare le nuove risorse. */
    fun setLanguage(activity: Activity, tag: String) {
        Settings(activity).language = tag
        val locales: LocaleList = if (tag == Settings.LOCALE_SYSTEM) {
            LocaleList.getEmptyLocaleList()
        } else {
            LocaleList.forLanguageTags(tag)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val lm = activity.getSystemService(LocaleManager::class.java)
            if (lm != null) lm.applicationLocales = locales
        } else {
            AppCompatDelegate.setApplicationLocales(
                LocaleListCompat.forLanguageTags(if (tag == Settings.LOCALE_SYSTEM) "" else tag)
            )
        }
        activity.recreate()
    }
}
