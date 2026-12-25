package com.localimage.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

private const val RGBA_PROMPT_PREFIX = "This is an RGBA image with transparency. "
private const val RGBA_PROMPT_SUFFIX = " The image has alpha channel and the background is transparent."

/** Tab 1 · Text-to-Image con default minimi ad alta velocita' (utente puo' alzare risoluzione/passi/VAE). */
@Composable
fun TextToImageTab(
    profile: HardwareProfile,
    activeItem: SessionItem?,
    history: List<SessionItem>,
    busy: Boolean,
    progress: InferenceProgress?,
    activeBackend: String = "",
    stageStartMs: Long = 0L,
    usePrivacyKeyboard: Boolean = false,
    reusedSeedEvent: Pair<Long, Int>? = null,
    onSelectHistory: (SessionItem) -> Unit = {},
    onReuseSeed: (Long) -> Unit = {},
    onGenerate: (InferenceRequest) -> Unit,
    onCancel: () -> Unit,
    onClearRam: () -> Unit,
    onSaveVault: (Long) -> Unit,
    onExportResult: (Boolean) -> Unit,
) {
    var prompt by remember { mutableStateOf("") }
    var negative by remember { mutableStateOf("") }
    var variant by remember { mutableStateOf(InferenceService.VARIANT_TURBO) }
    var preset by remember(profile.resolution) {
        val match = RESOLUTION_PRESETS.firstOrNull { it.width == profile.resolution && it.height == profile.resolution }
            ?: ResolutionPreset("${profile.resolution} × ${profile.resolution}", profile.resolution, profile.resolution)
        mutableStateOf(match)
    }
    var steps by remember(profile.steps) { mutableIntStateOf(profile.steps) }
    var decoder by remember { mutableStateOf(InferenceService.DECODER_TAE) }
    var seedText by remember { mutableStateOf("-1") }
    var cfgText by remember { mutableStateOf("1.0") }
    var rgba by remember { mutableStateOf(false) }
    var resMenu by remember { mutableStateOf(false) }
    val supported = profile.tier != Tier.UNSUPPORTED

    LaunchedEffect(reusedSeedEvent) {
        if (reusedSeedEvent != null) seedText = reusedSeedEvent.first.toString()
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.t2i_heading), style = MaterialTheme.typography.titleMedium)

        SecurePromptField(
            value = prompt,
            onValueChange = { prompt = it },
            label = stringResource(R.string.prompt_label),
            placeholder = stringResource(R.string.prompt_placeholder),
            usePrivacyKeyboard = usePrivacyKeyboard,
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
        )
        SecurePromptField(
            value = negative,
            onValueChange = { negative = it },
            label = stringResource(R.string.negative_prompt_label) + " · " + stringResource(R.string.optional),
            placeholder = stringResource(R.string.negative_prompt_placeholder),
            usePrivacyKeyboard = usePrivacyKeyboard,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        Text(stringResource(R.string.model_label), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = variant == InferenceService.VARIANT_TURBO,
                onClick = { variant = InferenceService.VARIANT_TURBO; steps = 4; cfgText = "1.0" },
                label = { Text(stringResource(R.string.variant_turbo)) },
            )
            FilterChip(
                selected = variant == InferenceService.VARIANT_STANDARD,
                onClick = { variant = InferenceService.VARIANT_STANDARD; steps = 20; cfgText = "6.0" },
                label = { Text(stringResource(R.string.variant_standard)) },
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.resolution_label))
            Box {
                TextButton(onClick = { resMenu = true }) { Text(preset.label) }
                DropdownMenu(expanded = resMenu, onDismissRequest = { resMenu = false }) {
                    RESOLUTION_PRESETS.forEach { p ->
                        DropdownMenuItem(
                            text = { Text(p.label) },
                            onClick = { preset = p; resMenu = false },
                        )
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.steps_label), style = MaterialTheme.typography.labelMedium)
            val stepChoices = if (variant == InferenceService.VARIANT_STANDARD) listOf(12, 20) else listOf(4, 6, 8)
            stepChoices.forEach { s ->
                FilterChip(
                    selected = steps == s,
                    onClick = { steps = s },
                    label = { Text("$s") },
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.decoder_label), style = MaterialTheme.typography.labelMedium)
            FilterChip(
                selected = decoder == InferenceService.DECODER_TAE,
                onClick = { decoder = InferenceService.DECODER_TAE },
                label = { Text(stringResource(R.string.decoder_tae_fast)) },
            )
            FilterChip(
                selected = decoder == InferenceService.DECODER_VAE,
                onClick = { decoder = InferenceService.DECODER_VAE },
                label = { Text(stringResource(R.string.decoder_vae_full)) },
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = seedText,
                onValueChange = { v -> seedText = v.filter { it.isDigit() || it == '-' }.take(19) },
                label = { Text(stringResource(R.string.seed_label) + " · " + stringResource(R.string.seed_hint)) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = cfgText,
                onValueChange = { v -> cfgText = v.filter { it.isDigit() || it == '.' } },
                label = { Text(stringResource(R.string.cfg_label)) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = rgba,
                onCheckedChange = { on ->
                    rgba = on
                    if (on) decoder = InferenceService.DECODER_VAE
                },
            )
            Text(stringResource(R.string.rgba_label))
        }

        Button(
            onClick = {
                val v = if (variant == InferenceService.VARIANT_STANDARD) InferenceService.VARIANT_STANDARD else InferenceService.VARIANT_TURBO
                val cfg = cfgText.toFloatOrNull() ?: if (v == InferenceService.VARIANT_STANDARD) 6.0f else 1.0f
                val seed = seedText.toLongOrNull() ?: -1L
                val basePrompt = prompt.trim()
                val finalPrompt = if (rgba) RGBA_PROMPT_PREFIX + basePrompt + RGBA_PROMPT_SUFFIX else basePrompt
                val effectiveDecoder = if (rgba) InferenceService.DECODER_VAE else decoder
                onGenerate(
                    InferenceRequest(
                        prompt = finalPrompt,
                        negativePrompt = negative.trim(),
                        width = preset.width,
                        height = preset.height,
                        steps = steps,
                        seed = seed,
                        cfg = cfg,
                        variant = v,
                        decoder = effectiveDecoder,
                    )
                )
            },
            enabled = !busy && prompt.isNotBlank() && supported,
        ) { Text(stringResource(R.string.generate_button)) }
        if (!supported) {
            Text(stringResource(R.string.profile_unsupported_error), color = MaterialTheme.colorScheme.error)
        }

        ResultSection(
            bitmap = activeItem?.bitmap,
            busy = busy,
            progress = progress,
            placeholder = stringResource(R.string.result_placeholder),
            activeBackend = activeBackend,
            stageStartMs = stageStartMs,
            activeItem = activeItem,
            history = history,
            onSelectHistory = onSelectHistory,
            onReuseSeed = onReuseSeed,
            onCancel = onCancel,
            onClearRam = onClearRam,
            onSaveVault = onSaveVault,
            onExportResult = onExportResult,
        )
    }
}
