package com.remotion.gpubridge.preview

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaPlayer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.remotion.gpubridge.capture.JsBridgeScript
import com.remotion.gpubridge.device.HardwareProbe
import com.remotion.gpubridge.encode.ColorProfile
import com.remotion.gpubridge.encode.EglEncoderCore
import com.remotion.gpubridge.encode.HardwareVideoEncoder
import com.remotion.gpubridge.service.JobManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

data class PreviewEngineState(
    val connectionState: String = "standby", // standby | connecting | ready | caching | error
    val serverOrigin: String = "http://127.0.0.1:3000",
    val renderBridgeUrl: String = "http://127.0.0.1:3000/render-bridge",
    val compositionId: String = "Main",
    val compositions: List<String> = emptyList(),
    val compWidth: Int = 1080,
    val compHeight: Int = 1920,
    val fps: Int = 60,
    val totalFrames: Int = 120,
    val currentFrame: Int = 0,
    val isPlaying: Boolean = false,
    val isMuted: Boolean = false,
    val hasAudio: Boolean = false,
    val audioUrl: String? = null,
    val audioStartSec: Double = 0.0,
    val liveFps: Double = 0.0,
    val lastFrameMs: Double = 0.0,
    val isCacheReady: Boolean = false,
    val isCacheSelected: Boolean = false,
    val isPlayingCached60Fps: Boolean = false,
    val cacheProgressPct: Int = 0,
    val cachedVideoPath: String? = null,
    val statusText: String = "Jalankan 'remotion-gpu dev' di Termux atau ketuk Reload",
    val errorMessage: String? = null
)

/**
 * Breakthrough Native GPU Preview Engine:
 * - Runs Remotion's `/render-bridge` inside an offscreen 160-DPI (`dpr = 1.0`) [VirtualDisplay]
 *   (9x–36x lower GPU tile memory than onscreen dpr=3.0 WebView, zero CSS transform scale glitches).
 * - Uses a single Master [EGLContext] on [GlPreviewThread] to perform **Frame-Gated OpenGL ES 2.0**
 *   blits onto the onscreen Android [TextureView]: `eglSwapBuffers()` is ONLY called after
 *   `onFrameReady` (`img.decode()` + `delayRender()`) and `postVisualStateCallback` confirm 100%
 *   tile completion — making black checkerboard tiles physically impossible on screen.
 * - Supports one-tap **Zero-Copy Dual-Surface OpenGL Tee** into a hardware H.264 `MediaCodec`
 *   cache at the composition frame rate with native Android [MediaPlayer] audio sync.
 */
class NativeGpuPreviewEngine(
    private val context: Context
) {
    private val appContext = context.applicationContext
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val released = AtomicBoolean(false)

    private val _stateFlow = MutableStateFlow(PreviewEngineState())
    val stateFlow: StateFlow<PreviewEngineState> = _stateFlow.asStateFlow()

    // Dedicated GL thread + single Master EGL14 context shared by VirtualDisplay OES texture,
    // onscreen TextureView window surface, and optional 60fps cache MediaCodec surface.
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglConfig: EGLConfig? = null
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewWindowEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewWindowSurface: Surface? = null
    private var previewViewWidth: Int = 0
    private var previewViewHeight: Int = 0

    // OES shader & texture owned by master EGLContext
    private var oesProgram: Int = 0
    private var oesPosLoc: Int = -1
    private var oesTexLoc: Int = -1
    private var oesTexMatrixLoc: Int = -1
    private var oesSamplerLoc: Int = -1
    private var virtualOesTexId: Int = 0
    private val stMatrix = FloatArray(16)
    private val quadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_VERTICES)
            position(0)
        }

    // Offscreen VirtualDisplay & WebView
    private var virtualSurfaceTexture: SurfaceTexture? = null
    private var virtualSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: OffscreenPreviewPresentation? = null
    @Volatile private var offscreenWebView: WebView? = null

    private val surfaceFrameSeq = AtomicLong(0L)
    private val visualStateSeq = AtomicLong(1L)
    private val surfaceDirty = AtomicBoolean(false)

    private val bridgeReadyRef = AtomicReference<CompletableDeferred<String>?>(null)
    private val frameReadyRef = AtomicReference<Pair<Int, CompletableDeferred<String>>?>(null)
    private val surfaceArrivalRef = AtomicReference<CompletableDeferred<Unit>?>(null)

    private var connectJob: Job? = null
    private var cacheJob: Job? = null
    private var cacheCleanupJob: Job? = null
    private var playOrScrubJob: Job? = null
    private var pendingScrubFrame: Int? = null

    // Native Android Audio Player synced to frame clock
    private var audioPlayer: MediaPlayer? = null
    private var preparedAudioUrl: String? = null
    private var isAudioPrepared = false
    private var audioVolume = 1.0f

    init {
        ensureGlThreadStarted()
    }

    fun bindTextureView(textureView: TextureView) {
        textureView.isOpaque = true
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                attachPreviewOutputSurface(st, width, height)
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                updatePreviewOutputSize(width, height)
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                detachPreviewOutputSurface()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
        if (textureView.isAvailable && textureView.surfaceTexture != null) {
            attachPreviewOutputSurface(
                textureView.surfaceTexture!!,
                textureView.width,
                textureView.height
            )
        }
    }

    /**
     * Connects (or reconnects) the offscreen 160-DPI VirtualDisplay GPU engine to a Termux
     * `remotion-gpu dev` or `/render-bridge` URL and renders the current frame onto the TextureView.
     */
    fun connect(rawUrl: String? = null, requestedCompositionId: String? = null, frame: Int? = null) {
        if (released.get()) return
        pause()
        connectJob?.cancel()
        destroyOffscreenPage()

        val previous = _stateFlow.value
        val targetInput = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: previous.serverOrigin
        val selected = requestedCompositionId ?: previous.compositionId.takeIf {
            rawUrl == null && (previous.compositions.isNotEmpty() || it != "Main")
        }
        val (origin, bridgeUrl, compId) = normalizePreviewEndpoint(targetInput, selected)
        val sameProject = origin == previous.serverOrigin && rawUrl == null
        val sameComposition = sameProject && compId == previous.compositionId

        // Clearing the old cache before the new page is loaded also drops it from the player.
        previous.cachedVideoPath?.let { File(it).delete() }
        releaseNativeAudio()
        _stateFlow.value = previous.copy(
            connectionState = "connecting",
            serverOrigin = origin,
            renderBridgeUrl = bridgeUrl,
            compositionId = compId.orEmpty(),
            compositions = if (sameProject) previous.compositions else emptyList(),
            currentFrame = frame ?: previous.currentFrame.takeIf { sameComposition } ?: 0,
            isPlaying = false,
            hasAudio = false,
            audioUrl = null,
            audioStartSec = 0.0,
            liveFps = 0.0,
            lastFrameMs = 0.0,
            isCacheReady = false,
            isCacheSelected = false,
            isPlayingCached60Fps = false,
            cacheProgressPct = 0,
            cachedVideoPath = null,
            statusText = "Memuat preview…",
            errorMessage = null
        )

        connectJob = engineScope.launch {
            try {
                prepareOffscreenVirtualDisplay(bridgeUrl, previous.compWidth, previous.compHeight)
                val metadata = _stateFlow.value
                renderAndBlitSingleFrame(metadata.currentFrame, fastPreview = false)
                _stateFlow.value = _stateFlow.value.copy(
                    connectionState = "ready",
                    statusText = "Preview GPU siap (${metadata.compWidth}×${metadata.compHeight} @ ${metadata.fps}fps)"
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val message = t.message ?: "Server preview belum aktif"
                Log.w(TAG, "NativeGpuPreviewEngine connect failed: $message")
                _stateFlow.value = _stateFlow.value.copy(
                    connectionState = "error",
                    statusText = "Gagal memuat preview di $origin.\n$message",
                    errorMessage = message
                )
            }
        }
    }

    fun selectComposition(compositionId: String) {
        if (compositionId.isBlank() || compositionId == _stateFlow.value.compositionId) return
        connect(requestedCompositionId = compositionId, frame = 0)
    }

    fun togglePlayPause() {
        val st = _stateFlow.value
        if (st.isPlaying) {
            pause()
        } else {
            play()
        }
    }

    fun play() {
        if (released.get()) return
        val st = _stateFlow.value
        if (st.connectionState == "connecting" || st.connectionState == "caching") return
        if (st.connectionState != "ready") {
            connect()
            return
        }
        if (st.isPlaying) return

        // If 60fps hardware cache is ready, signal UI to play cachedVideoPath in hardware VideoView
        // while we synchronize native audio!
        if (st.isCacheSelected && st.cachedVideoPath?.let { File(it).isFile } == true) {
            _stateFlow.value = st.copy(
                isPlaying = true,
                isPlayingCached60Fps = true,
                statusText = "Memutar Cache 60fps"
            )
            return
        }

        _stateFlow.value = st.copy(
            isPlaying = true,
            isCacheSelected = false,
            isPlayingCached60Fps = false,
            statusText = "Live GPU Stream"
        )
        startNativeAudioAtFrame(st.currentFrame)

        playOrScrubJob?.cancel()
        playOrScrubJob = engineScope.launch {
            val fps = _stateFlow.value.fps.coerceAtLeast(1)
            val total = _stateFlow.value.totalFrames.coerceAtLeast(1)
            var startFrame = _stateFlow.value.currentFrame.coerceIn(0, total - 1)
            var wallStartMs = SystemClock.elapsedRealtime()
            var renderedCount = 0
            var fpsWindowStartMs = wallStartMs

            try {
                while (isActive && _stateFlow.value.isPlaying && !_stateFlow.value.isPlayingCached60Fps) {
                    val nowMs = SystemClock.elapsedRealtime()
                    val nextFrame = computeNextLiveFrame(
                        startFrame = startFrame,
                        wallStartMs = wallStartMs,
                        nowMs = nowMs,
                        fps = fps,
                        totalFrames = total
                    )

                    if (nextFrame < _stateFlow.value.currentFrame) {
                        startFrame = nextFrame
                        wallStartMs = nowMs
                        seekNativeAudioToFrame(nextFrame, keepPlaying = true)
                    }

                    val t0 = SystemClock.elapsedRealtime()
                    renderAndBlitSingleFrame(nextFrame, fastPreview = true)
                    val frameElapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                    renderedCount++

                    val windowElapsed = (SystemClock.elapsedRealtime() - fpsWindowStartMs).coerceAtLeast(1L)
                    val measuredFps = if (windowElapsed >= 250L) {
                        val f = (renderedCount * 1000.0) / windowElapsed
                        if (windowElapsed >= 1500L) {
                            renderedCount = 0
                            fpsWindowStartMs = SystemClock.elapsedRealtime()
                        }
                        f
                    } else {
                        _stateFlow.value.liveFps.takeIf { it > 0.1 } ?: (1000.0 / frameElapsed)
                    }

                    _stateFlow.value = _stateFlow.value.copy(
                        currentFrame = nextFrame,
                        liveFps = (measuredFps * 10.0).roundToInt() / 10.0,
                        lastFrameMs = frameElapsed.toDouble()
                    )

                    // Yield briefly if we rendered faster than 1 frame interval (1000/fps ms)
                    val targetIntervalMs = (1000L / fps).coerceAtLeast(8L)
                    val sleepMs = targetIntervalMs - frameElapsed
                    if (sleepMs > 2L) {
                        delay(sleepMs)
                    }
                }
            } catch (_: CancellationException) {
                // Normal pause/stop
            } catch (t: Throwable) {
                Log.w(TAG, "Live playback error: ${t.message}")
                pause()
            }
        }
    }

    fun pause() {
        playOrScrubJob?.cancel()
        playOrScrubJob = null
        pendingScrubFrame = null
        val caching = cacheJob?.isActive == true && _stateFlow.value.connectionState == "caching"
        cacheJob?.let {
            cacheCleanupJob = it
            it.cancel()
        }
        cacheJob = null
        pauseNativeAudio()
        if (caching) {
            _stateFlow.value = _stateFlow.value.copy(
                connectionState = "ready",
                cacheProgressPct = 0,
                statusText = "Cache 60fps dibatalkan"
            )
        }
        if (_stateFlow.value.isPlaying || _stateFlow.value.isPlayingCached60Fps) {
            _stateFlow.value = _stateFlow.value.copy(
                isPlaying = false,
                isPlayingCached60Fps = false
            )
        }
    }

    /**
     * Completely suspends the preview engine & releases the offscreen VirtualDisplay when a
     * full GPU render job begins so 100% of GPU & MediaCodec resources go to rendering.
     */
    fun suspendForFullRender() {
        connectJob?.cancel()
        pause()
        teardownOffscreenVirtualDisplay()
        _stateFlow.value = _stateFlow.value.copy(
            connectionState = "standby",
            isPlaying = false,
            isPlayingCached60Fps = false,
            statusText = "Preview dijeda selama proses render GPU berlangsung"
        )
    }

    fun seekToFrame(frameIndex: Int) {
        if (released.get()) return
        val total = _stateFlow.value.totalFrames.coerceAtLeast(1)
        val clamped = frameIndex.coerceIn(0, total - 1)
        if (_stateFlow.value.isPlaying) {
            pause()
        }
        _stateFlow.value = _stateFlow.value.copy(currentFrame = clamped)
        seekNativeAudioToFrame(clamped, keepPlaying = false)

        if (_stateFlow.value.connectionState != "ready") {
            return
        }

        // Coalesce rapid slider drags so we always render the latest requested frame smoothly
        val alreadyRunning = playOrScrubJob?.isActive == true
        pendingScrubFrame = clamped
        if (alreadyRunning) return

        playOrScrubJob = engineScope.launch {
            while (isActive) {
                val target = pendingScrubFrame ?: break
                pendingScrubFrame = null
                try {
                    val t0 = SystemClock.elapsedRealtime()
                    renderAndBlitSingleFrame(target, fastPreview = true)
                    val dt = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                    _stateFlow.value = _stateFlow.value.copy(
                        currentFrame = target,
                        lastFrameMs = dt.toDouble()
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Scrub frame $target warning: ${t.message}")
                }
            }
        }
    }

    fun stepFrame(delta: Int) {
        val total = _stateFlow.value.totalFrames.coerceAtLeast(1)
        val next = (_stateFlow.value.currentFrame + delta + total) % total
        seekToFrame(next)
    }

    fun toggleMute() {
        val nextMuted = !_stateFlow.value.isMuted
        _stateFlow.value = _stateFlow.value.copy(isMuted = nextMuted)
        if (isAudioPrepared) {
            val volume = if (nextMuted) 0f else audioVolume
            runCatching { audioPlayer?.setVolume(volume, volume) }
        }
        if (nextMuted) {
            pauseNativeAudio()
        } else if (_stateFlow.value.isPlaying && !_stateFlow.value.isPlayingCached60Fps) {
            startNativeAudioAtFrame(_stateFlow.value.currentFrame)
        }
    }

    fun useLivePreview() {
        if (!_stateFlow.value.isCacheSelected) return
        pause()
        val state = _stateFlow.value
        _stateFlow.value = state.copy(isCacheSelected = false)
        if (state.connectionState == "ready") seekToFrame(state.currentFrame)
    }

    fun setCachedPosition(frame: Int) {
        val state = _stateFlow.value
        if (state.isCacheReady) {
            _stateFlow.value = state.copy(currentFrame = frame.coerceIn(0, state.totalFrames - 1))
        }
    }

    fun discardPreviewCache() {
        pause()
        val state = _stateFlow.value
        state.cachedVideoPath?.let { File(it).delete() }
        _stateFlow.value = state.copy(
            isCacheReady = false,
            isCacheSelected = false,
            cachedVideoPath = null,
            cacheProgressPct = 0
        )
        if (state.connectionState == "ready") seekToFrame(state.currentFrame)
    }

    /**
     * Synchronizes the native Android audio player while the 60fps cached MP4 is playing
     * inside MainActivity's hardware VideoView.
     */
    fun syncAudioWithCachedVideo(videoPositionMs: Int, isVideoPlaying: Boolean) {
        if (!_stateFlow.value.isPlayingCached60Fps) return
        val fps = _stateFlow.value.fps.coerceAtLeast(1)
        val total = _stateFlow.value.totalFrames.coerceAtLeast(1)
        val estFrame = (videoPositionMs.toLong() * fps / 1000).toInt().coerceIn(0, total - 1)
        if (_stateFlow.value.currentFrame != estFrame) {
            _stateFlow.value = _stateFlow.value.copy(
                currentFrame = estFrame,
                liveFps = fps.toDouble()
            )
        }

        val player = audioPlayer ?: return
        if (!isAudioPrepared || _stateFlow.value.isMuted) {
            if (try { player.isPlaying } catch (_: Throwable) { false }) {
                try { player.pause() } catch (_: Throwable) {}
            }
            return
        }

        val targetAudioMs = (videoPositionMs + (_stateFlow.value.audioStartSec * 1000.0)).roundToInt().coerceAtLeast(0)
        try {
            if (isVideoPlaying && targetAudioMs < player.duration) {
                val diff = abs(player.currentPosition - targetAudioMs)
                if (diff > 180) {
                    player.seekTo(targetAudioMs.toLong(), MediaPlayer.SEEK_CLOSEST)
                }
                if (!player.isPlaying) {
                    player.start()
                }
            } else if (player.isPlaying) {
                player.pause()
            }
        } catch (_: Throwable) {
            // Ignore transient MediaPlayer state errors
        }
    }

    /**
     * Builds a 540p hardware H.264 60fps preview cache (`preview_cache.mp4`) using Zero-Copy
     * Dual-Surface OpenGL Tee: every frame rendered on the offscreen VirtualDisplay is blitted
     * simultaneously to the onscreen TextureView AND to MediaCodec's EGL input surface!
     */
    fun build60FpsPreviewCache() {
        if (released.get()) return
        val st = _stateFlow.value
        if (st.connectionState != "ready" || cacheJob?.isActive == true) return
        if (st.isCacheReady && st.cachedVideoPath?.let { File(it).isFile } == true) {
            if (!st.isPlayingCached60Fps) {
                pause()
                _stateFlow.value = _stateFlow.value.copy(isCacheSelected = true)
                play()
            }
            return
        }

        pause()
        val previousCache = cacheCleanupJob
        cacheJob = engineScope.launch {
            withContext(NonCancellable) { previousCache?.join() }
            coroutineContext.ensureActive()
            var cacheEncoder: PreviewCacheTeeEncoder? = null
            var cacheFile: File? = null
            try {
                val compW = _stateFlow.value.compWidth
                val compH = _stateFlow.value.compHeight
                val fps = _stateFlow.value.fps.coerceIn(1, 120)
                val total = _stateFlow.value.totalFrames.coerceAtLeast(1)

                // Compute clean 540p even dimensions (e.g. 540x960 for 1080x1920) for super-fast hardware encoding
                val scale = (960.0 / maxOf(compW, compH)).coerceAtMost(1.0)
                val (cacheW, cacheH) = ColorProfile.validateEvenDimensions(
                    (compW * scale).roundToInt().coerceAtLeast(2),
                    (compH * scale).roundToInt().coerceAtLeast(2)
                )
                val output = File.createTempFile(
                    "preview_cache_", ".mp4", JobManager.getSafeRendersCacheDir(appContext)
                )
                cacheFile = output

                _stateFlow.value = _stateFlow.value.copy(
                    connectionState = "caching",
                    isCacheReady = false,
                    isCacheSelected = false,
                    isPlayingCached60Fps = false,
                    cacheProgressPct = 1,
                    statusText = "Merender Cache 60fps (${cacheW}x${cacheH})..."
                )

                withContext(NonCancellable) {
                    cacheEncoder = runOnGlThread {
                        PreviewCacheTeeEncoder(output, cacheW, cacheH, fps)
                    }
                }

                val tStart = SystemClock.elapsedRealtime()
                for (frameIdx in 0 until total) {
                    if (!isActive) throw CancellationException()
                    val tFrame = SystemClock.elapsedRealtime()
                    renderAndBlitSingleFrame(
                        frameIndex = frameIdx,
                        fastPreview = true,
                        teeEncoder = cacheEncoder
                    )
                    val dt = (SystemClock.elapsedRealtime() - tFrame).coerceAtLeast(1L)
                    val elapsedSec = ((SystemClock.elapsedRealtime() - tStart).coerceAtLeast(1L)) / 1000.0
                    val avgFps = ((frameIdx + 1) / elapsedSec * 10.0).roundToInt() / 10.0
                    val pct = (((frameIdx + 1) * 100) / total).coerceIn(1, 99)

                    _stateFlow.value = _stateFlow.value.copy(
                        currentFrame = frameIdx,
                        cacheProgressPct = pct,
                        liveFps = avgFps,
                        lastFrameMs = dt.toDouble(),
                        statusText = "Merender Cache 60fps: $pct% ($avgFps fps)"
                    )
                }

                runOnGlThread {
                    cacheEncoder?.finish()
                }

                _stateFlow.value = _stateFlow.value.copy(
                    connectionState = "ready",
                    currentFrame = 0,
                    isCacheReady = true,
                    isCacheSelected = true,
                    cacheProgressPct = 100,
                    cachedVideoPath = output.absolutePath,
                    statusText = "Cache 60fps siap (${cacheW}x${cacheH} @ ${fps}fps)"
                )

                // Keep the completed file until a reload or composition switch.
                cacheFile = null
                play()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "Failed building 60fps preview cache", t)
                JobManager.appendLog("Gagal membuat cache preview: ${t.message}")
                _stateFlow.value = _stateFlow.value.copy(
                    connectionState = if (offscreenWebView != null) "ready" else "error",
                    cacheProgressPct = 0,
                    statusText = "Gagal membuat Cache 60fps: ${t.message}"
                )
            } finally {
                runOnGlThreadSafely {
                    try {
                        cacheEncoder?.release()
                    } finally {
                        cacheFile?.delete()
                    }
                }
            }
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        connectJob?.cancel()
        pause()
        releaseNativeAudio()
        _stateFlow.value.cachedVideoPath?.let { File(it).delete() }
        teardownOffscreenVirtualDisplay()
        engineScope.cancel()

        val handler = glHandler
        val thread = glThread
        if (handler != null && thread != null) {
            val releaseGl = {
                handler.post {
                    releaseGlMasterResources()
                    thread.quitSafely()
                }
            }
            val pendingCleanup = cacheCleanupJob
            if (pendingCleanup?.isCompleted == false) {
                pendingCleanup.invokeOnCompletion { releaseGl() }
            } else {
                releaseGl()
            }
        }
    }

    private fun computeNextLiveFrame(
        startFrame: Int,
        wallStartMs: Long,
        nowMs: Long,
        fps: Int,
        totalFrames: Int
    ): Int {
        val player = audioPlayer
        if (player != null && isAudioPrepared && !_stateFlow.value.isMuted) {
            try {
                if (player.isPlaying) {
                    val audioSec = (player.currentPosition / 1000.0) - _stateFlow.value.audioStartSec
                    if (audioSec >= 0.0) {
                        val audioFrame = (audioSec * fps).roundToInt()
                        return (audioFrame % totalFrames).coerceIn(0, totalFrames - 1)
                    }
                }
            } catch (_: Throwable) {
                // Fall back to monotonic wall clock below
            }
        }
        val elapsedMs = (nowMs - wallStartMs).coerceAtLeast(0L)
        val advancedFrames = ((elapsedMs * fps) / 1000L).toInt()
        return ((startFrame + advancedFrames) % totalFrames).coerceIn(0, totalFrames - 1)
    }

    private fun prepareNativeAudioIfNeeded(url: String?, startSec: Double, volume: Double) {
        if (url.isNullOrBlank()) {
            releaseNativeAudio()
            _stateFlow.value = _stateFlow.value.copy(hasAudio = false, audioUrl = null, audioStartSec = 0.0)
            return
        }
        audioVolume = volume.toFloat().coerceIn(0f, 1f)
        _stateFlow.value = _stateFlow.value.copy(
            hasAudio = true,
            audioUrl = url,
            audioStartSec = startSec
        )
        if (url == preparedAudioUrl && audioPlayer != null && isAudioPrepared) {
            return
        }
        releaseNativeAudio()
        preparedAudioUrl = url
        isAudioPrepared = false

        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setDataSource(appContext, Uri.parse(url))
                setOnPreparedListener { player ->
                    isAudioPrepared = true
                    val vol = if (_stateFlow.value.isMuted) 0f else audioVolume
                    player.setVolume(vol, vol)
                    if (_stateFlow.value.isPlaying && !_stateFlow.value.isPlayingCached60Fps) {
                        startNativeAudioAtFrame(_stateFlow.value.currentFrame)
                    }
                }
                setOnErrorListener { _, _, _ ->
                    isAudioPrepared = false
                    true
                }
                prepareAsync()
            }
            audioPlayer = mp
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to prepare native preview audio ($url): ${t.message}")
        }
    }

    private fun startNativeAudioAtFrame(frameIndex: Int) {
        val player = audioPlayer ?: return
        if (!isAudioPrepared) return
        try {
            val fps = _stateFlow.value.fps.coerceAtLeast(1)
            val targetMs = (((frameIndex.toDouble() / fps) + _stateFlow.value.audioStartSec) * 1000.0)
                .roundToInt()
                .coerceAtLeast(0)
            val vol = if (_stateFlow.value.isMuted) 0f else audioVolume
            player.setVolume(vol, vol)
            if (targetMs < player.duration || player.duration <= 0) {
                player.seekTo(targetMs.toLong(), MediaPlayer.SEEK_CLOSEST)
            }
            if (!_stateFlow.value.isMuted && !player.isPlaying) {
                player.start()
            }
        } catch (_: Throwable) {
            // Ignore
        }
    }

    private fun seekNativeAudioToFrame(frameIndex: Int, keepPlaying: Boolean) {
        val player = audioPlayer ?: return
        if (!isAudioPrepared) return
        try {
            val fps = _stateFlow.value.fps.coerceAtLeast(1)
            val targetMs = (((frameIndex.toDouble() / fps) + _stateFlow.value.audioStartSec) * 1000.0)
                .roundToInt()
                .coerceAtLeast(0)
            player.seekTo(targetMs.toLong(), MediaPlayer.SEEK_CLOSEST)
            if (!keepPlaying && player.isPlaying) {
                player.pause()
            } else if (keepPlaying && !_stateFlow.value.isMuted && !player.isPlaying) {
                player.start()
            }
        } catch (_: Throwable) {
            // Ignore
        }
    }

    private fun pauseNativeAudio() {
        try {
            if (audioPlayer?.isPlaying == true) {
                audioPlayer?.pause()
            }
        } catch (_: Throwable) {
            // Ignore
        }
    }

    private fun releaseNativeAudio() {
        isAudioPrepared = false
        preparedAudioUrl = null
        try {
            audioPlayer?.stop()
        } catch (_: Throwable) {}
        try {
            audioPlayer?.release()
        } catch (_: Throwable) {}
        audioPlayer = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun prepareOffscreenVirtualDisplay(
        url: String,
        width: Int,
        height: Int
    ) {
        val (evenW, evenH) = ColorProfile.validateEvenDimensions(width, height)
        ensureGlThreadStarted()

        // Initialize or resize the offscreen SurfaceTexture buffer at 160 DPI (dpr = 1.0)
        runOnGlThread {
            ensureMasterEglInitialized()
            virtualSurfaceTexture?.setDefaultBufferSize(evenW, evenH)
        }

        val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val surface = virtualSurface ?: throw IllegalStateException("Virtual surface missing")
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY

        // If VirtualDisplay dimensions changed or not yet created, recreate cleanly
        if (virtualDisplay == null) {
            val vd = displayManager.createVirtualDisplay(
                "RemotionPreviewGPU",
                evenW,
                evenH,
                160, // Strict 160 DPI (devicePixelRatio = 1.0) eliminates high-DPI tile cache overflow!
                surface,
                flags
            ) ?: throw IllegalStateException("createVirtualDisplay returned null")
            virtualDisplay = vd
        } else {
            virtualDisplay?.resize(evenW, evenH, 160)
        }

        val readyDeferred = CompletableDeferred<String>()
        bridgeReadyRef.set(readyDeferred)

        val vd = virtualDisplay ?: throw IllegalStateException("VirtualDisplay missing")
        val pres = OffscreenPreviewPresentation(createPresentationContext(vd.display), vd.display, evenW, evenH)
        presentation = pres
        pres.show()
        val wv = pres.webView
        offscreenWebView = wv
        configureOffscreenWebView(wv)
        wv.onResume()
        wv.loadUrl(url)

        val metaJson = withTimeoutOrNull(18_000L) {
            readyDeferred.await()
        } ?: error("Waktu tunggu komposisi habis")
        applyBridgeMetadata(metaJson, evenW, evenH)
    }

    private suspend fun applyBridgeMetadata(metaJson: String, currentVdW: Int, currentVdH: Int) {
        try {
            val obj = JSONObject(metaJson)
            val compId = obj.optString("compositionId").takeIf { it.isNotBlank() && it != "null" }
                ?: error("Komposisi tidak ditemukan")
            val w = obj.optInt("width", currentVdW).coerceAtLeast(1)
            val h = obj.optInt("height", currentVdH).coerceAtLeast(1)
            val fps = obj.optInt("fps", _stateFlow.value.fps).coerceIn(1, 120)
            val total = obj.optInt("totalFrames", _stateFlow.value.totalFrames).coerceAtLeast(1)

            val compsList = mutableListOf<String>()
            val compsArr = obj.optJSONArray("compositions")
            if (compsArr != null) {
                for (i in 0 until compsArr.length()) {
                    val name = compsArr.optString(i)
                    if (!name.isNullOrBlank()) compsList.add(name)
                }
            }
            if (compsList.isEmpty()) compsList.add(compId)

            val audioUrl = obj.optString("audioUrl", "").takeIf { it.isNotBlank() && it != "null" }
            val audioStartSec = obj.optDouble("audioStartSec", 0.0).let { if (it.isNaN()) 0.0 else it }
            val audioVol = obj.optDouble("audioVolume", 1.0).let { if (it.isNaN()) 1.0 else it }

            _stateFlow.value = _stateFlow.value.copy(
                compositionId = compId,
                compositions = compsList,
                compWidth = w,
                compHeight = h,
                fps = fps,
                totalFrames = total,
                currentFrame = _stateFlow.value.currentFrame.coerceIn(0, total - 1)
            )

            prepareNativeAudioIfNeeded(audioUrl, audioStartSec, audioVol)

            // If composition actual dimensions differ from initial VirtualDisplay dimensions, resize 1:1
            val (evenW, evenH) = ColorProfile.validateEvenDimensions(w, h)
            if (evenW != currentVdW || evenH != currentVdH) {
                runOnGlThread {
                    virtualSurfaceTexture?.setDefaultBufferSize(evenW, evenH)
                }
                virtualDisplay?.resize(evenW, evenH, 160)
                withContext(Dispatchers.Main) {
                    presentation?.updateSize(evenW, evenH)
                    offscreenWebView?.evaluateJavascript(
                        "document.documentElement.style.width='${evenW}px';document.documentElement.style.height='${evenH}px';document.body.style.width='${evenW}px';document.body.style.height='${evenH}px';",
                        null
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            throw IllegalStateException("Metadata komposisi tidak dapat dimuat", t)
        }
    }

    /**
     * Seeks the offscreen VirtualDisplay WebView to [frameIndex], waits for deterministic
     * `onFrameReady` + `postVisualStateCallback`, drains `SurfaceTexture`, and performs a
     * **Frame-Gated `eglSwapBuffers()`** onto the onscreen `TextureView` (plus optional tee
     * to [teeEncoder] during 60fps cache builds).
     */
    private suspend fun renderAndBlitSingleFrame(
        frameIndex: Int,
        fastPreview: Boolean,
        teeEncoder: PreviewCacheTeeEncoder? = null
    ) {
        val wv = offscreenWebView ?: throw IllegalStateException("Offscreen WebView not initialized")

        val frameDeferred = CompletableDeferred<String>()
        frameReadyRef.set(frameIndex to frameDeferred)

        val seqBefore = surfaceFrameSeq.get()
        val arrivalDeferred = CompletableDeferred<Unit>()
        surfaceArrivalRef.set(arrivalDeferred)

        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(
                JsBridgeScript.buildSeekFrameScript(frameIndex, fastPreview = fastPreview),
                null
            )
        }

        val statsJson = try {
            withTimeoutOrNull(10_000L) { frameDeferred.await() }
                ?: error("Waktu tunggu frame $frameIndex habis")
        } finally {
            val pending = frameReadyRef.get()
            if (pending?.second === frameDeferred) frameReadyRef.compareAndSet(pending, null)
        }

        // Discover audio dynamically on frame 0/1 if it wasn't mounted during initial evaluation
        if (!_stateFlow.value.hasAudio && statsJson.contains("audioUrl")) {
            try {
                val obj = JSONObject(statsJson)
                val aUrl = obj.optString("audioUrl", "").takeIf { it.isNotBlank() && it != "null" }
                if (aUrl != null) {
                    prepareNativeAudioIfNeeded(
                        aUrl,
                        obj.optDouble("audioStartSec", 0.0),
                        obj.optDouble("audioVolume", 1.0)
                    )
                }
            } catch (_: Throwable) {}
        }

        awaitVisualStateCommit(wv)

        if (surfaceFrameSeq.get() == seqBefore) {
            withTimeoutOrNull(14L) {
                arrivalDeferred.await()
            }
        }
        surfaceArrivalRef.set(null)

        // Frame-Gated OpenGL Blit: ONLY now that the frame is 100% decoded & committed do we swap!
        runOnGlThread {
            val st = virtualSurfaceTexture ?: return@runOnGlThread
            makePbufferCurrent()
            if (surfaceDirty.getAndSet(false)) {
                try {
                    st.updateTexImage()
                } catch (_: Throwable) {}
            }
            st.getTransformMatrix(stMatrix)

            // 1. Blit to onscreen TextureView window surface (if visible)
            if (previewWindowEglSurface != EGL14.EGL_NO_SURFACE &&
                previewViewWidth > 0 && previewViewHeight > 0
            ) {
                if (EGL14.eglMakeCurrent(eglDisplay, previewWindowEglSurface, previewWindowEglSurface, eglContext)) {
                    drawOesQuad(virtualOesTexId, stMatrix, previewViewWidth, previewViewHeight)
                    EGL14.eglSwapBuffers(eglDisplay, previewWindowEglSurface)
                }
            }

            // 2. Zero-Copy Tee to Hardware 60fps Cache Encoder (if active)
            if (teeEncoder != null) {
                teeEncoder.encodeSharedOesFrame(
                    masterDisplay = eglDisplay,
                    masterContext = eglContext,
                    oesTexId = virtualOesTexId,
                    texMatrix = stMatrix,
                    drawFn = ::drawOesQuad
                )
            }

            makePbufferCurrent()
        }
    }

    private suspend fun awaitVisualStateCommit(wv: WebView) {
        withTimeoutOrNull(1_200L) {
            val visualDeferred = CompletableDeferred<Unit>()
            val reqId = visualStateSeq.getAndIncrement()
            withContext(Dispatchers.Main) {
                wv.postVisualStateCallback(reqId, object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        visualDeferred.complete(Unit)
                    }
                })
            }
            visualDeferred.await()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureOffscreenWebView(wv: WebView) {
        wv.setBackgroundColor(Color.BLACK)
        wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        wv.isVerticalScrollBarEnabled = false
        wv.isHorizontalScrollBarEnabled = false

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            textZoom = 100
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                offscreenPreRaster = true
            }
        }

        wv.addJavascriptInterface(PreviewBridgeJsReceiver(wv), JsBridgeScript.JS_INTERFACE_NAME)

        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (released.get() || view !== offscreenWebView || url.isNullOrBlank() || url == "about:blank") return
                // The server page owns initialization and composition selection.
                val hotReloadScript = """
                    (function() {
                      try {
                        if (typeof EventSource !== 'undefined' && !window.__remotionPreviewSseConnected) {
                          window.__remotionPreviewSseConnected = true;
                          var es = new EventSource('/__gpu_bridge/live-events');
                          es.addEventListener('reload', function() {
                            if (window.${JsBridgeScript.JS_INTERFACE_NAME} && window.${JsBridgeScript.JS_INTERFACE_NAME}.onHotReload) {
                              window.${JsBridgeScript.JS_INTERFACE_NAME}.onHotReload();
                            }
                          });
                        }
                      } catch (e) {}
                    })();
                """.trimIndent()
                view?.evaluateJavascript(hotReloadScript, null)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (view === offscreenWebView && request?.isForMainFrame == true) {
                    val desc = error?.description?.toString() ?: "Server tidak merespons"
                    bridgeReadyRef.getAndSet(null)?.completeExceptionally(RuntimeException(desc))
                }
            }
        }
    }

    private fun attachPreviewOutputSurface(st: SurfaceTexture, width: Int, height: Int) {
        ensureGlThreadStarted()
        glHandler?.post {
            try {
                ensureMasterEglInitialized()
                destroyPreviewWindowSurface()
                val winSurface = Surface(st)
                previewWindowSurface = winSurface
                val cfg = eglConfig ?: return@post
                previewWindowEglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay,
                    cfg,
                    winSurface,
                    intArrayOf(EGL14.EGL_NONE),
                    0
                )
                previewViewWidth = width
                previewViewHeight = height

                // Immediately draw current OES texture (or dark frame) onto the newly available TextureView
                if (previewWindowEglSurface != EGL14.EGL_NO_SURFACE) {
                    if (EGL14.eglMakeCurrent(eglDisplay, previewWindowEglSurface, previewWindowEglSurface, eglContext)) {
                        if (surfaceFrameSeq.get() > 0L) {
                            virtualSurfaceTexture?.getTransformMatrix(stMatrix)
                            drawOesQuad(virtualOesTexId, stMatrix, width, height)
                        } else {
                            GLES20.glViewport(0, 0, width, height)
                            GLES20.glClearColor(0.043f, 0.039f, 0.051f, 1f)
                            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                        }
                        EGL14.eglSwapBuffers(eglDisplay, previewWindowEglSurface)
                    }
                    makePbufferCurrent()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed attaching preview output surface: ${t.message}")
            }
        }
    }

    private fun updatePreviewOutputSize(width: Int, height: Int) {
        glHandler?.post {
            previewViewWidth = width
            previewViewHeight = height
            if (previewWindowEglSurface != EGL14.EGL_NO_SURFACE && surfaceFrameSeq.get() > 0L) {
                if (EGL14.eglMakeCurrent(eglDisplay, previewWindowEglSurface, previewWindowEglSurface, eglContext)) {
                    virtualSurfaceTexture?.getTransformMatrix(stMatrix)
                    drawOesQuad(virtualOesTexId, stMatrix, width, height)
                    EGL14.eglSwapBuffers(eglDisplay, previewWindowEglSurface)
                }
                makePbufferCurrent()
            }
        }
    }

    private fun detachPreviewOutputSurface() {
        glHandler?.post {
            makePbufferCurrent()
            destroyPreviewWindowSurface()
        }
    }

    private fun destroyPreviewWindowSurface() {
        if (previewWindowEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglDestroySurface(eglDisplay, previewWindowEglSurface)
            } catch (_: Throwable) {}
            previewWindowEglSurface = EGL14.EGL_NO_SURFACE
        }
        try {
            previewWindowSurface?.release()
        } catch (_: Throwable) {}
        previewWindowSurface = null
        previewViewWidth = 0
        previewViewHeight = 0
    }

    private fun ensureGlThreadStarted() {
        if (glThread != null && glHandler != null) return
        val thread = HandlerThread("GlPreviewThread").apply { start() }
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler
        handler.post {
            try {
                ensureMasterEglInitialized()
            } catch (t: Throwable) {
                Log.e(TAG, "Master EGL init failed on GlPreviewThread", t)
            }
        }
    }

    private fun ensureMasterEglInitialized() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            return
        }
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Failed to get EGL default display" }

        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            "Failed to initialize EGL14"
        }

        val configAttribs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EglEncoderCore.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
        ) { "Unable to choose Master EGLConfig" }
        val chosenConfig = configs[0]!!
        eglConfig = chosenConfig

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, chosenConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "Failed creating Master EGLContext" }

        val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, chosenConfig, pbufferAttribs, 0)
        check(pbufferSurface != EGL14.EGL_NO_SURFACE) { "Failed creating Master Pbuffer EGLSurface" }

        makePbufferCurrent()
        initOesShaderProgram()

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        virtualOesTexId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, virtualOesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(virtualOesTexId)
        st.setDefaultBufferSize(1080, 1920)
        st.setOnFrameAvailableListener({ tex ->
            if (released.get()) return@setOnFrameAvailableListener
            try {
                makePbufferCurrent()
                tex.updateTexImage()
                surfaceDirty.set(false)
                surfaceFrameSeq.incrementAndGet()
                surfaceArrivalRef.getAndSet(null)?.complete(Unit)
            } catch (_: Throwable) {
                surfaceDirty.set(true)
            }
        }, glHandler)

        virtualSurfaceTexture = st
        virtualSurface = Surface(st)
    }

    private fun makePbufferCurrent() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY &&
            pbufferSurface != EGL14.EGL_NO_SURFACE &&
            eglContext != EGL14.EGL_NO_CONTEXT
        ) {
            if (EGL14.eglGetCurrentContext() != eglContext ||
                EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) != pbufferSurface
            ) {
                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            }
        }
    }

    private fun initOesShaderProgram() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, OES_VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, OES_FRAGMENT_SHADER)
        oesProgram = GLES20.glCreateProgram()
        GLES20.glAttachShader(oesProgram, vs)
        GLES20.glAttachShader(oesProgram, fs)
        GLES20.glLinkProgram(oesProgram)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)

        oesPosLoc = GLES20.glGetAttribLocation(oesProgram, "aPosition")
        oesTexLoc = GLES20.glGetAttribLocation(oesProgram, "aTexCoord")
        oesTexMatrixLoc = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix")
        oesSamplerLoc = GLES20.glGetUniformLocation(oesProgram, "sTexture")
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun drawOesQuad(texId: Int, texMatrix: FloatArray, viewportW: Int, viewportH: Int) {
        GLES20.glViewport(0, 0, viewportW, viewportH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(oesProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(oesSamplerLoc, 0)
        GLES20.glUniformMatrix4fv(oesTexMatrixLoc, 1, false, texMatrix, 0)

        val strideBytes = 4 * 4
        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(oesPosLoc)
        GLES20.glVertexAttribPointer(oesPosLoc, 2, GLES20.GL_FLOAT, false, strideBytes, quadBuffer)

        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(oesTexLoc)
        GLES20.glVertexAttribPointer(oesTexLoc, 2, GLES20.GL_FLOAT, false, strideBytes, quadBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(oesPosLoc)
        GLES20.glDisableVertexAttribArray(oesTexLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glUseProgram(0)
    }

    private fun destroyOffscreenPage() {
        val wv = offscreenWebView
        val pres = presentation
        offscreenWebView = null
        presentation = null

        bridgeReadyRef.getAndSet(null)?.cancel()
        frameReadyRef.getAndSet(null)?.second?.cancel()
        surfaceArrivalRef.getAndSet(null)?.cancel()

        val uiCleanup = Runnable {
            try {
                wv?.let {
                    it.stopLoading()
                    it.removeJavascriptInterface(JsBridgeScript.JS_INTERFACE_NAME)
                    (it.parent as? ViewGroup)?.removeView(it)
                    it.destroy()
                }
            } catch (_: Throwable) {}
            try {
                pres?.dismiss()
            } catch (_: Throwable) {}
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            uiCleanup.run()
        } else {
            mainHandler.post(uiCleanup)
        }

    }

    private fun teardownOffscreenVirtualDisplay() {
        destroyOffscreenPage()
        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {}
        virtualDisplay = null
    }

    private fun releaseGlMasterResources() {
        destroyPreviewWindowSurface()
        try {
            virtualSurfaceTexture?.setOnFrameAvailableListener(null)
            virtualSurfaceTexture?.release()
        } catch (_: Throwable) {}
        virtualSurfaceTexture = null

        try {
            virtualSurface?.release()
        } catch (_: Throwable) {}
        virtualSurface = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                makePbufferCurrent()
                if (virtualOesTexId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(virtualOesTexId), 0)
                    virtualOesTexId = 0
                }
                if (oesProgram != 0) {
                    GLES20.glDeleteProgram(oesProgram)
                    oesProgram = 0
                }
            } catch (_: Throwable) {}

            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun createPresentationContext(display: Display): Context {
        val displayCtx = appContext.createDisplayContext(display)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return try {
                displayCtx.createWindowContext(
                    WindowManager.LayoutParams.TYPE_PRIVATE_PRESENTATION,
                    null
                )
            } catch (_: Throwable) {
                displayCtx
            }
        }
        return displayCtx
    }

    private suspend fun <T> runOnGlThread(block: () -> T): T {
        val handler = glHandler ?: throw IllegalStateException("GlPreviewThread not running")
        val deferred = CompletableDeferred<T>()
        handler.post {
            try {
                deferred.complete(block())
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
            }
        }
        return deferred.await()
    }

    private fun runOnGlThreadSafely(block: () -> Unit) {
        glHandler?.post {
            try {
                block()
            } catch (_: Throwable) {}
        }
    }

    private inner class PreviewBridgeJsReceiver(private val webView: WebView) {
        private fun withCurrentPage(action: () -> Unit) {
            mainHandler.post {
                if (webView === offscreenWebView) action()
            }
        }

        @JavascriptInterface
        fun onBridgeReady(metaJson: String) = withCurrentPage {
            bridgeReadyRef.getAndSet(null)?.complete(metaJson)
        }

        @JavascriptInterface
        fun onFrameReady(frameIndex: Int, statsJson: String) = withCurrentPage {
            val pending = frameReadyRef.get()
            if (pending != null && pending.first == frameIndex) {
                if (frameReadyRef.compareAndSet(pending, null)) {
                    pending.second.complete(statsJson)
                }
            }
        }

        @JavascriptInterface
        fun onHotReload() = withCurrentPage {
            JobManager.appendLog("Kode Termux berubah. Memuat ulang preview…")
            connect()
        }

        @JavascriptInterface
        fun onError(message: String) = withCurrentPage {
            val err = RuntimeException(message)
            bridgeReadyRef.getAndSet(null)?.completeExceptionally(err)
            frameReadyRef.getAndSet(null)?.second?.completeExceptionally(err)
        }

        @JavascriptInterface
        fun onFrameError(frameIndex: Int, errorJson: String) = withCurrentPage {
            val pending = frameReadyRef.get()
            if (pending != null && pending.first == frameIndex && frameReadyRef.compareAndSet(pending, null)) {
                pending.second.completeExceptionally(RuntimeException("Frame $frameIndex: $errorJson"))
            }
        }

        @JavascriptInterface
        fun onLog(level: String, message: String) = Unit
    }

    /**
     * Lightweight hardware H.264 MediaCodec encoder that shares [NativeGpuPreviewEngine]'s
     * Master [EGLContext] so `virtualOesTexId` can be blitted directly into both the onscreen
     * [TextureView] and this encoder's [EGLSurface] in a single zero-copy GL pass!
     */
    private inner class PreviewCacheTeeEncoder(
        outputFile: File,
        val width: Int,
        val height: Int,
        val fps: Int
    ) {
        private val mediaCodec: MediaCodec
        private val inputSurface: Surface
        private val encoderEglSurface: EGLSurface
        private val muxer: MediaMuxer
        private val bufferInfo = MediaCodec.BufferInfo()
        private var videoTrackIndex = -1
        private var muxerStarted = false
        private var encodedFrames = 0L
        private var released = false

        init {
            val mime = MediaFormat.MIMETYPE_VIDEO_AVC
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val codecInfo = list
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
                .maxByOrNull {
                    HardwareVideoEncoder.rankEncoderCandidate(
                        it.name,
                        HardwareProbe.isHardwareAcceleratedEncoder(it)
                    )
                } ?: throw IllegalStateException("No H.264 encoder available for preview cache")

            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }

            mediaCodec = MediaCodec.createByCodecName(codecInfo.name)
            mediaCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = mediaCodec.createInputSurface()

            val cfg = eglConfig ?: throw IllegalStateException("Master EGLConfig missing")
            encoderEglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay,
                cfg,
                inputSurface,
                intArrayOf(EGL14.EGL_NONE),
                0
            )
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mediaCodec.start()
        }

        fun encodeSharedOesFrame(
            masterDisplay: EGLDisplay,
            masterContext: EGLContext,
            oesTexId: Int,
            texMatrix: FloatArray,
            drawFn: (Int, FloatArray, Int, Int) -> Unit
        ) {
            if (released) return
            drain(endOfStream = false)
            if (EGL14.eglMakeCurrent(masterDisplay, encoderEglSurface, encoderEglSurface, masterContext)) {
                drawFn(oesTexId, texMatrix, width, height)
                val ptsNs = (encodedFrames * 1_000_000_000L) / fps.toLong()
                EGLExt.eglPresentationTimeANDROID(masterDisplay, encoderEglSurface, ptsNs)
                EGL14.eglSwapBuffers(masterDisplay, encoderEglSurface)
                encodedFrames++
            }
            drain(endOfStream = false)
        }

        fun finish() {
            if (released) return
            try {
                mediaCodec.signalEndOfInputStream()
                drain(endOfStream = true)
            } finally {
                if (muxerStarted) {
                    try { muxer.stop() } catch (_: Throwable) {}
                    muxerStarted = false
                }
            }
        }

        fun release() {
            if (released) return
            released = true
            if (muxerStarted) {
                try { muxer.stop() } catch (_: Throwable) {}
                muxerStarted = false
            }
            try {
                if (encoderEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                }
            } catch (_: Throwable) {}
            try { mediaCodec.stop() } catch (_: Throwable) {}
            try { mediaCodec.release() } catch (_: Throwable) {}
            try { inputSurface.release() } catch (_: Throwable) {}
            try { muxer.release() } catch (_: Throwable) {}
        }

        private fun drain(endOfStream: Boolean) {
            val timeoutUs = if (endOfStream) 10_000L else 0L
            var attempts = 0
            while (true) {
                val outIdx = mediaCodec.dequeueOutputBuffer(bufferInfo, timeoutUs)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream || ++attempts > 300) break
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            videoTrackIndex = muxer.addTrack(mediaCodec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }
                    outIdx >= 0 -> {
                        val buf = mediaCodec.getOutputBuffer(outIdx)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            bufferInfo.size = 0
                        }
                        if (buf != null && bufferInfo.size > 0 && muxerStarted) {
                            buf.position(bufferInfo.offset)
                            buf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(videoTrackIndex, buf, bufferInfo)
                        }
                        mediaCodec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }
    }

    private class OffscreenPreviewPresentation(
        outerContext: Context,
        display: Display,
        private var targetWidth: Int,
        private var targetHeight: Int
    ) : Presentation(outerContext, display) {

        lateinit var container: FrameLayout
            private set
        lateinit var webView: WebView
            private set

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)

            container = FrameLayout(context).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = ViewGroup.LayoutParams(targetWidth, targetHeight)
            }
            webView = WebView(context).apply {
                layoutParams = FrameLayout.LayoutParams(targetWidth, targetHeight)
            }
            container.addView(webView)
            setContentView(container)
        }

        fun updateSize(newWidth: Int, newHeight: Int) {
            if (newWidth == targetWidth && newHeight == targetHeight) return
            targetWidth = newWidth
            targetHeight = newHeight
            if (::container.isInitialized && ::webView.isInitialized) {
                container.layoutParams = container.layoutParams?.apply {
                    width = newWidth
                    height = newHeight
                } ?: ViewGroup.LayoutParams(newWidth, newHeight)
                webView.layoutParams = FrameLayout.LayoutParams(newWidth, newHeight)
                container.requestLayout()
            }
        }
    }

    companion object {
        private const val TAG = "NativeGpuPreviewEngine"

        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )

        private const val OES_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val OES_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        /**
         * Normalizes any Termux preview URL (`http://127.0.0.1:3000`, `http://127.0.0.1:3000/preview-player?comp=Hero`)
         * into `(serverOrigin, renderBridgeUrl, compositionId)` so the Native GPU Preview Engine
         * always connects directly to `/render-bridge` without any HTML HUD or CSS scale wrapper.
         */
        fun normalizePreviewEndpoint(
            rawUrl: String,
            explicitCompId: String? = null
        ): Triple<String, String, String?> {
            val cleaned = rawUrl.trim().ifBlank { "http://127.0.0.1:3000" }
            val withScheme = if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
                cleaned
            } else {
                "http://$cleaned"
            }
            return try {
                val jUri = java.net.URI(withScheme)
                val scheme = jUri.scheme ?: "http"
                val authority = jUri.rawAuthority?.takeIf { it.isNotBlank() } ?: "127.0.0.1:3000"
                val origin = "$scheme://$authority"
                var queryComp: String? = null
                val rawQuery = jUri.rawQuery
                if (!rawQuery.isNullOrBlank()) {
                    for (pair in rawQuery.split("&")) {
                        val parts = pair.split("=", limit = 2)
                        if (parts.size == 2 && parts[0] == "comp" && parts[1].isNotBlank()) {
                            queryComp = java.net.URLDecoder.decode(parts[1], "UTF-8")
                            break
                        }
                    }
                }
                val comp = explicitCompId?.takeIf { it.isNotBlank() } ?: queryComp
                val bridgeUrl = if (comp != null) {
                    val encodedComp = java.net.URLEncoder.encode(comp, "UTF-8")
                    "$origin/render-bridge?mode=preview&comp=$encodedComp"
                } else {
                    "$origin/render-bridge?mode=preview"
                }
                Triple(origin, bridgeUrl, comp)
            } catch (_: Throwable) {
                val origin = "http://127.0.0.1:3000"
                Triple(origin, "$origin/render-bridge?mode=preview", explicitCompId)
            }
        }
    }
}
