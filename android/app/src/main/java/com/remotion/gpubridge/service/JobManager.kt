package com.remotion.gpubridge.service

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.remotion.gpubridge.capture.FrameCaptureBackend
import com.remotion.gpubridge.capture.PixelCopyWebViewBackend
import com.remotion.gpubridge.capture.VirtualDisplayWebViewBackend
import com.remotion.gpubridge.encode.HardwareVideoEncoder
import com.remotion.gpubridge.model.BridgeJson
import com.remotion.gpubridge.model.JobStatus
import com.remotion.gpubridge.model.PreviewRequest
import com.remotion.gpubridge.model.RenderRequest
import com.remotion.gpubridge.storage.RenderOutputPublisher
import com.remotion.gpubridge.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.round

class RenderBusyException(message: String) : IllegalStateException(message)

object JobManager {

    private const val TAG = "JobManager"
    const val DEFAULT_PORT = 9797
    private const val PREFS_NAME = "remotion_gpu_bridge_prefs"
    private const val KEY_BRIDGE_TOKEN = "bridge_token"
    private const val MAX_LOG_LINES = 250
    private const val AUTO_MODE_FRAME0_TIMEOUT_MS = 5_000L
    private const val PROGRESS_EMIT_INTERVAL_MS = 80L

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobLock = Any()
    private val cancelRequested = AtomicBoolean(false)
    private val recentJobs = ConcurrentHashMap<String, JobStatus>()
    private val safeJobIdRegex = Regex("^[A-Za-z0-9._-]+$")

    private var activeRenderJob: Job? = null

    private val _statusFlow = MutableStateFlow(JobStatus())
    val statusFlow: StateFlow<JobStatus> = _statusFlow.asStateFlow()

    private val _previewUrlFlow = MutableStateFlow<String?>(null)
    val previewUrlFlow: StateFlow<String?> = _previewUrlFlow.asStateFlow()

    private val _previewTitleFlow = MutableStateFlow("Remotion Live Preview")
    val previewTitleFlow: StateFlow<String> = _previewTitleFlow.asStateFlow()

    private val _previewFullscreenFlow = MutableStateFlow(false)
    val previewFullscreenFlow: StateFlow<Boolean> = _previewFullscreenFlow.asStateFlow()

    private val _logsFlow = MutableStateFlow<List<String>>(emptyList())
    val logsFlow: StateFlow<List<String>> = _logsFlow.asStateFlow()

    private val _sseEventsFlow = MutableSharedFlow<Pair<String, String>>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val sseEventsFlow: SharedFlow<Pair<String, String>> = _sseEventsFlow.asSharedFlow()

    private val _serverRunningFlow = MutableStateFlow(false)
    val serverRunningFlow: StateFlow<Boolean> = _serverRunningFlow.asStateFlow()

    private val _activePortFlow = MutableStateFlow(DEFAULT_PORT)
    val activePortFlow: StateFlow<Int> = _activePortFlow.asStateFlow()

    fun getCurrentStatus(): JobStatus = _statusFlow.value

    fun getJobStatus(jobId: String?): JobStatus? {
        if (jobId.isNullOrBlank()) return _statusFlow.value
        val current = _statusFlow.value
        if (current.jobId == jobId) return current
        return recentJobs[jobId]
    }

    fun isBusy(): Boolean {
        val state = _statusFlow.value.state
        return state == "preparing" || state == "rendering" || state == "finalizing"
    }

    fun setServerRunning(running: Boolean, port: Int = DEFAULT_PORT) {
        _activePortFlow.value = port
        _serverRunningFlow.value = running
    }

    fun getBridgeToken(context: Context): String? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_BRIDGE_TOKEN, null)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun setBridgeToken(context: Context, token: String?) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            val cleaned = token?.trim()
            if (cleaned.isNullOrEmpty()) {
                remove(KEY_BRIDGE_TOKEN)
            } else {
                putString(KEY_BRIDGE_TOKEN, cleaned)
            }
        }.apply()
    }

    fun appendLog(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "[$stamp] $message"
        Log.i(TAG, message)
        synchronized(this) {
            val next = (_logsFlow.value + line).let { list ->
                if (list.size > MAX_LOG_LINES) list.takeLast(MAX_LOG_LINES) else list
            }
            _logsFlow.value = next
        }
    }

    fun getArtifactFile(context: Context, jobId: String): File? {
        if (jobId.isBlank() || jobId.contains("..") || !safeJobIdRegex.matches(jobId)) {
            return null
        }
        val rendersDir = File(context.applicationContext.cacheDir, "renders")
        val file = File(rendersDir, "$jobId.mp4")
        return if (file.exists() && file.isFile && file.length() > 0L) file else null
    }

    fun triggerPreview(context: Context, req: PreviewRequest) {
        _previewTitleFlow.value = req.title
        _previewFullscreenFlow.value = req.fullscreen
        _previewUrlFlow.value = req.url

        appendLog("Live preview -> ${req.url} (fullscreen=${req.fullscreen}, bringToFront=${req.bringToFront})")
        emitSse("preview.updated", BridgeJson.encodeToString(req))

        if (req.bringToFront) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_PREVIEW)
                putExtra(MainActivity.EXTRA_PREVIEW_URL, req.url)
                putExtra(MainActivity.EXTRA_PREVIEW_FULLSCREEN, req.fullscreen)
            }
            try {
                appCtx.startActivity(intent)
            } catch (t: Throwable) {
                appendLog("WARN: Could not foreground MainActivity for preview: ${t.message}")
            }
        }
    }

    fun submitRender(
        context: Context,
        req: RenderRequest,
        port: Int = _activePortFlow.value
    ): Pair<String, JobStatus> {
        val appContext = context.applicationContext

        synchronized(jobLock) {
            if (isBusy() || activeRenderJob?.isActive == true) {
                throw RenderBusyException(
                    "Another GPU render job (${_statusFlow.value.jobId ?: "active"}) is currently running"
                )
            }

            cancelRequested.set(false)
            val jobId = "job_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
            val rendersDir = File(appContext.cacheDir, "renders").apply { mkdirs() }
            val artifactFile = File(rendersDir, "$jobId.mp4")
            val downloadUrl = "http://127.0.0.1:$port/artifacts/$jobId"

            val initialStatus = JobStatus(
                ok = true,
                state = "preparing",
                jobId = jobId,
                compositionId = req.compositionId,
                frame = req.startFrame,
                startFrame = req.startFrame,
                totalFrames = req.totalFrames,
                pct = 0.0,
                fpsRate = 0.0,
                avgFrameMs = 0.0,
                elapsedSec = 0.0,
                etaSec = 0.0,
                captureBackend = null,
                outputPath = null,
                downloadUrl = downloadUrl,
                bytesWritten = 0L,
                error = null
            )

            updateStatus(initialStatus, emitEvent = "job.started")
            appendLog(
                "Queued $jobId [${req.compositionId}] ${req.width}x${req.height}@${req.fps}fps " +
                    "frames=${req.startFrame}..${req.startFrame + req.totalFrames - 1} mode=${req.captureMode}"
            )

            activeRenderJob = managerScope.launch {
                runRenderPipeline(appContext, jobId, req, artifactFile, downloadUrl)
            }

            return jobId to initialStatus
        }
    }

    fun cancelActiveJob(): JobStatus {
        val current = _statusFlow.value
        val jobToCancel: Job?
        synchronized(jobLock) {
            if (!isBusy() && activeRenderJob?.isActive != true) {
                return current
            }
            cancelRequested.set(true)
            jobToCancel = activeRenderJob
        }

        appendLog("Cancellation requested for ${current.jobId ?: "active job"}")
        jobToCancel?.cancel(CancellationException("Cancelled by user"))

        val cancelled = current.copy(
            ok = true,
            state = "cancelled",
            error = "Cancelled by user"
        )
        updateStatus(cancelled, emitEvent = "job.cancelled")
        return cancelled
    }

    private suspend fun runRenderPipeline(
        appContext: Context,
        jobId: String,
        req: RenderRequest,
        artifactFile: File,
        downloadUrl: String
    ) {
        var backend: FrameCaptureBackend? = null
        var encoder: HardwareVideoEncoder? = null
        val jobStartMs = SystemClock.elapsedRealtime()

        try {
            checkNotCancelled()

            val forceFallback = isForcePixelCopyMode(req.captureMode)
            val allowAutoFallback = isAutoCaptureMode(req.captureMode)

            encoder = HardwareVideoEncoder(artifactFile, req)
            appendLog(
                "Encoder ready: ${encoder.codecDisplayName} (hw=${encoder.isHardwareAccelerated}) " +
                    "${encoder.width}x${encoder.height}@${encoder.fps}fps"
            )

            val firstFrame = req.startFrame
            if (forceFallback) {
                val fb = PixelCopyWebViewBackend(appContext)
                backend = fb
                appendLog("Preparing Mode B (${fb.backendName})...")
                fb.prepare(req) { meta ->
                    appendLog("JS bridge ready (${fb.backendName}): ${meta.take(160)}")
                }
                checkNotCancelled()
                updateStatus(
                    _statusFlow.value.copy(
                        state = "rendering",
                        captureBackend = fb.backendName
                    ),
                    emitEvent = "job.progress"
                )
                fb.captureFrame(firstFrame, encoder)
            } else {
                val primary = VirtualDisplayWebViewBackend(appContext)
                backend = primary
                var frame0Captured = false

                try {
                    appendLog("Preparing Mode A (${primary.backendName})...")
                    primary.prepare(req) { meta ->
                        appendLog("JS bridge ready (${primary.backendName}): ${meta.take(160)}")
                    }
                    checkNotCancelled()
                    updateStatus(
                        _statusFlow.value.copy(
                            state = "rendering",
                            captureBackend = primary.backendName
                        ),
                        emitEvent = "job.progress"
                    )
                    if (allowAutoFallback) {
                        withTimeout(AUTO_MODE_FRAME0_TIMEOUT_MS) {
                            primary.captureFrame(firstFrame, encoder!!)
                        }
                    } else {
                        primary.captureFrame(firstFrame, encoder)
                    }
                    frame0Captured = true
                } catch (ce: CancellationException) {
                    if (cancelRequested.get() || !currentCoroutineContext().isActive) {
                        throw ce
                    }
                    if (!allowAutoFallback) {
                        throw ce
                    }
                    appendLog("Mode A Frame-0 timed out after 5s; falling back to Mode B PixelCopy")
                } catch (t: Throwable) {
                    if (!allowAutoFallback) {
                        throw t
                    }
                    appendLog("Mode A failed (${t.message}); falling back to Mode B PixelCopy")
                }

                if (!frame0Captured) {
                    checkNotCancelled()
                    try {
                        primary.release()
                    } catch (_: Throwable) {
                        // Ignore primary teardown errors
                    }
                    backend = null

                    // Reset encoder & temp MP4 cleanly before Mode B Frame 0
                    try {
                        encoder?.release()
                    } catch (_: Throwable) {
                        // Ignore
                    }
                    if (artifactFile.exists()) {
                        artifactFile.delete()
                    }
                    encoder = HardwareVideoEncoder(artifactFile, req)

                    val fallback = PixelCopyWebViewBackend(appContext)
                    backend = fallback
                    appendLog("Preparing Mode B (${fallback.backendName})...")
                    fallback.prepare(req) { meta ->
                        appendLog("JS bridge ready (${fallback.backendName}): ${meta.take(160)}")
                    }
                    checkNotCancelled()
                    updateStatus(
                        _statusFlow.value.copy(
                            state = "rendering",
                            captureBackend = fallback.backendName
                        ),
                        emitEvent = "job.progress"
                    )
                    fallback.captureFrame(firstFrame, encoder)
                }
            }

            val activeBackend = backend ?: throw IllegalStateException("No capture backend active")
            val activeEncoder = encoder ?: throw IllegalStateException("Encoder not initialized")

            val loopStartMs = SystemClock.elapsedRealtime()
            var lastEmitMs = 0L

            fun recordProgress(framesDone: Int, currentFrameIndex: Int, forceEmit: Boolean = false) {
                val nowMs = SystemClock.elapsedRealtime()
                val elapsedTotalMs = (nowMs - jobStartMs).coerceAtLeast(1L)
                val loopElapsedMs = (nowMs - loopStartMs).coerceAtLeast(1L)
                val effectiveMs = if (framesDone <= 1) elapsedTotalMs else loopElapsedMs
                val fpsRate = round2((framesDone * 1000.0) / effectiveMs)
                val avgFrameMs = round2(effectiveMs.toDouble() / framesDone)
                val remaining = (req.totalFrames - framesDone).coerceAtLeast(0)
                val etaSec = if (fpsRate > 0.01) round2(remaining / fpsRate) else 0.0
                val elapsedSec = round2(elapsedTotalMs / 1000.0)
                val pct = round2((framesDone * 100.0) / req.totalFrames)

                val updated = _statusFlow.value.copy(
                    ok = true,
                    state = "rendering",
                    frame = currentFrameIndex,
                    pct = pct,
                    fpsRate = fpsRate,
                    avgFrameMs = avgFrameMs,
                    elapsedSec = elapsedSec,
                    etaSec = etaSec,
                    captureBackend = activeBackend.backendName,
                    error = null
                )

                val shouldEmit = forceEmit ||
                    framesDone == 1 ||
                    framesDone == req.totalFrames ||
                    (nowMs - lastEmitMs) >= PROGRESS_EMIT_INTERVAL_MS

                if (shouldEmit) {
                    lastEmitMs = nowMs
                    updateStatus(updated, emitEvent = "job.progress")
                } else {
                    _statusFlow.value = updated
                    recentJobs[jobId] = updated
                }
            }

            // Record Frame 0 progress
            recordProgress(framesDone = 1, currentFrameIndex = firstFrame, forceEmit = true)

            // Capture remaining frames: startFrame + 1 .. startFrame + totalFrames - 1
            for (offset in 1 until req.totalFrames) {
                checkNotCancelled()
                val frameIndex = req.startFrame + offset
                activeBackend.captureFrame(frameIndex, activeEncoder)
                recordProgress(framesDone = offset + 1, currentFrameIndex = frameIndex)
            }

            checkNotCancelled()

            // Finalize MP4 muxer & publish to MediaStore/Downloads
            updateStatus(
                _statusFlow.value.copy(
                    state = "finalizing",
                    pct = 99.5
                ),
                emitEvent = "job.progress"
            )
            appendLog("Finalizing MP4 muxer for $jobId...")

            activeEncoder.finish()
            activeEncoder.release()
            encoder = null

            val published = RenderOutputPublisher.publish(appContext, artifactFile, req.outputFilename)
            val totalElapsedSec = round2(((SystemClock.elapsedRealtime() - jobStartMs).coerceAtLeast(1L)) / 1000.0)
            val finalFps = round2(req.totalFrames / totalElapsedSec.coerceAtLeast(0.01))

            val completed = _statusFlow.value.copy(
                ok = true,
                state = "completed",
                frame = req.startFrame + req.totalFrames - 1,
                pct = 100.0,
                fpsRate = finalFps,
                elapsedSec = totalElapsedSec,
                etaSec = 0.0,
                outputPath = published.displayPath,
                downloadUrl = downloadUrl,
                bytesWritten = published.bytesWritten,
                error = null
            )
            updateStatus(completed, emitEvent = "job.completed")
            appendLog(
                "Completed $jobId in ${totalElapsedSec}s (${finalFps} fps) -> " +
                    "${published.displayPath} (${published.bytesWritten} bytes)"
            )
        } catch (ce: CancellationException) {
            appendLog("Render $jobId cancelled")
            try {
                encoder?.release()
            } catch (_: Throwable) {
                // Ignore
            }
            encoder = null
            if (artifactFile.exists()) {
                artifactFile.delete()
            }
            val cancelled = _statusFlow.value.copy(
                ok = true,
                state = "cancelled",
                error = "Cancelled by user"
            )
            updateStatus(cancelled, emitEvent = "job.cancelled")
        } catch (t: Throwable) {
            val message = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            appendLog("ERROR [$jobId]: $message")
            Log.e(TAG, "Render job $jobId failed", t)
            try {
                encoder?.release()
            } catch (_: Throwable) {
                // Ignore
            }
            encoder = null
            val failed = _statusFlow.value.copy(
                ok = false,
                state = "failed",
                error = message
            )
            updateStatus(failed, emitEvent = "job.failed")
        } finally {
            try {
                backend?.release()
            } catch (t: Throwable) {
                Log.w(TAG, "Backend release error: ${t.message}")
            }
            try {
                encoder?.release()
            } catch (t: Throwable) {
                Log.w(TAG, "Encoder release error: ${t.message}")
            }
            synchronized(jobLock) {
                activeRenderJob = null
            }
        }
    }

    private suspend fun checkNotCancelled() {
        if (cancelRequested.get() || !currentCoroutineContext().isActive) {
            throw CancellationException("Render cancelled")
        }
    }

    private fun updateStatus(status: JobStatus, emitEvent: String? = null) {
        _statusFlow.value = status
        status.jobId?.let { recentJobs[it] = status }
        if (emitEvent != null) {
            emitSse(emitEvent, BridgeJson.encodeToString(status))
        }
    }

    private fun emitSse(eventName: String, jsonPayload: String) {
        _sseEventsFlow.tryEmit(eventName to jsonPayload)
    }

    internal fun isForcePixelCopyMode(rawMode: String?): Boolean {
        return when (rawMode?.trim()?.lowercase(Locale.US)) {
            "pixel_copy", "pixelcopy", "fallback", "mode_b" -> true
            else -> false
        }
    }

    internal fun isAutoCaptureMode(rawMode: String?): Boolean {
        val norm = rawMode?.trim()?.lowercase(Locale.US)
        return norm.isNullOrEmpty() || norm == "auto"
    }

    private fun round2(value: Double): Double = round(value * 100.0) / 100.0
}
