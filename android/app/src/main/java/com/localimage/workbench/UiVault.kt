package com.localimage.workbench

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatDate(ts: Long): String =
    SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(ts))

/** Tab 4 · Vault & Impostazioni Privacy: miniature cifrate, biometria, lingua, tastiera privata, RAM, Azzera sessione. */
@Composable
fun VaultPrivacyTab(
    vault: Vault,
    entries: List<VaultEntry>,
    settings: Settings,
    ram: RamSnapshot,
    unlocked: Boolean,
    onUnlockedChange: (Boolean) -> Unit,
    privacyKeyboard: Boolean,
    onPrivacyKeyboardChange: (Boolean) -> Unit,
    autoWipeBg: Boolean,
    onAutoWipeBgChange: (Boolean) -> Unit,
    keepScreenOn: Boolean = false,
    onKeepScreenOnChange: (Boolean) -> Unit = {},
    forceCpu: Boolean = false,
    onForceCpuChange: (Boolean) -> Unit = {},
    onReopenOnboarding: () -> Unit = {},
    onVaultChanged: () -> Unit,
    onPanicWipe: (includeVault: Boolean) -> Unit,
    onStatus: (String) -> Unit,
) {
    val ctx = LocalContext.current
    var biometric by remember { mutableStateOf(settings.vaultBiometric) }
    var viewing by remember { mutableStateOf<Bitmap?>(null) }
    var confirmShredAll by remember { mutableStateOf(false) }
    var includeVault by remember { mutableStateOf(false) }
    val thumbMap = remember { mutableStateMapOf<String, Bitmap>() }

    fun clearThumbs() {
        thumbMap.values.forEach { wipeBitmap(it) }
        thumbMap.clear()
    }

    fun closeViewer() {
        wipeBitmap(viewing)
        viewing = null
    }

    fun openFullEntry(id: String) {
        val bytes = vault.read(id)
        if (bytes != null) {
            val opts = BitmapFactory.Options().apply { inMutable = true }
            val bmp = try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } finally {
                bytes.fill(0)
            }
            if (bmp != null) {
                wipeBitmap(viewing)
                viewing = bmp
                onStatus(ctx.getString(R.string.privacy_vault_opened))
            } else {
                onStatus(ctx.getString(R.string.status_decode_failed))
            }
        } else {
            onStatus(ctx.getString(R.string.privacy_vault_unavailable))
            onVaultChanged()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            wipeBitmap(viewing)
            clearThumbs()
        }
    }

    LaunchedEffect(unlocked, entries) {
        if (!unlocked) {
            clearThumbs()
            return@LaunchedEffect
        }
        val activeIds = entries.mapTo(HashSet()) { it.id }
        val stale = thumbMap.keys.filter { it !in activeIds }
        stale.forEach { id -> wipeBitmap(thumbMap.remove(id)) }
        for (entry in entries) {
            if (thumbMap.containsKey(entry.id)) continue
            val bmp = withContext(Dispatchers.IO) {
                val bytes = vault.readThumbnail(entry.id) ?: return@withContext null
                try {
                    val opts = BitmapFactory.Options().apply { inMutable = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                } finally {
                    bytes.fill(0)
                }
            }
            if (bmp != null) thumbMap[entry.id] = bmp
        }
    }

    fun requestUnlock(
        onSuccess: () -> Unit = {
            onUnlockedChange(true)
            onStatus(ctx.getString(R.string.privacy_unlocked))
        },
    ) {
        val activity = ctx.findActivity() as? FragmentActivity
        if (activity == null) {
            onSuccess()
            return
        }
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(ctx),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onStatus(ctx.getString(R.string.privacy_biometric_auth_failed, errString.toString()))
                }
            },
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(ctx.getString(R.string.privacy_unlock_title))
            .setSubtitle(ctx.getString(R.string.privacy_unlock_subtitle))
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            .build()
        prompt.authenticate(info)
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // ---------------------------------------------------------- Vault cifrato
        Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.privacy_vault_heading), style = MaterialTheme.typography.titleMedium)
                    Badge("${entries.size}")
                }
                Text(stringResource(R.string.privacy_vault_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.privacy_biometric), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(
                        checked = biometric,
                        onCheckedChange = { on ->
                            if (!on) {
                                if (biometric && !unlocked) {
                                    requestUnlock {
                                        biometric = false
                                        settings.vaultBiometric = false
                                        onUnlockedChange(true)
                                        onStatus(ctx.getString(R.string.privacy_unlocked))
                                    }
                                } else {
                                    biometric = false
                                    settings.vaultBiometric = false
                                    onUnlockedChange(true)
                                }
                            } else {
                                val can = BiometricManager.from(ctx).canAuthenticate(
                                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                                )
                                if (can == BiometricManager.BIOMETRIC_SUCCESS) {
                                    biometric = true
                                    settings.vaultBiometric = true
                                    onUnlockedChange(false)
                                    onStatus(ctx.getString(R.string.privacy_locked_desc))
                                } else {
                                    onStatus(ctx.getString(R.string.privacy_biometric_unavailable))
                                }
                            }
                        },
                    )
                }

                if (biometric && !unlocked) {
                    Text(stringResource(R.string.privacy_vault_locked), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.privacy_locked_desc), style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { requestUnlock() }) { Text(stringResource(R.string.privacy_unlock)) }
                } else {
                    if (entries.isEmpty()) {
                        Text(
                            stringResource(R.string.privacy_vault_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    entries.forEach { entry ->
                        val thumb = thumbMap[entry.id]
                        Card(shape = RoundedCornerShape(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (thumb != null && !thumb.isRecycled) {
                                    Image(
                                        bitmap = thumb.asImageBitmap(),
                                        contentDescription = entry.id.take(8),
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(64.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { openFullEntry(entry.id) },
                                    )
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text("#" + entry.id.take(8), style = MaterialTheme.typography.titleSmall)
                                    val created = stringResource(R.string.privacy_vault_created, formatDate(entry.createdAt))
                                    val expires = if (entry.expiresAt > 0) {
                                        stringResource(R.string.privacy_vault_autodestruct, formatDate(entry.expiresAt))
                                    } else ""
                                    Text(created + expires, style = MaterialTheme.typography.bodySmall)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = { openFullEntry(entry.id) }) {
                                            Text(stringResource(R.string.privacy_vault_open))
                                        }
                                        OutlinedButton(onClick = {
                                            wipeBitmap(thumbMap.remove(entry.id))
                                            vault.shred(entry.id)
                                            onVaultChanged()
                                            onStatus(ctx.getString(R.string.privacy_shred_done))
                                        }) { Text(stringResource(R.string.privacy_vault_shred)) }
                                    }
                                }
                            }
                        }
                    }
                    if (entries.isNotEmpty()) {
                        Button(
                            onClick = { confirmShredAll = true },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        ) { Text(stringResource(R.string.privacy_shred_all)) }
                    }
                }
            }
        }

        // ---------------------------------------------------------- Impostazioni app e privacy
        Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.settings_app_heading), style = MaterialTheme.typography.titleMedium)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.language_label), style = MaterialTheme.typography.bodyMedium)
                    LanguageSelector()
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.privacy_keyboard_toggle), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = privacyKeyboard, onCheckedChange = onPrivacyKeyboardChange)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.privacy_autowipe_bg), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = autoWipeBg, onCheckedChange = onAutoWipeBgChange)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_keep_screen_on), style = MaterialTheme.typography.bodySmall)
                        Text(
                            stringResource(R.string.settings_keep_screen_on_desc),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = keepScreenOn, onCheckedChange = onKeepScreenOnChange)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_cpu_safe_mode), style = MaterialTheme.typography.bodySmall)
                        Text(
                            stringResource(R.string.settings_cpu_safe_mode_desc),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = forceCpu, onCheckedChange = onForceCpuChange)
                }

                // Spia RAM libera (spostata qui per tenere pulite le schermate principali)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val frac = (ram.availMb.toFloat() / ram.totalMb.toFloat()).coerceIn(0f, 1f)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            stringResource(R.string.ram_bar_label, ram.availMb / 1024f, ram.totalMb / 1024f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                        if (ram.lowMemory || ram.availMb < 3072L) {
                            Text(
                                stringResource(R.string.ram_bar_low_warning),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    LinearProgressIndicator(
                        progress = { frac },
                        color = if (ram.lowMemory || ram.availMb < 3072L) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Text(
                    stringResource(R.string.privacy_hardening_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onReopenOnboarding) {
                    Text(stringResource(R.string.onb_reopen_guide))
                }
            }
        }

        // ---------------------------------------------------------- Azzera sessione
        Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.privacy_session_heading), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.privacy_session_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = includeVault, onCheckedChange = { includeVault = it })
                    Text(stringResource(R.string.privacy_include_vault), style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    onClick = { onPanicWipe(includeVault) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.session_reset_button)) }
            }
        }
    }

    if (confirmShredAll) {
        AlertDialog(
            onDismissRequest = { confirmShredAll = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(stringResource(R.string.privacy_shred_all_confirm_title)) },
            text = { Text(stringResource(R.string.privacy_shred_all_confirm_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmShredAll = false
                    val count = vault.listEntries().size
                    clearThumbs()
                    vault.shredAll()
                    onVaultChanged()
                    onStatus(ctx.getString(R.string.privacy_shred_all_done, count))
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmShredAll = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    viewing?.let { bmp ->
        ZoomableImageDialog(
            bitmap = bmp,
            title = "${bmp.width}×${bmp.height} · ${stringResource(R.string.privacy_vault_opened)}",
            onDismiss = { closeViewer() },
        )
    }
}
