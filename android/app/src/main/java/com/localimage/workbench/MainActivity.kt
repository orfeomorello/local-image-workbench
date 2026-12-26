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
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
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

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Color(0xFF0D1016),
                    surface = Color(0xFF141A24),
                    surfaceVariant = Color(0xFF1C2432),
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
    val keyboardController = remember { PrivacyKeyboardController() }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val scrollState = rememberScrollState()
    val uiScope = rememberCoroutineScope()

    var profile by remember { mutableStateOf(initialProfile) }
    var bannerText by remember { mutableStateOf(initialNotice) }
    var bannerIsError by remember { mutableStateOf(initialNotice != null) }
    var onboardingDone by remember { mutableStateOf(settings.onboardingDone) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<InferenceProgress?>(null) }
    var stageStartMs by remember { mutableLongStateOf(0L) }
    var currentStage by remember { mutableStateOf("") }
    val sessionHistory = remember { mutableStateListOf<SessionItem>() }
    var activeItem by remember { mutableStateOf<SessionItem?>(null) }
    var reusedSeedEvent by remember { mutableStateOf<Pair<Long, Int>?>(null) }
    var seedSeq by remember { mutableIntStateOf(0) }
    var pendingEditBitmapEvent by remember { mutableStateOf<Pair<Bitmap, Int>?>(null) }
    var editSeq by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(0) }
    var resetKey by remember { mutableIntStateOf(0) }
    var vaultEntries by remember { mutableStateOf(vault.listEntries()) }
    var privacyKeyboard by remember { mutableStateOf(settings.privacyKeyboard) }
    var autoWipeBg by remember { mutableStateOf(settings.autoWipeBackground) }
    var forceCpuFallback by remember { mutableStateOf(settings.forceCpuFallback) }
    var lastLaunchMs by remember { mutableLongStateOf(0L) }
    var lastActiveBackend by remember { mutableStateOf("") }
    var vaultUnlocked by remember { mutableStateOf(!settings.vaultBiometric) }
    var showPanicDialog by remember { mutableStateOf(false) }
    var panicIncludeVault by remember { mutableStateOf(false) }
    var ram by remember { mutableStateOf(HardwareProfiler.currentRam(ctx)) }
    var activeBackendBadge by remember {
        mutableStateOf(
            ctx.getString(
                when {
                    settings.forceCpuFallback -> R.string.backend_cpu_safe_badge
                    initialProfile.vulkan12 -> R.string.backend_pending_vulkan
                    else -> R.string.backend_pending_cpu
                }
            )
        )
    }
    var activeBackendDetail by remember {
        mutableStateOf(
            ctx.getString(
                if (settings.forceCpuFallback) R.string.backend_cpu_safe_detail else R.string.backend_not_yet_probed
            )
        )
    }

    fun showMessage(msg: String, isError: Boolean = false) {
        bannerText = msg
        bannerIsError = isError
    }

    fun setForceCpu(enabled: Boolean) {
        forceCpuFallback = enabled
        settings.forceCpuFallback = enabled
        if (enabled) {
            activeBackendBadge = ctx.getString(R.string.backend_cpu_safe_badge)
            activeBackendDetail = ctx.getString(R.string.backend_cpu_safe_detail)
        } else {
            activeBackendBadge = ctx.getString(
                if (profile.vulkan12) R.string.backend_pending_vulkan else R.string.backend_pending_cpu
            )
            activeBackendDetail = ctx.getString(R.string.backend_not_yet_probed)
        }
    }

    fun resetAutoProfile() {
        settings.profileOverride = null
        profile = HardwareProfiler.detect(ctx)
        showMessage(
            ctx.getString(R.string.profile_reset_done, profile.name, profile.ramGb, profile.resolution),
            isError = false,
        )
    }

    LaunchedEffect(busy, tab) {
        while (true) {
            ram = HardwareProfiler.currentRam(ctx)
            delay(if (busy) 2000L else 5000L)
        }
    }

    // Chiude automaticamente la Tastiera Privata cambiando scheda o dopo Azzera sessione.
    LaunchedEffect(tab, resetKey, privacyKeyboard) {
        keyboardController.dismiss()
    }

    BackHandler(enabled = keyboardController.isOpen) {
        keyboardController.dismiss()
    }

    fun clearAllSessionBitmaps() {
        val current = activeItem
        if (current != null && sessionHistory.none { it.id == current.id }) {
            wipeBitmap(current.bitmap)
        }
        sessionHistory.forEach { wipeBitmap(it.bitmap) }
        sessionHistory.clear()
        activeItem = null
        pendingEditBitmapEvent?.let { wipeBitmap(it.first) }
        pendingEditBitmapEvent = null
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
                keyboardController.dismiss()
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
                showMessage(msg, isError = true)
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
        keyboardController.dismiss()
        busy = true
        bannerText = null
        ram = HardwareProfiler.currentRam(ctx)
        val resolvedSeed = if (request.seed < 0L) {
            SecureRandom().nextInt(Int.MAX_VALUE - 1).toLong() + 1L
        } else {
            request.seed
        }
        val effectiveRequest = request.copy(seed = resolvedSeed, forceCpu = forceCpuFallback)
        activeItem = null
        currentStage = "probe"
        lastLaunchMs = System.currentTimeMillis()
        lastActiveBackend = ""
        stageStartMs = lastLaunchMs
        progress = InferenceProgress("probe", "", 0, 0)
        InferenceClient.run(
            context = ctx,
            request = effectiveRequest,
            onProgress = { p ->
                if (p.stage == "probe" && p.detail.isNotBlank()) {
                    lastActiveBackend = p.detail
                }
                if (p.stage == InferenceService.STAGE_BACKEND) {
                    activeBackendBadge = p.detail.substringBefore('|', p.detail)
                    activeBackendDetail = p.detail.substringAfter('|', p.detail)
                    lastActiveBackend = activeBackendBadge
                }
                if (p.stage != currentStage) {
                    currentStage = p.stage
                    stageStartMs = System.currentTimeMillis()
                }
                progress = p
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
                    showMessage(ctx.getString(R.string.status_completed), isError = false)
                } else {
                    showMessage(ctx.getString(R.string.status_decode_failed), isError = true)
                }
            },
            onError = { msg ->
                busy = false
                progress = null
                stageStartMs = 0L
                showMessage(msg, isError = true)
            },
            onLmkd = {
                busy = false
                progress = null
                stageStartMs = 0L
                val launchTs = lastLaunchMs
                val diedStage = currentStage
                val wasGpu = !forceCpuFallback && (
                    lastActiveBackend.contains("Vulkan", ignoreCase = true) ||
                        lastActiveBackend.contains("Hexagon", ignoreCase = true) ||
                        (lastActiveBackend.isBlank() && profile.vulkan)
                    )
                // Attende brevemente che ActivityManager registri l'ApplicationExitInfo reale.
                mainHandler.postDelayed({
                    val report = ProcessHealth.latestInferenceExit(ctx, launchTs)
                    val freshRam = HardwareProfiler.currentRam(ctx)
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
                            setForceCpu(true)
                            showMessage(ctx.getString(R.string.native_crash_switched_cpu, diagParts), isError = true)
                        } else {
                            showMessage(ctx.getString(R.string.native_crash_detail, diagParts), isError = true)
                        }
                    } else if (wasGpu) {
                        setForceCpu(true)
                        showMessage(ctx.getString(R.string.lmkd_switched_cpu, rssNote), isError = true)
                    } else {
                        val down = HardwareProfiler.downgrade(profile)
                        if (down != null) {
                            profile = down
                            settings.profileOverride = down.overrideLabel
                            showMessage(ctx.getString(R.string.lmkd_downgraded, down.name, down.resolution), isError = true)
                        } else {
                            showMessage(
                                ctx.getString(R.string.lmkd_no_further_downgrade_detail, freshRam.availMb / 1024f, rssNote),
                                isError = true,
                            )
                        }
                    }
                }, 350L)
            },
        )
    }

    fun cancelInference() {
        InferenceClient.cancel(ctx)
        showMessage(ctx.getString(R.string.status_cancelling), isError = false)
        // Safety fallback: sblocca la UI se il servizio non risponde entro 5s.
        mainHandler.postDelayed({
            if (busy) {
                InferenceClient.panicWipe(ctx)
                busy = false
                progress = null
                stageStartMs = 0L
                showMessage(ctx.getString(R.string.status_cancelled), isError = false)
            }
        }, 5000L)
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
        val msg = if (ttlSeconds > 0) {
            ctx.getString(R.string.status_saved_vault_ttl, ttlSeconds)
        } else {
            ctx.getString(R.string.status_saved_vault)
        }
        showMessage(msg, isError = false)
    }

    fun reuseSeed(seed: Long) {
        seedSeq++
        reusedSeedEvent = seed to seedSeq
        showMessage(ctx.getString(R.string.seed_reused_status, seed), isError = false)
    }

    fun continueEditingActive(fromEditor: Boolean) {
        val bmp = activeItem?.bitmap ?: return
        if (bmp.isRecycled) return
        val copy = bmp.copy(Bitmap.Config.ARGB_8888, true) ?: return
        pendingEditBitmapEvent?.let { wipeBitmap(it.first) }
        editSeq++
        pendingEditBitmapEvent = copy to editSeq
        tab = 1
        uiScope.launch { scrollState.animateScrollTo(0) }
        showMessage(
            ctx.getString(if (fromEditor) R.string.continue_editing_status else R.string.sent_to_editor_status),
            isError = false,
        )
    }

    fun panicWipe(includeVault: Boolean) {
        keyboardController.dismiss()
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
                } else {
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
                // Header compatto e pulito
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Badge(activeBackendBadge)
                            Badge(stringResource(R.string.top_zero_trace))
                        }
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

                // Banner di stato / errore sempre visibile in alto e richiudibile
                bannerText?.let { msg ->
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (bannerIsError) {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                            },
                        ),
                        border = BorderStroke(
                            1.dp,
                            if (bannerIsError) MaterialTheme.colorScheme.error.copy(alpha = 0.6f)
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
                            IconButton(onClick = { bannerText = null }) {
                                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.dismiss))
                            }
                        }
                    }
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
                            onOpenModels = { tab = 2 },
                            onSelectHistory = { activeItem = it },
                            onReuseSeed = ::reuseSeed,
                            onContinueEdit = { continueEditingActive(fromEditor = false) },
                            onGenerate = ::launchInference,
                            onCancel = ::cancelInference,
                            onClearRam = {
                                clearActiveFromRam()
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
                            activeItem = activeItem,
                            history = sessionHistory,
                            busy = busy,
                            progress = progress,
                            activeBackend = activeBackendBadge,
                            stageStartMs = stageStartMs,
                            usePrivacyKeyboard = privacyKeyboard,
                            reusedSeedEvent = reusedSeedEvent,
                            pendingEditBitmapEvent = pendingEditBitmapEvent,
                            onConsumePendingEdit = { pendingEditBitmapEvent = null },
                            onOpenModels = { tab = 2 },
                            onSelectHistory = { activeItem = it },
                            onReuseSeed = ::reuseSeed,
                            onContinueEdit = { continueEditingActive(fromEditor = true) },
                            onGenerate = ::launchInference,
                            onCancel = ::cancelInference,
                            onClearRam = {
                                clearActiveFromRam()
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
                        ram = ram,
                        forceCpu = forceCpuFallback,
                        onForceCpuChange = ::setForceCpu,
                        onResetProfile = ::resetAutoProfile,
                        activeBackendBadge = activeBackendBadge,
                        activeBackendDetail = activeBackendDetail,
                        onStatus = { showMessage(it, isError = false) },
                    )
                    else -> VaultPrivacyTab(
                        vault = vault,
                        entries = vaultEntries,
                        settings = settings,
                        ram = ram,
                        unlocked = vaultUnlocked,
                        onUnlockedChange = { vaultUnlocked = it },
                        privacyKeyboard = privacyKeyboard,
                        onPrivacyKeyboardChange = { privacyKeyboard = it; settings.privacyKeyboard = it },
                        autoWipeBg = autoWipeBg,
                        onAutoWipeBgChange = { autoWipeBg = it; settings.autoWipeBackground = it },
                        forceCpu = forceCpuFallback,
                        onForceCpuChange = ::setForceCpu,
                        onReopenOnboarding = { onboardingDone = false },
                        onVaultChanged = ::refreshVault,
                        onPanicWipe = ::panicWipe,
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
