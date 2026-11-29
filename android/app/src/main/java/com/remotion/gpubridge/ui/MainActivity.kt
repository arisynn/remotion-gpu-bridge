package com.remotion.gpubridge.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.Menu
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.remotion.gpubridge.BuildConfig
import com.remotion.gpubridge.R
import com.remotion.gpubridge.device.HardwareProbe
import com.remotion.gpubridge.model.DeviceInfoResponse
import com.remotion.gpubridge.model.JobStatus
import com.remotion.gpubridge.preview.NativeGpuPreviewEngine
import com.remotion.gpubridge.preview.PreviewEngineState
import com.remotion.gpubridge.service.JobManager
import com.remotion.gpubridge.service.RenderBridgeService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var rootLayout: LinearLayout
    private lateinit var bottomNav: BottomNavigationView
    private lateinit var previewTabView: View
    private lateinit var monitorTabView: View
    private lateinit var bridgeTabView: View

    // Tab 0: Native GPU Preview Studio & Media Player
    private lateinit var nativePreviewEngine: NativeGpuPreviewEngine
    private lateinit var previewStageContainer: FrameLayout
    private lateinit var previewAspectFrame: FrameLayout
    private lateinit var liveGpuTextureView: TextureView
    private lateinit var previewVideoContainer: FrameLayout
    private lateinit var previewVideoView: VideoView
    private lateinit var previewStatusOverlay: LinearLayout
    private lateinit var previewStatusOverlayText: TextView
    private lateinit var previewStatusReloadBtn: MaterialButton

    private lateinit var previewTopBar: LinearLayout
    private lateinit var previewLiveModeBtn: MaterialButton
    private lateinit var previewResultModeBtn: MaterialButton
    private lateinit var previewCompositionPicker: MaterialButton
    private lateinit var previewTopSecondaryBtn: MaterialButton
    private lateinit var previewFullscreenBtn: MaterialButton

    private lateinit var previewMediaDock: LinearLayout
    private lateinit var previewCacheBar: LinearProgressIndicator
    private lateinit var previewSeekBar: SeekBar
    private lateinit var previewStepBackBtn: MaterialButton
    private lateinit var previewPlayPauseBtn: MaterialButton
    private lateinit var previewStepFwdBtn: MaterialButton
    private lateinit var previewAudioBtn: MaterialButton
    private lateinit var previewCacheOrGalleryBtn: MaterialButton
    private lateinit var previewHudText: TextView

    private var isActivityResumed = false
    private var pendingAutoResultJobId: String? = null
    private var isPreviewFullscreen = false
    private var isFullscreenOsdVisible = true
    private var isPreviewResultMode = false
    private var isUserDraggingSeekBar = false
    private var isResultVideoPlaying = false
    private var isResultVideoMuted = false
    private var resultVideoMediaPlayer: MediaPlayer? = null
    private var activeVideoPathInPlayer: String? = null
    private var hasTriedResultFallback = false
    private var videoTickerJob: Job? = null

    private var lastLoadedPreviewUrl: String? = null
    private var lastDisconnectedRenderJobId: String? = null
    private var lastAutoShownJobId: String? = null
    private var renderedVideoUri: String? = null
    private var renderedVideoTitle: String? = null
    private var renderedVideoHasAudio: Boolean = false
    private var currentStageRatioW: Int = 1080
    private var currentStageRatioH: Int = 1920

    private var lastSystemInsets: Insets = Insets.NONE
    private var fullscreenSafeInsets: Insets = Insets.NONE
    private var isSwitchingTab = false

    private val hideFullscreenOsdRunnable = Runnable {
        if (isPreviewFullscreen && isAnyPreviewPlaying()) {
            setFullscreenOsdVisible(false)
        }
    }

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

    private val COLOR_BG by lazy { getColor(R.color.bridge_background) }
    private val COLOR_SURFACE by lazy { getColor(R.color.bridge_surface) }
    private val COLOR_SURFACE_VARIANT by lazy { getColor(R.color.bridge_surface_variant) }
    private val COLOR_OSD_BG by lazy { getColor(R.color.bridge_overlay) }
    private val COLOR_BORDER by lazy { getColor(R.color.bridge_outline) }
    private val COLOR_PRIMARY by lazy { getColor(R.color.bridge_primary) }
    private val COLOR_ON_PRIMARY by lazy { getColor(R.color.bridge_on_primary) }
    private val COLOR_TEXT_PRIMARY by lazy { getColor(R.color.bridge_text) }
    private val COLOR_TEXT_MUTED by lazy { getColor(R.color.bridge_muted) }
    private val COLOR_ONLINE by lazy { getColor(R.color.bridge_success) }
    private val COLOR_ON_ONLINE by lazy { getColor(R.color.bridge_on_success) }
    private val COLOR_ONLINE_BG by lazy { getColor(R.color.bridge_success_surface) }
    private val COLOR_DANGER by lazy { getColor(R.color.bridge_error) }
    private val COLOR_ON_DANGER by lazy { getColor(R.color.bridge_on_error) }
    private val COLOR_DANGER_BG by lazy { getColor(R.color.bridge_error_surface) }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val light = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK !=
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }

        nativePreviewEngine = NativeGpuPreviewEngine(this)

        requestNotificationPermissionIfNeeded()
        buildUi()
        registerBackNavigation()
        RenderBridgeService.start(this)
        if (savedInstanceState == null) {
            handleIncomingIntent(intent, isInitialCreate = true)
        } else {
            lastLoadedPreviewUrl = savedInstanceState.getString("previewRequest")
            lastAutoShownJobId = savedInstanceState.getString("shownJob")
            pendingAutoResultJobId = savedInstanceState.getString("pendingResult")
            renderedVideoUri = savedInstanceState.getString("resultUri")
            renderedVideoTitle = savedInstanceState.getString("resultTitle")
            renderedVideoHasAudio = savedInstanceState.getBoolean("resultHasAudio")
            switchTab(savedInstanceState.getInt("tab", TAB_PREVIEW))
            setTerminalExpanded(savedInstanceState.getBoolean("expandedLog"))
            if (!JobManager.isBusy()) {
                nativePreviewEngine.connect(
                    savedInstanceState.getString("previewServer"),
                    savedInstanceState.getString("previewComposition"),
                    savedInstanceState.getInt("previewFrame")
                )
            }
            if (activeTab == TAB_PREVIEW) {
                if (savedInstanceState.getBoolean("resultMode") && hasPlayableResult()) {
                    showRenderedVideoInPreview(autoPlay = false)
                    previewVideoView.seekTo(savedInstanceState.getInt("resultPosition"))
                }
                setPreviewFullscreen(savedInstanceState.getBoolean("fullscreen"))
            }
        }
        observeStateFlows()
        loadHardwareProbeInfo()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        val preview = nativePreviewEngine.stateFlow.value
        outState.putInt("tab", activeTab)
        outState.putBoolean("expandedLog", isTerminalExpanded)
        outState.putBoolean("fullscreen", isPreviewFullscreen)
        outState.putString("previewRequest", lastLoadedPreviewUrl)
        outState.putString("previewServer", preview.serverOrigin)
        outState.putString("previewComposition", preview.compositionId)
        outState.putInt("previewFrame", preview.currentFrame)
        outState.putBoolean("resultMode", isPreviewResultMode)
        outState.putInt("resultPosition", if (isPreviewResultMode) previewVideoView.currentPosition else 0)
        outState.putString("resultUri", renderedVideoUri)
        outState.putString("resultTitle", renderedVideoTitle)
        outState.putBoolean("resultHasAudio", renderedVideoHasAudio)
        outState.putString("shownJob", lastAutoShownJobId)
        outState.putString("pendingResult", pendingAutoResultJobId)
        super.onSaveInstanceState(outState)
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
                if (activeTab == TAB_PREVIEW && isPreviewResultMode) {
                    switchPreviewMode(resultMode = false)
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
        isActivityResumed = true
        updateBatteryButtonLabel()
        showPendingResult()
    }

    override fun onUserLeaveHint() {
        isActivityResumed = false
        pauseAllPreviewPlayback()
        super.onUserLeaveHint()
    }

    override fun onPause() {
        isActivityResumed = false
        pauseAllPreviewPlayback()
        super.onPause()
    }

    override fun onStop() {
        pauseAllPreviewPlayback()
        super.onStop()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(hideFullscreenOsdRunnable)
        videoTickerJob?.cancel()
        uiScope.cancel()
        if (::previewVideoView.isInitialized) {
            try {
                previewVideoView.stopPlayback()
            } catch (_: Throwable) {}
        }
        if (::nativePreviewEngine.isInitialized) {
            nativePreviewEngine.release()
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
        refreshMediaDockControls()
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
            itemActiveIndicatorColor = ColorStateList.valueOf(COLOR_SURFACE_VARIANT)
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
            fullscreenSafeInsets = windowInsets.getInsetsIgnoringVisibility(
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

    private fun buildPreviewTab(): View {
        // Master FrameLayout so in Fullscreen Media-Player mode the video stage fills 100%
        // while Top Bar & Bottom Media Dock float as auto-hiding translucent OSD overlays!
        val container = FrameLayout(this).apply {
            setBackgroundColor(COLOR_BG)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. Center Stage Container (holds aspect-ratio locked OpenGL TextureView + Hardware VideoView)
        previewStageContainer = FrameLayout(this).apply {
            setBackgroundColor(COLOR_BG)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                onPreviewStageTapped()
            }
            addOnLayoutChangeListener { _, left, top, right, bottom, oldL, oldT, oldR, oldB ->
                if ((right - left) != (oldR - oldL) || (bottom - top) != (oldB - oldT)) {
                    previewStageContainer.post { updateAspectFrameSize() }
                }
            }
        }

        previewAspectFrame = FrameLayout(this).apply {
            background = roundedDrawable(Color.BLACK, dp(6), COLOR_BORDER, dp(1))
            clipToOutline = true
        }

        liveGpuTextureView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }
        nativePreviewEngine.bindTextureView(liveGpuTextureView)

        previewVideoContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }

        previewVideoView = VideoView(this).apply {
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) previewStageContainer.performClick()
                true
            }
            setOnPreparedListener { player ->
                if (activeVideoPathInPlayer == null) return@setOnPreparedListener
                resultVideoMediaPlayer = player
                player.isLooping = true
                val muted = !isPreviewResultMode || isResultVideoMuted
                val volume = if (muted) 0f else 1f
                player.setVolume(volume, volume)
                if (isPreviewResultMode) {
                    if (player.videoWidth > 0 && player.videoHeight > 0) {
                        setStageAspectRatio(player.videoWidth, player.videoHeight)
                    }
                    previewSeekBar.max = player.duration.coerceAtLeast(1)
                    updateResultVideoHud(currentPosition, player.duration)
                }
                if (shouldPlayVideo()) {
                    start()
                    startVideoProgressTicker()
                    scheduleFullscreenOsdAutoHide()
                } else {
                    pause()
                }
                refreshMediaDockControls()
            }
            setOnErrorListener { _, what, extra ->
                resultVideoMediaPlayer = null
                if (!isPreviewResultMode) {
                    nativePreviewEngine.discardPreviewCache()
                    JobManager.appendLog("Cache tidak dapat diputar ($what/$extra). Preview kembali ke Live GPU.")
                } else {
                    val localPath = JobManager.getLatestPlayableFile(this@MainActivity)?.absolutePath
                    val alternate = renderedVideoUri?.takeIf { it.startsWith("content://") && it != activeVideoPathInPlayer }
                        ?: localPath?.takeIf { it != activeVideoPathInPlayer && !hasTriedResultFallback }
                    if (!hasTriedResultFallback && alternate != null) {
                        hasTriedResultFallback = true
                        setPlayerSource(alternate)
                        return@setOnErrorListener true
                    }
                    isResultVideoPlaying = false
                    Toast.makeText(this@MainActivity, "Video tidak dapat diputar. Coba Galeri.", Toast.LENGTH_LONG).show()
                    JobManager.appendLog("Video hasil tidak dapat diputar ($what/$extra)")
                    refreshMediaDockControls()
                }
                true
            }
        }

        previewVideoContainer.addView(
            previewVideoView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

        previewAspectFrame.addView(liveGpuTextureView)
        previewAspectFrame.addView(previewVideoContainer)

        previewStageContainer.addView(
            previewAspectFrame,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

        // Status / Connection Overlay inside Center Stage
        previewStatusOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundedDrawable(COLOR_OSD_BG, dp(12), COLOR_BORDER, dp(1))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        previewStatusOverlayText = TextView(this).apply {
            text = "Menyiapkan preview…"
            setTextColor(COLOR_TEXT_PRIMARY)
            textSize = 12f
            gravity = Gravity.CENTER
        }

        previewStatusReloadBtn = makeCompactButton("Muat ulang", primary = true) {
            if (!isRenderActive) nativePreviewEngine.connect()
        }.apply {
            visibility = View.GONE
        }

        previewStatusOverlay.addView(previewStatusOverlayText)
        previewStatusOverlay.addView(
            previewStatusReloadBtn,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )

        previewStageContainer.addView(
            previewStatusOverlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                marginStart = dp(24)
                marginEnd = dp(24)
            }
        )

        previewTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(COLOR_SURFACE, 0, COLOR_BORDER, dp(1))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
        }

        val modeRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
        }
        previewLiveModeBtn = makeCompactButton("Live GPU", primary = true) {
            nativePreviewEngine.useLivePreview()
            switchPreviewMode(resultMode = false)
        }
        previewResultModeBtn = makeCompactButton("Hasil", primary = false) {
            switchPreviewMode(resultMode = true)
        }
        previewTopSecondaryBtn = makeCompactButton("Server", primary = false) {
            showPreviewSettingsDialog()
        }
        previewFullscreenBtn = makeCompactButton("⛶", primary = false) {
            setPreviewFullscreen(!isPreviewFullscreen)
        }.apply {
            textSize = 19f
            contentDescription = "Layar penuh"
        }
        val topButtonParams = { LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) } }
        modeRow.addView(previewLiveModeBtn, topButtonParams())
        modeRow.addView(previewResultModeBtn, topButtonParams())
        modeRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        modeRow.addView(previewTopSecondaryBtn, topButtonParams())
        modeRow.addView(previewFullscreenBtn, LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT))

        previewCompositionPicker = makeCompactButton("Pilih komposisi", primary = false) {
            showCompositionPicker()
        }.apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        previewTopBar.addView(modeRow)
        previewTopBar.addView(
            previewCompositionPicker,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6) }
        )

        // 3. Bottom Native Media Player Dock (Timeline Scrubber + Green-Bar Cache + Transport Controls)
        previewMediaDock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(COLOR_SURFACE, 0, COLOR_BORDER, dp(1))
            setPadding(dp(10), dp(6), dp(10), dp(8))
            isClickable = true
        }

        previewCacheBar = LinearProgressIndicator(this).apply {
            max = 100
            progress = 0
            setIndicatorColor(COLOR_ONLINE)
            trackColor = COLOR_SURFACE_VARIANT
            trackThickness = dp(3)
            trackCornerRadius = dp(2)
        }
        previewMediaDock.addView(
            previewCacheBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
                bottomMargin = dp(2)
            }
        )

        previewSeekBar = SeekBar(this).apply {
            max = 119
            progress = 0
            thumbTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            progressTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            progressBackgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_VARIANT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    scheduleFullscreenOsdAutoHide()
                    when {
                        isPreviewResultMode -> {
                            previewVideoView.seekTo(progress)
                            updateResultVideoHud(progress, previewSeekBar.max)
                        }
                        hasLoadedPreviewCache() -> seekCachedPreview(progress)
                        else -> nativePreviewEngine.seekToFrame(progress)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    isUserDraggingSeekBar = true
                    pauseAllPreviewPlayback()
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    isUserDraggingSeekBar = false
                    scheduleFullscreenOsdAutoHide()
                }
            })
        }
        previewMediaDock.addView(
            previewSeekBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val transportRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
        }

        previewStepBackBtn = makeCompactButton("-1f", primary = false) {
            scheduleFullscreenOsdAutoHide()
            if (isPreviewResultMode) {
                stepResultVideoMs(-2000)
            } else {
                stepPreviewFrame(-1)
            }
        }

        previewPlayPauseBtn = makeCompactButton("Play", primary = true) {
            scheduleFullscreenOsdAutoHide()
            if (isPreviewResultMode) {
                toggleResultVideoPlayPause()
            } else {
                if (!isRenderActive) nativePreviewEngine.togglePlayPause()
            }
        }

        previewStepFwdBtn = makeCompactButton("+1f", primary = false) {
            scheduleFullscreenOsdAutoHide()
            if (isPreviewResultMode) {
                stepResultVideoMs(2000)
            } else {
                stepPreviewFrame(1)
            }
        }

        previewAudioBtn = makeCompactButton("Audio", primary = false) {
            scheduleFullscreenOsdAutoHide()
            if (isPreviewResultMode) {
                isResultVideoMuted = !isResultVideoMuted
                val vol = if (isResultVideoMuted) 0f else 1f
                try {
                    resultVideoMediaPlayer?.setVolume(vol, vol)
                } catch (_: Throwable) {}
                refreshMediaDockControls()
            } else {
                nativePreviewEngine.toggleMute()
            }
        }

        previewCacheOrGalleryBtn = makeCompactButton("⚡ 60fps", primary = false) {
            scheduleFullscreenOsdAutoHide()
            if (isPreviewResultMode) {
                openVideoInGallery()
            } else {
                nativePreviewEngine.build60FpsPreviewCache()
            }
        }

        previewHudText = TextView(this).apply {
            text = "0 / 120 · 60 fps"
            setTextColor(COLOR_TEXT_MUTED)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1
        }

        previewMediaDock.addView(previewHudText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        listOf(previewStepBackBtn, previewPlayPauseBtn, previewStepFwdBtn, previewAudioBtn, previewCacheOrGalleryBtn)
            .forEachIndexed { index, button ->
                transportRow.addView(
                    button,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (index > 0) marginStart = dp(4)
                    }
                )
            }
        previewMediaDock.addView(transportRow)

        container.addView(previewStageContainer)
        container.addView(previewTopBar)
        container.addView(previewMediaDock)

        val updateStage = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (!isPreviewFullscreen && bottom - top != oldBottom - oldTop) {
                container.post { updateStandardStageMargins() }
            }
        }
        previewTopBar.addOnLayoutChangeListener(updateStage)
        previewMediaDock.addOnLayoutChangeListener(updateStage)
        applyPreviewLayoutMode()
        return container
    }

    private fun applyPreviewLayoutMode() {
        if (!::previewTopBar.isInitialized || !::previewMediaDock.isInitialized || !::previewStageContainer.isInitialized) {
            return
        }
        if (isPreviewFullscreen) {
            // Media Player Fullscreen Mode: Stage fills 100%, Top Bar & Bottom Dock float as translucent OSD!
            previewStageContainer.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            previewTopBar.background = roundedDrawable(COLOR_OSD_BG, dp(12), COLOR_BORDER, dp(1))
            previewTopBar.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                topMargin = fullscreenSafeInsets.top + dp(8)
                leftMargin = fullscreenSafeInsets.left + dp(8)
                rightMargin = fullscreenSafeInsets.right + dp(8)
            }

            previewMediaDock.background = roundedDrawable(COLOR_OSD_BG, dp(14), COLOR_BORDER, dp(1))
            previewMediaDock.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                bottomMargin = fullscreenSafeInsets.bottom + dp(8)
                leftMargin = fullscreenSafeInsets.left + dp(8)
                rightMargin = fullscreenSafeInsets.right + dp(8)
            }
            previewFullscreenBtn.text = "↙"
            previewFullscreenBtn.contentDescription = "Keluar layar penuh"
        } else {
            // Standard Studio Mode: Stage sits cleanly between Top Bar and Bottom Media Dock
            previewTopBar.background = roundedDrawable(COLOR_SURFACE, 0, COLOR_BORDER, dp(1))
            previewTopBar.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )

            previewMediaDock.background = roundedDrawable(COLOR_SURFACE, 0, COLOR_BORDER, dp(1))
            previewMediaDock.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )

            previewStageContainer.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            updateStandardStageMargins()
            previewFullscreenBtn.text = "⛶"
            previewFullscreenBtn.contentDescription = "Layar penuh"
            setFullscreenOsdVisible(true)
        }
        previewStageContainer.post { updateAspectFrameSize() }
    }

    private fun updateStandardStageMargins() {
        if (isPreviewFullscreen) return
        val params = previewStageContainer.layoutParams as FrameLayout.LayoutParams
        if (params.topMargin == previewTopBar.height && params.bottomMargin == previewMediaDock.height) return
        params.topMargin = previewTopBar.height
        params.bottomMargin = previewMediaDock.height
        previewStageContainer.layoutParams = params
    }

    private fun setStageAspectRatio(width: Int, height: Int) {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        if (w != currentStageRatioW || h != currentStageRatioH) {
            currentStageRatioW = w
            currentStageRatioH = h
            updateAspectFrameSize()
        }
    }

    private fun updateAspectFrameSize() {
        if (!::previewStageContainer.isInitialized || !::previewAspectFrame.isInitialized) return
        val inset = if (isPreviewFullscreen) fullscreenSafeInsets else Insets.NONE
        val safeSides = maxOf(inset.left, inset.right)
        val safeEnds = maxOf(inset.top, inset.bottom)
        val availW = (previewStageContainer.width - dp(12) - 2 * safeSides).coerceAtLeast(1)
        val availH = (previewStageContainer.height - dp(12) - 2 * safeEnds).coerceAtLeast(1)
        val ratioW = currentStageRatioW.toFloat()
        val ratioH = currentStageRatioH.toFloat()
        val scale = min(availW / ratioW, availH / ratioH)
        val targetW = (ratioW * scale).roundToInt().coerceAtLeast(1)
        val targetH = (ratioH * scale).roundToInt().coerceAtLeast(1)

        val lp = (previewAspectFrame.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            previewAspectFrame.layoutParams = lp
        }
    }

    private fun onPreviewStageTapped() {
        if (isPreviewFullscreen) {
            setFullscreenOsdVisible(!isFullscreenOsdVisible)
            if (isFullscreenOsdVisible) {
                scheduleFullscreenOsdAutoHide()
            }
        } else {
            // In normal view, tapping the video toggles Play/Pause just like a media player
            if (isPreviewResultMode) {
                toggleResultVideoPlayPause()
            } else {
                if (!isRenderActive) nativePreviewEngine.togglePlayPause()
            }
        }
    }

    private fun setFullscreenOsdVisible(visible: Boolean) {
        isFullscreenOsdVisible = visible
        mainHandler.removeCallbacks(hideFullscreenOsdRunnable)
        if (!::previewTopBar.isInitialized || !::previewMediaDock.isInitialized) return

        previewTopBar.animate().cancel()
        previewMediaDock.animate().cancel()
        if (visible || !isPreviewFullscreen) {
            previewTopBar.visibility = View.VISIBLE
            previewMediaDock.visibility = View.VISIBLE
            previewTopBar.animate().alpha(1f).setDuration(160L).start()
            previewMediaDock.animate().alpha(1f).setDuration(160L).start()
        } else {
            previewTopBar.animate().alpha(0f).setDuration(200L).withEndAction {
                if (isPreviewFullscreen && !isFullscreenOsdVisible) {
                    previewTopBar.visibility = View.GONE
                }
            }.start()
            previewMediaDock.animate().alpha(0f).setDuration(200L).withEndAction {
                if (isPreviewFullscreen && !isFullscreenOsdVisible) {
                    previewMediaDock.visibility = View.GONE
                }
            }.start()
        }
    }

    private fun scheduleFullscreenOsdAutoHide() {
        mainHandler.removeCallbacks(hideFullscreenOsdRunnable)
        if (isPreviewFullscreen && isFullscreenOsdVisible && isAnyPreviewPlaying() && !isUserDraggingSeekBar) {
            mainHandler.postDelayed(hideFullscreenOsdRunnable, 3_000L)
        }
    }

    private fun isAnyPreviewPlaying(): Boolean {
        return if (isPreviewResultMode) {
            isResultVideoPlaying
        } else {
            nativePreviewEngine.stateFlow.value.isPlaying
        }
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
        monitorBackendBadge = makePill("SIAGA", COLOR_SURFACE_VARIANT, COLOR_PRIMARY)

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
            setTextColor(COLOR_ON_ONLINE)
            backgroundTintList = ColorStateList.valueOf(COLOR_ONLINE)
            cornerRadius = dp(9)
            setOnClickListener {
                if (!hasPlayableResult()) return@setOnClickListener
                switchTab(TAB_PREVIEW, syncNav = true)
                showRenderedVideoInPreview(autoPlay = true)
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

        val logCard = makeCard(bgColor = COLOR_SURFACE)
        monitorLogScroll = ScrollView(this).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isVerticalScrollBarEnabled = true
        }
        monitorLogText = TextView(this).apply {
            text = "Siap menerima perintah dari Termux..."
            setTextColor(COLOR_TEXT_PRIMARY)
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
            text = "Server Bridge"
            setTextColor(COLOR_PRIMARY)
            textSize = 12f
            letterSpacing = 0.14f
            typeface = Typeface.DEFAULT_BOLD
        }
        serverBody.addView(serverHeader)

        bridgeStatusPill = makePill("Menyiapkan · 127.0.0.1:9797", COLOR_SURFACE_VARIANT, COLOR_PRIMARY)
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
            text = "Hentikan server"
            isAllCaps = false
            cornerRadius = dp(10)
            setTextColor(COLOR_ON_PRIMARY)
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
            text = "Izinkan berjalan di latar belakang"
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
            text = "GPU & encoder"
            setTextColor(COLOR_PRIMARY)
            textSize = 12f
            letterSpacing = 0.14f
            typeface = Typeface.DEFAULT_BOLD
        }
        hwBody.addView(hwHeader)

        hardwareSummaryText = TextView(this).apply {
            text = "Membaca informasi GPU…"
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
            text = "Pengembang"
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
            text = "Karisyono"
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
            setTextColor(COLOR_ON_PRIMARY)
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
            strokeColor = ColorStateList.valueOf(COLOR_BORDER)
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
            text = "Lisensi MIT"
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
            nativePreviewEngine.stateFlow.collect { engineState ->
                renderPreviewEngineState(engineState)
            }
        }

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
                if (!url.isNullOrBlank() && url != lastLoadedPreviewUrl) {
                    lastLoadedPreviewUrl = url
                    switchTab(TAB_PREVIEW)
                    switchPreviewMode(resultMode = false)
                    if (!JobManager.isBusy()) nativePreviewEngine.connect(url)
                    setPreviewFullscreen(JobManager.previewFullscreenFlow.value)
                }
            }
        }

        uiScope.launch {
            JobManager.serverRunningFlow.collect { running ->
                val port = JobManager.activePortFlow.value
                if (running) {
                    bridgeStatusPill.text = "Aktif · 127.0.0.1:$port"
                    bridgeStatusPill.setTextColor(COLOR_ONLINE)
                    bridgeStatusPill.background = roundedDrawable(COLOR_ONLINE_BG, dp(20), COLOR_ONLINE, dp(1))
                    bridgeToggleBtn.text = "Hentikan server"
                    bridgeToggleBtn.backgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_VARIANT)
                    bridgeToggleBtn.setTextColor(COLOR_TEXT_PRIMARY)
                } else {
                    bridgeStatusPill.text = "Berhenti · 127.0.0.1:$port"
                    bridgeStatusPill.setTextColor(COLOR_DANGER)
                    bridgeStatusPill.background = roundedDrawable(COLOR_DANGER_BG, dp(20), COLOR_DANGER, dp(1))
                    bridgeToggleBtn.text = "Jalankan server"
                    bridgeToggleBtn.backgroundTintList = ColorStateList.valueOf(COLOR_PRIMARY)
                    bridgeToggleBtn.setTextColor(COLOR_ON_PRIMARY)
                }
            }
        }
    }

    private fun renderPreviewEngineState(st: PreviewEngineState) {
        if (isPreviewResultMode) return

        setStageAspectRatio(st.compWidth, st.compHeight)
        val cachePath = st.cachedVideoPath
        if (st.isCacheSelected && cachePath != null && activeTab == TAB_PREVIEW) {
            if (activeVideoPathInPlayer != cachePath) {
                stopVideoPlayer()
                previewVideoContainer.visibility = View.VISIBLE
                setPlayerSource(cachePath)
                previewVideoView.seekTo(frameToMs(st.currentFrame, st.fps))
            }
            val shouldPlay = shouldPlayVideo()
            if (shouldPlay && resultVideoMediaPlayer != null && !previewVideoView.isPlaying) {
                previewVideoView.start()
                startVideoProgressTicker()
            } else if (!shouldPlay) {
                previewVideoView.pause()
            }
        } else {
            stopVideoPlayer()
        }

        val showOverlay = st.connectionState != "ready"
        previewStatusOverlay.visibility = if (showOverlay) View.VISIBLE else View.GONE
        previewStatusOverlayText.text = st.statusText
        previewStatusReloadBtn.visibility = if (!isRenderActive &&
            (st.connectionState == "error" || st.connectionState == "standby")
        ) View.VISIBLE else View.GONE

        refreshMediaDockControls()
        if (!st.isPlaying) {
            mainHandler.removeCallbacks(hideFullscreenOsdRunnable)
        } else if (!wasLivePlaying) {
            scheduleFullscreenOsdAutoHide()
        }
        wasLivePlaying = st.isPlaying
    }

    private var wasLivePlaying = false

    private fun hasLoadedPreviewCache(): Boolean =
        activeVideoPathInPlayer != null && activeVideoPathInPlayer == nativePreviewEngine.stateFlow.value.cachedVideoPath

    private fun frameToMs(frame: Int, fps: Int): Int =
        ((frame * 1000L + fps - 1) / fps).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private fun seekCachedPreview(frame: Int) {
        val st = nativePreviewEngine.stateFlow.value
        nativePreviewEngine.setCachedPosition(frame)
        val millis = frameToMs(frame, st.fps)
        val player = resultVideoMediaPlayer
        if (player == null) previewVideoView.seekTo(millis)
        else player.seekTo(millis.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    private fun stepPreviewFrame(delta: Int) {
        if (hasLoadedPreviewCache()) {
            pauseAllPreviewPlayback()
            val st = nativePreviewEngine.stateFlow.value
            seekCachedPreview(Math.floorMod(st.currentFrame + delta, st.totalFrames))
        } else {
            nativePreviewEngine.stepFrame(delta)
        }
    }

    private fun shouldPlayVideo(): Boolean {
        if (!isActivityResumed || activeTab != TAB_PREVIEW || isUserDraggingSeekBar) return false
        return if (isPreviewResultMode) isResultVideoPlaying else nativePreviewEngine.stateFlow.value.isPlayingCached60Fps
    }

    private fun setPlayerSource(source: String) {
        activeVideoPathInPlayer = source
        resultVideoMediaPlayer = null
        if (source.startsWith("content://")) {
            previewVideoView.setVideoURI(Uri.parse(source))
        } else {
            previewVideoView.setVideoPath(source)
        }
    }

    private fun stopVideoPlayer() {
        videoTickerJob?.cancel()
        if (activeVideoPathInPlayer != null) {
            activeVideoPathInPlayer = null
            resultVideoMediaPlayer = null
            previewVideoView.stopPlayback()
        }
        previewVideoContainer.visibility = View.GONE
    }

    private fun switchPreviewMode(resultMode: Boolean) {
        if (resultMode == isPreviewResultMode) return
        if (resultMode) {
            showRenderedVideoInPreview(autoPlay = true)
        } else {
            pauseAllPreviewPlayback()
            stopVideoPlayer()
            isPreviewResultMode = false
            liveGpuTextureView.visibility = View.VISIBLE
            renderPreviewEngineState(nativePreviewEngine.stateFlow.value)
        }
    }

    private fun refreshMediaDockControls() {
        if (!::previewTopBar.isInitialized || !::previewMediaDock.isInitialized) return

        val hasResult = hasPlayableResult()
        previewResultModeBtn.visibility = if (hasResult) View.VISIBLE else View.GONE

        // Update Top Mode pills
        val st = nativePreviewEngine.stateFlow.value
        styleModeButton(previewLiveModeBtn, selected = !isPreviewResultMode && !st.isCacheSelected)
        styleModeButton(previewResultModeBtn, selected = isPreviewResultMode)
        styleModeButton(previewCacheOrGalleryBtn, selected = !isPreviewResultMode && st.isCacheSelected)

        val mediaReady = if (isPreviewResultMode) {
            activeVideoPathInPlayer != null
        } else {
            st.connectionState == "ready" && !isRenderActive
        }
        previewStepBackBtn.isEnabled = mediaReady
        previewPlayPauseBtn.isEnabled = mediaReady
        previewStepFwdBtn.isEnabled = mediaReady
        previewAudioBtn.isEnabled = mediaReady
        previewCacheOrGalleryBtn.isEnabled = if (isPreviewResultMode) hasResult else mediaReady
        if (isPreviewResultMode) {
            previewStatusOverlay.visibility = View.GONE
            val title = renderedVideoTitle ?: "Hasil Render.mp4"
            previewCompositionPicker.text = title
            previewCompositionPicker.contentDescription = title
            previewCompositionPicker.isClickable = false
            previewTopSecondaryBtn.visibility = View.GONE
            previewSeekBar.isEnabled = resultVideoMediaPlayer != null

            previewStepBackBtn.text = "-2s"
            previewPlayPauseBtn.text = if (isResultVideoPlaying) "Pause" else "Play"
            previewStepFwdBtn.text = "+2s"
            previewAudioBtn.text = if (isResultVideoMuted) "Mute" else "Audio"
            previewCacheOrGalleryBtn.text = "Galeri"
            previewCacheBar.visibility = View.INVISIBLE
        } else {
            val label = st.compositionId.ifBlank { "Pilih komposisi" }
            previewCompositionPicker.text = "▾  $label"
            previewCompositionPicker.contentDescription = "Pilih komposisi. $label"
            previewCompositionPicker.isClickable = true
            previewTopSecondaryBtn.visibility = View.VISIBLE
            val ready = st.connectionState == "ready" && !isRenderActive
            previewSeekBar.isEnabled = ready
            previewCacheBar.visibility = if (st.cacheProgressPct > 0) View.VISIBLE else View.INVISIBLE

            previewStepBackBtn.text = "-1f"
            previewPlayPauseBtn.text = if (st.isPlaying) "Pause" else "Play"
            previewStepFwdBtn.text = "+1f"
            previewAudioBtn.text = if (st.isMuted) "Mute" else "Audio"
            previewCacheOrGalleryBtn.text = when {
                st.connectionState == "caching" -> "${st.cacheProgressPct}%"
                st.isCacheReady -> "✓ 60fps"
                else -> "⚡ 60fps"
            }

            previewCacheBar.setProgressCompat(st.cacheProgressPct.coerceIn(0, 100), true)
            val maxFrame = (st.totalFrames - 1).coerceAtLeast(1)
            if (previewSeekBar.max != maxFrame) {
                previewSeekBar.max = maxFrame
            }
            if (!isUserDraggingSeekBar) {
                previewSeekBar.progress = st.currentFrame.coerceIn(0, maxFrame)
            }

            val sec = String.format(Locale.US, "%.1fs", st.currentFrame.toDouble() / st.fps.coerceAtLeast(1))
            val fpsTag = when {
                st.isCacheSelected -> "${st.fps}fps CACHE"
                st.liveFps > 0.1 -> String.format(Locale.US, "%.0ffps", st.liveFps)
                else -> "${st.fps}fps"
            }
            previewHudText.text = "${st.currentFrame}/${st.totalFrames} · $sec · $fpsTag"
        }
    }

    private fun styleModeButton(btn: MaterialButton, selected: Boolean) {
        if (selected) {
            btn.setTextColor(COLOR_ON_PRIMARY)
            btn.backgroundTintList = ColorStateList.valueOf(COLOR_PRIMARY)
            btn.strokeWidth = 0
        } else {
            btn.setTextColor(COLOR_TEXT_PRIMARY)
            btn.backgroundTintList = ColorStateList.valueOf(COLOR_SURFACE_VARIANT)
            btn.strokeColor = ColorStateList.valueOf(COLOR_BORDER)
            btn.strokeWidth = dp(1)
        }
    }

    private fun toggleResultVideoPlayPause() {
        if (activeVideoPathInPlayer == null || !isActivityResumed) return
        if (isResultVideoPlaying) {
            pauseAllPreviewPlayback()
        } else {
            isResultVideoPlaying = true
            if (resultVideoMediaPlayer != null) {
                previewVideoView.start()
                startVideoProgressTicker()
            }
            refreshMediaDockControls()
            scheduleFullscreenOsdAutoHide()
        }
    }

    private fun stepResultVideoMs(deltaMs: Int) {
        if (!::previewVideoView.isInitialized) return
        try {
            val dur = previewVideoView.duration.coerceAtLeast(100)
            val next = (previewVideoView.currentPosition + deltaMs).coerceIn(0, dur)
            previewVideoView.seekTo(next)
            previewSeekBar.progress = next
            updateResultVideoHud(next, dur)
        } catch (_: Throwable) {}
    }

    private fun updateResultVideoHud(posMs: Int, durationMs: Int) {
        val curSec = (posMs / 1000).coerceAtLeast(0)
        val totSec = (durationMs / 1000).coerceAtLeast(1)
        val tag = if (renderedVideoHasAudio) "AUDIO" else "VIDEO"
        previewHudText.text = String.format(
            Locale.US,
            "%02d:%02d / %02d:%02d · %s",
            curSec / 60,
            curSec % 60,
            totSec / 60,
            totSec % 60,
            tag
        )
    }

    private fun startVideoProgressTicker() {
        if (videoTickerJob?.isActive == true) return
        videoTickerJob = uiScope.launch {
            while (isActive) {
                val st = nativePreviewEngine.stateFlow.value
                if (isPreviewResultMode) {
                    if (!isResultVideoPlaying) break
                    if (::previewVideoView.isInitialized) {
                        try {
                            val pos = previewVideoView.currentPosition
                            val dur = previewVideoView.duration.coerceAtLeast(100)
                            if (!isUserDraggingSeekBar) {
                                previewSeekBar.max = dur
                                previewSeekBar.progress = pos.coerceIn(0, dur)
                            }
                            updateResultVideoHud(pos, dur)
                        } catch (_: Throwable) {}
                    }
                } else if (st.isPlayingCached60Fps) {
                    if (::previewVideoView.isInitialized) {
                        try {
                            val pos = previewVideoView.currentPosition
                            val playing = previewVideoView.isPlaying
                            nativePreviewEngine.syncAudioWithCachedVideo(pos, playing)
                        } catch (_: Throwable) {}
                    }
                } else {
                    break
                }
                delay(50L)
            }
        }
    }

    private fun showPreviewSettingsDialog() {
        val st = nativePreviewEngine.stateFlow.value
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }

        val urlLabel = TextView(this).apply {
            text = "URL Server Dev Termux"
            setTextColor(COLOR_PRIMARY)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
        }
        val urlInput = EditText(this).apply {
            setText(st.serverOrigin)
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_TEXT_MUTED)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        layout.addView(urlLabel)
        layout.addView(urlInput)

        MaterialAlertDialogBuilder(this)
            .setTitle("Server Preview")
            .setView(layout)
            .setPositiveButton("Hubungkan") { _, _ ->
                val entered = urlInput.text.toString().trim().ifBlank { DEFAULT_PREVIEW_URL }
                if (!isRenderActive) {
                    if (entered == st.serverOrigin) nativePreviewEngine.connect()
                    else {
                        lastLoadedPreviewUrl = entered
                        nativePreviewEngine.connect(entered)
                    }
                }
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun showCompositionPicker() {
        val preview = nativePreviewEngine.stateFlow.value
        if (preview.compositions.isEmpty()) {
            showPreviewSettingsDialog()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Pilih komposisi")
            .setSingleChoiceItems(
                preview.compositions.toTypedArray(),
                preview.compositions.indexOf(preview.compositionId)
            ) { dialog, index ->
                dialog.dismiss()
                if (!isRenderActive) nativePreviewEngine.selectComposition(preview.compositions[index])
            }
            .setNegativeButton("Tutup", null)
            .show()
    }

    private fun renderJobStatus(status: JobStatus) {
        isRenderActive = status.state in setOf("preparing", "rendering", "finalizing")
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
                monitorStateBadge.setTextColor(COLOR_ON_PRIMARY)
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
            "virtual_display_gl", "virtual_display_oes" -> "GPU"
            "pixelcopy_fallback" -> "PIXELCOPY"
            null, "" -> "SIAGA"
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
            status.state == "completed" && (status.finalVideoReady || status.publishedToGallery) && !friendlyFile.isNullOrBlank() -> {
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

        // Automatically suspend live preview engine when a full render begins so GPU/RAM go 100% to rendering
        if ((status.state == "preparing" || status.state == "rendering") &&
            status.jobId != null && status.jobId != lastDisconnectedRenderJobId
        ) {
            lastDisconnectedRenderJobId = status.jobId
            pauseAllPreviewPlayback()
            nativePreviewEngine.suspendForFullRender()
        }

        val localPlayableFile = JobManager.getLatestPlayableFile(this)
        val playableUri = if (status.state == "completed" && (status.finalVideoReady || status.publishedToGallery)) {
            status.contentUri?.takeIf { it.isNotBlank() } ?: localPlayableFile?.absolutePath
        } else {
            null
        }

        if (playableUri != null) {
            renderedVideoUri = status.contentUri?.takeIf { it.isNotBlank() }
            renderedVideoTitle = friendlyFile ?: (status.compositionId ?: "Hasil_Render.mp4")
            renderedVideoHasAudio = status.hasAudio
            refreshMediaDockControls()

            if (status.jobId != null && status.jobId != lastAutoShownJobId) {
                pendingAutoResultJobId = status.jobId
                showPendingResult()
            }
        }

        val canPlay = hasPlayableResult()
        monitorPlayBtn.isEnabled = canPlay
        monitorPlayBtn.alpha = if (canPlay) 1f else 0.4f
        monitorPlayBtn.text = "Lihat Hasil"

        refreshMonitorActionButton(status)
    }

    private fun showPendingResult() {
        val jobId = pendingAutoResultJobId ?: return
        if (!isActivityResumed || isRenderActive || !hasPlayableResult()) return
        pendingAutoResultJobId = null
        lastAutoShownJobId = jobId
        switchTab(TAB_PREVIEW)
        showRenderedVideoInPreview(autoPlay = true)
    }

    private fun hasPlayableResult(): Boolean {
        val localFile = JobManager.getLatestPlayableFile(this)
        return localFile != null || !renderedVideoUri.isNullOrBlank()
    }

    private fun refreshMonitorActionButton(status: JobStatus) {
        if (!::monitorActionBtn.isInitialized) return
        val active = status.state == "preparing" || status.state == "rendering" || status.state == "finalizing"
        isRenderActive = active
        if (active) {
            monitorActionBtn.text = "Batalkan"
            monitorActionBtn.isEnabled = true
            monitorActionBtn.alpha = 1f
            monitorActionBtn.setTextColor(COLOR_ON_DANGER)
            monitorActionBtn.backgroundTintList = ColorStateList.valueOf(COLOR_DANGER)
            monitorActionBtn.strokeWidth = 0
        } else {
            val canClear = status.state != "idle" || hasSessionLogs || hasPlayableResult()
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

    /**
     * Plays the final rendered MP4 inside Tab Preview (`Hasil` mode) using the APK's guaranteed
     * local playable file (`cacheDir/renders/latest_final.mp4`) first so Android 11–16 Scoped Storage
     * never blocks in-app playback, falling back to `renderedVideoUri`.
     */
    private fun showRenderedVideoInPreview(autoPlay: Boolean) {
        val source = JobManager.getLatestPlayableFile(this)?.absolutePath ?: renderedVideoUri ?: return
        pauseAllPreviewPlayback()
        stopVideoPlayer()
        isPreviewResultMode = true
        hasTriedResultFallback = false
        previewStatusOverlay.visibility = View.GONE
        liveGpuTextureView.visibility = View.INVISIBLE
        previewVideoContainer.visibility = View.VISIBLE
        previewSeekBar.progress = 0
        updateResultVideoHud(0, 0)
        isResultVideoPlaying = autoPlay && isActivityResumed
        setPlayerSource(source)
        refreshMediaDockControls()
    }

    private fun openVideoInGallery() {
        pauseAllPreviewPlayback()
        val galleryUri = renderedVideoUri?.let(Uri::parse)?.takeIf {
            it.scheme == "content" && it.authority == "media" &&
                runCatching { contentResolver.openFileDescriptor(it, "r")?.use { true } }.getOrNull() == true
        }
        val localUri = JobManager.getLatestPlayableFile(this)?.let { file ->
            runCatching { FileProvider.getUriForFile(this, "$packageName.fileprovider", file) }.getOrNull()
        }
        for (uri in listOfNotNull(galleryUri, localUri)) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                clipData = ClipData.newRawUri("Hasil render", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (runCatching { startActivity(intent) }.isSuccess) return
        }
        Toast.makeText(this, "Tidak ada pemutar video yang dapat membuka hasil ini.", Toast.LENGTH_LONG).show()
    }

    private fun pauseAllPreviewPlayback() {
        mainHandler.removeCallbacks(hideFullscreenOsdRunnable)
        videoTickerJob?.cancel()
        isResultVideoPlaying = false
        if (::nativePreviewEngine.isInitialized) nativePreviewEngine.pause()
        if (::previewVideoView.isInitialized && activeVideoPathInPlayer != null) previewVideoView.pause()
        if (::previewTopBar.isInitialized) refreshMediaDockControls()
    }

    private fun clearAllSessionState() {
        if (!JobManager.clearSession(this)) {
            return
        }
        pauseAllPreviewPlayback()
        renderedVideoUri = null
        renderedVideoTitle = null
        renderedVideoHasAudio = false
        lastAutoShownJobId = null
        pendingAutoResultJobId = null
        lastDisconnectedRenderJobId = null
        stopVideoPlayer()
        nativePreviewEngine.discardPreviewCache()
        switchPreviewMode(resultMode = false)
        setTerminalExpanded(false)
        renderJobStatus(JobManager.getCurrentStatus())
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
                hardwareSummaryText.text = "Informasi perangkat belum tersedia (${t.message ?: "unavailable"})"
            }
        }
    }

    private fun formatHardwareInfo(info: DeviceInfoResponse, thermal: String): String {
        val hardwareEncoders = info.encoders.filter { it.hardwareAccelerated }
            .distinctBy { it.codec }
        return buildString {
            appendLine(info.gpuRenderer)
            appendLine("${info.manufacturer} ${info.model} · Android API ${info.androidApi}")
            appendLine("Suhu $thermal · WebView ${info.webviewVersion}")
            for (encoder in hardwareEncoders) {
                appendLine("${encoder.codec.uppercase(Locale.US)} · ${encoder.name}")
            }
        }.trimEnd()
    }

    private fun handleIncomingIntent(intent: Intent?, isInitialCreate: Boolean) {
        if (intent == null) {
            if (isInitialCreate) {
                nativePreviewEngine.connect(DEFAULT_PREVIEW_URL)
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
                    if (JobManager.isBusy()) return
                    RenderBridgeService.start(this)
                    val targetUrl = data.getQueryParameter("url")?.trim()
                    val full = data.getQueryParameter("fullscreen") == "1"
                    switchTab(TAB_PREVIEW)
                    switchPreviewMode(resultMode = false)
                    val urlToLoad = targetUrl?.takeIf { it.isNotBlank() } ?: DEFAULT_PREVIEW_URL
                    lastLoadedPreviewUrl = urlToLoad
                    nativePreviewEngine.connect(urlToLoad)
                    setPreviewFullscreen(full)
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
            lastLoadedPreviewUrl = extraPreviewUrl
            switchTab(TAB_PREVIEW)
            switchPreviewMode(resultMode = false)
            if (!JobManager.isBusy()) nativePreviewEngine.connect(extraPreviewUrl)
            setPreviewFullscreen(extraFullscreen)
        } else if (isInitialCreate && lastLoadedPreviewUrl == null) {
            lastLoadedPreviewUrl = DEFAULT_PREVIEW_URL
            if (!JobManager.isBusy()) nativePreviewEngine.connect(DEFAULT_PREVIEW_URL)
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
                pauseAllPreviewPlayback()
            }
            if (tabIndex == TAB_PREVIEW && previousTab != TAB_PREVIEW && !isPreviewResultMode) {
                renderPreviewEngineState(nativePreviewEngine.stateFlow.value)
            }
            if (tabIndex != TAB_PREVIEW && isPreviewFullscreen) {
                setPreviewFullscreen(false)
            }
        } finally {
            isSwitchingTab = false
        }
    }

    private fun setPreviewFullscreen(fullscreen: Boolean) {
        isPreviewFullscreen = fullscreen
        bottomNav.visibility = if (fullscreen) View.GONE else View.VISIBLE
        applyRootInsets()
        applyPreviewLayoutMode()
        setFullscreenOsdVisible(true)
        if (fullscreen) {
            scheduleFullscreenOsdAutoHide()
        }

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
            applyPreviewLayoutMode()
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
            "Akses latar belakang aktif"
        } else {
            "Izinkan berjalan di latar belakang"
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
            textSize = 11.5f
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(40)
            minimumHeight = dp(40)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(8)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            if (primary) {
                setTextColor(COLOR_ON_PRIMARY)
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

    }
}
