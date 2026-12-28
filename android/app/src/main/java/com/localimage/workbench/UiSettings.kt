package com.localimage.workbench

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * Schermata dedicata Impostazioni (accessibile dall'icona rotellina in alto):
 * 1. Privacy & Sicurezza (tastiera privata, cancella prompt all'avvio, auto-wipe RAM, Azzera sessione)
 * 2. App & Rete (lingua, mantieni schermo acceso, Wi-Fi / Airgap, guida iniziale)
 * 3. Sistema & Hardware (barra RAM libera, SoC/Vulkan/Hexagon, backend attivo, UMA, CPU sicura)
 */
@Composable
fun SettingsScreen(
    profile: HardwareProfile,
    settings: Settings,
    ram: RamSnapshot,
    privacyKeyboard: Boolean,
    onPrivacyKeyboardChange: (Boolean) -> Unit,
    clearPromptOnGenerate: Boolean,
    onClearPromptOnGenerateChange: (Boolean) -> Unit,
    autoWipeBg: Boolean,
    onAutoWipeBgChange: (Boolean) -> Unit,
    keepScreenOn: Boolean,
    onKeepScreenOnChange: (Boolean) -> Unit,
    wifiOnly: Boolean,
    onWifiOnlyChange: (Boolean) -> Unit,
    airgap: Boolean,
    onAirgapChange: (Boolean) -> Unit,
    forceCpu: Boolean,
    onForceCpuChange: (Boolean) -> Unit,
    onResetProfile: () -> Unit,
    activeBackendBadge: String,
    activeBackendDetail: String,
    onReopenOnboarding: () -> Unit,
    onPanicWipe: (includeVault: Boolean) -> Unit,
) {
    var includeVault by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // ---------------------------------------------------------- 1) Privacy & Sicurezza
        Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.settings_section_privacy), style = MaterialTheme.typography.titleMedium)

                SettingSwitchRow(
                    title = stringResource(R.string.settings_clear_prompt_on_gen),
                    subtitle = stringResource(R.string.settings_clear_prompt_on_gen_desc),
                    checked = clearPromptOnGenerate,
                    onCheckedChange = onClearPromptOnGenerateChange,
                )

                SettingSwitchRow(
                    title = stringResource(R.string.privacy_keyboard_toggle),
                    subtitle = null,
                    checked = privacyKeyboard,
                    onCheckedChange = onPrivacyKeyboardChange,
                )

                SettingSwitchRow(
                    title = stringResource(R.string.privacy_autowipe_bg),
                    subtitle = null,
                    checked = autoWipeBg,
                    onCheckedChange = onAutoWipeBgChange,
                )

                Text(
                    stringResource(R.string.privacy_hardening_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ---------------------------------------------------------- 2) App & Rete
        Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.settings_section_app_network), style = MaterialTheme.typography.titleMedium)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.language_label), style = MaterialTheme.typography.bodyMedium)
                    LanguageSelector()
                }

                SettingSwitchRow(
                    title = stringResource(R.string.settings_keep_screen_on),
                    subtitle = stringResource(R.string.settings_keep_screen_on_desc),
                    checked = keepScreenOn,
                    onCheckedChange = onKeepScreenOnChange,
                )

                SettingSwitchRow(
                    title = stringResource(R.string.models_wifi_only),
                    subtitle = null,
                    checked = wifiOnly,
                    onCheckedChange = onWifiOnlyChange,
                )

                SettingSwitchRow(
                    title = stringResource(R.string.models_airgap),
                    subtitle = null,
                    checked = airgap,
                    onCheckedChange = onAirgapChange,
                )

                TextButton(onClick = onReopenOnboarding) {
                    Text(stringResource(R.string.onb_reopen_guide))
                }
            }
        }

        // ---------------------------------------------------------- 3) Sistema & Hardware
        Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            val (maxVramGib, maxRamGib) = remember(ram.availMb) { HardwareProfiler.memoryBudgetsGib(ram.availMb) }
            val socText = remember {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Build.SOC_MODEL.isNotBlank()) {
                    "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim()
                } else {
                    "${Build.HARDWARE} (${Build.MODEL})".trim()
                }
            }
            val vulkanLabel = when {
                profile.vulkan12 -> stringResource(R.string.models_available)
                profile.vulkan -> stringResource(R.string.models_vulkan_below_12)
                else -> stringResource(R.string.models_unavailable)
            }
            val hexagonLabel = stringResource(if (profile.hexagon) R.string.models_available else R.string.models_unavailable)

            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.settings_section_system_hw), style = MaterialTheme.typography.titleMedium)

                // Spia RAM libera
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
                    "${stringResource(R.string.models_profile)}: ${profile.name} · ${profile.ramGb} GB RAM",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "SoC: $socText · Vulkan: $vulkanLabel · Hexagon: $hexagonLabel",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (activeBackendBadge.isNotBlank()) {
                    Text(
                        stringResource(R.string.backend_active_label, "$activeBackendBadge ($activeBackendDetail)"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    stringResource(R.string.models_pipeline_value, profile.resolution, profile.steps) +
                        " · " + stringResource(R.string.models_threads, profile.threads) +
                        " (ARMv8.2 DOTPROD+FP16 · KleidiAI)",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    stringResource(R.string.models_mem_budget, maxVramGib, maxRamGib),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                SettingSwitchRow(
                    title = stringResource(R.string.settings_cpu_safe_mode),
                    subtitle = stringResource(R.string.settings_cpu_safe_mode_desc),
                    checked = forceCpu,
                    onCheckedChange = onForceCpuChange,
                )

                if (settings.profileOverride != null) {
                    OutlinedButton(onClick = onResetProfile) {
                        Text(stringResource(R.string.models_reset_profile))
                    }
                }
            }
        }

        // ---------------------------------------------------------- 4) Azzera sessione
        Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.privacy_session_heading), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.privacy_session_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodySmall)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
