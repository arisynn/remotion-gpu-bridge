package com.remotion.gpubridge

import com.remotion.gpubridge.encode.HardwareVideoEncoder
import com.remotion.gpubridge.model.BridgeJson
import com.remotion.gpubridge.model.CacheDeleteResponse
import com.remotion.gpubridge.model.JobStatus
import com.remotion.gpubridge.model.PreviewRequest
import com.remotion.gpubridge.model.PublishRequest
import com.remotion.gpubridge.model.PublishResponse
import com.remotion.gpubridge.model.RenderRequest
import com.remotion.gpubridge.preview.NativeGpuPreviewEngine
import com.remotion.gpubridge.server.LocalHttpServer
import com.remotion.gpubridge.service.JobManager
import com.remotion.gpubridge.storage.RenderOutputPublisher
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeModelsTest {

    @Test
    fun renderRequest_roundTripSerialization_preservesFieldsAndDefaults() {
        val raw = """{"url":"http://127.0.0.1:3000/render","width":1080,"height":1920,"fps":60,"totalFrames":300,"unknownFutureField":123}"""
        val decoded = BridgeJson.decodeFromString<RenderRequest>(raw)

        assertEquals("http://127.0.0.1:3000/render", decoded.url)
        assertEquals("Main", decoded.compositionId)
        assertEquals(1080, decoded.width)
        assertEquals(1920, decoded.height)
        assertEquals(60, decoded.fps)
        assertEquals(0, decoded.startFrame)
        assertEquals(300, decoded.totalFrames)
        assertEquals("h264", decoded.codec)
        assertEquals(14_000_000, decoded.bitrate)
        assertEquals("auto", decoded.captureMode)
        assertEquals(1.0f, decoded.deviceScaleFactor, 0.0001f)
        assertEquals(15_000L, decoded.timeoutPerFrameMs)
        assertEquals("remotion_gpu_render.mp4", decoded.outputFilename)

        val encoded = BridgeJson.encodeToString(decoded)
        val roundTrip = BridgeJson.decodeFromString<RenderRequest>(encoded)
        assertEquals(decoded, roundTrip)
    }

    @Test
    fun previewRequest_roundTripSerialization_worksWithDefaultsAndOverrides() {
        val minimal = BridgeJson.decodeFromString<PreviewRequest>("""{"url":"http://127.0.0.1:3000"}""")
        assertEquals("http://127.0.0.1:3000", minimal.url)
        assertEquals("Remotion Live Preview", minimal.title)
        assertEquals(720, minimal.width)
        assertEquals(1280, minimal.height)
        assertTrue(minimal.fullscreen)
        assertTrue(minimal.bringToFront)

        val custom = PreviewRequest(
            url = "http://127.0.0.1:3000/?comp=Hero",
            title = "Hero Preview",
            width = 1920,
            height = 1080,
            fullscreen = false,
            bringToFront = false
        )
        val json = BridgeJson.encodeToString(custom)
        val parsed = BridgeJson.decodeFromString<PreviewRequest>(json)
        assertEquals(custom, parsed)
        assertFalse(parsed.fullscreen)
        assertFalse(parsed.bringToFront)
    }

    @Test
    fun jobStatus_serializationIncludesProgressAndOutputFields() {
        val idle = JobStatus()
        assertTrue(idle.ok)
        assertEquals("idle", idle.state)
        assertNull(idle.jobId)

        val active = JobStatus(
            ok = true,
            state = "rendering",
            jobId = "job_2026_001",
            compositionId = "JedakJeduk",
            frame = 430,
            startFrame = 0,
            totalFrames = 1025,
            pct = 41.95,
            fpsRate = 28.4,
            avgFrameMs = 35.2,
            elapsedSec = 15.14,
            etaSec = 20.95,
            captureBackend = "virtual_display_oes",
            outputPath = "/sdcard/Download/RemotionGPU/jedak.mp4",
            downloadUrl = "http://127.0.0.1:9797/artifacts/job_2026_001",
            bytesWritten = 12_345_678L,
            error = null
        )
        val json = BridgeJson.encodeToString(active)
        assertTrue(json.contains("\"state\":\"rendering\""))
        assertTrue(json.contains("\"jobId\":\"job_2026_001\""))
        assertTrue(json.contains("\"captureBackend\":\"virtual_display_oes\""))

        val decoded = BridgeJson.decodeFromString<JobStatus>(json)
        assertEquals(active, decoded)
    }

    @Test
    fun finalVideoReadyCanBeReportedBeforeGalleryPublication() {
        val status = JobStatus(state = "completed", finalVideoReady = true)
        val roundTrip = BridgeJson.decodeFromString<JobStatus>(BridgeJson.encodeToString(status))
        assertTrue(roundTrip.finalVideoReady)
        assertFalse(roundTrip.publishedToGallery)
        val oldStatus = BridgeJson.decodeFromString<JobStatus>("""{"state":"completed"}""")
        assertFalse(oldStatus.finalVideoReady)
    }

    @Test
    fun presentationTimeMath_hasZeroCumulativeDriftAtStandardFrameRates() {
        fun ptsNs(frameIndex: Long, fps: Int): Long = (frameIndex * 1_000_000_000L) / fps.toLong()

        // 60 fps: exact 1 second at frame 60, exact 10 seconds at frame 600, exact 1 hour at frame 216,000
        assertEquals(0L, ptsNs(0L, 60))
        assertEquals(16_666_666L, ptsNs(1L, 60))
        assertEquals(1_000_000_000L, ptsNs(60L, 60))
        assertEquals(10_000_000_000L, ptsNs(600L, 60))
        assertEquals(3_600_000_000_000L, ptsNs(216_000L, 60))

        // 30 fps & 24 fps exact integer seconds
        assertEquals(1_000_000_000L, ptsNs(30L, 30))
        assertEquals(1_000_000_000L, ptsNs(24L, 24))

        // Monotonicity check over 10,000 frames at 60 fps
        var prev = -1L
        for (i in 0L until 10_000L) {
            val cur = ptsNs(i, 60)
            assertTrue("PTS must be strictly increasing at frame $i", cur > prev)
            prev = cur
        }
    }

    @Test
    fun encoderRanking_prefersGeneralHardwareCodec2OverOmaxAndSpecialized() {
        val candidates = listOf(
            "c2.android.avc.encoder" to false,
            "OMX.qcom.video.encoder.avc" to true,
            "c2.qti.avc.encoder.cq" to true,
            "c2.qti.avc.encoder.hdr" to true,
            "c2.qti.avc.encoder" to true
        )
        val winner = candidates.maxByOrNull { (name, hw) ->
            HardwareVideoEncoder.rankEncoderCandidate(name, hw)
        }?.first
        assertEquals("c2.qti.avc.encoder", winner)
    }

    @Test
    fun outputPublisher_sanitizesUnsafeFilenames() {
        assertEquals("hello_world.mp4", RenderOutputPublisher.sanitizeFilename("../dir/hello world"))
        assertEquals("clip-01.MP4", RenderOutputPublisher.sanitizeFilename("clip-01.MP4"))
        assertEquals("clip-02.mp4", RenderOutputPublisher.sanitizeFilename("clip-02.mp4"))
    }

    @Test
    fun captureMode_pixelCopyAliases_triggerForceFallback() {
        assertTrue(JobManager.isForcePixelCopyMode("pixel_copy"))
        assertTrue(JobManager.isForcePixelCopyMode("pixelcopy"))
        assertTrue(JobManager.isForcePixelCopyMode("PIXEL_COPY"))
        assertTrue(JobManager.isForcePixelCopyMode("fallback"))
        assertTrue(JobManager.isForcePixelCopyMode("mode_b"))

        assertFalse(JobManager.isForcePixelCopyMode("auto"))
        assertFalse(JobManager.isForcePixelCopyMode("virtual_display"))
        assertFalse(JobManager.isForcePixelCopyMode(null))

        assertTrue(JobManager.isAutoCaptureMode("auto"))
        assertTrue(JobManager.isAutoCaptureMode(""))
        assertFalse(JobManager.isAutoCaptureMode("virtual_display"))
        assertFalse(JobManager.isAutoCaptureMode("pixel_copy"))
    }

    @Test
    fun corsOriginValidation_allowsStrictLoopbackAndRejectsSpoofedSuffixes() {
        assertTrue(LocalHttpServer.isLoopbackOrigin("http://127.0.0.1"))
        assertTrue(LocalHttpServer.isLoopbackOrigin("http://127.0.0.1:3001"))
        assertTrue(LocalHttpServer.isLoopbackOrigin("http://localhost"))
        assertTrue(LocalHttpServer.isLoopbackOrigin("http://localhost:9797"))

        assertFalse(LocalHttpServer.isLoopbackOrigin("http://localhost.evil.com"))
        assertFalse(LocalHttpServer.isLoopbackOrigin("http://127.0.0.1.evil.com"))
        assertFalse(LocalHttpServer.isLoopbackOrigin("http://localhost@evil.com"))
        assertFalse(LocalHttpServer.isLoopbackOrigin("http://localhost:99999"))
        assertFalse(LocalHttpServer.isLoopbackOrigin("http://localhost:0"))
        assertFalse(LocalHttpServer.isLoopbackOrigin("https://evil.com"))
        assertFalse(LocalHttpServer.isLoopbackOrigin(""))
        assertFalse(LocalHttpServer.isLoopbackOrigin(null))
    }

    @Test
    fun renderRequest_publishToGallery_defaultsTrueAndHonorsFalse() {
        val defaultReq = BridgeJson.decodeFromString<RenderRequest>(
            """{"url":"http://127.0.0.1:3001/render-bridge"}"""
        )
        assertTrue(defaultReq.publishToGallery)

        val audioStagedReq = BridgeJson.decodeFromString<RenderRequest>(
            """{"url":"http://127.0.0.1:3001/render-bridge","publishToGallery":false}"""
        )
        assertFalse(audioStagedReq.publishToGallery)
    }

    @Test
    fun publishAndCacheModels_roundTripAndNormalizeSharedPaths() {
        val pubReq = BridgeJson.decodeFromString<PublishRequest>(
            """{"filePath":"/storage/emulated/0/Download/Remotion_Renders/final.mp4","filename":"final.mp4","hasAudio":true}"""
        )
        assertEquals("/storage/emulated/0/Download/Remotion_Renders/final.mp4", pubReq.filePath)
        assertTrue(pubReq.hasAudio)

        val pubResp = PublishResponse(
            ok = true,
            jobId = "job_42",
            publishedToGallery = true,
            outputPath = "Download/Remotion_Renders/final.mp4",
            contentUri = "content://media/external/video/media/99",
            bytesWritten = 28_700_000L,
            hasAudio = true
        )
        val decodedPub = BridgeJson.decodeFromString<PublishResponse>(BridgeJson.encodeToString(pubResp))
        assertEquals(pubResp, decodedPub)

        val delResp = CacheDeleteResponse(ok = true, jobId = "job_42", deletedFiles = 1, freedBytes = 28_270_000L)
        val decodedDel = BridgeJson.decodeFromString<CacheDeleteResponse>(BridgeJson.encodeToString(delResp))
        assertEquals(delResp, decodedDel)

        assertEquals(
            "/storage/emulated/0/Download/Remotion_Renders/test.mp4",
            RenderOutputPublisher.normalizeSharedStoragePath("/sdcard/Download/Remotion_Renders/test.mp4")
        )
        assertNull(RenderOutputPublisher.normalizeSharedStoragePath("/data/data/com.termux/files/home/test.mp4"))
        assertNull(RenderOutputPublisher.normalizeSharedStoragePath("/storage/emulated/0/../etc/passwd"))
        assertEquals(
            "Download/Remotion_Renders/test.mp4",
            RenderOutputPublisher.toFriendlyDisplayPath("/storage/emulated/0/Download/Remotion_Renders/test.mp4")
        )
    }

    @Test
    fun jobManager_clearSession_resetsStatusAndLogs() {
        JobManager.appendLog("Log uji coba sementara")
        assertTrue(JobManager.logsFlow.value.isNotEmpty())

        assertTrue(JobManager.clearSession())
        assertEquals("idle", JobManager.getCurrentStatus().state)
        assertNull(JobManager.getCurrentStatus().jobId)
        assertTrue(JobManager.logsFlow.value.isEmpty())
        assertTrue(JobManager.historyFlow.value.isEmpty())
    }

    @Test
    fun nativePreviewEngine_normalizesAnyPreviewUrlToRenderBridgeEndpoint() {
        val (origin1, bridge1, comp1) = NativeGpuPreviewEngine.normalizePreviewEndpoint(
            "http://127.0.0.1:3000/preview-player?comp=Hero"
        )
        assertEquals("http://127.0.0.1:3000", origin1)
        assertEquals("http://127.0.0.1:3000/render-bridge?mode=preview&comp=Hero", bridge1)
        assertEquals("Hero", comp1)

        val (origin2, bridge2, comp2) = NativeGpuPreviewEngine.normalizePreviewEndpoint(
            "127.0.0.1:3001",
            explicitCompId = "JedakJeduk"
        )
        assertEquals("http://127.0.0.1:3001", origin2)
        assertEquals("http://127.0.0.1:3001/render-bridge?mode=preview&comp=JedakJeduk", bridge2)
        assertEquals("JedakJeduk", comp2)
    }
}
