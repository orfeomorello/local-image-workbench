package com.localimage.workbench

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private enum class ModelFileState { Missing, Partial, Verifying, Verified, Checksum }

private fun formatSize(bytes: Long): String {
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) String.format(Locale.US, "%.2f GB", gb)
    else String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

/** Tab 3 · Modelli & Download: HardwareProfiler, licenza, Model Manager, Airgap, import SAF. */
@Composable
fun ModelsTab(
    profile: HardwareProfile,
    settings: Settings,
    activeBackendBadge: String = "",
    activeBackendDetail: String = "",
    onStatus: (String) -> Unit,
) {
    val ctx = LocalContext.current
    var licenseAccepted by remember { mutableStateOf(settings.licenseAccepted) }
    var wifiOnly by remember { mutableStateOf(settings.wifiOnly) }
    var airgap by remember { mutableStateOf(settings.airgap) }
    var showLicense by remember { mutableStateOf(false) }
    var freeBytes by remember { mutableStateOf(-1L) }
    var refreshKey by remember { mutableIntStateOf(0) }
    val noticeText = remember {
        runCatching { ctx.assets.open("NOTICE.txt").bufferedReader(Charsets.UTF_8).use { it.readText() } }
            .getOrDefault("")
    }
    val licenseUrl = "https://huggingface.co/Qwen/Qwen-Image-2.1/blob/main/LICENSE"

    LaunchedEffect(refreshKey) {
        freeBytes = withContext(Dispatchers.IO) { ModelCatalog.freeBytes(ctx) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // ---------------------------------------------------------- HardwareProfiler
        Card {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.models_hw_heading), style = MaterialTheme.typography.titleMedium)
                Text("${stringResource(R.string.models_profile)}: ${profile.name} · ${profile.ramGb} GB RAM", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Vulkan: ${yesNo(profile.vulkan)} · Hexagon: ${yesNo(profile.hexagon)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (activeBackendBadge.isNotBlank()) {
                    Text(
                        stringResource(R.string.backend_active_label, "$activeBackendBadge ($activeBackendDetail)"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(stringResource(R.string.backend_chain_hint), style = MaterialTheme.typography.bodySmall)
                Text(
                    stringResource(R.string.models_pipeline_value, profile.resolution, profile.steps) +
                        " · " + stringResource(R.string.models_threads, profile.threads),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (freeBytes >= 0) {
                    Text(
                        stringResource(R.string.models_disk_free) + ": " + formatSize(freeBytes),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        // ---------------------------------------------------------- Licenza
        Card {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.models_license_heading), style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = licenseAccepted,
                        onCheckedChange = { checked ->
                            licenseAccepted = checked
                            settings.licenseAccepted = checked
                        },
                    )
                    Text(stringResource(R.string.models_license_accept), style = MaterialTheme.typography.bodyMedium)
                }
                TextButton(onClick = { showLicense = true }) { Text(stringResource(R.string.models_license_open)) }
                Text(stringResource(R.string.models_license_notice), style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = wifiOnly, onCheckedChange = { wifiOnly = it; settings.wifiOnly = it })
                    Text(stringResource(R.string.models_wifi_only), style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = airgap,
                        onCheckedChange = { on ->
                            airgap = on
                            settings.airgap = on
                            if (on) onStatus(ctx.getString(R.string.models_airgap_blocked))
                        },
                    )
                    Text(stringResource(R.string.models_airgap), style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    onClick = {
                        val started = ModelManager.enqueue(ctx, ModelCatalog.coreIdsFor(profile), wifiOnly, licenseAccepted)
                        onStatus(
                            ctx.getString(
                                when {
                                    started -> R.string.models_downloads_started
                                    airgap -> R.string.models_airgap_blocked
                                    else -> R.string.models_license_required
                                }
                            )
                        )
                        refreshKey++
                    },
                    enabled = licenseAccepted && !airgap,
                ) { Text(stringResource(R.string.models_download_core)) }
            }
        }

        // ---------------------------------------------------------- Model Manager
        Text(stringResource(R.string.models_manager_heading), style = MaterialTheme.typography.titleMedium)
        ModelCatalog.ENTRIES.forEach { entry ->
            ModelRow(
                entry = entry,
                licenseAccepted = licenseAccepted,
                airgap = airgap,
                wifiOnly = wifiOnly,
                onStatus = onStatus,
                onChanged = { refreshKey++ },
            )
        }
    }

    if (showLicense) {
        AlertDialog(
            onDismissRequest = { showLicense = false },
            title = { Text(stringResource(R.string.models_license_text_title)) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(noticeText, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showLicense = false
                    runCatching {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(licenseUrl)))
                    }
                }) { Text(stringResource(R.string.models_license_open)) }
            },
            dismissButton = {
                TextButton(onClick = { showLicense = false }) { Text(stringResource(R.string.privacy_close)) }
            },
        )
    }
}

@Composable
private fun yesNo(v: Boolean): String =
    stringResource(if (v) R.string.models_available else R.string.models_unavailable)

@Composable
private fun ModelRow(
    entry: ModelEntry,
    licenseAccepted: Boolean,
    airgap: Boolean,
    wifiOnly: Boolean,
    onStatus: (String) -> Unit,
    onChanged: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val workName = "download_${entry.id}"
    val infos by WorkManager.getInstance(ctx).getWorkInfosForUniqueWorkFlow(workName)
        .collectAsState(initial = emptyList())
    val info = infos.lastOrNull()
    val running = info != null && (
        info.state == WorkInfo.State.RUNNING || info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.BLOCKED
        )
    val pct = info?.progress?.getInt("progress", -1) ?: -1

    var state by remember(entry.id) { mutableStateOf(ModelFileState.Missing) }
    var localRefresh by remember { mutableIntStateOf(0) }
    var importing by remember { mutableStateOf(false) }

    LaunchedEffect(entry.id, info?.state, localRefresh) {
        val file = ModelCatalog.path(ctx, entry)
        state = when {
            !file.isFile || file.length() <= 0L -> ModelFileState.Missing
            file.length() < entry.size -> ModelFileState.Partial
            else -> {
                state = ModelFileState.Verifying
                val ok = withContext(Dispatchers.IO) { ModelCatalog.verifyFile(file, entry) }
                if (ok) ModelFileState.Verified else ModelFileState.Checksum
            }
        }
        onChanged()
    }

    val importDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                importing = true
                onStatus(ctx.getString(R.string.models_importing))
                val outcome = ModelManager.importOffline(ctx, entry.id, uri)
                importing = false
                val msg = when (outcome) {
                    ImportOutcome.OK -> ctx.getString(R.string.models_import_done)
                    ImportOutcome.CHECKSUM_MISMATCH ->
                        ctx.getString(R.string.models_import_failed, ctx.getString(R.string.models_error_sha))
                    ImportOutcome.WRONG_SIZE ->
                        ctx.getString(R.string.models_import_failed, ctx.getString(R.string.models_error_size))
                    ImportOutcome.IO_ERROR ->
                        ctx.getString(R.string.models_import_failed, ctx.getString(R.string.error_generic))
                }
                onStatus(msg)
                localRefresh++
            }
        }
    }

    Card {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(entry.label, style = MaterialTheme.typography.titleSmall)
            Text(entry.filename, style = MaterialTheme.typography.bodySmall)
            Text(
                stringResource(R.string.models_size_label) + ": " + formatSize(entry.size) + " · " + entry.license,
                style = MaterialTheme.typography.bodySmall,
            )
            Text("SHA-256: " + entry.sha256, style = MaterialTheme.typography.labelSmall)

            val stateText = when (state) {
                ModelFileState.Missing -> stringResource(R.string.models_missing)
                ModelFileState.Partial -> stringResource(R.string.models_partial, if (pct >= 0) pct else 0)
                ModelFileState.Verifying -> stringResource(R.string.models_verifying)
                ModelFileState.Verified -> stringResource(R.string.models_verified)
                ModelFileState.Checksum -> stringResource(R.string.models_checksum)
            }
            val stateColor = when (state) {
                ModelFileState.Verified -> MaterialTheme.colorScheme.primary
                ModelFileState.Checksum -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Text(stateText, color = stateColor, style = MaterialTheme.typography.bodyMedium)

            if (running || (state == ModelFileState.Partial && pct >= 0)) {
                if (pct in 0..100) {
                    LinearProgressIndicator(
                        progress = { pct / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (pct >= 0) {
                    Text(stringResource(R.string.models_downloading, pct), style = MaterialTheme.typography.bodySmall)
                }
            }

            if (importing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(stringResource(R.string.models_importing), style = MaterialTheme.typography.bodySmall)
            }

            if (running) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        ModelManager.pause(ctx, entry.id)
                        onStatus(ctx.getString(R.string.models_paused))
                        localRefresh++
                    }) { Text(stringResource(R.string.models_pause)) }
                    OutlinedButton(onClick = {
                        ModelManager.cancel(ctx, entry.id)
                        onStatus(ctx.getString(R.string.models_cancelled))
                        localRefresh++
                    }) { Text(stringResource(R.string.models_cancel)) }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state != ModelFileState.Verified) {
                        Button(
                            onClick = {
                                val started = ModelManager.enqueue(ctx, listOf(entry.id), wifiOnly, licenseAccepted)
                                onStatus(
                                    ctx.getString(
                                        when {
                                            started -> R.string.models_downloads_started
                                            airgap -> R.string.models_airgap_blocked
                                            else -> R.string.models_license_required
                                        }
                                    )
                                )
                                localRefresh++
                            },
                            enabled = licenseAccepted && !airgap && !importing,
                        ) {
                            Text(
                                if (state == ModelFileState.Partial) stringResource(R.string.models_resume)
                                else stringResource(R.string.models_download_button, formatSize(entry.size))
                            )
                        }
                    }
                    if (state == ModelFileState.Checksum || state == ModelFileState.Verified) {
                        OutlinedButton(
                            onClick = {
                                localRefresh++
                                onStatus(ctx.getString(R.string.models_verify_requested, entry.label))
                            },
                            enabled = !importing,
                        ) { Text(stringResource(R.string.models_verify)) }
                    }
                }
            }

            OutlinedButton(
                onClick = { importDoc.launch(arrayOf("*/*")) },
                enabled = !importing && !running,
            ) { Text(stringResource(R.string.models_import)) }
        }
    }
}
