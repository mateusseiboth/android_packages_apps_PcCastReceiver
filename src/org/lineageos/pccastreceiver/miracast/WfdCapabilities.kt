// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.miracast

import android.os.Build

/**
 * What this sink tells the source in the capability exchange (M3), and how to read the source's choice (M4).
 * Values follow the Wi-Fi Display Technical Specification; the resolution tables are the ones AOSP's
 * removed sink and its remaining source use (frameworks/av media/libstagefright/wifi-display/VideoFormats.cpp).
 */
object WfdCapabilities {
    /**
     * H.264 only. Native 1080p60 (CEA index 8: 8 << 3 | 0 = 0x40), Constrained Baseline and Constrained High
     * (0x03) up to level 4.2 (0x10). Every progressive CEA mode (the interlaced ones, 480i, 576i and 1080i,
     * are left out: 0x1bdeb), every VESA mode up to 1920x1200p60 and every handheld mode.
     */
    const val VIDEO_FORMATS = "40 00 03 10 0001bdeb 3fffffff 00000fff 00 0000 0000 00 none none"

    /** LPCM 48 kHz stereo (mandatory, bit 1) and AAC 48 kHz stereo (bit 0); no added latency. */
    const val AUDIO_CODECS = "LPCM 00000002 00, AAC 00000001 00"

    /** The default size until the source says which mode it picked. */
    const val DEFAULT_WIDTH = 1920
    const val DEFAULT_HEIGHT = 1080

    private val CEA = listOf(
        640 to 480, 720 to 480, 720 to 480, 720 to 576, 720 to 576, 1280 to 720, 1280 to 720, 1920 to 1080,
        1920 to 1080, 1920 to 1080, 1280 to 720, 1280 to 720, 1920 to 1080, 1920 to 1080, 1920 to 1080,
        1280 to 720, 1920 to 1080,
    )
    private val VESA = listOf(
        800 to 600, 800 to 600, 1024 to 768, 1024 to 768, 1152 to 864, 1152 to 864, 1280 to 768, 1280 to 768,
        1280 to 800, 1280 to 800, 1360 to 768, 1360 to 768, 1366 to 768, 1366 to 768, 1280 to 1024, 1280 to 1024,
        1400 to 1050, 1400 to 1050, 1440 to 900, 1440 to 900, 1600 to 900, 1600 to 900, 1600 to 1200, 1600 to 1200,
        1680 to 1024, 1680 to 1024, 1680 to 1050, 1680 to 1050, 1920 to 1200, 1920 to 1200,
    )
    private val HANDHELD = listOf(
        800 to 480, 800 to 480, 854 to 480, 854 to 480, 864 to 480, 864 to 480, 640 to 360, 640 to 360,
        960 to 540, 960 to 540, 848 to 480, 848 to 480,
    )
    private val TABLES = listOf(CEA, VESA, HANDHELD)

    /**
     * The answer for each parameter the source may ask for in M3. Parameters not listed here are left out
     * of the answer, which tells the source this sink does not have them.
     */
    fun buildAnswers(rtpPort: Int, friendlyName: String): Map<String, String> =
        mapOf(
            "wfd_video_formats" to VIDEO_FORMATS,
            "wfd_audio_codecs" to AUDIO_CODECS,
            "wfd_client_rtp_ports" to "RTP/AVP/UDP;unicast $rtpPort 0 mode=play",
            // No HDCP: protected content stays on the phone.
            "wfd_content_protection" to "none",
            "wfd_3d_video_formats" to "none",
            "wfd_display_edid" to "none",
            "wfd_coupled_sink" to "none",
            "wfd_uibc_capability" to "none",
            "wfd_standby_resume_capability" to "none",
            "wfd_I2C" to "none",
            "wfd_connector_type" to "05",
            // Windows asks for these names to label the sink.
            "intel_friendly_name" to friendlyName,
            "intel_sink_manufacturer_name" to Build.MANUFACTURER,
            "intel_sink_model_name" to Build.MODEL,
        )

    /** The picture size of the mode the source chose in M4 ("00 00 02 04 00000080 00000000 00000000 ..."). */
    fun parseChosenSize(videoFormats: String?): Pair<Int, Int>? {
        val fields = videoFormats?.trim()?.split(Regex("\\s+")) ?: return null
        if (fields.size < 7) return null
        val masks = (4..6).map { fields[it].toLongOrNull(16) ?: return null }
        return masks.withIndex().firstNotNullOfOrNull { (type, mask) -> findSize(TABLES[type], mask) }
    }

    private fun findSize(table: List<Pair<Int, Int>>, mask: Long): Pair<Int, Int>? {
        if (mask == 0L) return null
        val index = java.lang.Long.numberOfTrailingZeros(mask)
        return table.getOrNull(index)
    }
}
