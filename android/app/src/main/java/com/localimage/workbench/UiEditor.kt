package com.localimage.workbench

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tab 2 · Editor fotografico Zero-Trace:
 * - Avviso chiaro se mancano i modelli (incluso mmproj) con 1-tap verso Modelli
 * - Card foto di riferimento (1–3 in RAM) + Pennello maschera
 * - Chip rapidi + Prompt + CTA grande Applica modifica
 * - Opzioni avanzate richiudibili
 */
@Composable
fun EditorTab(
    profile: HardwareProfile,
    activeItem: SessionItem?,
    history: List<SessionItem>,
    busy: Boolean,
    progress: InferenceProgress?,
    activeBackend: String = "",
    stageStartMs: Long = 0L,
    usePrivacyKeyboard: Boolean = false,
    reusedSeedEvent: Pair<Long, Int>? = null,
    pendingEditBitmapEvent: Pair<Bitmap, Int>? = null,
    onConsumePendingEdit: () -> Unit = {},
    onOpenModels: () -> Unit = {},
    onSelectHistory: (SessionItem) -> Unit = {},
    onReuseSeed: (Long) -> Unit = {},
    onContinueEdit: () -> Unit = {},
    onGenerate: (InferenceRequest) -> Unit,
    onCancel: () -> Unit,
    onClearRam: () -> Unit,
    onSaveVault: (Long) -> Unit,
    onExportResult: (Boolean) -> Unit,
    onStatus: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val refs = remember { mutableStateListOf<RefImage>() }
    DisposableEffect(Unit) {
        onDispose {
            refs.forEach { it.wipe() }
            refs.clear()
        }
    }

    var instruction by remember { mutableStateOf("") }
    var negative by remember { mutableStateOf("") }
    var rgba by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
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
    var resMenu by remember { mutableStateOf(false) }
    var inspectingRef by remember { mutableStateOf<RefImage?>(null) }
    var maskStrokes by remember { mutableStateOf<List<MaskStroke>>(emptyList()) }
    var inpaintStrength by remember { mutableStateOf(0.9f) }
    var showMaskDialog by remember { mutableStateOf(false) }
    val supported = profile.tier != Tier.UNSUPPORTED

    val missingModels = remember(variant, busy) {
        ModelCatalog.missingForGeneration(ctx, profile, variant, forEditor = true)
    }

    LaunchedEffect(reusedSeedEvent) {
        if (reusedSeedEvent != null) seedText = reusedSeedEvent.first.toString()
    }

    LaunchedEffect(pendingEditBitmapEvent) {
        val event = pendingEditBitmapEvent ?: return@LaunchedEffect
        val bmp = event.first
        if (!bmp.isRecycled) {
            refs.forEach { it.wipe() }
            refs.clear()
            refs.add(RefImage(bmp))
            maskStrokes = emptyList()
            instruction = ""
            val (mw, mh) = matchAspectRatio(bmp.width, bmp.height, maxOf(profile.resolution, minOf(bmp.width, bmp.height)))
            preset = RESOLUTION_PRESETS.firstOrNull { it.width == bmp.width && it.height == bmp.height }
                ?: ResolutionPreset("$mw × $mh", mw, mh)
        }
        onConsumePendingEdit()
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(RefImageLoader.MAX_REFS)
    ) { uris ->
        if (uris.isNotEmpty()) {
            val room = RefImageLoader.MAX_REFS - refs.size
            if (uris.size > room) onStatus(ctx.getString(R.string.edit_max_refs))
            scope.launch {
                val loaded = withContext(Dispatchers.IO) {
                    uris.take(room.coerceAtLeast(0)).map { uri -> RefImageLoader.load(ctx, uri) }
                }
                loaded.forEach { ref ->
                    if (ref != null) {
                        if (refs.size < RefImageLoader.MAX_REFS) refs.add(ref)
                        else ref.wipe()
                    } else {
                        onStatus(ctx.getString(R.string.edit_load_failed))
                    }
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (missingModels.isNotEmpty()) {
            MissingModelsCard(
                modeName = stringResource(R.string.nav_edit),
                missing = missingModels,
                onOpenModels = onOpenModels,
            )
        }

        // Card selezione foto (1-3 in RAM)
        Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.edit_refs_header, refs.size, RefImageLoader.MAX_REFS),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (refs.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                refs.forEach { it.wipe() }
                                refs.clear()
                                maskStrokes = emptyList()
                            },
                            enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) { Text(stringResource(R.string.edit_clear_all_refs)) }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = {
                            if (refs.size >= RefImageLoader.MAX_REFS) {
                                onStatus(ctx.getString(R.string.edit_max_refs))
                            } else {
                                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            }
                        },
                        enabled = !busy && refs.size < RefImageLoader.MAX_REFS,
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null)
                        Text(" " + stringResource(R.string.edit_add_refs))
                    }

                    val currentBmp = activeItem?.bitmap
                    if (currentBmp != null && !currentBmp.isRecycled) {
                        OutlinedButton(
                            onClick = {
                                if (refs.size >= RefImageLoader.MAX_REFS) {
                                    onStatus(ctx.getString(R.string.edit_max_refs))
                                } else {
                                    val copy = currentBmp.copy(Bitmap.Config.ARGB_8888, true)
                                    if (copy != null) refs.add(RefImage(copy))
                                }
                            },
                            enabled = !busy && refs.size < RefImageLoader.MAX_REFS,
                        ) { Text(stringResource(R.string.edit_use_result_ref)) }
                    }
                }

                if (refs.isEmpty()) {
                    Text(
                        stringResource(R.string.edit_refs_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        refs.forEachIndexed { idx, ref ->
                            Card(shape = RoundedCornerShape(10.dp)) {
                                Column(
                                    modifier = Modifier.padding(6.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text("#${idx + 1}", style = MaterialTheme.typography.labelSmall)
                                    Image(
                                        bitmap = ref.bitmap.asImageBitmap(),
                                        contentDescription = "#${idx + 1}",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(84.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { inspectingRef = ref },
                                    )
                                    Row {
                                        if (idx > 0) {
                                            TextButton(
                                                onClick = {
                                                    val item = refs.removeAt(idx)
                                                    refs.add(idx - 1, item)
                                                },
                                                enabled = !busy,
                                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                            ) { Text("←") }
                                        }
                                        if (idx < refs.lastIndex) {
                                            TextButton(
                                                onClick = {
                                                    val item = refs.removeAt(idx)
                                                    refs.add(idx + 1, item)
                                                },
                                                enabled = !busy,
                                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                            ) { Text("→") }
                                        }
                                        TextButton(
                                            onClick = {
                                                if (idx == 0) maskStrokes = emptyList()
                                                refs.remove(ref); ref.wipe()
                                            },
                                            enabled = !busy,
                                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                        ) { Text("×") }
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = { showMaskDialog = true },
                            enabled = !busy,
                        ) { Text(stringResource(R.string.edit_draw_mask)) }
                        if (maskStrokes.isNotEmpty()) {
                            Text(
                                stringResource(R.string.edit_mask_active, (inpaintStrength * 100).toInt()),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            TextButton(
                                onClick = { maskStrokes = emptyList() },
                                enabled = !busy,
                            ) { Text(stringResource(R.string.edit_clear_mask)) }
                        }
                    }
                }
            }
        }

        // Chip rapidi per modifiche frequenti
        val bgPrompt = stringResource(R.string.edit_preset_bg_prompt)
        val textPrompt = stringResource(R.string.edit_preset_text_prompt)
        val stylePrompt = stringResource(R.string.edit_preset_style_prompt)
        val lightPrompt = stringResource(R.string.edit_preset_light_prompt)
        val mergePrompt = stringResource(R.string.edit_preset_merge_prompt)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AssistChip(
                onClick = {
                    instruction = bgPrompt
                    rgba = true
                    decoder = InferenceService.DECODER_VAE
                },
                label = { Text(stringResource(R.string.edit_preset_bg_label)) },
            )
            AssistChip(onClick = { instruction = textPrompt }, label = { Text(stringResource(R.string.edit_preset_text_label)) })
            AssistChip(onClick = { instruction = stylePrompt }, label = { Text(stringResource(R.string.edit_preset_style_label)) })
            AssistChip(onClick = { instruction = lightPrompt }, label = { Text(stringResource(R.string.edit_preset_light_label)) })
            AssistChip(onClick = { instruction = mergePrompt }, label = { Text(stringResource(R.string.edit_preset_merge_label)) })
        }

        SecurePromptField(
            value = instruction,
            onValueChange = { instruction = it },
            label = stringResource(R.string.edit_instruction_label),
            placeholder = stringResource(R.string.edit_instruction_placeholder),
            usePrivacyKeyboard = usePrivacyKeyboard,
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
        )

        Button(
            onClick = {
                if (refs.isEmpty()) {
                    onStatus(ctx.getString(R.string.edit_need_ref))
                    return@Button
                }
                val base = instruction.trim()
                val finalPrompt = if (rgba) "This is an RGBA image with transparency. $base The image has alpha channel and the background is transparent." else base
                val cfg = cfgText.toFloatOrNull() ?: if (variant == InferenceService.VARIANT_STANDARD) 6.0f else 1.0f
                val seed = seedText.toLongOrNull() ?: -1L
                val effectiveDecoder = if (rgba) InferenceService.DECODER_VAE else decoder
                val maskBytes = if (maskStrokes.isNotEmpty()) {
                    MaskRasterizer.rasterize(maskStrokes, preset.width, preset.height)
                } else null
                onGenerate(
                    InferenceRequest(
                        prompt = finalPrompt,
                        negativePrompt = negative.trim(),
                        width = preset.width,
                        height = preset.height,
                        steps = steps,
                        seed = seed,
                        cfg = cfg,
                        variant = variant,
                        decoder = effectiveDecoder,
                        refs = refs.toList(),
                        maskPixels = maskBytes,
                        maskWidth = if (maskBytes != null) preset.width else 0,
                        maskHeight = if (maskBytes != null) preset.height else 0,
                        inpaintStrength = inpaintStrength,
                    )
                )
            },
            enabled = !busy && instruction.isNotBlank() && refs.isNotEmpty() && supported && missingModels.isEmpty(),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(50.dp),
        ) {
            Text(stringResource(R.string.edit_apply_button), style = MaterialTheme.typography.titleSmall)
        }

        if (!supported) {
            Text(stringResource(R.string.profile_unsupported_error), color = MaterialTheme.colorScheme.error)
        }

        TextButton(
            onClick = { showAdvanced = !showAdvanced },
            modifier = Modifier.align(Alignment.Start),
        ) {
            Icon(
                if (showAdvanced) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
            )
            Text(
                " " + stringResource(if (showAdvanced) R.string.advanced_options_hide else R.string.advanced_options_show),
            )
        }

        if (showAdvanced) {
            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = rgba,
                            onCheckedChange = { on ->
                                rgba = on
                                if (on) decoder = InferenceService.DECODER_VAE
                            },
                        )
                        Text(stringResource(R.string.edit_rgba_label), style = MaterialTheme.typography.bodySmall)
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = variant == InferenceService.VARIANT_TURBO,
                            onClick = { variant = InferenceService.VARIANT_TURBO; steps = profile.steps; cfgText = "1.0" },
                            label = { Text(stringResource(R.string.mode_turbo_short)) },
                        )
                        FilterChip(
                            selected = variant == InferenceService.VARIANT_STANDARD,
                            onClick = { variant = InferenceService.VARIANT_STANDARD; steps = 20; cfgText = "6.0" },
                            label = { Text(stringResource(R.string.mode_standard_short)) },
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.resolution_label), style = MaterialTheme.typography.labelMedium)
                        Box {
                            TextButton(onClick = { resMenu = true }) { Text(preset.label) }
                            DropdownMenu(expanded = resMenu, onDismissRequest = { resMenu = false }) {
                                refs.firstOrNull()?.let { firstRef ->
                                    val (mw, mh) = matchAspectRatio(firstRef.width, firstRef.height, maxOf(profile.resolution, 512))
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.edit_match_ref1, mw, mh)) },
                                        onClick = {
                                            preset = ResolutionPreset("$mw × $mh", mw, mh)
                                            resMenu = false
                                        },
                                    )
                                }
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
                            FilterChip(selected = steps == s, onClick = { steps = s }, label = { Text("$s") })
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
                            label = { Text(stringResource(R.string.seed_label)) },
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

                    SecurePromptField(
                        value = negative,
                        onValueChange = { negative = it },
                        label = stringResource(R.string.negative_prompt_label) + " · " + stringResource(R.string.optional),
                        placeholder = stringResource(R.string.negative_prompt_placeholder),
                        usePrivacyKeyboard = usePrivacyKeyboard,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                }
            }
        }

        ResultSection(
            bitmap = activeItem?.bitmap,
            busy = busy,
            progress = progress,
            placeholder = stringResource(R.string.edit_placeholder),
            activeBackend = activeBackend,
            stageStartMs = stageStartMs,
            activeItem = activeItem,
            history = history,
            onSelectHistory = onSelectHistory,
            onReuseSeed = onReuseSeed,
            continueEditLabel = stringResource(R.string.continue_editing_button),
            onContinueEdit = onContinueEdit,
            onCancel = onCancel,
            onClearRam = onClearRam,
            onSaveVault = onSaveVault,
            onExportResult = onExportResult,
        )
    }

    inspectingRef?.let { ref ->
        ZoomableImageDialog(
            bitmap = ref.bitmap,
            title = "${ref.width} × ${ref.height} · ${stringResource(R.string.zoom_viewer_ram_note)}",
            onDismiss = { inspectingRef = null },
        )
    }

    if (showMaskDialog && refs.isNotEmpty()) {
        MaskEditorDialog(
            baseBitmap = refs.first().bitmap,
            initialStrokes = maskStrokes,
            initialStrength = inpaintStrength,
            onApply = { newStrokes, newStrength ->
                maskStrokes = newStrokes
                inpaintStrength = newStrength
                showMaskDialog = false
            },
            onDismiss = { showMaskDialog = false },
        )
    }
}
