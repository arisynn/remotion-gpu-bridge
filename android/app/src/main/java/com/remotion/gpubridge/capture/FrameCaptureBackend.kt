package com.remotion.gpubridge.capture

import android.app.Activity
import android.webkit.WebView
import com.remotion.gpubridge.encode.HardwareVideoEncoder
import com.remotion.gpubridge.model.RenderRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicReference

/**
 * Abstraction for WebView frame capture backends:
 * - Mode A: [VirtualDisplayWebViewBackend] (zero-copy GPU VirtualDisplay -> OES SurfaceTexture -> MediaCodec)
 * - Mode B: [PixelCopyWebViewBackend] (FallbackRenderActivity -> PixelCopy Bitmap -> GL upload -> MediaCodec)
 */
interface FrameCaptureBackend {
    val backendName: String

    suspend fun prepare(
        config: RenderRequest,
        onBridgeReady: (String) -> Unit
    )

    suspend fun captureFrame(
        frameIndex: Int,
        encoder: HardwareVideoEncoder
    )

    fun release()
}

/**
 * Callback registry linking [PixelCopyWebViewBackend] with `FallbackRenderActivity`
 * when Mode B fallback rendering is invoked.
 */
object FallbackRenderHost {

    const val EXTRA_URL = "extra_render_url"
    const val EXTRA_WIDTH = "extra_render_width"
    const val EXTRA_HEIGHT = "extra_render_height"
    const val EXTRA_SCALE = "extra_render_scale"

    data class Session(
        val activity: Activity,
        val webView: WebView
    )

    private val waiterRef = AtomicReference<CompletableDeferred<Session>?>(null)

    @Volatile
    var activeSession: Session? = null
        private set

    fun register(activity: Activity, webView: WebView) {
        val session = Session(activity, webView)
        activeSession = session
        waiterRef.getAndSet(null)?.complete(session)
    }

    fun unregister(activity: Activity) {
        val current = activeSession
        if (current != null && current.activity === activity) {
            activeSession = null
        }
    }

    fun prepareWaiter(): CompletableDeferred<Session> {
        val deferred = CompletableDeferred<Session>()
        waiterRef.getAndSet(deferred)?.cancel()
        return deferred
    }

    suspend fun awaitSession(timeoutMs: Long = 12_000L): Session {
        val existing = activeSession
        if (existing != null && !existing.activity.isFinishing && !existing.activity.isDestroyed) {
            return existing
        }
        return awaitSession(prepareWaiter(), timeoutMs)
    }

    suspend fun awaitSession(
        deferred: CompletableDeferred<Session>,
        timeoutMs: Long = 12_000L
    ): Session {
        val existing = activeSession
        if (existing != null && !existing.activity.isFinishing && !existing.activity.isDestroyed) {
            deferred.complete(existing)
            return existing
        }
        return withTimeout(timeoutMs) {
            deferred.await()
        }
    }

    fun finishActive() {
        val session = activeSession
        activeSession = null
        waiterRef.getAndSet(null)?.cancel()
        if (session != null && !session.activity.isFinishing && !session.activity.isDestroyed) {
            session.activity.runOnUiThread {
                try {
                    session.activity.finish()
                } catch (_: Throwable) {
                    // Ignore finish failure
                }
            }
        }
    }
}
