package com.remotion.gpubridge.encode

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.util.Log
import android.view.Surface
import com.remotion.gpubridge.device.HardwareProbe
import com.remotion.gpubridge.model.RenderRequest
import java.io.File

/**
 * Hardware-accelerated H.264/HEVC video encoder backed by MediaCodec Surface input,
 * EglEncoderCore, and MediaMuxer. Produces constant-frame-rate BT.709 Limited SDR MP4 files
 * with zero B-frame reordering latency.
 */
class HardwareVideoEncoder(
    val outputFile: File,
    width: Int,
    height: Int,
    val fps: Int = 60,
    val codec: String = "h264",
    val bitrate: Int = 14_000_000
) {
    constructor(outputFile: File, config: RenderRequest) : this(
        outputFile = outputFile,
        width = config.width,
        height = config.height,
        fps = config.fps,
        codec = config.codec,
        bitrate = config.bitrate
    )

    val width: Int
    val height: Int
    val mimeType: String
    val codecDisplayName: String
    val isHardwareAccelerated: Boolean

    private val mediaCodec: MediaCodec
    private val inputSurface: Surface
    val eglCore: EglEncoderCore
    private val muxer: MediaMuxer
    private val bufferInfo = MediaCodec.BufferInfo()
    private val stMatrix = FloatArray(16)

    private var videoTrackIndex = -1
    private var muxerStarted = false
    private var finished = false
    private var released = false
    private var encodedFrames = 0L
    private var managedOesTextureId = 0

    init {
        val (evenW, evenH) = ColorProfile.validateEvenDimensions(width, height)
        this.width = evenW
        this.height = evenH
        require(fps in 1..240) { "FPS must be in 1..240 (got $fps)" }

        outputFile.parentFile?.mkdirs()

        mimeType = when (codec.lowercase()) {
            "hevc", "h265", "h.265", MediaFormat.MIMETYPE_VIDEO_HEVC -> MediaFormat.MIMETYPE_VIDEO_HEVC
            else -> MediaFormat.MIMETYPE_VIDEO_AVC
        }

        val selectedCodecInfo = selectEncoderInfo(mimeType)
            ?: throw IllegalStateException("No video encoder found for MIME type $mimeType")

        codecDisplayName = selectedCodecInfo.name
        isHardwareAccelerated = HardwareProbe.isHardwareAcceleratedEncoder(selectedCodecInfo)

        val format = MediaFormat.createVideoFormat(mimeType, this.width, this.height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate.coerceAtLeast(500_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
        }
        ColorProfile.applyColorAndProfile(format, selectedCodecInfo, mimeType, this.width, this.height, fps)

        mediaCodec = MediaCodec.createByCodecName(selectedCodecInfo.name)
        try {
            mediaCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (t: Throwable) {
            Log.w(TAG, "Profile/color configuration rejected by $codecDisplayName, retrying baseline format", t)
            val fallbackFormat = MediaFormat.createVideoFormat(mimeType, this.width, this.height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate.coerceAtLeast(500_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
            mediaCodec.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }

        inputSurface = mediaCodec.createInputSurface()
        eglCore = EglEncoderCore(inputSurface)
        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        mediaCodec.start()

        Log.i(
            TAG,
            "Initialized encoder=$codecDisplayName (hw=$isHardwareAccelerated) " +
                "${this.width}x${this.height}@${fps}fps bitrate=$bitrate -> ${outputFile.name}"
        )
    }

    fun makeEglCurrent() {
        eglCore.makeCurrent()
    }

    fun detachEglCurrent() {
        eglCore.detachCurrent()
    }

    /**
     * Returns a lazily created OES external texture owned by this encoder's EGL context.
     * Must be invoked on the encoder GL thread.
     */
    fun getOrCreateOesTexture(): Int {
        eglCore.makeCurrent()
        if (managedOesTextureId == 0) {
            managedOesTextureId = eglCore.createExternalOesTexture()
        }
        return managedOesTextureId
    }

    /**
     * Encodes the current frame held in [surfaceTexture] using the encoder's managed OES texture.
     * Caller should have already updated [surfaceTexture] via updateTexImage() on the current GL thread.
     */
    fun encodeOesFrame(surfaceTexture: SurfaceTexture, frameIndex: Int) {
        val texId = getOrCreateOesTexture()
        encodeOesFrame(surfaceTexture, texId, frameIndex)
    }

    /**
     * Encodes the current frame held in [surfaceTexture] bound to [texId].
     */
    fun encodeOesFrame(surfaceTexture: SurfaceTexture, texId: Int, frameIndex: Int) {
        check(!finished && !released) { "Encoder is already finished or released" }
        drainEncoder(endOfStream = false)

        eglCore.makeCurrent()
        surfaceTexture.getTransformMatrix(stMatrix)
        eglCore.drawOesTexture(texId, stMatrix, width, height)

        val ptsNs = computePresentationTimeNs(encodedFrames)
        eglCore.setPresentationTime(ptsNs)
        eglCore.swapBuffers()
        encodedFrames++

        drainEncoder(endOfStream = false)
        if (frameIndex % 60 == 0) {
            Log.d(TAG, "Encoded OES frame=$frameIndex (count=$encodedFrames, ptsMs=${ptsNs / 1_000_000L})")
        }
    }

    /**
     * Encodes a top-left origin Android [Bitmap] (from PixelCopy fallback) into the video stream.
     */
    fun encodeBitmapFrame(bitmap: Bitmap, frameIndex: Int) {
        check(!finished && !released) { "Encoder is already finished or released" }
        drainEncoder(endOfStream = false)

        eglCore.makeCurrent()
        eglCore.drawBitmap(bitmap, width, height)

        val ptsNs = computePresentationTimeNs(encodedFrames)
        eglCore.setPresentationTime(ptsNs)
        eglCore.swapBuffers()
        encodedFrames++

        drainEncoder(endOfStream = false)
        if (frameIndex % 60 == 0) {
            Log.d(TAG, "Encoded Bitmap frame=$frameIndex (count=$encodedFrames, ptsMs=${ptsNs / 1_000_000L})")
        }
    }

    /**
     * Signals end-of-stream to MediaCodec, drains all remaining encoded packets, and finalizes the MP4 muxer.
     */
    fun finish() {
        if (finished || released) return
        finished = true
        try {
            mediaCodec.signalEndOfInputStream()
            drainEncoder(endOfStream = true)
        } finally {
            stopMuxerSafely()
        }
    }

    fun release() {
        if (released) return
        released = true

        if (!finished) {
            stopMuxerSafely()
        }

        try {
            if (managedOesTextureId != 0) {
                eglCore.deleteTexture(managedOesTextureId)
                managedOesTextureId = 0
            }
        } catch (_: Throwable) {
            // Ignore
        }

        try {
            eglCore.release()
        } catch (t: Throwable) {
            Log.w(TAG, "Error releasing EglEncoderCore: ${t.message}")
        }

        try {
            mediaCodec.stop()
        } catch (_: Throwable) {
            // Ignore if already stopped or failed during configure
        }

        try {
            mediaCodec.release()
        } catch (t: Throwable) {
            Log.w(TAG, "Error releasing MediaCodec: ${t.message}")
        }

        try {
            inputSurface.release()
        } catch (_: Throwable) {
            // Ignore
        }

        try {
            muxer.release()
        } catch (t: Throwable) {
            Log.w(TAG, "Error releasing MediaMuxer: ${t.message}")
        }
    }

    private fun stopMuxerSafely() {
        if (muxerStarted) {
            try {
                muxer.stop()
            } catch (t: Throwable) {
                Log.w(TAG, "MediaMuxer.stop() failed: ${t.message}")
            } finally {
                muxerStarted = false
            }
        }
    }

    private fun computePresentationTimeNs(sequentialFrameIndex: Long): Long {
        return (sequentialFrameIndex * 1_000_000_000L) / fps.toLong()
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var eosAttempts = 0

        while (true) {
            val outputIndex = mediaCodec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) {
                        break
                    }
                    eosAttempts++
                    if (eosAttempts > 500) {
                        Log.w(TAG, "Timed out waiting for MediaCodec EOS flag")
                        break
                    }
                }

                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxerStarted) {
                        Log.w(TAG, "Output format changed after muxer started; ignoring")
                    } else {
                        val newFormat = mediaCodec.outputFormat
                        videoTrackIndex = muxer.addTrack(newFormat)
                        muxer.start()
                        muxerStarted = true
                        Log.i(TAG, "MediaMuxer started with format: $newFormat")
                    }
                }

                outputIndex >= 0 -> {
                    val encodedData = mediaCodec.getOutputBuffer(outputIndex)
                        ?: throw RuntimeException("MediaCodec output buffer $outputIndex was null")

                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        bufferInfo.size = 0
                    }

                    if (bufferInfo.size > 0 && muxerStarted) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                    }

                    mediaCodec.releaseOutputBuffer(outputIndex, false)

                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        if (!endOfStream) {
                            Log.w(TAG, "Reached unexpected MediaCodec EOS")
                        }
                        break
                    }
                }
            }
        }
    }

    private fun selectEncoderInfo(mime: String): MediaCodecInfo? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val matching = list.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
        return matching.maxByOrNull { info ->
            rankEncoderCandidate(info.name, HardwareProbe.isHardwareAcceleratedEncoder(info))
        }
    }

    companion object {
        private const val TAG = "HardwareVideoEncoder"
        private val SPECIALIZED_ENCODER_SUFFIXES = listOf(".cq", ".hdr", ".secure", ".low_latency", ".dv")

        /**
         * Ranks MediaCodec encoder candidates so general-purpose hardware Codec2 (`c2.`) encoders
         * beat legacy `OMX.` encoders, specialized `.cq`/`.hdr` variants, and software fallbacks.
         */
        internal fun rankEncoderCandidate(name: String, isHardware: Boolean): Int {
            val lower = name.lowercase()
            var score = 0
            if (isHardware) score += 1000
            if (SPECIALIZED_ENCODER_SUFFIXES.none { suffix -> lower.contains(suffix) }) score += 100
            if (lower.startsWith("c2.")) score += 10
            return score
        }
    }
}
