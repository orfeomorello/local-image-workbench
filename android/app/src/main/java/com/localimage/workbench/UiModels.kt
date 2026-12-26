package com.localimage.workbench

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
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

/**
 * Tab 3 · Modelli & Download — organizzato chiaramente per l'utente medio:
 * 1. Licenza, spazio libero, Wi-Fi / Offline
 * 2. Sezione TURBO (consigliata · 3 file essenziali + pulsante 1-tap)
 * 3. Sezione STANDARD (opzionale · 20 step + VAE BF16)
 * 4. Estensione Editor foto (opzionale · mmproj)
 * 5. File avanzati e info hardware (richiusi di default)
 */
@Composable
fun ModelsTab(
    profile: HardwareProfile,
    settings: Settings,
    ram: RamSnapshot,
    forceCpu: Boolean = false,
    onForceCpuChange: (Boolean) -> Unit = {},
    onResetProfile: () -> Unit = {},
    activeBackendBadge: String = "",
    activeBackendDetail: String = "",
    onStatus: (String) -> Unit,
) {
    val ctx = LocalContext.current
    var licenseAccepted by remember { mutableStateOf(settings.licenseAccepted) }
    var wifiOnly by remember { mutableStateOf(settings.wifiOnly) }
    var airgap by remember { mutableStateOf(settings.airgap) }
    var showLicense by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var freeBytes by remember { mutableStateOf(-1L) }
    var refreshKey by remember { mutableIntStateOf(0) }
    val noticeText = remember {
        runCatching { ctx.assets.open("NOTICE.txt").bufferedReader(Charsets.UTF_8).use { it.readText() } }
            .getOrDefault("")
    }
    val licenseUrl = "https://huggingface.co/Qwen/Qwen-Image-2.1/blob/main/LICENSE"

    // Se l'utente su 12-16 GB ha gia' scaricato il lettore Q3 (es. da una versione precedente) e non Q4,
    // lo teniamo nel pacchetto Turbo cosi' resta "Pronto" senza obbligarlo a scaricare altri 5 GB.
    var preferExistingQ3 by remember { mutableStateOf(false) }
    LaunchedEffect(refreshKey, profile) {
        withContext(Dispatchers.IO) {
            val q4 = ModelCatalog.entry("text_encoder_q4")?.let { ModelCatalog.path(ctx, it) to it.size }
            val q3 = ModelCatalog.entry("text_encoder_q3")?.let { ModelCatalog.path(ctx, it) to it.size }
            val hasQ4 = q4 != null && q4.first.isFile && q4.first.length() == q4.second
            val hasQ3 = q3 != null && q3.first.isFile && q3.first.length() == q3.second
            preferExistingQ3 = profile.tier != Tier.ENTRY && !hasQ4 && hasQ3
        }
    }

    val turboIds = remember(profile, preferExistingQ3) {
        val base = ModelCatalog.turboIdsFor(profile)
        if (preferExistingQ3) base.map { if (it == "text_encoder_q4") "text_encoder_q3" else it } else base
    }
    val standardIds = remember { ModelCatalog.standardAddonIds() }
    val editorIds = remember { ModelCatalog.editorAddonIds() }
    val advancedIds = remember(profile, preferExistingQ3) {
        val base = ModelCatalog.advancedIdsFor(profile)
        if (preferExistingQ3) base.map { if (it == "text_encoder_q3") "text_encoder_q4" else it } else base
    }

    val turboEntries = remember(turboIds) { turboIds.mapNotNull { ModelCatalog.entry(it) } }
    val standardEntries = remember(standardIds) { standardIds.mapNotNull { ModelCatalog.entry(it) } }
    val editorEntries = remember(editorIds) { editorIds.mapNotNull { ModelCatalog.entry(it) } }
    val advancedEntries = remember(advancedIds) { advancedIds.mapNotNull { ModelCatalog.entry(it) } }

    var turboMissingCount by remember { mutableIntStateOf(turboEntries.size) }
    var standardMissingCount by remember { mutableIntStateOf(standardEntries.size) }
    var editorMissingCount by remember { mutableIntStateOf(editorEntries.size) }

    LaunchedEffect(refreshKey, turboEntries, standardEntries, editorEntries) {
        withContext(Dispatchers.IO) {
            freeBytes = ModelCatalog.freeBytes(ctx)
            fun countMissing(list: List<ModelEntry>): Int = list.count { e ->
                val f = ModelCatalog.path(ctx, e)
                !f.isFile || f.length() != e.size
            }
            turboMissingCount = countMissing(turboEntries)
            standardMissingCount = countMissing(standardEntries)
            editorMissingCount = countMissing(editorEntries)
        }
    }

    fun startPack(ids: List<String>) {
        val started = ModelManager.enqueue(ctx, ids, wifiOnly, licenseAccepted)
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
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // ---------------------------------------------------------- Licenza + spazio + opzioni download
        Card(
            shape = RoundedCornerShape(14.dp),
            border = if (!licenseAccepted) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.models_license_heading), style = MaterialTheme.typography.titleSmall)
                    if (freeBytes >= 0) {
                        Badge(stringResource(R.string.models_disk_free) + ": " + formatSize(freeBytes))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = licenseAccepted,
                        onCheckedChange = { checked ->
                            licenseAccepted = checked
                            settings.licenseAccepted = checked
                        },
                    )
                    Text(stringResource(R.string.models_license_accept), style = MaterialTheme.typography.bodySmall)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { showLicense = true },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    ) { Text(stringResource(R.string.models_license_open)) }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.models_wifi_only), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(checked = wifiOnly, onCheckedChange = { wifiOnly = it; settings.wifiOnly = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.models_airgap), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    Switch(
                        checked = airgap,
                        onCheckedChange = { on ->
                            airgap = on
                            settings.airgap = on
                            if (on) onStatus(ctx.getString(R.string.models_airgap_blocked))
                        },
                    )
                }
            }
        }

        // ---------------------------------------------------------- 1) SEZIONE TURBO (Consigliata)
        ModelSectionCard(
            title = stringResource(R.string.models_section_turbo_title),
            description = stringResource(R.string.models_section_turbo_desc),
            missingCount = turboMissingCount,
            totalCount = turboEntries.size,
            highlighted = true,
            packButtonLabel = if (turboMissingCount > 0) stringResource(R.string.models_download_turbo) else null,
            packButtonEnabled = licenseAccepted && !airgap && turboIds.isNotEmpty(),
            onPackClick = { startPack(turboIds) },
        ) {
            turboEntries.forEach { entry ->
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

        // ---------------------------------------------------------- 2) SEZIONE STANDARD (Opzionale)
        ModelSectionCard(
            title = stringResource(R.string.models_section_standard_title),
            description = stringResource(R.string.models_section_standard_desc),
            missingCount = standardMissingCount,
            totalCount = standardEntries.size,
            highlighted = false,
            packButtonLabel = if (standardMissingCount > 0) stringResource(R.string.models_download_standard) else null,
            packButtonEnabled = licenseAccepted && !airgap,
            onPackClick = { startPack(standardIds) },
        ) {
            standardEntries.forEach { entry ->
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

        // ---------------------------------------------------------- 3) ESTENSIONE EDITOR FOTO
        ModelSectionCard(
            title = stringResource(R.string.models_section_editor_title),
            description = stringResource(R.string.models_section_editor_desc),
            missingCount = editorMissingCount,
            totalCount = editorEntries.size,
            highlighted = false,
            packButtonLabel = null,
            packButtonEnabled = false,
            onPackClick = {},
        ) {
            editorEntries.forEach { entry ->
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

        // ---------------------------------------------------------- 4) AVANZATE & INFO DISPOSITIVO
        TextButton(
            onClick = { showAdvanced = !showAdvanced },
            modifier = Modifier.align(Alignment.Start),
        ) {
            Icon(
                if (showAdvanced) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
            )
            Text(
                " " + stringResource(
                    if (showAdvanced) R.string.models_section_advanced_hide else R.string.models_section_advanced_show
                ),
            )
        }

        if (showAdvanced) {
            val (maxVramGib, maxRamGib) = remember(ram.availMb) { HardwareProfiler.memoryBudgetsGib(ram.availMb) }
            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.models_hw_heading), style = MaterialTheme.typography.titleSmall)
                    Text(
                        "${stringResource(R.string.models_profile)}: ${profile.name} · ${profile.ramGb} GB RAM",
                        style = MaterialTheme.typography.bodySmall,
                    )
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
                    Text(
                        "SoC: $socText · Vulkan: $vulkanLabel · Hexagon: ${yesNo(profile.hexagon)}",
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
                    if (settings.profileOverride != null) {
                        OutlinedButton(onClick = onResetProfile) {
                            Text(stringResource(R.string.models_reset_profile))
                        }
                    }
                }
            }
            advancedEntries.forEach { entry ->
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
    }

    if (showLicense) {
        AlertDialog(
            onDismissRequest = { showLicense = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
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
private fun ModelSectionCard(
    title: String,
    description: String,
    missingCount: Int,
    totalCount: Int,
    highlighted: Boolean,
    packButtonLabel: String?,
    packButtonEnabled: Boolean,
    onPackClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        border = if (highlighted) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)) else null,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (missingCount == 0) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                ) {
                    Text(
                        if (missingCount == 0) stringResource(R.string.models_section_ready)
                        else stringResource(R.string.models_section_missing, missingCount, totalCount),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (packButtonLabel != null) {
                if (highlighted) {
                    Button(
                        onClick = onPackClick,
                        enabled = packButtonEnabled,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(packButtonLabel) }
                } else {
                    FilledTonalButton(
                        onClick = onPackClick,
                        enabled = packButtonEnabled,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(packButtonLabel) }
                }
            }
            content()
        }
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
    var showDetails by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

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

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(entry.label, style = MaterialTheme.typography.titleSmall)
                    Text(
                        formatSize(entry.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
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
                Text(stateText, color = stateColor, style = MaterialTheme.typography.labelMedium)
            }

            if (running || (state == ModelFileState.Partial && pct >= 0)) {
                if (pct in 0..100) {
                    LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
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

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (running) {
                    OutlinedButton(
                        onClick = {
                            ModelManager.pause(ctx, entry.id)
                            onStatus(ctx.getString(R.string.models_paused))
                            localRefresh++
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) { Text(stringResource(R.string.models_pause)) }
                    OutlinedButton(
                        onClick = {
                            ModelManager.cancel(ctx, entry.id)
                            onStatus(ctx.getString(R.string.models_cancelled))
                            localRefresh++
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) { Text(stringResource(R.string.models_cancel)) }
                } else {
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
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                if (state == ModelFileState.Partial) stringResource(R.string.models_resume)
                                else stringResource(R.string.models_download_button, formatSize(entry.size))
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { importDoc.launch(arrayOf("*/*")) },
                        enabled = !importing,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    ) { Text(stringResource(R.string.models_import)) }

                    if (state != ModelFileState.Missing) {
                        TextButton(
                            onClick = { confirmDelete = true },
                            enabled = !importing,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        ) { Text(stringResource(R.string.models_delete)) }
                    }
                }
            }

            TextButton(
                onClick = { showDetails = !showDetails },
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
            ) {
                Text(
                    stringResource(R.string.models_details_toggle) + if (showDetails) " ▴" else " ▾",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (showDetails) {
                Text(entry.filename, style = MaterialTheme.typography.labelSmall)
                Text(entry.license, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("SHA-256: ${entry.sha256}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(stringResource(R.string.models_delete_confirm_title)) },
            text = { Text(stringResource(R.string.models_delete_confirm_body, entry.label)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDelete = false
                        ModelManager.delete(ctx, entry.id)
                        onStatus(ctx.getString(R.string.models_deleted, entry.label))
                        localRefresh++
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.models_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
