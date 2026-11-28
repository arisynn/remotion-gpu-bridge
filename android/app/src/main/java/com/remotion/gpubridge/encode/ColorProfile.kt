package com.remotion.gpubridge.encode

import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log

object ColorProfile {

    private const val TAG = "ColorProfile"

    /**
     * Validates and enforces even pixel dimensions required by YUV420 hardware video encoders.
     */
    fun validateEvenDimensions(width: Int, height: Int): Pair<Int, Int> {
        require(width >= 16 && height >= 16) {
            "Video dimensions must be at least 16x16 (got ${width}x${height})"
        }
        val evenWidth = if (width % 2 == 0) width else width - 1
        val evenHeight = if (height % 2 == 0) height else height - 1
        require(evenWidth >= 16 && evenHeight >= 16) {
            "Aligned dimensions must be at least 16x16 (got ${evenWidth}x${evenHeight})"
        }
        return evenWidth to evenHeight
    }

    /**
     * Configures standard BT.709 Limited SDR color metadata and capability-checked
     * H.264 High / HEVC Main profile & level on the target MediaFormat.
     */
    fun applyColorAndProfile(
        format: MediaFormat,
        codecInfo: MediaCodecInfo,
        mime: String,
        width: Int,
        height: Int,
        fps: Int
    ) {
        // Explicit BT.709 Limited SDR signaling so desktop/mobile players match exact colors
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)

        val caps = try {
            codecInfo.getCapabilitiesForType(mime)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to inspect codec capabilities for ${codecInfo.name}: ${t.message}")
            return
        }

        val profileLevels = caps.profileLevels ?: return
        if (profileLevels.isEmpty()) return

        when (mime.lowercase()) {
            MediaFormat.MIMETYPE_VIDEO_AVC -> applyAvcProfileLevel(format, profileLevels, width, height, fps)
            MediaFormat.MIMETYPE_VIDEO_HEVC -> applyHevcProfileLevel(format, profileLevels, width, height, fps)
        }
    }

    private fun applyAvcProfileLevel(
        format: MediaFormat,
        profileLevels: Array<MediaCodecInfo.CodecProfileLevel>,
        width: Int,
        height: Int,
        fps: Int
    ) {
        val preferredProfiles = intArrayOf(
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
            MediaCodecInfo.CodecProfileLevel.AVCProfileMain,
            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
        )

        val desiredLevel = selectDesiredAvcLevel(width, height, fps)

        for (profile in preferredProfiles) {
            val matchingLevels = profileLevels
                .filter { it.profile == profile }
                .map { it.level }
            if (matchingLevels.isEmpty()) continue

            val maxSupported = matchingLevels.maxOrNull() ?: continue
            val chosenLevel = if (maxSupported >= desiredLevel) desiredLevel else maxSupported
            format.setInteger(MediaFormat.KEY_PROFILE, profile)
            format.setInteger(MediaFormat.KEY_LEVEL, chosenLevel)
            Log.d(TAG, "Configured AVC profile=$profile level=$chosenLevel (maxSupported=$maxSupported)")
            return
        }
    }

    private fun applyHevcProfileLevel(
        format: MediaFormat,
        profileLevels: Array<MediaCodecInfo.CodecProfileLevel>,
        width: Int,
        height: Int,
        fps: Int
    ) {
        val mainMatches = profileLevels
            .filter { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain }
            .map { it.level }
        if (mainMatches.isEmpty()) return

        val desiredLevel = selectDesiredHevcLevel(width, height, fps)
        val maxSupported = mainMatches.maxOrNull() ?: return
        val chosenLevel = if (maxSupported >= desiredLevel) desiredLevel else maxSupported

        format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
        format.setInteger(MediaFormat.KEY_LEVEL, chosenLevel)
        Log.d(TAG, "Configured HEVC Main profile level=$chosenLevel (maxSupported=$maxSupported)")
    }

    private fun selectDesiredAvcLevel(width: Int, height: Int, fps: Int): Int {
        val pixelsPerSec = width.toLong() * height.toLong() * fps.coerceAtLeast(1).toLong()
        return when {
            pixelsPerSec > 245_760_000L -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
            pixelsPerSec > 125_829_120L -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            pixelsPerSec > 62_914_560L -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
            pixelsPerSec > 31_457_280L -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
            else -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
        }
    }

    private fun selectDesiredHevcLevel(width: Int, height: Int, fps: Int): Int {
        val pixelsPerSec = width.toLong() * height.toLong() * fps.coerceAtLeast(1).toLong()
        return when {
            pixelsPerSec > 267_386_880L -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
            pixelsPerSec > 133_693_440L -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5
            pixelsPerSec > 66_846_720L -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
            else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4
        }
    }
}
