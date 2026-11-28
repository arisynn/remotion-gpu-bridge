package com.remotion.gpubridge.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.remotion.gpubridge.BuildConfig
import com.remotion.gpubridge.device.HardwareProbe
import com.remotion.gpubridge.model.DeviceInfoResponse
import com.remotion.gpubridge.model.JobStatus
import com.remotion.gpubridge.service.JobManager
import com.remotion.gpubridge.service.RenderBridgeService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootLayout: LinearLayout
    private lateinit var bottomNav: BottomNavigationView
    private lateinit var previewTabView: View
    private lateinit var monitorTabView: View
    private lateinit var bridgeTabView: View

    // Tab 0: Dual-Mode Preview (Live Web Preview + Rendered MP4 Player)
    private lateinit var previewTopBar: FrameLayout
    private lateinit var previewWebBar: LinearLayout
    private lateinit var previewVideoBar: LinearLayout
    private lateinit var previewTopDivider: View
    private lateinit var previewToVideoBtn: MaterialButton
    private lateinit var previewUrlInput: EditText
    private lateinit var previewVideoTitle: TextView
    private lateinit var previewWebView: WebView
    private lateinit var previewVideoContainer: FrameLayout
    private lateinit var previewVideoView: VideoView
    private lateinit var exitFullscreenBtn: MaterialButton
    private var isPreviewFullscreen = false
    private var isPreviewVideoMode = false
    private var isWebPreviewSuspendedForRender = false
    private var lastLoadedPreviewUrl: String? = null
    private var lastDisconnectedRenderJobId: String? = null
    private var lastAutoShownJobId: String? = null
    private var renderedVideoUri: String? = null
    private var renderedVideoTitle: String? = null
    private var renderedVideoHasAudio: Boolean = false
    private var lastSystemInsets: Insets = Insets.NONE
    private var isSwitchingTab = false

    // Tab 1: Minimalist GPU Render Monitor + Expandable Terminal
    private lateinit var monitorHeader: TextView
    private lateinit var monitorHeroCard: MaterialCardView
    private lateinit var monitorStateBadge: TextView
    private lateinit var monitorBackendBadge: TextView
    private lateinit var monitorPctText: TextView
    private lateinit var monitorMetricsText: TextView
    private lateinit var monitorProgressBar: LinearProgressIndicator
    private lateinit var monitorOutputText: TextView
    private lateinit var monitorPlayBtn: MaterialButton
    private lateinit var monitorActionBtn: MaterialButton
    private lateinit var monitorExpandBtn: MaterialButton
    private lateinit var monitorLogScroll: ScrollView
    private lateinit var monitorLogText: TextView
    private var isTerminalExpanded = false
    private var isRenderActive = false
    private var hasSessionLogs = false

    // Tab 2: Bridge & Developer Credits
    private lateinit var bridgeStatusPill: TextView
    private lateinit var bridgeToggleBtn: MaterialButton
    private lateinit var batteryOptBtn: MaterialButton
    private lateinit var hardwareSummaryText: TextView

    private var activeTab = TAB_PREVIEW

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = COLOR_BG
        @Suppress("DEPRECATION")
        window.navigationBarColor = COLOR_BG
        try {
            WindowInsetsControllerCompat(window, window.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        } catch (_: Throwable) {
            // Ignore on older OEM devices
        }

        requestNotificationPermissionIfNeeded()
        buildUi()
        registerBackNavigation()
        observeStateFlows()
        loadHardwareProbeInfo()

        RenderBridgeService.start(this)
        handleIncomingIntent(intent, isInitialCreate = true)
    }

    private fun registerBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isPreviewFullscreen) {
                    setPreviewFullscreen(false)
                    return
                }
                if (activeTab == TAB_MONITOR && isTerminalExpanded) {
                    setTerminalExpanded(false)
                    return
                }
                if (activeTab == TAB_PREVIEW && isPreviewVideoMode) {
                    showPreviewWebMode()
                    return
                }
                if (activeTab == TAB_PREVIEW && !isPreviewVideoMode &&
                    ::previewWebView.isInitialized && previewWebView.canGoBack()
                ) {
                    previewWebView.goBack()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent, isInitialCreate = false)
    }

    override fun onResume() {
        super.onResume()
        if (activeTab == TAB_PREVIEW && !isPreviewVideoMode && !isWebPreviewSuspendedForRender &&
            ::previewWebView.isInitialized
        ) {
            previewWebView.onResume()
        }
        updateBatteryButtonLabel()
    }

    override fun onPause() {
        pausePreviewMedia()
        super.onPause()
    }

    override fun onDestroy() {
        uiScope.cancel()
        if (::previewVideoView.isInitialized) {
            try {
                previewVideoView.stopPlayback()
            } catch (_: Throwable) {
                // Ignore cleanup errors
            }
        }
        if (::previewWebView.isInitialized) {
            try {
                previewWebView.stopLoading()
                (previewWebView.parent as? ViewGroup)?.removeView(previewWebView)
                previewWebView.destroy()
            } catch (_: Throwable) {
                // Ignore cleanup errors
            }
        }
        super.onDestroy()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootLayout = root

        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        previewTabView = buildPreviewTab()
        monitorTabView = buildMonitorTab()
        bridgeTabView = buildBridgeTab()

        contentFrame.addView(previewTabView)
        contentFrame.addView(monitorTabView)
        contentFrame.addView(bridgeTabView)
        root.addView(contentFrame)

        bottomNav = BottomNavigationView(this).apply {
            setBackgroundColor(COLOR_SURFACE)
            itemIconTintList = createNavColorStateList()
            itemTextColor = createNavColorStateList()
            labelVisibilityMode = BottomNavigationView.LABEL_VISIBILITY_LABELED
            menu.add(Menu.NONE, TAB_PREVIEW, 0, "Preview")
                .setIcon(android.R.drawable.ic_media_play)
            menu.add(Menu.NONE, TAB_MONITOR, 1, "Monitor")
                .setIcon(android.R.drawable.ic_menu_manage)
            menu.add(Menu.NONE, TAB_BRIDGE, 2, "Bridge")
                .setIcon(android.R.drawable.ic_menu_info_details)

            setOnItemSelectedListener { item ->
                if (!isSwitchingTab) {
                    switchTab(item.itemId, syncNav = false)
                }
                true
            }
        }
        root.addView(
            bottomNav,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            lastSystemInsets = Insets.of(
                bars.left,
                bars.top,
                bars.right,
                maxOf(bars.bottom, ime.bottom)
            )
            applyRootInsets()
            WindowInsetsCompat.CONSUMED
        }

        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        switchTab(TAB_PREVIEW, syncNav = true)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildPreviewTab(): View {
        val container = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        previewTopBar = FrameLayout(this).apply {
            setBackgroundColor(COLOR_SURFACE)
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }

        // Sub-bar A: Live Web Preview Controls
        previewWebBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        previewToVideoBtn = makeCompactButton("Hasil", primary = true) {
            val uri = renderedVideoUri ?: return@makeCompactButton
            showRenderedVideoInPreview(
                uriString = uri,
                title = renderedVideoTitle ?: "Hasil Render",
                autoPlay = true
            )
        }.apply {
            visibility = View.GONE
        }

        previewUrlInput = EditText(this).apply {
            setText(DEFAULT_PREVIEW_URL)
            hint = "http://127.0.0.1:3000"
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_TEXT_MUTED)
            textSize = 12.5f
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            minHeight = 0
            minimumHeight = 0
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            background = roundedDrawable(COLOR_SURFACE_VARIANT, dp(8), COLOR_BORDER, dp(1))
            setPadding(dp(10), 0, dp(10), 0)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                    loadPreviewUrl(text.toString())
                    true
                } else {
                    false
                }
            }
        }

        val reloadBtn = makeCompactButton("Reload", primary = true) {
            loadPreviewUrl(previewUrlInput.text.toString())
        }

        val fullscreenBtn = makeCompactButton("Full", primary = false) {
            setPreviewFullscreen(!isPreviewFullscreen)
        }

        previewWebBar.addView(
            previewToVideoBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                marginEnd = dp(5)
            }
        )
        previewWebBar.addView(
            previewUrlInput,
            LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                marginEnd = dp(6)
            }
        )
        previewWebBar.addView(
            reloadBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                marginEnd = dp(5)
            }
        )
        previewWebBar.addView(
            fullscreenBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
        )

        // Sub-bar B: Built-in Rendered MP4 Player Controls
        previewVideoBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val previewToWebBtn = makeCompactButton("Web", primary = false) {
            showPreviewWebMode()
        }

        previewVideoTitle = TextView(this).apply {
            text = "Hasil Render"
            setTextColor(COLOR_PRIMARY)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }

        val previewOpenGalleryBtn = makeCompactButton("Galeri", primary = false) {
            renderedVideoUri?.let { openVideoContentUri(it) }
        }

        val previewVideoFullBtn = makeCompactButton("Full", primary = false) {
            setPreviewFullscreen(!isPreviewFullscreen)
        }

        previewVideoBar.addView(
            previewToWebBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                marginEnd = dp(6)
            }
        )
        previewVideoBar.addView(
            previewVideoTitle,
            LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                marginEnd = dp(6)
            }
        )
        previewVideoBar.addView(
            previewOpenGalleryBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                marginEnd = dp(5)
            }
        )
        previewVideoBar.addView(
            previewVideoFullBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
        )

        previewTopBar.addView(previewWebBar)
        previewTopBar.addView(previewVideoBar)

        previewTopDivider = View(this).apply {
            setBackgroundColor(COLOR_BORDER)
        }

        val previewStage = FrameLayout(this).apply {
            setBackgroundColor(COLOR_BG)
        }

        previewWebView = WebView(this).apply {
            setBackgroundColor(COLOR_BG)
            // Keep default LAYER_TYPE_NONE so WebView uses native hardware acceleration
            // directly without a redundant HWUI offscreen FBO (which causes black-tile glitches on Adreno GPUs).
            setLayerType(View.LAYER_TYPE_NONE, null)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    offscreenPreRaster = true
                }
            }
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!isFinishing && !isDestroyed && !url.isNullOrBlank() &&
                        !url.startsWith("data:") && url != "about:blank" && !previewUrlInput.hasFocus()
                    ) {
                        previewUrlInput.setText(url)
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    JobManager.appendLog("Preview WebView terhenti sementara — memulihkan otomatis")
                    return true
                }
            }
        }

        previewVideoContainer = FrameLayout(this).apply {
            setBackgroundColor(COLOR_BG)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val mediaController = MediaController(this)
        previewVideoView = VideoView(this).apply {
            setMediaController(mediaController)
            setOnPreparedListener { mp ->
                mp.isLooping = true
                if (activeTab == TAB_PREVIEW && isPreviewVideoMode) {
                    start()
                }
            }
            setOnErrorListener { _, what, extra ->
                JobManager.appendLog("Video preview tidak dapat diputar ($what/$extra) — coba tombol Galeri")
                true
            }
        }
        mediaController.setAnchorView(previewVideoContainer)

        previewVideoContainer.addView(
            previewVideoView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

        previewStage.addView(
            previewWebView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        previewStage.addView(previewVideoContainer)

        column.addView(
            previewTopBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        column.addView(
            previewTopDivider,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1).coerceAtLeast(1)
            )
        )
        column.addView(
            previewStage,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        container.addView(column)

        exitFullscreenBtn = makeCompactButton("Keluar Full", primary = false) {
            setPreviewFullscreen(false)
        }.apply {
            visibility = View.GONE
            alpha = 0.85f
        }
        container.addView(
            exitFullscreenBtn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(16)
                marginEnd = dp(16)
            }
        )

        return container
    }

    private fun buildMonitorTab(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        monitorHeader = TextView(this).apply {
            text = "MONITOR RENDER"
            setTextColor(COLOR_PRIMARY)
            textSize = 11.5f
            letterSpacing = 0.14f
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(monitorHeader)

        // Minimalist Hero Progress Card
        monitorHeroCard = makeCard()
        val heroBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val badgesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        monitorStateBadge = makePill("SIAP", COLOR_SURFACE_VARIANT, COLOR_TEXT_PRIMARY)
        monitorBackendBadge = makePill("STANDBY", COLOR_SURFACE_VARIANT, COLOR_PRIMARY)

        badgesRow.addView(monitorStateBadge)
        badgesRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        badgesRow.addView(monitorBackendBadge)
        heroBody.addView(badgesRow)

        val statsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(6))
        }

        monitorPctText = TextView(this).apply {
            text = "0%"
            setTextColor(COLOR_PRIMARY)
            textSize = 30f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }

        monitorMetricsText = TextView(this).apply {
            text = "Menunggu tugas"
            setTextColor(COLOR_TEXT_MUTED)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        statsRow.addView(monitorPctText)
        statsRow.addView(
            monitorMetricsText,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
            }
        )
        heroBody.addView(statsRow)

        monitorProgressBar = LinearProgressIndicator(this).apply {
            max = 1000
            progress = 0
            setIndicatorColor(COLOR_PRIMARY)
            trackColor = COLOR_SURFACE_VARIANT
            trackThickness = dp(6)
            trackCornerRadius = dp(3)
        }
        heroBody.addView(
            monitorProgressBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        )

        monitorOutputText = TextView(this).apply {
            text = "Siap menerima perintah dari Termux"
            setTextColor(COLOR_TEXT_MUTED)
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        heroBody.addView(monitorOutputText)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        monitorPlayBtn = MaterialButton(this).apply {
            text = "Lihat Hasil"
            isAllCaps = false
            textSize = 12.5f
            minHeight = 0
            minimumHeight = 0
            insetTop = 0
            insetBottom = 0
            isEnabled = false
            alpha = 0.4f
            setTextColor(COLOR_BG)
            backgroundTintList = ColorStateList.valueOf(COLOR_ONLINE)
            cornerRadius = dp(9)
            setOnClickListener {
                val uri = renderedVideoUri ?: return@setOnClickListener
                switchTab(TAB_PREVIEW, syncNav = true)
                showRenderedVideoInPreview(
                    uriString = uri,
                    title = renderedVideoTitle ?: "Hasil Render",
                    autoPlay = true
                )
            }
        }

        monitorActionBtn = MaterialButton(this).apply {
            text = "Bersihkan"
            isAllCaps = false
            textSize = 12.5f
            minHeight = 0
            minimumHeight = 0
            insetTop = 0
            insetBottom = 0
            isEnabled = false
            alpha = 0.4f
            setTextColor(COLOR_TEXT_PRIMARY)
            backgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_VARIANT)
            strokeColor = ColorStateList.valueOf(COLOR_BORDER)
            strokeWidth = dp(1)
            cornerRadius = dp(9)
            setOnClickListener {
                if (isRenderActive) {
                    JobManager.cancelActiveJob()
                } else {
                    clearAllSessionState()
                }
            }
        }

        actionRow.addView(
            monitorPlayBtn,
            LinearLayout.LayoutParams(0, dp(36), 1.35f).apply {
                marginEnd = dp(8)
            }
        )
        actionRow.addView(
            monitorActionBtn,
            LinearLayout.LayoutParams(0, dp(36), 1f)
        )
        heroBody.addView(
            actionRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        )

        monitorHeroCard.addView(heroBody)
        root.addView(
            monitorHeroCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(10)
            }
        )

        // Activity Terminal Header + Perbesar/Kecilkan Toggle
        val logHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val logLabel = TextView(this).apply {
            text = "AKTIVITAS"
            setTextColor(COLOR_TEXT_MUTED)
            textSize = 11.5f
            letterSpacing = 0.12f
            typeface = Typeface.DEFAULT_BOLD
        }

        monitorExpandBtn = makeCompactButton("Perbesar", primary = false) {
            setTerminalExpanded(!isTerminalExpanded)
        }

        logHeaderRow.addView(
            logLabel,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        logHeaderRow.addView(
            monitorExpandBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28))
        )
        root.addView(logHeaderRow)

        val logCard = makeCard(bgColor = COLOR_TERMINAL_BG)
        monitorLogScroll = ScrollView(this).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isVerticalScrollBarEnabled = true
        }
        monitorLogText = TextView(this).apply {
            text = "Siap menerima perintah dari Termux..."
            setTextColor(COLOR_TERMINAL_TEXT)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        monitorLogScroll.addView(monitorLogText)
        logCard.addView(monitorLogScroll)

        root.addView(
            logCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { topMargin = dp(6) }
        )

        return root
    }

    private fun buildBridgeTab(): View {
        val scroll = ScrollView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        // 1. Bridge Server Control Card
        val serverCard = makeCard()
        val serverBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }

        val serverHeader = TextView(this).apply {
            text = "LOCAL HTTP BRIDGE"
            setTextColor(COLOR_PRIMARY)
            textSize = 12f
            letterSpacing = 0.14f
            typeface = Typeface.DEFAULT_BOLD
        }
        serverBody.addView(serverHeader)

        bridgeStatusPill = makePill("STARTING · 127.0.0.1:9797", COLOR_SURFACE_VARIANT, COLOR_PRIMARY)
        serverBody.addView(
            bridgeStatusPill,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(14)
            }
        )

        bridgeToggleBtn = MaterialButton(this).apply {
            text = "Stop Bridge Server"
            isAllCaps = false
            cornerRadius = dp(10)
            setTextColor(COLOR_BG)
            backgroundTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            setOnClickListener {
                if (JobManager.serverRunningFlow.value) {
                    RenderBridgeService.stop(this@MainActivity)
                } else {
                    RenderBridgeService.start(this@MainActivity)
                }
            }
        }
        serverBody.addView(
            bridgeToggleBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        batteryOptBtn = MaterialButton(this).apply {
            text = "Request Battery Optimization Exemption"
            isAllCaps = false
            cornerRadius = dp(10)
            setTextColor(COLOR_TEXT_PRIMARY)
            backgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_VARIANT)
            strokeColor = ColorStateList.valueOf(COLOR_BORDER)
            strokeWidth = dp(1)
            setOnClickListener { requestBatteryOptimizationExemption() }
        }
        serverBody.addView(
            batteryOptBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )

        serverCard.addView(serverBody)
        col.addView(
            serverCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        )

        // 2. GPU & Hardware Encoders Card
        val hwCard = makeCard()
        val hwBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        val hwHeader = TextView(this).apply {
            text = "GPU & HARDWARE ENCODERS"
            setTextColor(COLOR_PRIMARY)
            textSize = 12f
            letterSpacing = 0.14f
            typeface = Typeface.DEFAULT_BOLD
        }
        hwBody.addView(hwHeader)

        hardwareSummaryText = TextView(this).apply {
            text = "Probing GPU & MediaCodec hardware encoders..."
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(10), 0, 0)
        }
        hwBody.addView(hardwareSummaryText)
        hwCard.addView(hwBody)
        col.addView(
            hwCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        )

        // 3. Prominent Developer Credits Card
        val creditsCard = makeCard(stroke = COLOR_PRIMARY)
        val creditsBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
        }

        val creditsEyebrow = TextView(this).apply {
            text = "DEVELOPER CREDITS"
            setTextColor(COLOR_PRIMARY)
            textSize = 11.5f
            letterSpacing = 0.16f
            typeface = Typeface.DEFAULT_BOLD
        }
        creditsBody.addView(creditsEyebrow)

        val creditsTitle = TextView(this).apply {
            text = "Remotion GPU Bridge v${BuildConfig.VERSION_NAME}"
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(6), 0, dp(2))
        }
        creditsBody.addView(creditsTitle)

        val creditsSubtitle = TextView(this).apply {
            text = "Created & Designed by Karisyono"
            setTextColor(COLOR_PRIMARY)
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, 0, 0, dp(14))
        }
        creditsBody.addView(creditsSubtitle)

        val igButton = MaterialButton(this).apply {
            text = "Instagram @kryn.yon"
            isAllCaps = false
            cornerRadius = dp(10)
            setTextColor(COLOR_BG)
            backgroundTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            setOnClickListener { openExternalUrl(INSTAGRAM_URL) }
        }
        creditsBody.addView(
            igButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val ghButton = MaterialButton(this).apply {
            text = "GitHub · arisynn/remotion-gpu-bridge"
            isAllCaps = false
            cornerRadius = dp(10)
            setTextColor(COLOR_TEXT_PRIMARY)
            backgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_VARIANT)
            strokeColor = ColorStateList.valueOf(COLOR_SECONDARY)
            strokeWidth = dp(1)
            setOnClickListener { openExternalUrl(GITHUB_URL) }
        }
        creditsBody.addView(
            ghButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )

        val licenseNote = TextView(this).apply {
            text = "Open Source · MIT License"
            setTextColor(COLOR_TEXT_MUTED)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        creditsBody.addView(licenseNote)

        creditsCard.addView(creditsBody)
        col.addView(
            creditsCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        scroll.addView(col)
        return scroll
    }

    private fun observeStateFlows() {
        uiScope.launch {
            JobManager.statusFlow.collect { status ->
                renderJobStatus(status)
            }
        }

        uiScope.launch {
            JobManager.logsFlow.collect { lines ->
                hasSessionLogs = lines.isNotEmpty()
                if (lines.isEmpty()) {
                    monitorLogText.text = "Siap menerima perintah dari Termux..."
                } else {
                    monitorLogText.text = lines.joinToString("\n")
                    monitorLogScroll.post {
                        monitorLogScroll.fullScroll(View.FOCUS_DOWN)
                    }
                }
                refreshMonitorActionButton(JobManager.getCurrentStatus())
            }
        }

        uiScope.launch {
            JobManager.previewUrlFlow.collect { url ->
                if (!url.isNullOrBlank() && (url != lastLoadedPreviewUrl || isPreviewVideoMode || isWebPreviewSuspendedForRender)) {
                    switchTab(TAB_PREVIEW)
                    showPreviewWebMode()
                    loadPreviewUrl(url)
                    setPreviewFullscreen(JobManager.previewFullscreenFlow.value)
                }
            }
        }

        uiScope.launch {
            JobManager.serverRunningFlow.collect { running ->
                val port = JobManager.activePortFlow.value
                if (running) {
                    bridgeStatusPill.text = "ONLINE · 127.0.0.1:$port"
                    bridgeStatusPill.setTextColor(COLOR_ONLINE)
                    bridgeStatusPill.background = roundedDrawable(COLOR_ONLINE_BG, dp(20), COLOR_ONLINE, dp(1))
                    bridgeToggleBtn.text = "Stop Bridge Server"
                    bridgeToggleBtn.backgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_VARIANT)
                    bridgeToggleBtn.setTextColor(COLOR_TEXT_PRIMARY)
                } else {
                    bridgeStatusPill.text = "OFFLINE · 127.0.0.1:$port"
                    bridgeStatusPill.setTextColor(COLOR_DANGER)
                    bridgeStatusPill.background = roundedDrawable(COLOR_DANGER_BG, dp(20), COLOR_DANGER, dp(1))
                    bridgeToggleBtn.text = "Start Bridge Server"
                    bridgeToggleBtn.backgroundTintList = ColorStateList.valueOf(COLOR_PRIMARY)
                    bridgeToggleBtn.setTextColor(COLOR_BG)
                }
            }
        }
    }

    private fun renderJobStatus(status: JobStatus) {
        val stateLabel = when (status.state) {
            "preparing" -> "MEMPERSIAPKAN"
            "rendering" -> "MERENDER"
            "finalizing" -> "FINALISASI"
            "completed" -> "SELESAI"
            "failed" -> "GAGAL"
            "cancelled" -> "DIBATALKAN"
            else -> "SIAP"
        }
        monitorStateBadge.text = stateLabel
        when (status.state) {
            "rendering", "preparing", "finalizing" -> {
                monitorStateBadge.setTextColor(COLOR_BG)
                monitorStateBadge.background = roundedDrawable(COLOR_PRIMARY, dp(20))
            }
            "completed" -> {
                monitorStateBadge.setTextColor(COLOR_ONLINE)
                monitorStateBadge.background = roundedDrawable(COLOR_ONLINE_BG, dp(20), COLOR_ONLINE, dp(1))
            }
            "failed" -> {
                monitorStateBadge.setTextColor(COLOR_DANGER)
                monitorStateBadge.background = roundedDrawable(COLOR_DANGER_BG, dp(20), COLOR_DANGER, dp(1))
            }
            else -> {
                monitorStateBadge.setTextColor(COLOR_TEXT_PRIMARY)
                monitorStateBadge.background = roundedDrawable(COLOR_SURFACE_VARIANT, dp(20), COLOR_BORDER, dp(1))
            }
        }

        val backendLabel = when (status.captureBackend) {
            "virtual_display_gl", "virtual_display_oes" -> "GPU ADRENO"
            "pixelcopy_fallback" -> "PIXELCOPY"
            null, "" -> "STANDBY"
            else -> status.captureBackend.uppercase(Locale.US)
        }
        monitorBackendBadge.text = backendLabel

        val pctClamped = status.pct.coerceIn(0.0, 100.0)
        monitorPctText.text = if (status.state == "idle") {
            "0%"
        } else {
            String.format(Locale.US, "%.1f%%", pctClamped)
        }

        val isIndeterminate = status.state == "preparing" || status.state == "finalizing"
        try {
            if (monitorProgressBar.isIndeterminate != isIndeterminate) {
                val prevVisibility = monitorProgressBar.visibility
                monitorProgressBar.visibility = View.INVISIBLE
                monitorProgressBar.isIndeterminate = isIndeterminate
                monitorProgressBar.visibility = prevVisibility
            }
            if (!isIndeterminate) {
                monitorProgressBar.setProgressCompat((pctClamped * 10.0).toInt().coerceIn(0, 1000), true)
            }
        } catch (_: Throwable) {
            // Ignore transient indicator mode switch glitches
        }

        val doneFrames = if (status.totalFrames > 0 && status.state != "idle") {
            ((status.frame - status.startFrame) + 1).coerceIn(0, status.totalFrames)
        } else {
            0
        }
        monitorMetricsText.text = when {
            status.state == "idle" -> "Menunggu tugas"
            status.state == "preparing" -> "Menyiapkan GPU..."
            status.totalFrames > 0 -> String.format(
                Locale.US,
                "%d/%d · %.1f fps · %.0f dtk",
                doneFrames,
                status.totalFrames,
                status.fpsRate,
                status.elapsedSec
            )
            else -> String.format(Locale.US, "%.0f dtk", status.elapsedSec)
        }

        val friendlyFile = status.outputPath?.substringAfterLast('/')
        monitorOutputText.text = when {
            !status.error.isNullOrBlank() -> "Gagal: ${status.error}"
            status.state == "completed" && status.publishedToGallery && !friendlyFile.isNullOrBlank() -> {
                val tag = if (status.hasAudio) "Video + Audio" else "Video"
                "Selesai ($tag): $friendlyFile"
            }
            status.state == "completed" && !status.publishedToGallery -> {
                "Video GPU selesai — sedang menggabungkan audio..."
            }
            status.state == "rendering" -> "Merender ${status.compositionId ?: "Main"}..."
            status.state == "preparing" -> "Menyiapkan halaman & encoder GPU..."
            status.state == "finalizing" -> "Menyimpan file video..."
            status.state == "cancelled" -> "Render dibatalkan."
            else -> "Siap menerima perintah dari Termux"
        }

        // Automatically disconnect live web preview when a new render begins so GPU/RAM go 100% to rendering
        if ((status.state == "preparing" || status.state == "rendering") &&
            status.jobId != null && status.jobId != lastDisconnectedRenderJobId
        ) {
            lastDisconnectedRenderJobId = status.jobId
            disconnectLivePreviewForRender()
        }

        val playableUri = if (status.state == "completed" && status.publishedToGallery) {
            status.contentUri?.takeIf { it.isNotBlank() }
        } else {
            null
        }

        if (playableUri != null) {
            renderedVideoUri = playableUri
            renderedVideoTitle = friendlyFile ?: (status.compositionId ?: "Hasil Render")
            renderedVideoHasAudio = status.hasAudio
            if (::previewToVideoBtn.isInitialized) {
                previewToVideoBtn.visibility = View.VISIBLE
            }
            // Automatically jump to Tab Preview & play the final MP4 once when a job finishes
            if (status.jobId != null && status.jobId != lastAutoShownJobId) {
                lastAutoShownJobId = status.jobId
                switchTab(TAB_PREVIEW, syncNav = true)
                showRenderedVideoInPreview(
                    uriString = playableUri,
                    title = renderedVideoTitle ?: "Hasil Render",
                    autoPlay = true
                )
            }
        }

        val canPlay = !renderedVideoUri.isNullOrBlank()
        monitorPlayBtn.isEnabled = canPlay
        monitorPlayBtn.alpha = if (canPlay) 1f else 0.4f
        monitorPlayBtn.text = if (renderedVideoHasAudio && canPlay) "Lihat Hasil (Audio)" else "Lihat Hasil"

        refreshMonitorActionButton(status)
    }

    private fun refreshMonitorActionButton(status: JobStatus) {
        if (!::monitorActionBtn.isInitialized) return
        val active = status.state == "preparing" || status.state == "rendering" || status.state == "finalizing"
        isRenderActive = active
        if (active) {
            monitorActionBtn.text = "Batalkan"
            monitorActionBtn.isEnabled = true
            monitorActionBtn.alpha = 1f
            monitorActionBtn.setTextColor(COLOR_BG)
            monitorActionBtn.backgroundTintList = ColorStateList.valueOf(COLOR_DANGER)
            monitorActionBtn.strokeWidth = 0
        } else {
            val canClear = status.state != "idle" || hasSessionLogs || !renderedVideoUri.isNullOrBlank()
            monitorActionBtn.text = "Bersihkan"
            monitorActionBtn.isEnabled = canClear
            monitorActionBtn.alpha = if (canClear) 1f else 0.4f
            monitorActionBtn.setTextColor(COLOR_TEXT_PRIMARY)
            monitorActionBtn.backgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_VARIANT)
            monitorActionBtn.strokeColor = ColorStateList.valueOf(COLOR_BORDER)
            monitorActionBtn.strokeWidth = dp(1)
        }
    }

    private fun setTerminalExpanded(expanded: Boolean) {
        isTerminalExpanded = expanded
        if (::monitorHeader.isInitialized) {
            monitorHeader.visibility = if (expanded) View.GONE else View.VISIBLE
        }
        if (::monitorHeroCard.isInitialized) {
            monitorHeroCard.visibility = if (expanded) View.GONE else View.VISIBLE
        }
        if (::monitorExpandBtn.isInitialized) {
            monitorExpandBtn.text = if (expanded) "Kecilkan" else "Perbesar"
        }
        if (::monitorLogText.isInitialized) {
            monitorLogText.textSize = if (expanded) 12.5f else 11.5f
        }
    }

    private fun disconnectLivePreviewForRender() {
        isWebPreviewSuspendedForRender = true
        if (::previewVideoView.isInitialized && previewVideoView.isPlaying) {
            try {
                previewVideoView.pause()
            } catch (_: Throwable) {
                // Ignore
            }
        }
        if (::previewWebView.isInitialized) {
            try {
                previewWebView.stopLoading()
                previewWebView.onPause()
                previewWebView.loadUrl("about:blank")
            } catch (_: Throwable) {
                // Ignore
            }
        }
    }

    private fun showPreviewWebMode() {
        isPreviewVideoMode = false
        if (::previewVideoView.isInitialized) {
            try {
                if (previewVideoView.isPlaying) {
                    previewVideoView.pause()
                }
            } catch (_: Throwable) {
                // Ignore
            }
        }
        if (::previewVideoContainer.isInitialized) {
            previewVideoContainer.visibility = View.GONE
        }
        if (::previewWebView.isInitialized) {
            previewWebView.visibility = View.VISIBLE
            if (!isWebPreviewSuspendedForRender) {
                previewWebView.onResume()
            }
        }
        if (::previewVideoBar.isInitialized) {
            previewVideoBar.visibility = View.GONE
        }
        if (::previewWebBar.isInitialized) {
            previewWebBar.visibility = View.VISIBLE
        }
        if (::previewToVideoBtn.isInitialized) {
            previewToVideoBtn.visibility = if (renderedVideoUri.isNullOrBlank()) View.GONE else View.VISIBLE
        }
    }

    private fun showRenderedVideoInPreview(uriString: String, title: String, autoPlay: Boolean) {
        isPreviewVideoMode = true
        if (::previewWebView.isInitialized) {
            try {
                previewWebView.onPause()
            } catch (_: Throwable) {
                // Ignore
            }
            previewWebView.visibility = View.GONE
        }
        if (::previewWebBar.isInitialized) {
            previewWebBar.visibility = View.GONE
        }
        if (::previewVideoBar.isInitialized) {
            previewVideoBar.visibility = View.VISIBLE
        }
        if (::previewVideoTitle.isInitialized) {
            previewVideoTitle.text = "Hasil · $title"
        }
        if (::previewVideoContainer.isInitialized) {
            previewVideoContainer.visibility = View.VISIBLE
        }
        if (::previewVideoView.isInitialized) {
            try {
                previewVideoView.stopPlayback()
                previewVideoView.setVideoURI(Uri.parse(uriString))
                previewVideoView.requestFocus()
                if (autoPlay) {
                    previewVideoView.start()
                }
            } catch (t: Throwable) {
                JobManager.appendLog("Gagal memuat preview hasil: ${t.message}")
            }
        }
    }

    private fun pausePreviewMedia() {
        if (::previewVideoView.isInitialized) {
            try {
                if (previewVideoView.isPlaying) {
                    previewVideoView.pause()
                }
            } catch (_: Throwable) {
                // Ignore
            }
        }
        if (::previewWebView.isInitialized) {
            try {
                previewWebView.onPause()
            } catch (_: Throwable) {
                // Ignore
            }
        }
    }

    private fun clearAllSessionState() {
        if (!JobManager.clearSession()) {
            return
        }
        renderedVideoUri = null
        renderedVideoTitle = null
        renderedVideoHasAudio = false
        lastAutoShownJobId = null
        lastDisconnectedRenderJobId = null
        isWebPreviewSuspendedForRender = false
        if (::previewVideoView.isInitialized) {
            try {
                previewVideoView.stopPlayback()
            } catch (_: Throwable) {
                // Ignore
            }
        }
        showPreviewWebMode()
        setTerminalExpanded(false)
        renderJobStatus(JobManager.getCurrentStatus())
    }

    private fun openVideoContentUri(uriString: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriString), "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (t: Throwable) {
            JobManager.appendLog("Tidak dapat membuka pemutar galeri: ${t.message}")
        }
    }

    private fun loadHardwareProbeInfo() {
        uiScope.launch {
            try {
                val (info, thermal) = withContext(Dispatchers.IO) {
                    HardwareProbe.probe(applicationContext) to
                        HardwareProbe.getThermalStatusName(applicationContext)
                }
                hardwareSummaryText.text = formatHardwareInfo(info, thermal)
            } catch (t: Throwable) {
                hardwareSummaryText.text = "Hardware probe deferred (${t.message ?: "unavailable"})"
            }
        }
    }

    private fun formatHardwareInfo(info: DeviceInfoResponse, thermal: String): String {
        val sb = StringBuilder()
        sb.appendLine("Device  : ${info.manufacturer} ${info.model}")
        sb.appendLine("OS / ABI: Android API ${info.androidApi} · ${info.abi}")
        sb.appendLine("GPU     : ${info.gpuRenderer}")
        sb.appendLine("Vendor  : ${info.gpuVendor}")
        sb.appendLine("WebView : ${info.webviewVersion}")
        sb.appendLine("Thermal : $thermal")
        sb.appendLine("Output  : ${info.outputDir}")
        val freeMb = info.freeBytes / (1024L * 1024L)
        sb.appendLine("Free    : ${freeMb} MB")
        sb.appendLine()
        sb.appendLine("Encoders (${info.encoders.size}):")
        info.encoders.take(6).forEach { enc ->
            val tag = if (enc.hardwareAccelerated) "HW" else "SW"
            sb.appendLine(" • [${enc.codec.uppercase(Locale.US)}/$tag] ${enc.name} (${enc.maxWidth}x${enc.maxHeight}@${enc.maxFps}fps)")
        }
        return sb.toString().trimEnd()
    }

    private fun handleIncomingIntent(intent: Intent?, isInitialCreate: Boolean) {
        if (intent == null) {
            if (isInitialCreate) {
                loadPreviewUrl(DEFAULT_PREVIEW_URL)
            }
            return
        }

        val data: Uri? = intent.data
        if (data != null && data.scheme.equals("remotiongpu", ignoreCase = true)) {
            when (data.host?.lowercase(Locale.US)) {
                "wake" -> {
                    RenderBridgeService.start(this)
                    JobManager.appendLog("Aplikasi dibangunkan dari Termux")
                    if (data.getQueryParameter("background") == "1") {
                        moveTaskToBack(true)
                    } else {
                        switchTab(TAB_BRIDGE)
                    }
                    return
                }

                "preview" -> {
                    RenderBridgeService.start(this)
                    val targetUrl = data.getQueryParameter("url")?.trim()
                    val full = data.getQueryParameter("fullscreen") == "1"
                    switchTab(TAB_PREVIEW)
                    if (!targetUrl.isNullOrBlank()) {
                        loadPreviewUrl(targetUrl)
                    } else if (isInitialCreate) {
                        loadPreviewUrl(DEFAULT_PREVIEW_URL)
                    }
                    if (full) {
                        setPreviewFullscreen(true)
                    }
                    return
                }

                "status" -> {
                    switchTab(TAB_MONITOR)
                    return
                }
            }
        }

        val extraTab = intent.getIntExtra(EXTRA_TAB, -1)
        val extraPreviewUrl = intent.getStringExtra(EXTRA_PREVIEW_URL)
        val extraFullscreen = intent.getBooleanExtra(EXTRA_PREVIEW_FULLSCREEN, false)

        if (extraTab in TAB_PREVIEW..TAB_BRIDGE) {
            switchTab(extraTab)
        }
        if (!extraPreviewUrl.isNullOrBlank()) {
            switchTab(TAB_PREVIEW)
            loadPreviewUrl(extraPreviewUrl)
            setPreviewFullscreen(extraFullscreen)
        } else if (isInitialCreate && lastLoadedPreviewUrl == null) {
            loadPreviewUrl(DEFAULT_PREVIEW_URL)
        }
    }

    private fun switchTab(tabIndex: Int, syncNav: Boolean = true) {
        if (isSwitchingTab) return
        isSwitchingTab = true
        try {
            val previousTab = activeTab
            activeTab = tabIndex
            previewTabView.visibility = if (tabIndex == TAB_PREVIEW) View.VISIBLE else View.GONE
            monitorTabView.visibility = if (tabIndex == TAB_MONITOR) View.VISIBLE else View.GONE
            bridgeTabView.visibility = if (tabIndex == TAB_BRIDGE) View.VISIBLE else View.GONE

            if (syncNav && bottomNav.selectedItemId != tabIndex) {
                bottomNav.selectedItemId = tabIndex
            }
            if (previousTab == TAB_PREVIEW && tabIndex != TAB_PREVIEW) {
                pausePreviewMedia()
            } else if (tabIndex == TAB_PREVIEW && !isPreviewVideoMode && !isWebPreviewSuspendedForRender) {
                if (::previewWebView.isInitialized) {
                    previewWebView.onResume()
                }
            }
            if (tabIndex != TAB_PREVIEW && isPreviewFullscreen) {
                setPreviewFullscreen(false)
            }
        } finally {
            isSwitchingTab = false
        }
    }

    private fun loadPreviewUrl(rawUrl: String) {
        val cleaned = rawUrl.trim().ifBlank { DEFAULT_PREVIEW_URL }
        val finalUrl = if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
            cleaned
        } else {
            "http://$cleaned"
        }
        isWebPreviewSuspendedForRender = false
        lastLoadedPreviewUrl = finalUrl
        showPreviewWebMode()
        previewUrlInput.setText(finalUrl)
        try {
            if (::previewWebView.isInitialized) {
                previewWebView.onResume()
                previewWebView.loadUrl(finalUrl)
            }
        } catch (t: Throwable) {
            JobManager.appendLog("Gagal membuka preview $finalUrl: ${t.message}")
        }
    }

    private fun setPreviewFullscreen(fullscreen: Boolean) {
        isPreviewFullscreen = fullscreen
        previewTopBar.visibility = if (fullscreen) View.GONE else View.VISIBLE
        if (::previewTopDivider.isInitialized) {
            previewTopDivider.visibility = if (fullscreen) View.GONE else View.VISIBLE
        }
        bottomNav.visibility = if (fullscreen) View.GONE else View.VISIBLE
        exitFullscreenBtn.visibility = if (fullscreen) View.VISIBLE else View.GONE
        applyRootInsets()

        try {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            if (fullscreen) {
                controller.hide(WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        } catch (_: Throwable) {
            // Ignore WindowInsetsController quirks on older devices
        }
    }

    private fun applyRootInsets() {
        if (!::rootLayout.isInitialized) return
        if (isPreviewFullscreen) {
            rootLayout.setPadding(0, 0, 0, 0)
            if (::exitFullscreenBtn.isInitialized) {
                val lp = exitFullscreenBtn.layoutParams as? FrameLayout.LayoutParams
                if (lp != null) {
                    lp.topMargin = maxOf(dp(14), lastSystemInsets.top + dp(8))
                    lp.marginEnd = maxOf(dp(14), lastSystemInsets.right + dp(10))
                    exitFullscreenBtn.layoutParams = lp
                }
            }
        } else {
            rootLayout.setPadding(
                lastSystemInsets.left,
                lastSystemInsets.top,
                lastSystemInsets.right,
                lastSystemInsets.bottom
            )
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_POST_NOTIFICATIONS
                )
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (t: Throwable) {
                JobManager.appendLog("Battery settings unavailable: ${t.message}")
            }
        }
    }

    private fun updateBatteryButtonLabel() {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        val exempt = pm.isIgnoringBatteryOptimizations(packageName)
        batteryOptBtn.text = if (exempt) {
            "Battery Optimization: Unrestricted ✓"
        } else {
            "Request Battery Optimization Exemption"
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Throwable) {
            JobManager.appendLog("Unable to open URL $url: ${t.message}")
        }
    }

    private fun makeCard(bgColor: Int = COLOR_SURFACE, stroke: Int = COLOR_BORDER): MaterialCardView {
        return MaterialCardView(this).apply {
            setCardBackgroundColor(bgColor)
            radius = dp(14).toFloat()
            strokeWidth = dp(1)
            strokeColor = stroke
            cardElevation = 0f
        }
    }

    private fun makePill(text: String, bgColor: Int, textColor: Int): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(textColor)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            background = roundedDrawable(bgColor, dp(20))
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }
    }

    private fun makeCompactButton(label: String, primary: Boolean, onClick: () -> Unit): MaterialButton {
        return MaterialButton(this).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(8)
            setPadding(dp(10), 0, dp(10), 0)
            if (primary) {
                setTextColor(COLOR_BG)
                backgroundTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            } else {
                setTextColor(COLOR_TEXT_PRIMARY)
                backgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_VARIANT)
                strokeColor = ColorStateList.valueOf(COLOR_BORDER)
                strokeWidth = dp(1)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun roundedDrawable(
        fillColor: Int,
        radiusPx: Int,
        strokeColor: Int? = null,
        strokeWidthPx: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = radiusPx.toFloat()
            if (strokeColor != null && strokeWidthPx > 0) {
                setStroke(strokeWidthPx, strokeColor)
            }
        }
    }

    private fun createNavColorStateList(): ColorStateList {
        return ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked)
            ),
            intArrayOf(COLOR_PRIMARY, COLOR_TEXT_MUTED)
        )
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val TAB_PREVIEW = 0
        const val TAB_MONITOR = 1
        const val TAB_BRIDGE = 2

        const val EXTRA_TAB = "extra_tab"
        const val EXTRA_PREVIEW_URL = "extra_preview_url"
        const val EXTRA_PREVIEW_FULLSCREEN = "extra_preview_fullscreen"

        private const val DEFAULT_PREVIEW_URL = "http://127.0.0.1:3000"
        private const val INSTAGRAM_URL = "https://instagram.com/kryn.yon"
        private const val GITHUB_URL = "https://github.com/arisynn/remotion-gpu-bridge"
        private const val REQ_POST_NOTIFICATIONS = 1001

        // Vintage-Dark palette matching themes.xml
        private val COLOR_BG = Color.parseColor("#0B0A0D")
        private val COLOR_SURFACE = Color.parseColor("#141218")
        private val COLOR_SURFACE_VARIANT = Color.parseColor("#1E1B24")
        private val COLOR_BORDER = Color.parseColor("#2B2635")
        private val COLOR_PRIMARY = Color.parseColor("#E8A86B")
        private val COLOR_SECONDARY = Color.parseColor("#C88850")
        private val COLOR_TEXT_PRIMARY = Color.parseColor("#F4EFE8")
        private val COLOR_TEXT_MUTED = Color.parseColor("#A69C93")
        private val COLOR_ONLINE = Color.parseColor("#5CD68D")
        private val COLOR_ONLINE_BG = Color.parseColor("#13281D")
        private val COLOR_DANGER = Color.parseColor("#E06C75")
        private val COLOR_DANGER_BG = Color.parseColor("#2C161A")
        private val COLOR_TERMINAL_BG = Color.parseColor("#08070A")
        private val COLOR_TERMINAL_TEXT = Color.parseColor("#D8D1C7")
    }
}
