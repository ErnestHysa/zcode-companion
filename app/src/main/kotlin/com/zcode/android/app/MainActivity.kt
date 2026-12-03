package com.zcode.android.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import com.zcode.android.app.theme.applySystemBarsFor
import com.zcode.android.core.ui.theme.resolveDark
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.zcode.android.app.nav.ZCodeApp
import com.zcode.android.app.theme.ZCodeTheme
import com.zcode.android.features.pairing.PairingViewModel
import com.zcode.android.features.pairing.flow.PairingFlow
import com.zcode.android.features.tasks.TasksViewModel
import com.zcode.android.features.pairing.ui.QrScanner
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen

/**
 * Single-activity root (§18.2). Phase 6 destination: pairing → tasks → conversation
 * (+ connection center / settings), one NavHost, edge-to-edge + predictive back
 * (§18.1). extends FragmentActivity — BiometricPrompt (androidx.biometric) requires it.
 */
/**
 * C6-taskdesc: the recents card shows the open task's name (the label is the ONE
 * thing the OS recents surface reads), never a generic app label. No-op on a
 * blank label — never a wiped description.
 */
internal fun android.app.Activity.updateRecentsTaskLabel(label: String?) {
    if (label.isNullOrBlank()) return
    @Suppress("DEPRECATION")
    setTaskDescription(android.app.ActivityManager.TaskDescription(label))
}

/**
 * F-37-F (§27): screenshot protection on this window — FLAG_SECURE blanks the Recents
 * thumbnail and blocks screenshots, screen recording and Select-text capture. Compose
 * dialogs, sheets and popups inherit it (their default SecureFlagPolicy is Inherit).
 */
internal fun android.app.Activity.applyScreenshotProtection(enabled: Boolean) {
    if (enabled) {
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    } else {
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    }
}

/**
 * F-PERM (field 2026-10-25): the camera permission is requested DIRECTLY through
 * [androidx.core.app.ActivityCompat.requestPermissions] with this fixed, 16-bit-safe
 * request code — never through the ActivityResult registry. That registry draws its
 * request codes from Random.nextInt(2147418112) + 65536, i.e. ALWAYS above the 16-bit
 * request-code contract that FragmentActivity validates, so every permission prompt
 * it opens crashed the app (field report: fresh install, Scan QR, both devices).
 */
internal const val CAMERA_PERMISSION_REQUEST_CODE = 3902

class MainActivity : FragmentActivity() {

    // internal: the instrumented suites assert wiring state directly (no product surface).
    internal lateinit var container: AppContainer
    private lateinit var pairingVm: PairingViewModel
    private lateinit var tasksVm: TasksViewModel

    /**
     * F-PERM: the result of the direct [androidx.core.app.ActivityCompat.requestPermissions]
     * camera ask (null = not answered yet). The pairing scanner observes this instead of the
     * ActivityResult registry, whose random request codes overflow the 16-bit contract.
     */
    internal val cameraPermissionResult = kotlinx.coroutines.flow.MutableStateFlow<Boolean?>(null)

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION_REQUEST_CODE) {
            cameraPermissionResult.value = grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    companion object {
        /** G37: the process-wide locale cache — attachBaseContext reads it BEFORE
         *  any repository exists; the composition effect keeps it in sync. The
         *  SharedPreferences mirror (written by the same collector) survives the
         *  process, so a cold start reads the persisted pick synchronously. */
        val cachedLocale = java.util.concurrent.atomic.AtomicReference(
            com.zcode.android.domain.model.AppPreferences.AppLocale.SYSTEM,
        )
        private const val LOCALE_STORE = "zcode_prefs"
        private const val LOCALE_KEY = "app_locale_mirror"
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        val persisted = newBase.getSharedPreferences(LOCALE_STORE, android.content.Context.MODE_PRIVATE)
            .getString(LOCALE_KEY, null)
            ?.let { runCatching { com.zcode.android.domain.model.AppPreferences.AppLocale.valueOf(it) }.getOrNull() }
        if (persisted != null) cachedLocale.set(persisted)
        super.attachBaseContext(applyLocale(newBase, cachedLocale.get()))
    }

    /** G37: wrap the base context with the in-app locale (SYSTEM = untouched). */
    private fun applyLocale(base: android.content.Context, locale: com.zcode.android.domain.model.AppPreferences.AppLocale): android.content.Context {
        val tag = locale.javaTag ?: return base
        val list = androidx.core.os.LocaleListCompat.forLanguageTags(tag)
        val config = android.content.res.Configuration(base.resources.configuration)
        config.setLocale(java.util.Locale.forLanguageTag(tag))
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag(tag))
        return base.createConfigurationContext(config)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // B3-splash (N4.1): the branded launch window — must run BEFORE super.onCreate
        // so the first visible frame is the splash (never the blank white window).
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)

        // F-33-A (vc52 Phase 8): bind to THE process container — never build a second
        // graph per Activity (the retained conversation VM drove the destroyed one: the
        // zombie screen). The crash capture is installed with it, ONCE per process
        // (ProcessCrashCapture — the per-onCreate handler chain retained every Activity).
        container = AppContainer.forProcess(this)
        container.attachHost(this)
        container.log.info("app.lifecycle", "onCreate savedInstanceState=${savedInstanceState != null}")
        // F-37-F (§27): screenshot protection follows the preference LIVE (no restart).
        // FAIL-CLOSED: the window is secure before its first frame (the default is ON); a
        // user who turned protection off has it cleared as soon as the stored value loads.
        applyScreenshotProtection(true)
        lifecycleScope.launch {
            container.stores.preferencesRepository.observe()
                .map { it.screenshotProtection }
                .distinctUntilChanged()
                .collect { protect ->
                    applyScreenshotProtection(protect)
                    container.log.info("app.privacy", "screenshotProtection=$protect")
                }
        }
        // §43.2-11.1: benchmark-only seeding (BuildConfig.BENCHMARK_SEEDING is true
        // ONLY in the benchmark build type) — seals a direct-endpoint credential for
        // the loopback MockZCode the benchmark process runs, so the measured launch
        // is the real §28.1 budget path: cold start → task list (warm cache).
        if (com.zcode.android.app.BuildConfig.BENCHMARK_SEEDING &&
            intent?.getBooleanExtra("zcode.benchmark.seed", false) == true
        ) {
            seedForBenchmark(intent)
        }
        enableEdgeToEdge()
        pairingVm = PairingViewModel(container.pairingPort, lifecycleScope)
        tasksVm = TasksViewModel(container.tasksPort, lifecycleScope)
        // G39 (vc51): the persisted aging policy feeds the VM (0 = off, the default).
        lifecycleScope.launch {
            container.stores.preferencesRepository.observe().collect { prefs ->
                tasksVm.autoArchiveDays = prefs.taskAutoArchiveDays
            }
        }

        container.hub.start()
        // C6 (gate-before-first-frame): hold the splash until §11.6's active-endpoint
        // selection has run — the first composed frame then reads a settled paired
        // gate, so a cold start with an existing pairing never flashes Pairing.
        splash.setKeepOnScreenCondition { !container.hub.gateResolved.value }
        // F-33-B: the network-restored probe is process-scoped (AppContainer) now.
        handleDeepLink(intent)
        handleShortcut(intent)
        setContent {
            val windowSize = androidx.compose.material3.windowsizeclass.calculateWindowSizeClass(this)
            // Phase 4F (H1.4-phase1): the theme override applies WITHOUT restart
            // (the pref is a StateFlow read; recomposition follows the toggle).
            val prefs by container.stores.preferencesRepository.observe()
                .collectAsState(com.zcode.android.domain.model.AppPreferences())
            // G37 (vc51): the locale flip applies on the NEXT activity launch —
            // attachBaseContext wraps the base context from the process-wide cache.
            // An in-place recreate() here raced the hub across AppContainer instances
            // (the rig caught the UNPAIRED flap); the desktop's own language switch is
            // restart-shaped, and the theme/scale instant-apply seam is NOT touched.
            val localePref = prefs.appLocale
            LaunchedEffect(localePref) {
                cachedLocale.set(localePref)
                getSharedPreferences("zcode_prefs", android.content.Context.MODE_PRIVATE)
                    .edit()
                    .putString("app_locale_mirror", localePref.name)
                    .apply()
            }
            val themeMode = when (prefs.themeMode) {
                com.zcode.android.domain.model.AppPreferences.ThemeMode.LIGHT -> com.zcode.android.core.ui.theme.ThemeMode.LIGHT
                com.zcode.android.domain.model.AppPreferences.ThemeMode.DARK -> com.zcode.android.core.ui.theme.ThemeMode.DARK
                com.zcode.android.domain.model.AppPreferences.ThemeMode.ZAI_LIGHT -> com.zcode.android.core.ui.theme.ThemeMode.ZAI_LIGHT
                com.zcode.android.domain.model.AppPreferences.ThemeMode.ZAI_DARK -> com.zcode.android.core.ui.theme.ThemeMode.ZAI_DARK
                com.zcode.android.domain.model.AppPreferences.ThemeMode.SYSTEM -> com.zcode.android.core.ui.theme.ThemeMode.SYSTEM
            }
            // U7 (verification pass 2): the window's system bars follow the RESOLVED theme.
            // onCreate's enableEdgeToEdge() reads the SYSTEM uiMode once — an in-app Dark
            // override on a light system left dark status icons on the dark background
            // and the light nav scrim under the dark app. Re-applied whenever it flips.
            val dark = themeMode.resolveDark()
            LaunchedEffect(dark) { applySystemBarsFor(dark) }
            // N-BC-4 (vc52 Phase 10): report fully drawn after the FIRST composed
            // frame — sharpens Android's startup measurement (logcat "fully drawn"
            // once per cold start) and the baseline-profile derivation.
            LaunchedEffect(Unit) { FullyDrawnReporter.report(this@MainActivity) }
            // G38 (vc51): the in-app text scale rides the SAME instant-apply path.
            ZCodeTheme(themeMode = themeMode, fontScale = prefs.fontScale) {
                androidx.compose.runtime.CompositionLocalProvider(
                    com.zcode.android.core.ui.components.LocalWindowWidthClass provides windowSize.widthSizeClass,
                ) {
                ZCodeApp(
                    container = container,
                    pairingVm = pairingVm,
                    tasksVm = tasksVm,
                    scope = lifecycleScope,
                    scannerContent = { ScannerWithPermission() },
                )
                }
            }
        }
    }

    /**
     * §11.3/§12.4 benchmark seeding path: identical storage writes as the real
     * add-direct flow (Tink-sealed token + registry row + persisted selection),
     * fed from the benchmark intent extras (mock-only, INV-15).
     */
    private fun seedForBenchmark(intent: Intent) {
        val url = intent.getStringExtra("zcode.benchmark.url") ?: return
        val token = intent.getStringExtra("zcode.benchmark.token") ?: return
        val name = intent.getStringExtra("zcode.benchmark.name") ?: "BenchBook"
        runCatching {
            val stores = container.stores
            val vault = com.zcode.android.core.security.vault.CredentialVault(
                stores.credentialStore,
                com.zcode.android.core.security.vault.AndroidKeystoreKeyWrap(biometricBound = false),
                container.log.let { com.zcode.android.core.common.log.ZLog(sink = {}) },
            )
            val endpointId = "benchmark-direct-endpoint"
            vault.sealDirectToken(
                token,
                com.zcode.android.core.security.vault.DirectEndpointMetadata(
                    endpointId = endpointId,
                    displayName = name,
                    wsUrl = url,
                    serverId = "benchmark-mock",
                    serverVersion = "3.14.3",
                    addedAtMs = System.currentTimeMillis(),
                ),
            )
            kotlinx.coroutines.runBlocking {
                stores.endpointRepository.save(
                    com.zcode.android.domain.model.Endpoint(
                        endpointId = com.zcode.android.domain.ids.EndpointId(endpointId),
                        kind = com.zcode.android.domain.model.EndpointKind.DIRECT_SERVER,
                        displayName = name,
                        wsUrl = url,
                        pairedAtMs = System.currentTimeMillis(),
                    ),
                )
                stores.preferencesRepository.update {
                    it.copy(selectedEndpointId = endpointId)
                }
            }
            container.log.info("benchmark.seed", "seeded endpoint url=${url.take(40)}")
        }.onFailure { container.log.warn("benchmark.seedFailed", it.javaClass.simpleName) }
    }

    /**
     * N-BC-4: the reportFullyDrawn seam — once per cold start (a recreation never
     * re-reports), never throws (some OEM/system launch states reject the call).
     */
    internal object FullyDrawnReporter {
        @Volatile internal var reportedForTest = false

        fun report(activity: android.app.Activity) {
            if (reportedForTest) return
            reportedForTest = true
            runCatching { activity.reportFullyDrawn() }
        }

        fun resetForTest() {
            reportedForTest = false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // §24.7 singleTask: a notification tap re-enters the LIVE activity here.
        container.log.info("app deeplink", "onNewIntent data=${intent.data?.toString()?.take(120)}")
        handleDeepLink(intent)
        handleShortcut(intent)
    }

    /** §24.7: a deep link is a routing HINT — parse here, the nav graph resolves. */
    /** H2.2: launcher shortcuts ride the notifications seam like deep links. */
    internal fun handleShortcut(intent: Intent?) {
        val target = com.zcode.android.app.notifications.AppShortcuts.intake(intent) ?: return
        container.log.info("app.shortcut", "target=${target.id}")
        container.notifications.offerShortcut(target)
    }

    internal fun handleDeepLink(intent: Intent?) {
        // N-BI-4 (vc52 Phase 10): a malformed zcode:// link was a SILENT no-op — no
        // navigation, no toast, no ring line. Routing stays fail-closed; the user
        // gets one honest toast and the ring gets one line.
        val verdict = com.zcode.android.app.notifications.DeepLinks.classify(intent)
        if (verdict is com.zcode.android.app.notifications.DeepLinks.Verdict.Rejected) {
            container.log.warn(
                "nav.deeplink.rejected",
                "reason=${verdict.reason} uri=${intent?.data?.toString()?.take(120)}",
            )
            // Honest feedback rides the app's notification seam; ZCodeApp renders it
            // through the Snackbar notifier (the StatesDiscipline contract: no Toasts).
            container.notifications.offerRejectedLink()
            return
        }
        when (val candidate = com.zcode.android.app.notifications.DeepLinks.intake(intent)) {
            is com.zcode.android.app.notifications.DeepLinks.Candidate.Task ->
                container.notifications.offerDeepLink(candidate.taskId, candidate.interactionId)
            // LEDGER-SMALLS (a): the Connection-lost shade entry rides the H2.2 shortcut
            // seam — the nav graph routes it to the connection screen post-pairing.
            is com.zcode.android.app.notifications.DeepLinks.Candidate.Connection ->
                container.notifications.offerShortcut(
                    com.zcode.android.app.notifications.AppShortcuts.Target.CONNECTION,
                )
            null -> return
        }
    }

    override fun onStart() {
        super.onStart()
        container.log.info("app.lifecycle", "onStart")
        // VC61-L6 (D-01): during the double-create cold start the DYING first
        // instance's lifecycle edges raced the live one. Only the container's current
        // host drives foreground state.
        if (container.host() === this) {
            container.hub.foregroundTrigger()
            container.ensureLiveConnectionIfEnabled(fromForeground = true)
            // §9.9/Phase 8: the broker suppresses while foregrounded and re-posts still-
            // open attention items on the next background entry.
            container.notifications.onForeground()
        }
    }

    override fun onStop() {
        container.log.info("app.lifecycle", "onStop changingConfigurations=$isChangingConfigurations")
        // F-33-C: a configuration-change stop (dark-mode flip, font/display size, locale)
        // is NOT a background entry — the user never left the app. Treating it as one
        // re-posted every open approval on the HIGH channel mid-use (19 reposts / 12 shows
        // / 17 "recently noisy" system mutes in one session).
        if (!isChangingConfigurations) container.notifications.onBackground()
        super.onStop()
    }

    override fun onDestroy() {
        container.log.info("app.lifecycle", "onDestroy isFinishing=$isFinishing")
        // F-33-B: the process container never retains a destroyed host.
        container.detachHost(this)
        super.onDestroy()
    }

    @Composable
    private fun ScannerWithPermission() {
        // FIELD FIX (2026-09-30, camera dead after first-time grant): `granted` was a
        // plain remember{} (frozen at composition) and the pairing state was read via
        // .value (unsubscribed) — after the user granted the permission NOTHING
        // recomposed, so the scanner never appeared until a full app restart.
        val state by pairingVm.state.collectAsState()
        // F-PERM: the grant lands in MainActivity.onRequestPermissionsResult, which
        // writes cameraPermissionResult; this composable observes it (null = the
        // user has not answered the prompt yet).
        val grantedResult by cameraPermissionResult.collectAsState()
        val granted = grantedResult == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        LaunchedEffect(grantedResult) {
            when (grantedResult) {
                true -> pairingVm.dispatch(PairingFlow.Event.CameraPermissionGranted)
                false -> pairingVm.dispatch(PairingFlow.Event.CameraPermissionDenied)
                null -> {}
            }
        }
        LaunchedEffect(Unit) {
            if (!granted) {
                androidx.core.app.ActivityCompat.requestPermissions(
                    this@MainActivity,
                    arrayOf(Manifest.permission.CAMERA),
                    CAMERA_PERMISSION_REQUEST_CODE,
                )
            } else {
                pairingVm.dispatch(PairingFlow.Event.CameraPermissionGranted)
            }
        }
        if (state is PairingFlow.State.Scanning && granted) {
            QrScanner(lifecycleOwner = this, onDecoded = { raw -> pairingVm.dispatch(PairingFlow.Event.QrDecoded(raw)) })
        }
    }
}
