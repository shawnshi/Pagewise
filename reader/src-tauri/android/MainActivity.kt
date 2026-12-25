package io.pagewise.reader

// 覆盖 `tauri android init` 生成的 MainActivity (CI 在 init 后复制进 gen/android)。
// edge-to-edge 下网页铺到系统栏之下; 旧版 System WebView (如 Android 12 + Chromium 135)
// 不给 env(safe-area-inset-*) 赋值, 这里把系统栏 + 刘海的实际尺寸 (CSS px) 经
// window.LightReadInsets 交给前端 src/services/systemBars.ts; 前端再按页面实际深浅
// 回调 setBarsDark 切换状态栏 / 导航栏图标颜色。

import android.app.ActivityManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : TauriActivity() {
    private var nativeBackView: WebView? = null
    private var nativeManagementSurface: NativeManagementSurface? = null
    private var managementHost: NativeManagementHost? = null

    internal fun managementWebView(): WebView? = nativeBackView

    internal fun ensureManagementHost(): NativeManagementHost {
        managementHost?.let { return it }
        return NativeManagementHost(
            this,
            ::managementWebView,
            ::repaintManagementSurface,
        ).also {
            attachManagementSurface(it)
            managementHost = it
        }
    }

    internal fun onyxBridgeInstance(): OnyxSdkBridge? = onyxBridge

    internal fun repaintManagementNow(mode: String = "gc") {
        onyxBridge?.repaintScreen(nativeBackView, mode)
    }

    private var pendingCreateDocCallback: ((Uri?) -> Unit)? = null
    private val createMarkdownDocLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
            val cb = pendingCreateDocCallback
            pendingCreateDocCallback = null
            cb?.invoke(uri)
        }

    internal fun launchCreateMarkdownDocument(
        suggestedName: String,
        onResult: (Uri?) -> Unit,
    ) {
        pendingCreateDocCallback = onResult
        createMarkdownDocLauncher.launch(suggestedName)
    }

    internal fun attachManagementSurface(surface: NativeManagementSurface) {
        check(nativeManagementSurface == null || nativeManagementSurface === surface)
        nativeManagementSurface = surface
    }

    internal fun repaintManagementSurface() {
        onyxBridge?.repaintSurfaceImmediate(nativeBackView, "regal")
    }

    internal fun pulseViewDirtyRect(
        view: android.view.View,
        mode: String = "du",
    ) {
        val b = onyxBridge ?: return
        if (view.width <= 0 || view.height <= 0) return
        b.pulseDirtyRect(view, 0, 0, view.width, view.height, mode)
    }

    private var nativeBackDispatching = false
    private val nativeBackCallback: OnBackPressedCallback =
        object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (nativeBackDispatching) return
                if (nativeManagementSurface?.handleBack() == true) return
                val webView = nativeBackView
                if (webView == null) {
                    fallbackNativeBack()
                    return
                }
                nativeBackDispatching = true
                webView.evaluateJavascript(
                    "(function(){var handle=window.__pagewiseReaderBack;return typeof handle==='function' && handle();})()",
                ) { handled ->
                    nativeBackDispatching = false
                    if (handled != "true") fallbackNativeBack()
                }
            }
        }

    private fun fallbackNativeBack() {
        nativeBackCallback.isEnabled = false
        try {
            onBackPressedDispatcher.onBackPressed()
        } finally {
            nativeBackCallback.isEnabled = true
        }
    }

    @Volatile
    private var insetsJson = "{\"top\":0,\"right\":0,\"bottom\":0,\"left\":0}"

    @Volatile
    private var readerEnvironmentJson = "{}"
    private val readerWindow = ReaderWindowState()
    private var onyxBridge: OnyxSdkBridge? = null
    private var onyxHardwareProfileJson = "{}"
    private var wasPaused = false

    @Volatile
    private var performanceProbe = false
    private val performanceRecords = AtomicInteger(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        performanceProbe = intent?.getBooleanExtra("io.pagewise.reader.PERF_PROBE", false) ?: false
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
        }
        val memory = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val bridge = OnyxSdkBridge(this, readerWindow)
        onyxBridge = bridge
        val brands = listOf(Build.MANUFACTURER, Build.BRAND).map { it.lowercase(Locale.ROOT) }
        val isBoox = brands.any { it == "onyx" || it == "boox" } || bridge.isBooxHardware()
        onyxHardwareProfileJson = bridge.buildHardwareProfileJson(memory.isLowRamDevice, memory.memoryClass)
        readerEnvironmentJson =
            org.json
                .JSONObject()
                .put("version", 1)
                .put("boox", isBoox)
                .put("lowRam", memory.isLowRamDevice)
                .put("memoryClassMb", memory.memoryClass)
                .toString()
        bridge.ingestExternalIntent(intent, nativeBackView)
        scheduleNativeColdStart()
    }

    private fun scheduleNativeColdStart() {
        val appContext = applicationContext
        Thread(
            {
                val readyForColdStart =
                    runCatching {
                        val status = NativeStateStore(appContext).use { it.command("status", org.json.JSONObject()) }
                        if (status.optString("state") != "complete") return@runCatching false
                        NativeLibraryRepository(appContext).use { }
                        true
                    }.getOrDefault(false)
                if (!readyForColdStart) return@Thread
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    val host = ensureManagementHost()
                    if (!host.isWebReady() && !host.isColdStarted()) {
                        host.coldStartLibrary()
                    }
                }
            },
            "pagewise-native-cold-start",
        ).start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        onyxBridge?.ingestExternalIntent(intent, nativeBackView)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (nativeManagementSurface?.handleKey(event) == true) {
            return true
        }
        if (onyxBridge?.handleHardwareKeyEvent(nativeBackView, event) == true) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        readerWindow.resume()
        applyReaderWindowState()
        managementHost?.reattachOverlayIfVisible()
        if (wasPaused) {
            wasPaused = false
            onyxBridge?.scheduleOverlayRepaint(nativeBackView, "gc", 120)
        }
    }

    override fun onPause() {
        readerWindow.pause()
        applyKeepScreenOn(false)
        super.onPause()
        wasPaused = true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        onyxBridge?.scheduleOverlayRepaint(nativeBackView, "gu", 80)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && readerWindow.resumed) applyReaderWindowState()
    }

    override fun onDestroy() {
        nativeManagementSurface?.close()
        nativeManagementSurface = null
        managementHost = null
        synchronized(performanceRecords) { performanceProbe = false }
        readerWindow.destroy()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onyxBridge?.onLifecycleDestroy(nativeBackView)
        super.onDestroy()
    }

    private fun applyReaderWindowState() {
        applyImmersive(readerWindow.immersive)
        applyKeepScreenOn(readerWindow.keepScreenOn)
        onyxBridge?.onLifecycleResume(nativeBackView)
    }

    override fun onWebViewCreate(webView: WebView) {
        nativeBackView = webView
        onyxBridge?.attachWebView(webView)
        // Wry installs its history callback during setWebView, before this hook.
        // PW-NATIVE-BACK-01: the reader must own the later dispatcher position.
        nativeBackCallback.remove()
        onBackPressedDispatcher.addCallback(this, nativeBackCallback)
        webView.addJavascriptInterface(InsetsBridge(), "LightReadInsets")
        managementHost?.reattachOverlayIfVisible()
        webView.post {
            if (!isDestroyed && !isFinishing) {
                managementHost?.reattachOverlayIfVisible()
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(webView) { view, insets ->
            val bars =
                insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                )
            val density = view.resources.displayMetrics.density

            fun css(px: Int) = px / density
            insetsJson = "{\"top\":${css(bars.top)},\"right\":${css(bars.right)}," +
                "\"bottom\":${css(bars.bottom)},\"left\":${css(bars.left)}}"
            (view as WebView).evaluateJavascript("window.__lightreadApplyInsets?.()", null)
            // 交还 WebView 自身的处理, 新版 Chromium 仍据此填充 env()
            ViewCompat.onApplyWindowInsets(view, insets)
        }
        ViewCompat.requestApplyInsets(webView)
    }

    private var barsDark: Boolean? = null

    private fun applyBarsDark(dark: Boolean) {
        if (barsDark == dark) return
        barsDark = dark
        // 透明系统栏, 仅切换图标深浅; 背景由网页自身延伸到栏下
        val style =
            if (dark) {
                SystemBarStyle.dark(Color.TRANSPARENT)
            } else {
                SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
            }
        enableEdgeToEdge(style, style)
    }

    /** 沉浸阅读: 隐藏状态栏与导航栏 (从屏幕边缘滑动可临时呼出) */
    private fun applyImmersive(on: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun applyKeepScreenOn(on: Boolean) {
        if (!readerWindow.resumed) {
            onyxBridge?.onLifecyclePause(nativeBackView)
        }
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private inner class InsetsBridge {
        @JavascriptInterface
        fun performanceProbeEnabled(): Boolean = performanceProbe

        // Explicit synthetic-fixture opt-in, not authentication: WebView exposes bridges to all frames.
        @JavascriptInterface
        fun recordPerformance(
            actionCode: Int,
            engineCode: Int,
            elapsedMs: Double,
            completed: Boolean,
        ): Boolean =
            synchronized(performanceRecords) {
                if (!performanceProbe || performanceRecords.get() >= 512 ||
                    !elapsedMs.isFinite() || elapsedMs < 0.0 || elapsedMs > 60000.0
                ) {
                    return@synchronized false
                }
                val action =
                    when (actionCode) {
                        0 -> if (engineCode == 0) "ready" else return@synchronized false
                        1 -> if (engineCode == 1 || engineCode == 2) "open" else return@synchronized false
                        2 -> if (engineCode == 1 || engineCode == 2) "turn" else return@synchronized false
                        else -> return@synchronized false
                    }
                val engine =
                    when (engineCode) {
                        0 -> "probe"
                        1 -> "reflow"
                        else -> "pdf"
                    }
                performanceRecords.incrementAndGet()
                Log.i(
                    "PagewisePerf",
                    String.format(
                        Locale.US,
                        "PWPERF action=%s engine=%s completed=%d ms=%.3f",
                        action,
                        engine,
                        if (completed) 1 else 0,
                        elapsedMs,
                    ),
                )
                true
            }

        @JavascriptInterface
        fun setImmersive(on: Boolean) {
            runOnUiThread {
                readerWindow.requestImmersive(on)
                if (readerWindow.resumed) applyImmersive(readerWindow.immersive)
            }
        }

        @JavascriptInterface
        fun setKeepScreenOn(on: Boolean) {
            runOnUiThread {
                readerWindow.requestKeepScreenOn(on)
                applyKeepScreenOn(readerWindow.keepScreenOn)
            }
        }

        @JavascriptInterface
        fun nativeFileJobsVersion(): Int = 1

        @JavascriptInterface
        fun nativeBookImportVersion(): Int = 1

        // Capability only: no settings, identity or credentials are exposed to frame bridges.
        @JavascriptInterface
        fun nativeStorageVersion(): Int = 1

        @JavascriptInterface
        fun nativePagesVersion(): Int = 1

        @JavascriptInterface
        fun getReaderEnvironment(): String = readerEnvironmentJson

        @JavascriptInterface
        fun getOnyxHardwareProfile(): String = onyxHardwareProfileJson

        private fun callOnUiThread(
            fallback: () -> String,
            block: () -> String,
        ): String {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                return block()
            }
            val latch = java.util.concurrent.CountDownLatch(1)
            val ref = java.util.concurrent.atomic.AtomicReference<String?>(null)
            runOnUiThread {
                try {
                    ref.set(block())
                } finally {
                    latch.countDown()
                }
            }
            latch.await(250L, java.util.concurrent.TimeUnit.MILLISECONDS)
            return ref.get() ?: fallback()
        }

        @JavascriptInterface
        fun configureEpdGcInterval(pages: Int): String {
            val bridge = onyxBridge ?: return "{}"
            return callOnUiThread({ bridge.epdStatus() }) {
                bridge.configureGcInterval(pages)
            }
        }

        @JavascriptInterface
        fun notifyEpdPageTurn(): String {
            val bridge = onyxBridge ?: return "{}"
            return bridge.notifyPageTurnAsync(nativeBackView) { block -> runOnUiThread(block) }
        }

        @JavascriptInterface
        fun setEpdFastMode(
            enabled: Boolean,
            scene: String,
            mode: String,
        ): String {
            val bridge = onyxBridge ?: return "{}"
            return bridge.setFastModeAsync(nativeBackView, enabled, scene, mode) { block -> runOnUiThread(block) }
        }

        @JavascriptInterface
        fun repaintEpd(mode: String): String {
            val bridge = onyxBridge ?: return "{}"
            return bridge.repaintScreenAsync(nativeBackView, mode) { block -> runOnUiThread(block) }
        }

        @JavascriptInterface
        fun scheduleEpdFastExit(delayMs: Int) {
            runOnUiThread { onyxBridge?.scheduleFastExit(nativeBackView, delayMs) }
        }

        @JavascriptInterface
        fun scheduleEpdOverlayRepaint(
            mode: String,
            delayMs: Int,
        ) {
            runOnUiThread { onyxBridge?.scheduleOverlayRepaint(nativeBackView, mode, delayMs) }
        }

        @JavascriptInterface
        fun getEpdStatus(): String = onyxBridge?.epdStatus() ?: "{}"

        @JavascriptInterface
        fun getFrontLightState(): String = onyxBridge?.getFrontLightStateJson() ?: "{}"

        @JavascriptInterface
        fun setFrontLightEnabled(enabled: Boolean): String = onyxBridge?.setFrontLightEnabled(enabled) ?: "{}"

        @JavascriptInterface
        fun setColdLight(percent: Int): String = onyxBridge?.setColdLightPercent(percent) ?: "{}"

        @JavascriptInterface
        fun setWarmLight(percent: Int): String = onyxBridge?.setWarmLightPercent(percent) ?: "{}"

        @JavascriptInterface
        fun pulseEpdDirtyRect(
            cssX: Float,
            cssY: Float,
            cssW: Float,
            cssH: Float,
            mode: String,
        ) {
            runOnUiThread { onyxBridge?.pulseCssDirtyRect(nativeBackView, cssX, cssY, cssW, cssH, mode) }
        }

        @JavascriptInterface
        fun clearScribbleRawOverlay() {
            runOnUiThread { onyxBridge?.clearAndResyncRawDrawing(nativeBackView) }
        }

        @JavascriptInterface
        fun configureScribble(
            enabled: Boolean,
            style: Int,
            strokeWidth: Float,
            limitRectJson: String,
            excludeRectsJson: String,
        ): String {
            val bridge = onyxBridge ?: return "{}"
            runOnUiThread {
                bridge.configureScribble(nativeBackView, enabled, style, strokeWidth, limitRectJson, excludeRectsJson)
            }
            return bridge.scribbleStatus()
        }

        @JavascriptInterface
        fun setScribbleModalSuspended(suspended: Boolean): String {
            val bridge = onyxBridge ?: return "{}"
            runOnUiThread {
                bridge.setScribbleModalSuspended(nativeBackView, suspended)
            }
            return bridge.scribbleStatus()
        }

        @JavascriptInterface
        fun configureHardwareKeys(
            capture: Boolean,
            volumeKeysEnabled: Boolean,
        ): String = onyxBridge?.configureHardwareKeys(capture, volumeKeysEnabled) ?: "{}"

        @JavascriptInterface
        fun stageReadingCheckpoint(
            bookId: String,
            cfi: String,
            progress: Double,
            readingDeltaSeconds: Int,
        ): Boolean = onyxBridge?.stageReadingCheckpoint(bookId, cfi, progress, readingDeltaSeconds) ?: false

        @JavascriptInterface
        fun consumeReadingCheckpoint(): String = onyxBridge?.consumeReadingCheckpointJson() ?: "{}"

        @JavascriptInterface
        fun drainExternalOpenQueue(): String = onyxBridge?.drainExternalOpenQueueJson() ?: "[]"

        @JavascriptInterface
        fun commitStagedExternalFile(
            stagedPath: String,
            targetRelPath: String,
        ): Boolean = onyxBridge?.commitStagedExternalFile(stagedPath, targetRelPath) ?: false

        @JavascriptInterface
        fun searchNativeEpubText(
            bookRelPath: String,
            query: String,
            maxHits: Int,
        ): String = onyxBridge?.searchNativeEpubText(bookRelPath, query, maxHits) ?: "[]"

        @JavascriptInterface
        fun openNativePdfInfo(bookRelPath: String): String = onyxBridge?.openNativePdfInfo(bookRelPath) ?: "{}"

        @JavascriptInterface
        fun renderNativePdfPage(
            bookRelPath: String,
            pageNumber: Int,
            targetWidth: Int,
            targetHeight: Int,
        ): String = onyxBridge?.renderNativePdfPageDataUrl(bookRelPath, pageNumber, targetWidth, targetHeight) ?: ""

        @JavascriptInterface
        fun lookupSystemDictionary(word: String): Boolean = onyxBridge?.lookupSystemDictionary(word) ?: false

        @JavascriptInterface
        fun updateSleepCover(
            title: String,
            author: String,
            progressPercent: Int,
            coverPath: String,
        ): String = onyxBridge?.generateSleepCover(title, author, progressPercent, coverPath) ?: ""

        @JavascriptInterface
        fun get(): String = insetsJson

        @JavascriptInterface
        fun setBarsDark(dark: Boolean) {
            runOnUiThread { applyBarsDark(dark) }
        }
    }
}

internal interface NativeManagementSurface : java.io.Closeable {
    fun handleBack(): Boolean

    fun handleKey(event: KeyEvent): Boolean
}
