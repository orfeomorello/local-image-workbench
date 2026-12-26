package com.localimage.workbench

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Onboarding guidato al primo avvio (3 step: Lingua/Privacy -> Licenza -> Modelli/Airgap). */
@Composable
fun OnboardingFlow(
    profile: HardwareProfile,
    settings: Settings,
    privacyKeyboard: Boolean,
    onPrivacyKeyboardChange: (Boolean) -> Unit,
    onFinish: (statusMessage: String?) -> Unit,
) {
    val ctx = LocalContext.current
    var step by remember { mutableIntStateOf(0) }
    var licenseAccepted by remember { mutableStateOf(settings.licenseAccepted) }
    val ram = remember { HardwareProfiler.currentRam(ctx) }
    val licenseUrl = "https://huggingface.co/Qwen/Qwen-Image-2.1/blob/main/LICENSE"

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = {
                settings.onboardingDone = true
                onFinish(null)
            }) { Text(stringResource(R.string.onb_skip)) }
        }

        Text(stringResource(R.string.onb_step_counter, step + 1, 3), style = MaterialTheme.typography.labelLarge)

        when (step) {
            0 -> Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.onb_step1_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.onb_step1_body), style = MaterialTheme.typography.bodyMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.language_label) + ": ", style = MaterialTheme.typography.bodyMedium)
                        LanguageSelector()
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = privacyKeyboard, onCheckedChange = onPrivacyKeyboardChange)
                        Text(stringResource(R.string.privacy_keyboard_toggle), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            1 -> Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.onb_step2_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.onb_step2_body), style = MaterialTheme.typography.bodyMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = licenseAccepted,
                            onCheckedChange = {
                                licenseAccepted = it
                                settings.licenseAccepted = it
                            },
                        )
                        Text(stringResource(R.string.models_license_accept), style = MaterialTheme.typography.bodyMedium)
                    }
                    TextButton(onClick = {
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(licenseUrl))) }
                    }) { Text(stringResource(R.string.models_license_open)) }
                }
            }
            else -> Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.onb_step3_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(
                            R.string.onb_step3_body,
                            profile.name,
                            ram.availMb / 1024f,
                            ram.totalMb / 1024f,
                            profile.resolution,
                            profile.steps,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(
                        onClick = {
                            settings.airgap = false
                            val started = ModelManager.enqueue(
                                ctx,
                                ModelCatalog.turboIdsFor(profile),
                                wifiOnly = settings.wifiOnly,
                                licenseAccepted = licenseAccepted,
                            )
                            settings.onboardingDone = true
                            onFinish(
                                ctx.getString(
                                    if (started) R.string.models_downloads_started else R.string.models_license_required
                                )
                            )
                        },
                        enabled = licenseAccepted,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.onb_download_turbo_pack)) }
                    OutlinedButton(
                        onClick = {
                            settings.airgap = true
                            settings.onboardingDone = true
                            onFinish(ctx.getString(R.string.models_airgap_blocked))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.onb_airgap_mode)) }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (step > 0) {
                OutlinedButton(onClick = { step-- }) { Text(stringResource(R.string.onb_back)) }
            } else {
                Text("")
            }
            if (step < 2) {
                Button(onClick = { step++ }) { Text(stringResource(R.string.onb_next)) }
            } else {
                Button(onClick = {
                    settings.onboardingDone = true
                    onFinish(null)
                }) { Text(stringResource(R.string.onb_start_app)) }
            }
        }
    }
}
