package com.remotion.gpubridge.device

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.util.Log
import android.webkit.WebView
import com.remotion.gpubridge.model.DeviceInfoResponse
import com.remotion.gpubridge.model.EncoderInfo
import com.remotion.gpubridge.storage.RenderOutputPublisher
import java.io.File

object HardwareProbe {

    private const val TAG = "HardwareProbe"

    private val SUPPORTED_MIMES = listOf(
        "h264" to MediaFormat.MIMETYPE_VIDEO_AVC,
        "hevc" to MediaFormat.MIMETYPE_VIDEO_HEVC
    )

    fun probe(context: Context): DeviceInfoResponse {
        val (gpuRenderer, gpuVendor) = probeGlesRenderer()
        val encoders = probeVideoEncoders()
        val webViewVersion = probeWebViewVersion()
        val freeBytes = probeFreeStorageBytes(context)
        val outputDir = "${Environment.DIRECTORY_DOWNLOADS}/${RenderOutputPublisher.SUBDIR_NAME}"

        return DeviceInfoResponse(
            ok = true,
            manufacturer = Build.MANUFACTURER ?: "unknown",
            model = Build.MODEL ?: "unknown",
            androidApi = Build.VERSION.SDK_INT,
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
            gpuRenderer = gpuRenderer,
            gpuVendor = gpuVendor,
            webviewVersion = webViewVersion,
            encoders = encoders,
            outputDir = outputDir,
            freeBytes = freeBytes
        )
    }

    fun getThermalStatusName(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return "UNAVAILABLE"
        }
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return "UNKNOWN"
        return when (powerManager.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "NONE"
            PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
            PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "UNKNOWN"
        }
    }

    fun probeVideoEncoders(): List<EncoderInfo> {
        val results = mutableListOf<EncoderInfo>()
        val codecList = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to enumerate MediaCodecList", t)
            return emptyList()
        }

        for (info in codecList.codecInfos) {
            if (!info.isEncoder) continue
            for ((codecKey, mime) in SUPPORTED_MIMES) {
                if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
                try {
                    val caps = info.getCapabilitiesForType(mime)
                    val videoCaps = caps.videoCapabilities ?: continue
                    val isHw = isHardwareAcceleratedEncoder(info)
                    results += EncoderInfo(
                        codec = codecKey,
                        mime = mime,
                        name = info.name,
                        hardwareAccelerated = isHw,
                        maxWidth = videoCaps.supportedWidths.upper,
                        maxHeight = videoCaps.supportedHeights.upper,
                        maxFps = videoCaps.supportedFrameRates.upper
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "Skipping encoder ${info.name} for $mime: ${t.message}")
                }
            }
        }

        return results.sortedWith(
            compareByDescending<EncoderInfo> { it.hardwareAccelerated }
                .thenBy { it.codec }
                .thenBy { it.name }
        )
    }

    fun isHardwareAcceleratedEncoder(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated
        }
        val lower = info.name.lowercase()
        val isSoftware = lower.startsWith("omx.google.") ||
            lower.startsWith("c2.android.") ||
            lower.contains(".sw.") ||
            lower.contains("software")
        return !isSoftware
    }

    private fun probeWebViewVersion(): String {
        return try {
            WebView.getCurrentWebViewPackage()?.versionName ?: "unknown"
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to read WebView package version", t)
            "unknown"
        }
    }

    private fun probeFreeStorageBytes(context: Context): Long {
        val targetDir: File = context.cacheDir ?: Environment.getDataDirectory()
        return try {
            StatFs(targetDir.absolutePath).availableBytes
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to query StatFs", t)
            0L
        }
    }

    private fun probeGlesRenderer(): Pair<String, String> {
        val prevDisplay = EGL14.eglGetCurrentDisplay()
        val prevDrawSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val prevReadSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        val prevContext = EGL14.eglGetCurrentContext()

        var display = EGL14.EGL_NO_DISPLAY
        var context = EGL14.EGL_NO_CONTEXT
        var surface = EGL14.EGL_NO_SURFACE

        return try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) {
                return "Unknown GPU" to "Unknown Vendor"
            }

            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                return "Unknown GPU" to "Unknown Vendor"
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
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0 || configs[0] == null
            ) {
                return "Unknown GPU" to "Unknown Vendor"
            }

            val ctxAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            )
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context == EGL14.EGL_NO_CONTEXT) {
                return "Unknown GPU" to "Unknown Vendor"
            }

            val pbufferAttribs = intArrayOf(
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
            )
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], pbufferAttribs, 0)
            if (surface == EGL14.EGL_NO_SURFACE) {
                return "Unknown GPU" to "Unknown Vendor"
            }

            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                return "Unknown GPU" to "Unknown Vendor"
            }

            val renderer = GLES20.glGetString(GLES20.GL_RENDERER)?.takeIf { it.isNotBlank() } ?: "Unknown GPU"
            val vendor = GLES20.glGetString(GLES20.GL_VENDOR)?.takeIf { it.isNotBlank() } ?: "Unknown Vendor"
            renderer to vendor
        } catch (t: Throwable) {
            Log.w(TAG, "EGL probe failed: ${t.message}")
            "Unknown GPU" to "Unknown Vendor"
        } finally {
            try {
                if (prevDisplay != EGL14.EGL_NO_DISPLAY && prevContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglMakeCurrent(prevDisplay, prevDrawSurface, prevReadSurface, prevContext)
                } else if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(
                        display,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                    )
                }
                if (surface != EGL14.EGL_NO_SURFACE && display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglDestroySurface(display, surface)
                }
                if (context != EGL14.EGL_NO_CONTEXT && display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglDestroyContext(display, context)
                }
            } catch (_: Throwable) {
                // Ignore teardown errors during hardware probe
            }
        }
    }
}
