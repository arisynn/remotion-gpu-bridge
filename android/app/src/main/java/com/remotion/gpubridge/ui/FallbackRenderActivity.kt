package com.remotion.gpubridge.ui

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.remotion.gpubridge.capture.FallbackRenderHost

/**
 * Lightweight visible fallback host Activity for Mode B ([com.remotion.gpubridge.capture.PixelCopyWebViewBackend]).
 * Hosts an unobstructed, hardware-accelerated WebView sized to match the requested render viewport
 * and registers itself with [FallbackRenderHost].
 */
class FallbackRenderActivity : AppCompatActivity() {

    private var renderWebView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        hideSystemBars()

        val reqWidth = intent.getIntExtra(FallbackRenderHost.EXTRA_WIDTH, 720).coerceAtLeast(16)
        val reqHeight = intent.getIntExtra(FallbackRenderHost.EXTRA_HEIGHT, 1280).coerceAtLeast(16)

        val metrics = resources.displayMetrics
        val maxW = metrics.widthPixels.coerceAtLeast(1)
        val maxH = metrics.heightPixels.coerceAtLeast(1)
        val fitScale = minOf(
            1f,
            maxW.toFloat() / reqWidth.toFloat(),
            maxH.toFloat() / reqHeight.toFloat()
        )
        val viewWidth = (reqWidth * fitScale).toInt().coerceAtLeast(2)
        val viewHeight = (reqHeight * fitScale).toInt().coerceAtLeast(2)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        val webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            layoutParams = FrameLayout.LayoutParams(viewWidth, viewHeight, Gravity.CENTER)
        }
        renderWebView = webView
        root.addView(webView)
        setContentView(root)

        // Register once the WebView has attached and measured inside the window
        webView.post {
            if (!isFinishing && !isDestroyed) {
                FallbackRenderHost.register(this, webView)
            }
        }
    }

    override fun onDestroy() {
        FallbackRenderHost.unregister(this)
        renderWebView?.let { wv ->
            try {
                wv.stopLoading()
                wv.destroy()
            } catch (_: Throwable) {
                // Ignore WebView cleanup exceptions
            }
        }
        renderWebView = null
        super.onDestroy()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}
