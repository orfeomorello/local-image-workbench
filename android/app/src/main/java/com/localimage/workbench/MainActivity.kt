package com.localimage.workbench

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import java.security.SecureRandom
import java.util.UUID

class MainActivity : FragmentActivity() {
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Anti-leak: blocca screenshot, registrazione schermo e anteprima nel task switcher.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        }
        // Anti-tapjacking, no autofill, e protezione Accessibility (Android 14+).
        window.decorView.filterTouchesWhenObscured = true
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            window.decorView.setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        }
        // Sweep TTL del Vault anche ad app chiusa (job WorkManager persistito).
        VaultSweeper.schedulePeriodic(this)

        // Permesso runtime notifiche (Android 13+): serve per la barra di avanzamento del FGS.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val settings = Settings(this)
        var profile = HardwareProfiler.detect(this)
        var notice: String? = null

        // Downgrade automatico se l'ultima esecuzione di :inference e' stata terminata per OOM (lmkd).
        if (ProcessHealth.consumeLmkdExit(this)) {
            val down = HardwareProfiler.downgrade(profile)
            if (down != null) {
                profile = down
                settings.profileOverride = down.overrideLabel
                notice = getString(R.string.profile_downgraded_lmkd, down.name, down.resolution)
            } else {
                notice = getString(R.string.lmkd_no_further_downgrade)
            }
        }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = androidx.compose.ui.graphics.Color(0xFF0D1016),
                    surface = androidx.compose.ui.graphics.Color(0xFF11161F),
                )
            ) {
                LocalImageWorkbenchApp(profile, notice)
            }
        }
    }
}

private const val MAX_SESSION_HISTORY = 5

@Composable
fun LocalImageWorkbenchApp(initialProfile: HardwareProfile, initialNotice: String?) {
    val ctx = LocalContext.current
    val settings = remember { Settings(ctx) }
    val vault = remember { Vault(ctx) }
    var profile by remember { mutableStateOf(initialProfile) }
    var notice by remember { mutableStateOf(initialNotice) }
    var status by remember {
        mutableStateOf(
            ctx.getString(R.string.status_profile, initialProfile.name, initialProfile.ramGb, initialProfile.vulkan.toString())
        )
    }
    var onboardingDone by remember { mutableStateOf(settings.onboardingDone) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<InferenceProgress?>(null) }
    var stageStartMs by remember { mutableLongStateOf(0L) }
    var currentStage by remember { mutableStateOf("") }
    val sessionHistory = remember { mutableStateListOf<SessionItem>() }
    var activeItem by remember { mutableStateOf<SessionItem?>(null) }
    var reusedSeedEvent by remember { mutableStateOf<Pair<Long, Int>?>(null) }
    var seedSeq by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(0) }
    var resetKey by remember { mutableIntStateOf(0) }
    var vaultEntries by remember { mutableStateOf(vault.listEntries()) }
    var privacyKeyboard by remember { mutableStateOf(settings.privacyKeyboard) }
    var autoWipeBg by remember { mutableStateOf(settings.autoWipeBackground) }
    var vaultUnlocked by remember { mutableStateOf(!settings.vaultBiometric) }
    var showPanicDialog by remember { mutableStateOf(false) }
    var panicIncludeVault by remember { mutableStateOf(false) }
    var ram by remember { mutableStateOf(HardwareProfiler.currentRam(ctx)) }
    var activeBackendBadge by remember {
        mutableStateOf(
            ctx.getString(
                if (initialProfile.vulkan) R.string.backend_pending_vulkan else R.string.backend_pending_cpu
            )
        )
    }
    var activeBackendDetail by remember {
        mutableStateOf(ctx.getString(R.string.backend_not_yet_probed))
    }

    LaunchedEffect(busy, tab) {
        while (true) {
            ram = HardwareProfiler.currentRam(ctx)
            delay(if (busy) 2000L else 5000L)
        }
    }

    fun clearAllSessionBitmaps() {
        val current = activeItem
        if (current != null && sessionHistory.none { it.id == current.id }) {
            wipeBitmap(current.bitmap)
        }
        sessionHistory.forEach { wipeBitmap(it.bitmap) }
        sessionHistory.clear()
        activeItem = null
    }

    fun clearActiveFromRam() {
        val current = activeItem ?: return
        sessionHistory.removeAll { it.id == current.id }
        wipeBitmap(current.bitmap)
        activeItem = sessionHistory.firstOrNull()
    }

    // Auto-lock del Vault e (opzionale) wipe RAM quando l'app passa in background.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, autoWipeBg, busy) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                if (settings.vaultBiometric) vaultUnlocked = false
                if (autoWipeBg && !busy) {
                    clearAllSessionBitmaps()
                    resetKey++
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(Unit) {
        onDispose { clearAllSessionBitmaps() }
    }

    // Gestione termica: avvisa e riduce i thread su SEVERE / CRITICAL.
    DisposableEffect(ctx) {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val listener = PowerManager.OnThermalStatusChangedListener { thermal ->
            if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) {
                val reduced = HardwareProfiler.threadsForThermal(profile, thermal)
                profile = HardwareProfiler.withThreads(profile, reduced)
                val msg = ctx.getString(
                    if (thermal >= PowerManager.THERMAL_STATUS_CRITICAL) R.string.thermal_critical else R.string.thermal_severe
                )
                status = msg
                notice = msg
            }
        }
        pm.addThermalStatusListener(ctx.mainExecutor, listener)
        onDispose { pm.removeThermalStatusListener(listener) }
    }

    fun refreshVault() {
        vaultEntries = vault.listEntries()
    }

    fun launchInference(request: InferenceRequest) {
        if (busy) return
        busy = true
        ram = HardwareProfiler.currentRam(ctx)
        val resolvedSeed = if (request.seed < 0L) {
            SecureRandom().nextInt(Int.MAX_VALUE - 1).toLong() + 1L
        } else {
            request.seed
        }
        val effectiveRequest = request.copy(seed = resolvedSeed)
        activeItem = null
        currentStage = "probe"
        stageStartMs = System.currentTimeMillis()
        progress = InferenceProgress("probe", "", 0, 0)
        status = ctx.getString(R.string.status_generating)
        InferenceClient.run(
            context = ctx,
            request = effectiveRequest,
            onProgress = { p ->
                if (p.stage == InferenceService.STAGE_BACKEND) {
                    activeBackendBadge = p.detail.substringBefore('|', p.detail)
                    activeBackendDetail = p.detail.substringAfter('|', p.detail)
                }
                if (p.stage != currentStage) {
                    currentStage = p.stage
                    stageStartMs = System.currentTimeMillis()
                }
                progress = p
                status = progressText(ctx, p)
            },
            onDone = { bmp ->
                busy = false
                progress = null
                stageStartMs = 0L
                if (bmp != null) {
                    val item = SessionItem(
                        id = UUID.randomUUID().toString(),
                        bitmap = bmp,
                        prompt = effectiveRequest.prompt,
                        seed = resolvedSeed,
                        width = effectiveRequest.width,
                        height = effectiveRequest.height,
                        variant = effectiveRequest.variant,
                        backend = activeBackendBadge,
                        createdAt = System.currentTimeMillis(),
                    )
                    sessionHistory.add(0, item)
                    while (sessionHistory.size > MAX_SESSION_HISTORY) {
                        val evicted = sessionHistory.removeAt(sessionHistory.lastIndex)
                        wipeBitmap(evicted.bitmap)
                    }
                    activeItem = item
                    status = ctx.getString(R.string.status_completed)
                } else {
                    status = ctx.getString(R.string.status_decode_failed)
                }
            },
            onError = { msg ->
                busy = false
                progress = null
                stageStartMs = 0L
                status = msg
            },
            onLmkd = {
                busy = false
                progress = null
                stageStartMs = 0L
                val down = HardwareProfiler.downgrade(profile)
                if (down != null) {
                    profile = down
                    settings.profileOverride = down.overrideLabel
                    val msg = ctx.getString(R.string.lmkd_downgraded, down.name, down.resolution)
                    status = msg
                    notice = msg
                } else {
                    val msg = ctx.getString(R.string.lmkd_no_further_downgrade)
                    status = msg
                    notice = msg
                }
            },
        )
    }

    fun saveToVault(ttlSeconds: Long) {
        val bmp = activeItem?.bitmap ?: return
        val png = pngOf(bmp)
        val thumb = thumbnailPngOf(bmp)
        try {
            val id = vault.save(png, ttlSeconds, thumb)
            if (ttlSeconds > 0) VaultSweeper.scheduleOneShot(ctx, id, ttlSeconds)
        } finally {
            png.fill(0)
            thumb.fill(0)
        }
        refreshVault()
        status = if (ttlSeconds > 0) {
            ctx.getString(R.string.status_saved_vault_ttl, ttlSeconds)
        } else {
            ctx.getString(R.string.status_saved_vault)
        }
    }

    fun reuseSeed(seed: Long) {
        seedSeq++
        reusedSeedEvent = seed to seedSeq
        status = ctx.getString(R.string.seed_reused_status, seed)
    }

    fun panicWipe(includeVault: Boolean) {
        InferenceClient.panicWipe(ctx)
        clearAllSessionBitmaps()
        busy = false
        progress = null
        stageStartMs = 0L
        resetKey++
        if (includeVault) {
            val count = vault.listEntries().size
            vault.shredAll()
            refreshVault()
            status = ctx.getString(R.string.session_reset_vault, count)
        } else {
            status = ctx.getString(R.string.session_reset_ram)
        }
    }

    if (!onboardingDone) {
        OnboardingFlow(
            profile = profile,
            settings = settings,
            privacyKeyboard = privacyKeyboard,
            onPrivacyKeyboardChange = { privacyKeyboard = it; settings.privacyKeyboard = it },
            onFinish = { msg ->
                onboardingDone = true
                if (msg != null) status = msg
            },
        )
        return
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Filled.Create, contentDescription = stringResource(R.string.nav_t2i)) },
                    label = { Text(stringResource(R.string.nav_t2i)) },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.nav_edit)) },
                    label = { Text(stringResource(R.string.nav_edit)) },
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Filled.Build, contentDescription = stringResource(R.string.nav_models)) },
                    label = { Text(stringResource(R.string.nav_models)) },
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { tab = 3 },
                    icon = { Icon(Icons.Filled.Lock, contentDescription = stringResource(R.string.nav_vault)) },
                    label = { Text(stringResource(R.string.nav_vault)) },
                )
            }
        },
    ) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge)
                    Text(stringResource(R.string.app_subtitle), style = MaterialTheme.typography.bodySmall)
                }
                LanguageSelector()
                Button(
                    onClick = {
                        panicIncludeVault = false
                        showPanicDialog = true
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.top_reset_btn))
                    Text(" " + stringResource(R.string.top_reset_btn), style = MaterialTheme.typography.labelMedium)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Badge(profile.name)
                Badge(activeBackendBadge)
                Badge(stringResource(R.string.top_zero_trace))
                Badge(getString(R.string.badge_threads, profile.threads))
            }

            // Spia RAM libera
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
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

            notice?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            val profileWarning = profile.warning
            if (profileWarning != null) {
                Text(profileWarning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }

            when (tab) {
                0 -> key(resetKey) {
                    TextToImageTab(
                        profile = profile,
                        activeItem = activeItem,
                        history = sessionHistory,
                        busy = busy,
                        progress = progress,
                        activeBackend = activeBackendBadge,
                        stageStartMs = stageStartMs,
                        usePrivacyKeyboard = privacyKeyboard,
                        reusedSeedEvent = reusedSeedEvent,
                        onSelectHistory = { activeItem = it },
                        onReuseSeed = ::reuseSeed,
                        onGenerate = ::launchInference,
                        onCancel = {
                            InferenceClient.cancel(ctx)
                            status = ctx.getString(R.string.status_cancelling)
                        },
                        onClearRam = {
                            clearActiveFromRam()
                            status = ctx.getString(R.string.status_cleared_ram)
                        },
                        onSaveVault = ::saveToVault,
                        onExportResult = { ok ->
                            status = ctx.getString(if (ok) R.string.export_done else R.string.export_failed)
                        },
                    )
                }
                1 -> key(resetKey) {
                    EditorTab(
                        profile = profile,
                        activeItem = activeItem,
                        history = sessionHistory,
                        busy = busy,
                        progress = progress,
                        activeBackend = activeBackendBadge,
                        stageStartMs = stageStartMs,
                        usePrivacyKeyboard = privacyKeyboard,
                        reusedSeedEvent = reusedSeedEvent,
                        onSelectHistory = { activeItem = it },
                        onReuseSeed = ::reuseSeed,
                        onGenerate = ::launchInference,
                        onCancel = {
                            InferenceClient.cancel(ctx)
                            status = ctx.getString(R.string.status_cancelling)
                        },
                        onClearRam = {
                            clearActiveFromRam()
                            status = ctx.getString(R.string.status_cleared_ram)
                        },
                        onSaveVault = ::saveToVault,
                        onExportResult = { ok ->
                            status = ctx.getString(if (ok) R.string.export_done else R.string.export_failed)
                        },
                        onStatus = { status = it },
                    )
                }
                2 -> ModelsTab(
                    profile = profile,
                    settings = settings,
                    activeBackendBadge = activeBackendBadge,
                    activeBackendDetail = activeBackendDetail,
                    onStatus = { status = it },
                )
                else -> VaultPrivacyTab(
                    vault = vault,
                    entries = vaultEntries,
                    settings = settings,
                    unlocked = vaultUnlocked,
                    onUnlockedChange = { vaultUnlocked = it },
                    privacyKeyboard = privacyKeyboard,
                    onPrivacyKeyboardChange = { privacyKeyboard = it; settings.privacyKeyboard = it },
                    autoWipeBg = autoWipeBg,
                    onAutoWipeBgChange = { autoWipeBg = it; settings.autoWipeBackground = it },
                    onReopenOnboarding = { onboardingDone = false },
                    onVaultChanged = ::refreshVault,
                    onPanicWipe = ::panicWipe,
                    onStatus = { status = it },
                )
            }

            HorizontalDivider()
            Text(status, style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.vault_count, vaultEntries.size),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    if (showPanicDialog) {
        AlertDialog(
            onDismissRequest = { showPanicDialog = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(stringResource(R.string.panic_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.panic_explain_session), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.panic_explain_full), style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = panicIncludeVault, onCheckedChange = { panicIncludeVault = it })
                        Text(stringResource(R.string.privacy_include_vault), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showPanicDialog = false
                        panicWipe(panicIncludeVault)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(
                        stringResource(
                            if (panicIncludeVault) R.string.panic_confirm_full else R.string.panic_confirm_session
                        )
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showPanicDialog = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun getString(resId: Int, vararg args: Any): String {
    return LocalContext.current.getString(resId, *args)
}

@Composable
fun LanguageSelector() {
    val ctx = LocalContext.current
    val activity = ctx.findActivity()
    val current = Settings(ctx).language
    val languages = remember { LocaleHelper.availableLanguages(ctx) }
    var expanded by remember { mutableStateOf(false) }
    val currentLabel = if (current == Settings.LOCALE_SYSTEM) {
        stringResource(R.string.language_system)
    } else {
        languages.firstOrNull { it.tag == current }?.displayName ?: current
    }
    Box {
        TextButton(onClick = { expanded = true }) { Text(currentLabel) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.language_system)) },
                onClick = {
                    expanded = false
                    activity?.let { LocaleHelper.setLanguage(it, Settings.LOCALE_SYSTEM) }
                },
            )
            languages.forEach { lang ->
                DropdownMenuItem(
                    text = { Text(lang.displayName) },
                    onClick = {
                        expanded = false
                        activity?.let { LocaleHelper.setLanguage(it, lang.tag) }
                    },
                )
            }
        }
    }
}
