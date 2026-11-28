package com.remotion.gpubridge.capture

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.PixelCopy
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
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

/**
 * Mode B Fallback Capture Backend:
 * Launches `FallbackRenderActivity`, attaches via [FallbackRenderHost], captures frames using
 * hardware-accelerated [PixelCopy.request], and uploads Bitmaps into [HardwareVideoEncoder]
 * on a dedicated EGL thread.
 */
class PixelCopyWebViewBackend(
    private val context: Context
) : FrameCaptureBackend {

    override val backendName: String = "pixelcopy_fallback"

    private val released = AtomicBoolean(false)
    private val visualStateSeq = AtomicLong(1L)

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var copyThread: HandlerThread? = null
    private var copyHandler: Handler? = null

    private var session: FallbackRenderHost.Session? = null
    private var currentConfig: RenderRequest? = null
    private var captureBitmap: Bitmap? = null
    private var boundEncoder: HardwareVideoEncoder? = null

    private val bridgeReadyRef = AtomicReference<CompletableDeferred<String>?>(null)
    private val frameReadyRef = AtomicReference<Pair<Int, CompletableDeferred<String>>?>(null)

    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun prepare(
        config: RenderRequest,
        onBridgeReady: (String) -> Unit
    ) {
        check(!released.get()) { "PixelCopyWebViewBackend was already released" }
        currentConfig = config

        val (evenW, evenH) = ColorProfile.validateEvenDimensions(config.width, config.height)

        glThread = HandlerThread("PixelCopyGlThread").apply { start() }
        glHandler = Handler(glThread!!.looper)

        copyThread = HandlerThread("PixelCopyReadThread").apply { start() }
        copyHandler = Handler(copyThread!!.looper)

        // Launch FallbackRenderActivity and await its registration via FallbackRenderHost
        val sessionDeferred = FallbackRenderHost.prepareWaiter()
        val launchIntent = Intent().apply {
            component = ComponentName(
                context.packageName,
                "com.remotion.gpubridge.ui.FallbackRenderActivity"
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(FallbackRenderHost.EXTRA_URL, config.url)
            putExtra(FallbackRenderHost.EXTRA_WIDTH, evenW)
            putExtra(FallbackRenderHost.EXTRA_HEIGHT, evenH)
            putExtra(FallbackRenderHost.EXTRA_SCALE, config.deviceScaleFactor)
        }
        context.startActivity(launchIntent)

        val active = FallbackRenderHost.awaitSession(sessionDeferred, timeoutMs = 12_000L)
        session = active

        val readyDeferred = CompletableDeferred<String>()
        bridgeReadyRef.set(readyDeferred)

        withContext(Dispatchers.Main) {
            val wv = active.webView
            configureWebView(wv, config)
            wv.onResume()
            wv.resumeTimers()
            wv.loadUrl(config.url)
        }

        val readyTimeoutMs = maxOf(config.timeoutPerFrameMs, 20_000L)
        val metaJson = withTimeout(readyTimeoutMs) {
            readyDeferred.await()
        }
        onBridgeReady(metaJson)
        Log.i(TAG, "PixelCopyWebViewBackend prepared (${evenW}x${evenH})")
    }

    override suspend fun captureFrame(
        frameIndex: Int,
        encoder: HardwareVideoEncoder
    ) {
        check(!released.get()) { "Backend released" }
        val active = session ?: throw IllegalStateException("FallbackRenderActivity session missing")
        val cfg = currentConfig ?: throw IllegalStateException("Backend not prepared")
        val wv = active.webView

        val frameDeferred = CompletableDeferred<String>()
        frameReadyRef.set(frameIndex to frameDeferred)

        // 1. Seek frame via JS bridge
        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(JsBridgeScript.buildSeekFrameScript(frameIndex), null)
        }

        // 2. Await JS frame completion
        withTimeout(cfg.timeoutPerFrameMs) {
            frameDeferred.await()
        }

        // 3. Await visual state commit + Choreographer frame tick
        awaitVisualStateAndChoreographer(wv)

        // 4. Readback frame via PixelCopy into reusable ARGB_8888 Bitmap
        val bitmap = captureViaPixelCopy(active, encoder.width, encoder.height)

        // 5. Upload Bitmap to GL_TEXTURE_2D (Y-flipped) and encode on dedicated EGL thread
        boundEncoder = encoder
        runOnGlThread {
            encoder.encodeBitmapFrame(bitmap, frameIndex)
        }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return

        bridgeReadyRef.getAndSet(null)?.cancel()
        frameReadyRef.getAndSet(null)?.second?.cancel()

        val active = session
        session = null
        if (active != null) {
            Handler(Looper.getMainLooper()).post {
                try {
                    active.webView.stopLoading()
                    active.webView.removeJavascriptInterface(JsBridgeScript.JS_INTERFACE_NAME)
                } catch (_: Throwable) {
                    // Ignore
                }
            }
        }
        FallbackRenderHost.finishActive()

        val gHandler = glHandler
        val gThread = glThread
        glHandler = null
        glThread = null

        if (gHandler != null && gThread != null) {
            gHandler.post {
                try {
                    boundEncoder?.detachEglCurrent()
                } catch (_: Throwable) {
                    // Ignore
                }
                boundEncoder = null
                try {
                    captureBitmap?.recycle()
                } catch (_: Throwable) {
                    // Ignore
                }
                captureBitmap = null
                gThread.quitSafely()
            }
        } else {
            try {
                captureBitmap?.recycle()
            } catch (_: Throwable) {
                // Ignore
            }
            captureBitmap = null
        }

        copyThread?.quitSafely()
        copyThread = null
        copyHandler = null
    }

    private suspend fun captureViaPixelCopy(
        active: FallbackRenderHost.Session,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap {
        val handler = copyHandler ?: throw IllegalStateException("PixelCopy handler not running")
        val rectDeferred = CompletableDeferred<Rect>()

        withContext(Dispatchers.Main) {
            val wv = active.webView
            val decor = active.activity.window?.decorView
            val loc = IntArray(2)
            wv.getLocationInWindow(loc)

            val w = wv.width.coerceAtLeast(1)
            val h = wv.height.coerceAtLeast(1)
            val maxW = decor?.width?.coerceAtLeast(1) ?: (loc[0] + w)
            val maxH = decor?.height?.coerceAtLeast(1) ?: (loc[1] + h)

            val left = loc[0].coerceIn(0, maxW - 1)
            val top = loc[1].coerceIn(0, maxH - 1)
            val right = (loc[0] + w).coerceIn(left + 1, maxW)
            val bottom = (loc[1] + h).coerceIn(top + 1, maxH)
            rectDeferred.complete(Rect(left, top, right, bottom))
        }

        val srcRect = rectDeferred.await()
        val bmpWidth = targetWidth.coerceAtLeast(2)
        val bmpHeight = targetHeight.coerceAtLeast(2)

        val existing = captureBitmap
        val bitmap = if (existing != null && !existing.isRecycled &&
            existing.width == bmpWidth && existing.height == bmpHeight
        ) {
            existing
        } else {
            existing?.recycle()
            Bitmap.createBitmap(bmpWidth, bmpHeight, Bitmap.Config.ARGB_8888).also {
                captureBitmap = it
            }
        }

        val window = active.activity.window
            ?: throw IllegalStateException("FallbackRenderActivity window is null")

        val copyResult = CompletableDeferred<Int>()
        PixelCopy.request(
            window,
            srcRect,
            bitmap,
            { result -> copyResult.complete(result) },
            handler
        )

        val status = withTimeout(5_000L) { copyResult.await() }
        if (status != PixelCopy.SUCCESS) {
            throw RuntimeException("PixelCopy.request failed with status code $status")
        }
        return bitmap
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
                    Log.e(TAG, "WebView JS Error: ${consoleMessage.message()}")
                }
                return true
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (released.get() || view == null) return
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
                    bridgeReadyRef.getAndSet(null)
                        ?.completeExceptionally(RuntimeException("Fallback WebView load failed: $desc"))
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

    private suspend fun <T> runOnGlThread(block: () -> T): T {
        val handler = glHandler ?: throw IllegalStateException("PixelCopyGlThread is not running")
        val deferred = CompletableDeferred<T>()
        val posted = handler.post {
            try {
                deferred.complete(block())
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
            }
        }
        if (!posted) {
            throw IllegalStateException("Failed to post task to PixelCopyGlThread")
        }
        return deferred.await()
    }

    private inner class BridgeJsReceiver {

        @JavascriptInterface
        fun onBridgeReady(metaJson: String) {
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
            val err = RuntimeException("Fallback WebView JS error: $message")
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

    companion object {
        private const val TAG = "PixelCopyBackend"
    }
}
