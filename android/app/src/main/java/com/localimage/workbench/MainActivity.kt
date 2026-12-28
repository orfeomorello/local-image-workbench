package com.localimage.workbench

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.launch
import java.security.SecureRandom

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
        settings.migrateIfNeeded()
        var profile = HardwareProfiler.detect(this)
        var notice: String? = null

        // Ripristino automatico se l'ultima esecuzione di :inference e' stata terminata per OOM (lmkd).
        if (ProcessHealth.consumeLmkdExit(this)) {
            if (!settings.forceCpuFallback && profile.vulkan) {
                settings.forceCpuFallback = true
                notice = getString(R.string.lmkd_switched_cpu, "")
            } else {
                val down = HardwareProfiler.downgrade(profile)
                if (down != null) {
                    profile = down
                    settings.profileOverride = down.overrideLabel
                    notice = getString(R.string.profile_downgraded_lmkd, down.name, down.resolution)
                } else {
                    val snap = HardwareProfiler.currentRam(this)
                    notice = getString(R.string.lmkd_no_further_downgrade_detail, snap.availMb / 1024f, "")
                }
            }
        }

        SessionStore.initSessionIfNeeded(this, profile, settings.forceCpuFallback, notice)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Color(0xFF0D1016),
                    surface = Color(0xFF141A24),
                    surfaceVariant = Color(0xFF1C2432),
                )
            ) {
                LocalImageWorkbenchApp(profile)
            }
        }
    }

    override fun onDestroy() {
        // Zero-Trace: azzera la RAM solo alla chiusura esplicita dell'app (non su blocco schermo/rotazione).
        if (isFinishing && !SessionStore.busy) {
            SessionStore.wipeAll()
        }
        super.onDestroy()
    }
}

@Composable
fun LocalImageWorkbenchApp(initialProfile: HardwareProfile) {
    val ctx = LocalContext.current
    val appCtx = remember(ctx) { ctx.applicationContext }
    val settings = remember { Settings(appCtx) }
    val vault = remember { Vault(appCtx) }
    val keyboardController = remember { PrivacyKeyboardController() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val scrollState = rememberScrollState()
    val uiScope = rememberCoroutineScope()

    val profile = SessionStore.activeProfile ?: initialProfile
    val busy = SessionStore.busy
    val tab = SessionStore.tab
    val showSettings = SessionStore.showSettings
    val resetKey = SessionStore.resetKey

    var onboardingDone by remember { mutableStateOf(settings.onboardingDone) }
    var vaultEntries by remember { mutableStateOf(vault.listEntries()) }
    var privacyKeyboard by remember { mutableStateOf(settings.privacyKeyboard) }
    var clearPromptOnGenerate by remember { mutableStateOf(settings.clearPromptOnGenerate) }
    var autoWipeBg by remember { mutableStateOf(settings.autoWipeBackground) }
    var keepScreenOn by remember { mutableStateOf(settings.keepScreenOn) }
    var wifiOnly by remember { mutableStateOf(settings.wifiOnly) }
    var airgap by remember { mutableStateOf(settings.airgap) }
    var vaultUnlocked by remember { mutableStateOf(!settings.vaultBiometric) }
    var showPanicDialog by remember { mutableStateOf(false) }
    var panicIncludeVault by remember { mutableStateOf(false) }
    var ram by remember { mutableStateOf(HardwareProfiler.currentRam(appCtx)) }

    fun showMessage(msg: String, isError: Boolean = false) {
        SessionStore.showMessage(msg, isError)
    }

    fun setForceCpu(enabled: Boolean) {
        SessionStore.applyForceCpu(LocaleHelper.wrap(appCtx), settings, profile, enabled)
    }

    fun resetAutoProfile() {
        settings.profileOverride = null
        val detected = HardwareProfiler.detect(appCtx)
        SessionStore.activeProfile = detected
        showMessage(
            ctx.getString(R.string.profile_reset_done, detected.name, detected.ramGb, detected.resolution),
            isError = false,
        )
    }

    fun handleLmkd() {
        SessionStore.busy = false
        SessionStore.progress = null
        SessionStore.stageStartMs = 0L
        val launchTs = SessionStore.lastLaunchMs
        val diedStage = SessionStore.currentStage
        val curProfile = SessionStore.activeProfile ?: initialProfile
        val wasGpu = !SessionStore.forceCpuFallback && (
            SessionStore.lastActiveBackend.contains("Vulkan", ignoreCase = true) ||
                SessionStore.lastActiveBackend.contains("Hexagon", ignoreCase = true) ||
                (SessionStore.lastActiveBackend.isBlank() && curProfile.vulkan)
            )
        // Attende brevemente che ActivityManager registri l'ApplicationExitInfo reale.
        mainHandler.postDelayed({
            val locCtx = LocaleHelper.wrap(appCtx)
            val report = ProcessHealth.latestInferenceExit(appCtx, launchTs)
            val freshRam = HardwareProfiler.currentRam(appCtx)
            ram = freshRam
            settings.lastLmkdCheck = System.currentTimeMillis()
            val rssNote = if (report != null && report.rssMb > 0L) " · RSS ${report.rssMb} MB" else ""

            if (report != null && report.isNativeCrash && !report.isLowMemory) {
                val baseSig = report.signalName ?: report.description
                val diagParts = listOfNotNull(
                    baseSig,
                    diedStage.takeIf { it.isNotBlank() }?.let { "stage=$it" },
                    report.crashHint,
                ).joinToString(" · ")
                if (wasGpu) {
                    SessionStore.applyForceCpu(locCtx, settings, curProfile, true)
                    SessionStore.showMessage(locCtx.getString(R.string.native_crash_switched_cpu, diagParts), isError = true)
                } else {
                    SessionStore.showMessage(locCtx.getString(R.string.native_crash_detail, diagParts), isError = true)
                }
            } else if (wasGpu) {
                SessionStore.applyForceCpu(locCtx, settings, curProfile, true)
                SessionStore.showMessage(locCtx.getString(R.string.lmkd_switched_cpu, rssNote), isError = true)
            } else {
                val down = HardwareProfiler.downgrade(curProfile)
                if (down != null) {
                    SessionStore.activeProfile = down
                    settings.profileOverride = down.overrideLabel
                    SessionStore.showMessage(locCtx.getString(R.string.lmkd_downgraded, down.name, down.resolution), isError = true)
                } else {
                    SessionStore.showMessage(
                        locCtx.getString(R.string.lmkd_no_further_downgrade_detail, freshRam.availMb / 1024f, rssNote),
                        isError = true,
                    )
                }
            }
        }, 350L)
    }

    fun tryAttachRunningService() {
        if (SessionStore.busy || InferenceClient.isBound) return
        var wasLiveAttached = false
        InferenceClient.attachIfRunning(
            context = appCtx,
            onAttached = { w, h, seed, variant, startMs ->
                wasLiveAttached = true
                val locCtx = LocaleHelper.wrap(appCtx)
                SessionStore.busy = true
                SessionStore.activeWidth = w
                SessionStore.activeHeight = h
                SessionStore.activeSeed = seed
                SessionStore.activeVariant = variant
                SessionStore.lastLaunchMs = startMs
                SessionStore.stageStartMs = startMs
                if (SessionStore.tab >= 2) SessionStore.tab = 0
                SessionStore.showMessage(locCtx.getString(R.string.status_reattached), isError = false)
            },
            onProgress = { p -> SessionStore.handleProgress(p) },
            onDone = { bmp, meta ->
                val locCtx = LocaleHelper.wrap(appCtx)
                SessionStore.handleDone(locCtx, bmp, meta, recovered = !wasLiveAttached)
                if (bmp != null && SessionStore.tab >= 2) SessionStore.tab = 0
            },
            onError = { msg -> SessionStore.handleError(msg) },
            onLmkd = { handleLmkd() },
        )
    }

    LaunchedEffect(Unit) {
        tryAttachRunningService()
    }

    // Mantiene lo schermo acceso (se attivato) SOLO durante una generazione attiva.
    DisposableEffect(busy, keepScreenOn) {
        val win = ctx.findActivity()?.window
        if (busy && keepScreenOn) {
            win?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            win?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            win?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LaunchedEffect(busy, tab, showSettings) {
        while (true) {
            ram = HardwareProfiler.currentRam(appCtx)
            delay(if (busy) 2000L else 5000L)
        }
    }

    LaunchedEffect(showSettings) {
        scrollState.scrollTo(0)
    }

    // Chiude automaticamente la Tastiera Privata cambiando scheda, aprendo Impostazioni o dopo Azzera sessione.
    LaunchedEffect(tab, showSettings, resetKey, privacyKeyboard) {
        keyboardController.dismiss()
    }

    BackHandler(enabled = keyboardController.isOpen) {
        keyboardController.dismiss()
    }

    BackHandler(enabled = showSettings && !keyboardController.isOpen) {
        SessionStore.showSettings = false
    }

    // Auto-lock del Vault e (opzionale) wipe RAM in background; riaggancio automatico al ritorno.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, autoWipeBg) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    keyboardController.dismiss()
                    if (settings.vaultBiometric) vaultUnlocked = false
                    if (autoWipeBg && !SessionStore.busy) {
                        SessionStore.wipeAll()
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    ram = HardwareProfiler.currentRam(appCtx)
                    tryAttachRunningService()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Gestione termica: avvisa e riduce i thread su SEVERE / CRITICAL.
    DisposableEffect(appCtx) {
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val listener = PowerManager.OnThermalStatusChangedListener { thermal ->
            if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) {
                val cur = SessionStore.activeProfile ?: initialProfile
                val reduced = HardwareProfiler.threadsForThermal(cur, thermal)
                SessionStore.activeProfile = HardwareProfiler.withThreads(cur, reduced)
                val locCtx = LocaleHelper.wrap(appCtx)
                val msg = locCtx.getString(
                    if (thermal >= PowerManager.THERMAL_STATUS_CRITICAL) R.string.thermal_critical else R.string.thermal_severe
                )
                SessionStore.showMessage(msg, isError = true)
            }
        }
        pm.addThermalStatusListener(appCtx.mainExecutor, listener)
        onDispose { pm.removeThermalStatusListener(listener) }
    }

    fun refreshVault() {
        vaultEntries = vault.listEntries()
    }

    fun launchInference(request: InferenceRequest) {
        if (SessionStore.busy) return
        keyboardController.dismiss()
        SessionStore.busy = true
        SessionStore.bannerText = null
        ram = HardwareProfiler.currentRam(appCtx)
        val resolvedSeed = if (request.seed < 0L) {
            SecureRandom().nextInt(Int.MAX_VALUE - 1).toLong() + 1L
        } else {
            request.seed
        }
        val effectiveRequest = request.copy(
            seed = resolvedSeed,
            variant = InferenceService.VARIANT_TURBO,
            forceCpu = SessionStore.forceCpuFallback,
        )
        // Privacy: cancella subito prompt e prompt negativo dallo schermo/RAM appena si avvia la generazione.
        if (clearPromptOnGenerate) {
            SessionStore.clearPrompts()
        } else {
            SessionStore.activePrompt = effectiveRequest.prompt
        }
        SessionStore.activeSeed = resolvedSeed
        SessionStore.activeWidth = effectiveRequest.width
        SessionStore.activeHeight = effectiveRequest.height
        SessionStore.activeVariant = effectiveRequest.variant
        SessionStore.activeItem = null
        SessionStore.currentStage = "probe"
        val now = System.currentTimeMillis()
        SessionStore.lastLaunchMs = now
        SessionStore.lastActiveBackend = ""
        SessionStore.stageStartMs = now
        SessionStore.progress = InferenceProgress("probe", "", 0, 0)
        InferenceClient.run(
            context = appCtx,
            request = effectiveRequest,
            onProgress = { p -> SessionStore.handleProgress(p) },
            onDone = { bmp, meta ->
                SessionStore.handleDone(LocaleHelper.wrap(appCtx), bmp, meta, recovered = false)
            },
            onError = { msg -> SessionStore.handleError(msg) },
            onLmkd = { handleLmkd() },
        )
    }

    fun cancelInference() {
        InferenceClient.cancel(appCtx)
        showMessage(ctx.getString(R.string.status_cancelling), isError = false)
        // Safety fallback: sblocca la UI se il servizio non risponde entro 5s.
        mainHandler.postDelayed({
            if (SessionStore.busy) {
                InferenceClient.panicWipe(appCtx)
                SessionStore.busy = false
                SessionStore.progress = null
                SessionStore.stageStartMs = 0L
                SessionStore.showMessage(LocaleHelper.wrap(appCtx).getString(R.string.status_cancelled), isError = false)
            }
        }, 5000L)
    }

    fun saveToVault(ttlSeconds: Long) {
        val bmp = SessionStore.activeItem?.bitmap ?: return
        val png = pngOf(bmp)
        val thumb = thumbnailPngOf(bmp)
        try {
            val id = vault.save(png, ttlSeconds, thumb)
            if (ttlSeconds > 0) VaultSweeper.scheduleOneShot(appCtx, id, ttlSeconds)
        } finally {
            png.fill(0)
            thumb.fill(0)
        }
        refreshVault()
        val msg = if (ttlSeconds > 0) {
            ctx.getString(R.string.status_saved_vault_ttl, ttlSeconds)
        } else {
            ctx.getString(R.string.status_saved_vault)
        }
        showMessage(msg, isError = false)
    }

    fun reuseSeed(seed: Long) {
        SessionStore.seedSeq++
        SessionStore.reusedSeedEvent = seed to SessionStore.seedSeq
        showMessage(ctx.getString(R.string.seed_reused_status, seed), isError = false)
    }

    fun continueEditingActive(fromEditor: Boolean) {
        val bmp = SessionStore.activeItem?.bitmap ?: return
        if (bmp.isRecycled) return
        val copy = bmp.copy(Bitmap.Config.ARGB_8888, true) ?: return
        SessionStore.pendingEditBitmapEvent?.let { wipeBitmap(it.first) }
        SessionStore.editSeq++
        SessionStore.pendingEditBitmapEvent = copy to SessionStore.editSeq
        SessionStore.tab = 1
        uiScope.launch { scrollState.animateScrollTo(0) }
        showMessage(
            ctx.getString(if (fromEditor) R.string.continue_editing_status else R.string.sent_to_editor_status),
            isError = false,
        )
    }

    fun panicWipe(includeVault: Boolean) {
        keyboardController.dismiss()
        InferenceClient.panicWipe(appCtx)
        SessionStore.wipeAll()
        if (includeVault) {
            val count = vault.listEntries().size
            vault.shredAll()
            refreshVault()
            showMessage(ctx.getString(R.string.session_reset_vault, count), isError = false)
        } else {
            showMessage(ctx.getString(R.string.session_reset_ram), isError = false)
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
                airgap = settings.airgap
                wifiOnly = settings.wifiOnly
                if (msg != null) showMessage(msg, isError = false)
            },
        )
        return
    }

    CompositionLocalProvider(LocalPrivacyKeyboard provides keyboardController) {
        Scaffold(
            bottomBar = {
                if (keyboardController.isOpen) {
                    InAppPrivacyKeyboard(
                        fieldLabel = keyboardController.label,
                        text = keyboardController.text,
                        onTextChange = { keyboardController.applyText(it) },
                        allowNewline = keyboardController.allowNewline,
                        onClose = { keyboardController.dismiss() },
                    )
                } else if (!showSettings) {
                    NavigationBar {
                        NavigationBarItem(
                            selected = tab == 0,
                            onClick = { SessionStore.tab = 0 },
                            icon = { Icon(Icons.Filled.Create, contentDescription = stringResource(R.string.nav_t2i)) },
                            label = { Text(stringResource(R.string.nav_t2i)) },
                        )
                        NavigationBarItem(
                            selected = tab == 1,
                            onClick = { SessionStore.tab = 1 },
                            icon = { Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.nav_edit)) },
                            label = { Text(stringResource(R.string.nav_edit)) },
                        )
                        NavigationBarItem(
                            selected = tab == 2,
                            onClick = { SessionStore.tab = 2 },
                            icon = { Icon(Icons.Filled.Build, contentDescription = stringResource(R.string.nav_models)) },
                            label = { Text(stringResource(R.string.nav_models)) },
                        )
                        NavigationBarItem(
                            selected = tab == 3,
                            onClick = { SessionStore.tab = 3 },
                            icon = { Icon(Icons.Filled.Lock, contentDescription = stringResource(R.string.nav_vault)) },
                            label = { Text(stringResource(R.string.nav_vault)) },
                        )
                    }
                }
            },
        ) { innerPadding ->
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Header: barra Impostazioni (con freccia indietro) oppure header principale con rotellina + Azzera
                if (showSettings) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        IconButton(onClick = { SessionStore.showSettings = false }) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.onb_back),
                            )
                        }
                        Text(stringResource(R.string.nav_settings), style = MaterialTheme.typography.titleLarge)
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Badge(SessionStore.activeBackendBadge)
                                Badge(stringResource(R.string.top_zero_trace))
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            IconButton(
                                onClick = {
                                    keyboardController.dismiss()
                                    SessionStore.showSettings = true
                                },
                            ) {
                                Icon(
                                    Icons.Filled.Settings,
                                    contentDescription = stringResource(R.string.nav_settings),
                                )
                            }
                            FilledTonalButton(
                                onClick = {
                                    keyboardController.dismiss()
                                    panicIncludeVault = false
                                    showPanicDialog = true
                                },
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.top_reset_btn))
                                Text(" " + stringResource(R.string.top_reset_btn), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }

                // Banner di stato / errore sempre visibile in alto e richiudibile
                SessionStore.bannerText?.let { msg ->
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (SessionStore.bannerIsError) {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                            },
                        ),
                        border = BorderStroke(
                            1.dp,
                            if (SessionStore.bannerIsError) MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
                            else MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                msg,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { SessionStore.bannerText = null }) {
                                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.dismiss))
                            }
                        }
                    }
                }

                if (showSettings) {
                    SettingsScreen(
                        profile = profile,
                        settings = settings,
                        ram = ram,
                        privacyKeyboard = privacyKeyboard,
                        onPrivacyKeyboardChange = { privacyKeyboard = it; settings.privacyKeyboard = it },
                        clearPromptOnGenerate = clearPromptOnGenerate,
                        onClearPromptOnGenerateChange = { clearPromptOnGenerate = it; settings.clearPromptOnGenerate = it },
                        autoWipeBg = autoWipeBg,
                        onAutoWipeBgChange = { autoWipeBg = it; settings.autoWipeBackground = it },
                        keepScreenOn = keepScreenOn,
                        onKeepScreenOnChange = { keepScreenOn = it; settings.keepScreenOn = it },
                        wifiOnly = wifiOnly,
                        onWifiOnlyChange = { wifiOnly = it; settings.wifiOnly = it },
                        airgap = airgap,
                        onAirgapChange = { on ->
                            airgap = on
                            settings.airgap = on
                            if (on) showMessage(ctx.getString(R.string.models_airgap_blocked), isError = false)
                        },
                        forceCpu = SessionStore.forceCpuFallback,
                        onForceCpuChange = ::setForceCpu,
                        onResetProfile = ::resetAutoProfile,
                        activeBackendBadge = SessionStore.activeBackendBadge,
                        activeBackendDetail = SessionStore.activeBackendDetail,
                        onReopenOnboarding = {
                            SessionStore.showSettings = false
                            onboardingDone = false
                        },
                        onPanicWipe = ::panicWipe,
                    )
                } else when (tab) {
                    0 -> key(resetKey) {
                        TextToImageTab(
                            profile = profile,
                            activeItem = SessionStore.activeItem,
                            history = SessionStore.sessionHistory,
                            busy = busy,
                            progress = SessionStore.progress,
                            activeBackend = SessionStore.activeBackendBadge,
                            stageStartMs = SessionStore.stageStartMs,
                            usePrivacyKeyboard = privacyKeyboard,
                            reusedSeedEvent = SessionStore.reusedSeedEvent,
                            onOpenModels = { SessionStore.tab = 2 },
                            onSelectHistory = { SessionStore.activeItem = it },
                            onReuseSeed = ::reuseSeed,
                            onContinueEdit = { continueEditingActive(fromEditor = false) },
                            onGenerate = ::launchInference,
                            onCancel = ::cancelInference,
                            onClearRam = {
                                SessionStore.clearActiveFromRam()
                                showMessage(ctx.getString(R.string.status_cleared_ram), isError = false)
                            },
                            onSaveVault = ::saveToVault,
                            onExportResult = { ok ->
                                showMessage(ctx.getString(if (ok) R.string.export_done else R.string.export_failed), isError = !ok)
                            },
                        )
                    }
                    1 -> key(resetKey) {
                        EditorTab(
                            profile = profile,
                            activeItem = SessionStore.activeItem,
                            history = SessionStore.sessionHistory,
                            busy = busy,
                            progress = SessionStore.progress,
                            activeBackend = SessionStore.activeBackendBadge,
                            stageStartMs = SessionStore.stageStartMs,
                            usePrivacyKeyboard = privacyKeyboard,
                            reusedSeedEvent = SessionStore.reusedSeedEvent,
                            pendingEditBitmapEvent = SessionStore.pendingEditBitmapEvent,
                            onConsumePendingEdit = { SessionStore.pendingEditBitmapEvent = null },
                            onOpenModels = { SessionStore.tab = 2 },
                            onSelectHistory = { SessionStore.activeItem = it },
                            onReuseSeed = ::reuseSeed,
                            onContinueEdit = { continueEditingActive(fromEditor = true) },
                            onGenerate = ::launchInference,
                            onCancel = ::cancelInference,
                            onClearRam = {
                                SessionStore.clearActiveFromRam()
                                showMessage(ctx.getString(R.string.status_cleared_ram), isError = false)
                            },
                            onSaveVault = ::saveToVault,
                            onExportResult = { ok ->
                                showMessage(ctx.getString(if (ok) R.string.export_done else R.string.export_failed), isError = !ok)
                            },
                            onStatus = { showMessage(it, isError = false) },
                        )
                    }
                    2 -> ModelsTab(
                        profile = profile,
                        settings = settings,
                        wifiOnly = wifiOnly,
                        airgap = airgap,
                        onOpenSettings = { SessionStore.showSettings = true },
                        onStatus = { showMessage(it, isError = false) },
                    )
                    else -> VaultPrivacyTab(
                        vault = vault,
                        entries = vaultEntries,
                        settings = settings,
                        unlocked = vaultUnlocked,
                        onUnlockedChange = { vaultUnlocked = it },
                        onVaultChanged = ::refreshVault,
                        onStatus = { showMessage(it, isError = false) },
                    )
                }
            }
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
