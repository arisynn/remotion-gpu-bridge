package com.remotion.gpubridge.capture

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Display
import android.view.Surface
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
import com.remotion.gpubridge.encode.ColorProfile
import com.remotion.gpubridge.encode.HardwareVideoEncoder
import com.remotion.gpubridge.model.RenderRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Mode A GPU Capture Backend:
 * Renders a hardware-accelerated WebView inside an app-private VirtualDisplay + Presentation,
 * backed by a SurfaceTexture continuously drained on a dedicated [GlEncoderThread].
 * Frames are blitted directly from the OES external texture into MediaCodec's EGL surface
 * with zero CPU pixel readback.
 */
class VirtualDisplayWebViewBackend(
    private val context: Context
) : FrameCaptureBackend {

    override val backendName: String = "virtual_display_gl"

    private val released = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    // Temporary 1x1 Pbuffer EGL context used to continuously drain SurfaceTexture during prepare()
    // before the HardwareVideoEncoder's EGL context is attached on the first captureFrame().
    private var scratchEglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var scratchEglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var scratchEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var scratchOesTexId: Int = 0

    private var attachedToEncoder = false
    private var encoderOesTexId: Int = 0
    private var boundEncoder: HardwareVideoEncoder? = null

    private var surfaceTexture: SurfaceTexture? = null
    private var virtualSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: OffscreenRenderPresentation? = null
    private var webView: WebView? = null
    private var currentConfig: RenderRequest? = null

    private val surfaceFrameSeq = AtomicLong(0L)
    private val visualStateSeq = AtomicLong(1L)
    private val surfaceDirty = AtomicBoolean(false)

    private val bridgeReadyRef = AtomicReference<CompletableDeferred<String>?>(null)
    private val frameReadyRef = AtomicReference<Pair<Int, CompletableDeferred<String>>?>(null)
    private val surfaceArrivalRef = AtomicReference<CompletableDeferred<Unit>?>(null)

    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun prepare(
        config: RenderRequest,
        onBridgeReady: (String) -> Unit
    ) {
        check(!released.get()) { "VirtualDisplayWebViewBackend was already released" }
        currentConfig = config

        val (evenW, evenH) = ColorProfile.validateEvenDimensions(config.width, config.height)
        val densityDpi = (160f * config.deviceScaleFactor.coerceIn(0.5f, 4.0f))
            .roundToInt()
            .coerceIn(120, 640)

        // 1. Start dedicated GL thread and initialize scratch EGL + SurfaceTexture drain
        val thread = HandlerThread("GlEncoderThread").apply { start() }
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        runOnGlThread {
            initScratchEglAndSurfaceTexture(evenW, evenH, handler)
        }

        // 2. Create app-private VirtualDisplay
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val surface = virtualSurface ?: throw IllegalStateException("Virtual surface was not initialized")
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY

        val vd = displayManager.createVirtualDisplay(
            "RemotionGPU",
            evenW,
            evenH,
            densityDpi,
            surface,
            flags
        ) ?: throw IllegalStateException("DisplayManager.createVirtualDisplay returned null")
        virtualDisplay = vd

        val readyDeferred = CompletableDeferred<String>()
        bridgeReadyRef.set(readyDeferred)

        // 3. Create Presentation + hardware WebView on main thread
        withContext(Dispatchers.Main) {
            val presContext = createPresentationContext(vd.display)
            val pres = OffscreenRenderPresentation(presContext, vd.display, evenW, evenH)
            presentation = pres
            pres.show()

            val wv = pres.webView
            webView = wv
            configureWebView(wv, config)
            wv.onResume()
            wv.resumeTimers()
            wv.loadUrl(config.url)
        }

        // 4. Wait for JS bridge ready callback
        val readyTimeoutMs = maxOf(config.timeoutPerFrameMs, 20_000L)
        val metaJson = withTimeout(readyTimeoutMs) {
            readyDeferred.await()
        }
        onBridgeReady(metaJson)
        Log.i(TAG, "VirtualDisplayWebViewBackend prepared (${evenW}x${evenH} @ ${densityDpi}dpi)")
    }

    override suspend fun captureFrame(
        frameIndex: Int,
        encoder: HardwareVideoEncoder
    ) {
        check(!released.get()) { "Backend released" }
        val wv = webView ?: throw IllegalStateException("WebView is not initialized")
        val cfg = currentConfig ?: throw IllegalStateException("Backend not prepared")

        // Ensure SurfaceTexture is attached to the encoder's EGL context on GlEncoderThread
        if (!attachedToEncoder) {
            runOnGlThread {
                migrateSurfaceTextureToEncoder(encoder)
            }
        }

        val frameDeferred = CompletableDeferred<String>()
        frameReadyRef.set(frameIndex to frameDeferred)

        val seqBefore = surfaceFrameSeq.get()
        val arrivalDeferred = CompletableDeferred<Unit>()
        surfaceArrivalRef.set(arrivalDeferred)

        // 1. Advance scene to frameIndex via JS bridge
        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(JsBridgeScript.buildSeekFrameScript(frameIndex), null)
        }

        // 2. Await deterministic JS onFrameReady(frameIndex)
        withTimeout(cfg.timeoutPerFrameMs) {
            frameDeferred.await()
        }

        // 3. Wait for Chromium compositor visual state commit + next Choreographer vsync
        awaitVisualStateAndChoreographer(wv)

        // 4. Wait up to 50ms static-frame grace for SurfaceTexture buffer arrival
        if (surfaceFrameSeq.get() == seqBefore) {
            withTimeoutOrNull(STATIC_FRAME_GRACE_MS) {
                arrivalDeferred.await()
            }
        }
        surfaceArrivalRef.set(null)

        // 5. Blit OES texture directly into MediaCodec EGL surface on GlEncoderThread
        runOnGlThread {
            val st = surfaceTexture ?: throw IllegalStateException("SurfaceTexture missing")
            encoder.makeEglCurrent()
            if (surfaceDirty.getAndSet(false)) {
                try {
                    st.updateTexImage()
                } catch (t: Throwable) {
                    Log.w(TAG, "updateTexImage warning on frame $frameIndex: ${t.message}")
                }
            }
            encoder.encodeOesFrame(st, encoderOesTexId, frameIndex)
        }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return

        bridgeReadyRef.getAndSet(null)?.cancel()
        frameReadyRef.getAndSet(null)?.second?.cancel()
        surfaceArrivalRef.getAndSet(null)?.cancel()

        // Teardown WebView & Presentation on main thread
        val wv = webView
        val pres = presentation
        webView = null
        presentation = null

        val uiCleanup = Runnable {
            try {
                wv?.let {
                    it.stopLoading()
                    it.removeJavascriptInterface(JsBridgeScript.JS_INTERFACE_NAME)
                    (it.parent as? ViewGroup)?.removeView(it)
                    it.destroy()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Error destroying WebView: ${t.message}")
            }
            try {
                pres?.dismiss()
            } catch (t: Throwable) {
                Log.w(TAG, "Error dismissing Presentation: ${t.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            uiCleanup.run()
        } else {
            mainHandler.post(uiCleanup)
        }

        try {
            virtualDisplay?.release()
        } catch (_: Throwable) {
            // Ignore
        }
        virtualDisplay = null

        try {
            virtualSurface?.release()
        } catch (_: Throwable) {
            // Ignore
        }
        virtualSurface = null

        val handler = glHandler
        val thread = glThread
        glHandler = null
        glThread = null

        if (handler != null && thread != null) {
            handler.post {
                try {
                    surfaceTexture?.setOnFrameAvailableListener(null)
                    surfaceTexture?.release()
                } catch (_: Throwable) {
                    // Ignore
                }
                surfaceTexture = null

                releaseScratchEgl()

                try {
                    boundEncoder?.detachEglCurrent()
                } catch (_: Throwable) {
                    // Ignore
                }
                boundEncoder = null
                attachedToEncoder = false
                encoderOesTexId = 0

                thread.quitSafely()
            }
        }
    }

    private fun createPresentationContext(display: Display): Context {
        val displayCtx = context.createDisplayContext(display)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return try {
                displayCtx.createWindowContext(
                    WindowManager.LayoutParams.TYPE_PRIVATE_PRESENTATION,
                    null
                )
            } catch (t: Throwable) {
                Log.w(TAG, "WindowContext(TYPE_PRIVATE_PRESENTATION) unavailable, using displayContext: ${t.message}")
                displayCtx
            }
        }
        return displayCtx
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView, config: RenderRequest) {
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
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            textZoom = 100
        }

        wv.addJavascriptInterface(BridgeJsReceiver(), JsBridgeScript.JS_INTERFACE_NAME)

        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.e(TAG, "WebView JS Console Error: ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})")
                }
                return true
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (released.get() || view == null) return
                Log.d(TAG, "Page finished loading: $url — injecting GPU bridge script")
                view.evaluateJavascript(JsBridgeScript.buildBootstrapScript(config), null)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val desc = error?.description?.toString() ?: "Unknown WebView load error"
                    val msg = "WebView failed loading ${request.url}: $desc"
                    Log.e(TAG, msg)
                    bridgeReadyRef.getAndSet(null)?.completeExceptionally(RuntimeException(msg))
                }
            }
        }
    }

    private suspend fun awaitVisualStateAndChoreographer(wv: WebView) {
        withTimeoutOrNull(2_000L) {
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

            val choreoDeferred = CompletableDeferred<Unit>()
            withContext(Dispatchers.Main) {
                Choreographer.getInstance().postFrameCallback {
                    choreoDeferred.complete(Unit)
                }
            }
            choreoDeferred.await()
        }
    }

    private fun initScratchEglAndSurfaceTexture(width: Int, height: Int, handler: Handler) {
        scratchEglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(scratchEglDisplay != EGL14.EGL_NO_DISPLAY) { "Failed to get EGL default display" }

        val version = IntArray(2)
        check(EGL14.eglInitialize(scratchEglDisplay, version, 0, version, 1)) {
            "Failed to initialize scratch EGL"
        }

        val configAttribs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(
            EGL14.eglChooseConfig(scratchEglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
        ) { "Unable to choose scratch Pbuffer EGLConfig" }

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        scratchEglContext = EGL14.eglCreateContext(
            scratchEglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0
        )
        check(scratchEglContext != EGL14.EGL_NO_CONTEXT) { "Failed creating scratch EGLContext" }

        val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        scratchEglSurface = EGL14.eglCreatePbufferSurface(scratchEglDisplay, configs[0], pbufferAttribs, 0)
        check(scratchEglSurface != EGL14.EGL_NO_SURFACE) { "Failed creating scratch Pbuffer EGLSurface" }

        check(EGL14.eglMakeCurrent(scratchEglDisplay, scratchEglSurface, scratchEglSurface, scratchEglContext)) {
            "Scratch eglMakeCurrent failed"
        }

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        scratchOesTexId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, scratchOesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(scratchOesTexId)
        st.setDefaultBufferSize(width, height)
        st.setOnFrameAvailableListener({ tex ->
            if (released.get()) return@setOnFrameAvailableListener
            try {
                // Continuously drain frames on GlEncoderThread so VirtualDisplay BufferQueue never stalls
                tex.updateTexImage()
                surfaceDirty.set(false)
                surfaceFrameSeq.incrementAndGet()
                surfaceArrivalRef.getAndSet(null)?.complete(Unit)
            } catch (t: Throwable) {
                surfaceDirty.set(true)
                Log.w(TAG, "Frame drain updateTexImage deferred: ${t.message}")
            }
        }, handler)

        surfaceTexture = st
        virtualSurface = Surface(st)
    }

    private fun migrateSurfaceTextureToEncoder(encoder: HardwareVideoEncoder) {
        val st = surfaceTexture ?: throw IllegalStateException("SurfaceTexture not initialized")

        // Detach SurfaceTexture from scratch EGL context
        if (scratchEglDisplay != EGL14.EGL_NO_DISPLAY && scratchEglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglMakeCurrent(scratchEglDisplay, scratchEglSurface, scratchEglSurface, scratchEglContext)
            try {
                st.updateTexImage()
            } catch (_: Throwable) {
                // Ignore if no initial frame yet
            }
            st.detachFromGLContext()
        }
        releaseScratchEgl()

        // Bind encoder EGL context on GlEncoderThread and attach SurfaceTexture to encoder's OES texture
        encoder.makeEglCurrent()
        val oesId = encoder.getOrCreateOesTexture()
        st.attachToGLContext(oesId)

        boundEncoder = encoder
        encoderOesTexId = oesId
        attachedToEncoder = true
        Log.i(TAG, "Migrated SurfaceTexture to encoder EGL context (oesTexId=$oesId)")
    }

    private fun releaseScratchEgl() {
        if (scratchEglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                if (scratchOesTexId != 0 && EGL14.eglGetCurrentContext() == scratchEglContext) {
                    GLES20.glDeleteTextures(1, intArrayOf(scratchOesTexId), 0)
                }
            } catch (_: Throwable) {
                // Ignore
            }
            scratchOesTexId = 0

            EGL14.eglMakeCurrent(
                scratchEglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (scratchEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(scratchEglDisplay, scratchEglSurface)
                scratchEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (scratchEglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(scratchEglDisplay, scratchEglContext)
                scratchEglContext = EGL14.EGL_NO_CONTEXT
            }
            scratchEglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private suspend fun <T> runOnGlThread(block: () -> T): T {
        val handler = glHandler ?: throw IllegalStateException("GlEncoderThread is not running")
        val deferred = CompletableDeferred<T>()
        val posted = handler.post {
            try {
                deferred.complete(block())
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
            }
        }
        if (!posted) {
            throw IllegalStateException("Failed to post task to GlEncoderThread")
        }
        return deferred.await()
    }

    private inner class BridgeJsReceiver {

        @JavascriptInterface
        fun onBridgeReady(metaJson: String) {
            Log.d(TAG, "JS bridge ready: $metaJson")
            bridgeReadyRef.getAndSet(null)?.complete(metaJson)
        }

        @JavascriptInterface
        fun onFrameReady(frameIndex: Int, statsJson: String) {
            val pending = frameReadyRef.get()
            if (pending != null && pending.first == frameIndex) {
                if (frameReadyRef.compareAndSet(pending, null)) {
                    pending.second.complete(statsJson)
                }
            }
        }

        @JavascriptInterface
        fun onError(message: String) {
            Log.e(TAG, "JS bridge reported error: $message")
            val err = RuntimeException("WebView JS error: $message")
            bridgeReadyRef.getAndSet(null)?.completeExceptionally(err)
            frameReadyRef.getAndSet(null)?.second?.completeExceptionally(err)
        }

        @JavascriptInterface
        fun onFrameError(frameIndex: Int, errorJson: String) {
            onError("Frame $frameIndex error: $errorJson")
        }

        @JavascriptInterface
        fun onLog(level: String, message: String) {
            Log.d(TAG, "[$level] $message")
        }
    }

    private class OffscreenRenderPresentation(
        outerContext: Context,
        display: Display,
        private val targetWidth: Int,
        private val targetHeight: Int
    ) : Presentation(outerContext, display) {

        lateinit var webView: WebView
            private set

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)

            val container = FrameLayout(context).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = ViewGroup.LayoutParams(targetWidth, targetHeight)
            }

            webView = WebView(context).apply {
                layoutParams = FrameLayout.LayoutParams(targetWidth, targetHeight)
            }
            container.addView(webView)
            setContentView(container)
        }
    }

    companion object {
        private const val TAG = "VirtualDisplayBackend"
        private const val STATIC_FRAME_GRACE_MS = 50L
    }
}
