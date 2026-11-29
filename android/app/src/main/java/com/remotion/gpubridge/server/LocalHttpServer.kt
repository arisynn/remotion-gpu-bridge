package com.remotion.gpubridge.server

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.remotion.gpubridge.BuildConfig
import com.remotion.gpubridge.device.HardwareProbe
import com.remotion.gpubridge.model.BridgeJson
import com.remotion.gpubridge.model.JobStatus
import com.remotion.gpubridge.model.PreviewRequest
import com.remotion.gpubridge.model.PublishRequest
import com.remotion.gpubridge.model.RenderRequest
import com.remotion.gpubridge.service.JobManager
import com.remotion.gpubridge.service.RenderBusyException
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

class LocalHttpServer(
    private val context: Context,
    val listenPort: Int = JobManager.DEFAULT_PORT
) : NanoHTTPD(LOOPBACK_HOST, listenPort) {

    private val startedElapsedMs: Long = SystemClock.elapsedRealtime()
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeSseStreams = ConcurrentHashMap.newKeySet<PipedOutputStream>()

    override fun stop() {
        for (out in activeSseStreams) {
            try {
                out.close()
            } catch (_: Throwable) {
                // Ignore
            }
        }
        activeSseStreams.clear()
        serverScope.cancel()
        super.stop()
    }

    override fun serve(session: IHTTPSession): Response {
        val method = session.method
        val uri = normalizePath(session.uri)

        if (!isLoopbackHostHeader(session.headers["host"])) {
            Log.w(TAG, "Blocked non-loopback Host header: ${session.headers["host"]}")
            return jsonError(
                Response.Status.FORBIDDEN,
                "Forbidden: DNS rebinding protection rejected Host header"
            )
        }

        if (method == Method.OPTIONS) {
            return withLoopbackCors(
                newFixedLengthResponse(Response.Status.NO_CONTENT, MIME_PLAINTEXT, ""),
                session
            )
        }

        val configuredToken = JobManager.getBridgeToken(context)
        val authRequired = !configuredToken.isNullOrBlank()

        if (method == Method.GET && uri == "/health") {
            val status = JobManager.getCurrentStatus()
            val uptimeSec = ((SystemClock.elapsedRealtime() - startedElapsedMs) / 1000L).coerceAtLeast(0L)
            val payload = HealthResponse(
                ok = true,
                service = "remotion-gpu-bridge",
                version = BuildConfig.VERSION_NAME,
                protocolVersion = PROTOCOL_VERSION,
                state = status.state,
                uptimeSec = uptimeSec,
                developer = "Karisyono",
                instagram = "@kryn.yon",
                github = "arisynn/remotion-gpu-bridge",
                authRequired = authRequired
            )
            return withLoopbackCors(
                jsonOk(Response.Status.OK, BridgeJson.encodeToString(payload)),
                session
            )
        }

        if (authRequired) {
            val headerToken = session.headers["x-bridge-token"]?.trim()
            val queryToken = session.parameters["token"]?.firstOrNull()?.trim()
            val supplied = headerToken?.takeIf { it.isNotEmpty() } ?: queryToken
            if (supplied != configuredToken) {
                return withLoopbackCors(
                    jsonError(Response.Status.UNAUTHORIZED, "Unauthorized: missing or invalid X-Bridge-Token"),
                    session
                )
            }
        }

        return try {
            val response = routeRequest(session, method, uri)
            withLoopbackCors(response, session)
        } catch (busy: RenderBusyException) {
            withLoopbackCors(
                jsonError(Response.Status.CONFLICT, busy.message ?: "Another render job is currently active"),
                session
            )
        } catch (iae: IllegalArgumentException) {
            withLoopbackCors(
                jsonError(Response.Status.BAD_REQUEST, iae.message ?: "Invalid request"),
                session
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Unhandled HTTP error on $method $uri", t)
            withLoopbackCors(
                jsonError(Response.Status.INTERNAL_ERROR, t.message ?: "Internal bridge server error"),
                session
            )
        }
    }

    private fun routeRequest(session: IHTTPSession, method: Method, uri: String): Response {
        // GET /device
        if (method == Method.GET && uri == "/device") {
            val info = HardwareProbe.probe(context)
            return jsonOk(Response.Status.OK, BridgeJson.encodeToString(info))
        }

        // POST /preview
        if (method == Method.POST && uri == "/preview") {
            val body = readJsonBody(session)
            val req = try {
                BridgeJson.decodeFromString<PreviewRequest>(body)
            } catch (t: Throwable) {
                throw IllegalArgumentException("Invalid PreviewRequest JSON: ${t.message}")
            }
            if (req.url.isBlank()) {
                throw IllegalArgumentException("PreviewRequest.url must not be blank")
            }
            JobManager.triggerPreview(context, req)
            val resp = PreviewAckResponse(
                ok = true,
                url = req.url,
                title = req.title,
                fullscreen = req.fullscreen,
                bringToFront = req.bringToFront
            )
            return jsonOk(Response.Status.OK, BridgeJson.encodeToString(resp))
        }

        // POST /render
        if (method == Method.POST && uri == "/render") {
            val body = readJsonBody(session)
            val req = try {
                BridgeJson.decodeFromString<RenderRequest>(body)
            } catch (t: Throwable) {
                throw IllegalArgumentException("Invalid RenderRequest JSON: ${t.message}")
            }
            validateRenderRequest(req)
            val (jobId, status) = JobManager.submitRender(context, req, listenPort)
            val resp = RenderAcceptedResponse(
                ok = true,
                jobId = jobId,
                state = status.state,
                outputPath = status.outputPath,
                downloadUrl = status.downloadUrl ?: "http://$LOOPBACK_HOST:$listenPort/artifacts/$jobId",
                status = status
            )
            return jsonOk(Response.Status.ACCEPTED, BridgeJson.encodeToString(resp))
        }

        // GET /status
        if (method == Method.GET && uri == "/status") {
            val status = JobManager.getCurrentStatus()
            return jsonOk(Response.Status.OK, BridgeJson.encodeToString(status))
        }

        // POST /cancel
        if (method == Method.POST && uri == "/cancel") {
            val status = JobManager.cancelActiveJob()
            return jsonOk(Response.Status.OK, BridgeJson.encodeToString(status))
        }

        // GET /events (Server-Sent Events)
        if (method == Method.GET && uri == "/events") {
            return createSseResponse()
        }

        // GET /artifacts/{jobId}
        if (method == Method.GET && uri.startsWith("/artifacts/")) {
            val jobId = uri.removePrefix("/artifacts/").substringBefore('/').trim()
            return serveArtifact(jobId)
        }

        // /jobs/{id}, /jobs/{id}/cancel, /jobs/{id}/output.mp4, /jobs/{id}/publish, /jobs/{id}/cache
        // /render/{id}/output, /render/{id}/publish, /render/{id}/cache
        if (uri.startsWith("/jobs/") || uri.startsWith("/render/")) {
            val isRenderPrefix = uri.startsWith("/render/")
            val rest = if (isRenderPrefix) uri.removePrefix("/render/") else uri.removePrefix("/jobs/")
            val parts = rest.split('/').filter { it.isNotEmpty() }
            if (parts.isEmpty()) {
                return jsonError(Response.Status.NOT_FOUND, "Job ID missing")
            }
            val jobId = parts[0]

            if (!isRenderPrefix && parts.size == 1 && method == Method.GET) {
                val status = JobManager.getJobStatus(jobId)
                    ?: return jsonError(Response.Status.NOT_FOUND, "Unknown jobId: $jobId")
                return jsonOk(Response.Status.OK, BridgeJson.encodeToString(status))
            }

            if (parts.size == 2 && parts[1] == "cancel" && method == Method.POST) {
                val activeId = JobManager.getCurrentStatus().jobId
                if (activeId != null && activeId != jobId) {
                    val existing = JobManager.getJobStatus(jobId)
                        ?: return jsonError(Response.Status.NOT_FOUND, "Unknown jobId: $jobId")
                    return jsonOk(Response.Status.OK, BridgeJson.encodeToString(existing))
                }
                val status = JobManager.cancelActiveJob()
                return jsonOk(Response.Status.OK, BridgeJson.encodeToString(status))
            }

            if (parts.size == 2 && (parts[1] == "output.mp4" || parts[1] == "output") && method == Method.GET) {
                return serveArtifact(jobId)
            }

            if (parts.size == 2 && parts[1] == "publish" && method == Method.POST) {
                return handlePublishFinal(session, jobId)
            }

            if (parts.size == 2 && parts[1] == "cache" && method == Method.DELETE) {
                val deleted = JobManager.deleteJobCache(context, jobId)
                return jsonOk(Response.Status.OK, BridgeJson.encodeToString(deleted))
            }
        }

        return jsonError(Response.Status.NOT_FOUND, "Route not found: $method $uri")
    }

    private fun handlePublishFinal(session: IHTTPSession, jobId: String): Response {
        if (!JobManager.isValidJobId(jobId)) {
            throw IllegalArgumentException("Invalid jobId: $jobId")
        }
        val contentType = session.headers["content-type"]?.lowercase().orEmpty()
        val isJson = contentType.contains("application/json") || contentType.isBlank()

        if (isJson) {
            val body = readJsonBody(session)
            val req = try {
                BridgeJson.decodeFromString<PublishRequest>(body)
            } catch (t: Throwable) {
                throw IllegalArgumentException("Invalid PublishRequest JSON: ${t.message}")
            }
            val filePath = req.filePath?.trim().orEmpty()
            if (filePath.isEmpty()) {
                throw IllegalArgumentException("PublishRequest.filePath must not be blank for JSON publish")
            }
            val result = JobManager.publishFinalFromSharedPath(
                context = context,
                jobId = jobId,
                filePath = filePath,
                desiredFilename = req.filename,
                hasAudio = req.hasAudio
            )
            return jsonOk(Response.Status.OK, BridgeJson.encodeToString(result))
        }

        // Binary video/mp4 or application/octet-stream upload: stream directly to disk in 64KB chunks
        val contentLength = session.headers["content-length"]?.trim()?.toLongOrNull() ?: -1L
        if (contentLength <= 0L) {
            throw IllegalArgumentException("Missing or invalid Content-Length for binary MP4 publish")
        }

        val queryFilename = session.parameters["filename"]?.firstOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "remotion_gpu_${jobId}.mp4"
        val hasAudioParam = session.parameters["hasAudio"]?.firstOrNull()?.trim()?.lowercase()
        val hasAudio = hasAudioParam != "0" && hasAudioParam != "false"

        val rendersDir = JobManager.getSafeRendersCacheDir(context)
        val stagedFile = File(rendersDir, "${jobId}_upload_final.mp4")

        try {
            val input = session.inputStream
            val buffer = ByteArray(64 * 1024)
            var remaining = contentLength
            FileOutputStream(stagedFile).use { out ->
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    remaining -= read
                }
                out.flush()
            }
            if (!stagedFile.exists() || stagedFile.length() == 0L) {
                throw IllegalArgumentException("Uploaded MP4 payload was empty")
            }

            val result = JobManager.publishFinalFromUploadedFile(
                context = context,
                jobId = jobId,
                uploadedFile = stagedFile,
                desiredFilename = queryFilename,
                hasAudio = hasAudio
            )
            return jsonOk(Response.Status.OK, BridgeJson.encodeToString(result))
        } finally {
            try {
                if (stagedFile.exists()) stagedFile.delete()
            } catch (_: Throwable) {
                // Ignore cleanup error
            }
        }
    }

    private fun validateRenderRequest(req: RenderRequest) {
        if (req.url.isBlank()) {
            throw IllegalArgumentException("RenderRequest.url must not be blank")
        }
        if (req.width < 16 || req.width % 2 != 0) {
            throw IllegalArgumentException("RenderRequest.width must be an even integer >= 16 (got ${req.width})")
        }
        if (req.height < 16 || req.height % 2 != 0) {
            throw IllegalArgumentException("RenderRequest.height must be an even integer >= 16 (got ${req.height})")
        }
        if (req.fps !in 1..240) {
            throw IllegalArgumentException("RenderRequest.fps must be in 1..240 (got ${req.fps})")
        }
        if (req.totalFrames <= 0) {
            throw IllegalArgumentException("RenderRequest.totalFrames must be > 0 (got ${req.totalFrames})")
        }
        if (req.startFrame < 0) {
            throw IllegalArgumentException("RenderRequest.startFrame must be >= 0 (got ${req.startFrame})")
        }
    }

    private fun serveArtifact(jobId: String): Response {
        val file = JobManager.getArtifactFile(context, jobId)
            ?: return jsonError(Response.Status.NOT_FOUND, "Render artifact not found for jobId: $jobId")

        val stream = FileInputStream(file)
        val resp = newFixedLengthResponse(Response.Status.OK, "video/mp4", stream, file.length())
        resp.addHeader("Content-Disposition", "attachment; filename=\"${file.name}\"")
        resp.addHeader("Accept-Ranges", "none")
        return resp
    }

    private fun createSseResponse(): Response {
        val pipedIn = PipedInputStream(64 * 1024)
        val pipedOut = PipedOutputStream(pipedIn)
        activeSseStreams.add(pipedOut)

        serverScope.launch {
            val writeLock = Any()

            fun writeEvent(eventName: String, jsonPayload: String): Boolean {
                val frame = "event: $eventName\ndata: $jsonPayload\n\n"
                return synchronized(writeLock) {
                    try {
                        pipedOut.write(frame.toByteArray(StandardCharsets.UTF_8))
                        pipedOut.flush()
                        true
                    } catch (_: IOException) {
                        false
                    }
                }
            }

            try {
                // Send immediate snapshot so SSE subscribers know current state right away
                val snapshot = BridgeJson.encodeToString(JobManager.getCurrentStatus())
                if (!writeEvent("status.snapshot", snapshot)) {
                    return@launch
                }

                val heartbeatJob = launch {
                    while (isActive) {
                        delay(15_000L)
                        val hb = """{"ok":true,"ts":${System.currentTimeMillis()}}"""
                        if (!writeEvent("heartbeat", hb)) {
                            cancel()
                            break
                        }
                    }
                }

                try {
                    JobManager.sseEventsFlow.collect { (eventName, payload) ->
                        if (!writeEvent(eventName, payload)) {
                            throw IOException("SSE client disconnected")
                        }
                    }
                } finally {
                    heartbeatJob.cancel()
                }
            } catch (_: IOException) {
                // Client disconnected normally
            } finally {
                activeSseStreams.remove(pipedOut)
                try {
                    pipedOut.close()
                } catch (_: Throwable) {
                    // Ignore
                }
            }
        }

        val response = newChunkedResponse(Response.Status.OK, "text/event-stream", pipedIn)
        response.addHeader("Cache-Control", "no-cache")
        response.addHeader("Connection", "keep-alive")
        response.addHeader("X-Accel-Buffering", "no")
        return response
    }

    private fun readJsonBody(session: IHTTPSession): String {
        val bodyMap = HashMap<String, String>()
        session.parseBody(bodyMap)
        val raw = bodyMap["postData"]?.trim().orEmpty()
        if (raw.isEmpty()) {
            throw IllegalArgumentException("Request body must be valid JSON")
        }
        return raw
    }

    private fun isLoopbackHostHeader(rawHost: String?): Boolean {
        if (rawHost.isNullOrBlank()) return false
        val trimmed = rawHost.trim().lowercase()
        val colonIdx = trimmed.indexOf(':')
        val hostPart: String
        if (colonIdx >= 0) {
            hostPart = trimmed.substring(0, colonIdx)
            val portPart = trimmed.substring(colonIdx + 1)
            if (portPart.isEmpty() || !portPart.all { it.isDigit() }) {
                return false
            }
        } else {
            hostPart = trimmed
        }
        return hostPart == "127.0.0.1" || hostPart == "localhost"
    }

    private fun normalizePath(rawUri: String?): String {
        if (rawUri.isNullOrBlank()) return "/"
        val cleaned = rawUri.substringBefore('?').trim()
        return if (cleaned.length > 1 && cleaned.endsWith('/')) {
            cleaned.dropLast(1)
        } else {
            cleaned
        }
    }

    private fun withLoopbackCors(response: Response, session: IHTTPSession): Response {
        val origin = session.headers["origin"]
        if (isLoopbackOrigin(origin)) {
            response.addHeader("Access-Control-Allow-Origin", origin!!.trim())
            response.addHeader("Vary", "Origin")
        }
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
        response.addHeader("Access-Control-Allow-Headers", "Content-Type, X-Bridge-Token")
        return response
    }

    private fun jsonOk(status: Response.IStatus, json: String): Response {
        return newFixedLengthResponse(status, MIME_JSON, json)
    }

    private fun jsonError(status: Response.IStatus, message: String): Response {
        val payload = BridgeJson.encodeToString(ErrorResponse(ok = false, error = message))
        return newFixedLengthResponse(status, MIME_JSON, payload)
    }

    @Serializable
    private data class HealthResponse(
        val ok: Boolean,
        val service: String,
        val version: String,
        val protocolVersion: String,
        val state: String,
        val uptimeSec: Long,
        val developer: String,
        val instagram: String,
        val github: String,
        val authRequired: Boolean
    )

    @Serializable
    private data class PreviewAckResponse(
        val ok: Boolean,
        val url: String,
        val title: String,
        val fullscreen: Boolean,
        val bringToFront: Boolean
    )

    @Serializable
    private data class RenderAcceptedResponse(
        val ok: Boolean,
        val jobId: String,
        val state: String,
        val outputPath: String? = null,
        val downloadUrl: String,
        val status: JobStatus
    )

    @Serializable
    private data class ErrorResponse(
        val ok: Boolean = false,
        val error: String
    )

    companion object {
        private const val TAG = "LocalHttpServer"
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val MIME_JSON = "application/json; charset=utf-8"
        private const val PROTOCOL_VERSION = "1.0"
        private val LOOPBACK_ORIGIN_REGEX = Regex("^http://(127\\.0\\.0\\.1|localhost)(:\\d{1,5})?$")

        /**
         * Strictly validates loopback-only CORS origins (`http://127.0.0.1[:port]` or
         * `http://localhost[:port]`), rejecting suffix-spoofed domains like `http://localhost.evil.com`.
         */
        internal fun isLoopbackOrigin(rawOrigin: String?): Boolean {
            if (rawOrigin.isNullOrBlank()) return false
            val trimmed = rawOrigin.trim().lowercase()
            val match = LOOPBACK_ORIGIN_REGEX.matchEntire(trimmed) ?: return false
            val portGroup = match.groupValues[2]
            if (portGroup.isNotEmpty()) {
                val port = portGroup.removePrefix(":").toIntOrNull() ?: return false
                if (port !in 1..65535) return false
            }
            return true
        }
    }
}
