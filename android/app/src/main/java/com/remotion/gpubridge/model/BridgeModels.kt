package com.remotion.gpubridge.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class JobState {
    IDLE,
    PREPARING,
    RENDERING,
    FINALIZING,
    COMPLETED,
    FAILED,
    CANCELLED
}

@Serializable
data class RenderRequest(
    val url: String,
    val compositionId: String = "Main",
    val width: Int = 720,
    val height: Int = 1280,
    val fps: Int = 60,
    val startFrame: Int = 0,
    val totalFrames: Int = 120,
    val codec: String = "h264",
    val bitrate: Int = 14_000_000,
    val captureMode: String = "auto",
    val deviceScaleFactor: Float = 1.0f,
    val timeoutPerFrameMs: Long = 15_000L,
    val outputFilename: String = "remotion_gpu_render.mp4",
    val publishToGallery: Boolean = true
)

@Serializable
data class PublishRequest(
    val filePath: String? = null,
    val filename: String? = null,
    val hasAudio: Boolean = true
)

@Serializable
data class PublishResponse(
    val ok: Boolean,
    val jobId: String,
    val publishedToGallery: Boolean = false,
    val outputPath: String? = null,
    val contentUri: String? = null,
    val bytesWritten: Long = 0L,
    val hasAudio: Boolean = false,
    val fallbackToUpload: Boolean = false,
    val error: String? = null
)

@Serializable
data class CacheDeleteResponse(
    val ok: Boolean,
    val jobId: String,
    val deletedFiles: Int = 0,
    val freedBytes: Long = 0L
)

@Serializable
data class PreviewRequest(
    val url: String,
    val title: String = "Remotion Live Preview",
    val width: Int = 720,
    val height: Int = 1280,
    val fullscreen: Boolean = true,
    val bringToFront: Boolean = true
)

@Serializable
data class JobStatus(
    val ok: Boolean = true,
    val state: String = "idle",
    val jobId: String? = null,
    val compositionId: String? = null,
    val frame: Int = 0,
    val startFrame: Int = 0,
    val totalFrames: Int = 0,
    val pct: Double = 0.0,
    val fpsRate: Double = 0.0,
    val avgFrameMs: Double = 0.0,
    val elapsedSec: Double = 0.0,
    val etaSec: Double = 0.0,
    val captureBackend: String? = null,
    val outputPath: String? = null,
    val contentUri: String? = null,
    val downloadUrl: String? = null,
    val bytesWritten: Long = 0L,
    val publishedToGallery: Boolean = false,
    val finalVideoReady: Boolean = false,
    val hasAudio: Boolean = false,
    val error: String? = null
)

@Serializable
data class EncoderInfo(
    val codec: String,
    val mime: String,
    val name: String,
    val hardwareAccelerated: Boolean,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFps: Int
)

@Serializable
data class DeviceInfoResponse(
    val ok: Boolean = true,
    val manufacturer: String,
    val model: String,
    val androidApi: Int,
    val abi: String,
    val gpuRenderer: String,
    val gpuVendor: String,
    val webviewVersion: String,
    val encoders: List<EncoderInfo>,
    val outputDir: String,
    val freeBytes: Long,
    val developer: String = "Karisyono",
    val instagram: String = "@kryn.yon",
    val github: String = "arisynn/remotion-gpu-bridge"
)

val BridgeJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    isLenient = true
}
