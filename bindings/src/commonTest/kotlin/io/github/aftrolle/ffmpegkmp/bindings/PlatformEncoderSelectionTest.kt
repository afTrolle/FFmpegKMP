// SPDX-License-Identifier: LGPL-2.1-or-later
@file:OptIn(io.github.aftrolle.ffmpegkmp.bindings.InternalFFmpegKmpApi::class)

package io.github.aftrolle.ffmpegkmp.bindings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlatformEncoderSelectionTest {
    @Test
    fun anEntryMatchesItsExactNameOrATrailingStarPrefix() {
        assertTrue(isExcludedEncoder("c2.android.avc.encoder", listOf("c2.android.avc.encoder")))
        assertFalse(isExcludedEncoder("c2.android.avc.encoder", listOf("c2.android.avc")))
        assertFalse(isExcludedEncoder("c2.android.avc.encoder", listOf("C2.android.avc.encoder")))
        assertTrue(isExcludedEncoder("OMX.qcom.video.encoder.avc", listOf("OMX.qcom.*")))
        assertFalse(isExcludedEncoder("OMX.google.h264.encoder", listOf("OMX.qcom.*")))
        assertTrue(isExcludedEncoder("anything", listOf("*")))
        assertFalse(isExcludedEncoder("c2.android.avc.encoder", listOf("*.encoder", "")))
        assertFalse(isExcludedEncoder("c2.android.avc.encoder", emptyList()))
    }

    @Test
    fun nothingIsExcludedUnlessTheConfigSaysSo() {
        val plan = mediaCodecEncoderPlan(config(NativePlayerDecoderPreference.REQUIRE_HARDWARE), listOf(C2_AVC, GOOGLE))

        assertEquals(listOf("c2.android.avc.encoder", "OMX.google.h264.encoder"), plan.attempts.map { it.platformEncoder })
        assertNull(plan.unavailable)
    }

    @Test
    fun aPreferencePinsEachAllowedComponentInThePlatformsOrderThenFallsBackToSoftware() {
        val plan = mediaCodecEncoderPlan(config(excluded = setOf("OMX.qcom.*")), listOf(QCOM, EXYNOS, GOOGLE))

        assertEquals(listOf("OMX.Exynos.AVC.Encoder", "OMX.google.h264.encoder", null), plan.attempts.map { it.platformEncoder })
        val pinned = plan.attempts.first().config
        assertEquals("h264_mediacodec", pinned.encoderName)
        assertEquals(mapOf("codec_name" to "OMX.Exynos.AVC.Encoder"), pinned.encoderOptions)
        assertEquals(NativePlayerDecoderPreference.AUTO, pinned.preference)
        val software = plan.attempts.last().config
        assertNull(software.encoderName)
        assertEquals(NativePlayerDecoderPreference.SOFTWARE, software.preference)
        assertNull(plan.unavailable)
    }

    @Test
    fun withEveryComponentExcludedHardwareHasNoEncoderAndAutoOnlySoftware() {
        val required = mediaCodecEncoderPlan(config(NativePlayerDecoderPreference.REQUIRE_HARDWARE, excluded = setOf("c2.*")), listOf(C2_AVC))
        assertEquals(emptyList(), required.attempts)
        assertEquals("every MediaCodec encoder for H264 is excluded: c2.android.avc.encoder", required.unavailable)

        val auto = mediaCodecEncoderPlan(config(excluded = setOf("*")), listOf(C2_AVC))
        assertEquals(listOf(NativePlayerDecoderPreference.SOFTWARE), auto.attempts.map { it.config.preference })

        val none = mediaCodecEncoderPlan(config(NativePlayerDecoderPreference.REQUIRE_HARDWARE), emptyList())
        assertEquals("the device lists no MediaCodec encoder for H264", none.unavailable)
    }

    @Test
    fun anAliasExcludesTheComponentItStandsFor() {
        val qti = PlatformEncoderComponent("c2.qti.avc.encoder", aliases = listOf("OMX.qcom.video.encoder.avc"))
        val plan = mediaCodecEncoderPlan(config(excluded = setOf("OMX.qcom.video.encoder.avc")), listOf(qti, C2_AVC))

        assertEquals(listOf("c2.android.avc.encoder", null), plan.attempts.map { it.platformEncoder })
    }

    @Test
    fun aNamedMediaCodecEncoderWithoutAComponentIsPinnedWithItsOptionsAndNoFallback() {
        val named = config(encoderName = "hevc_mediacodec", options = mapOf("bitrate_mode" to "cbr"), codec = NativeVideoCodec.HEVC)
        val plan = mediaCodecEncoderPlan(named, listOf(PlatformEncoderComponent("c2.exynos.hevc.encoder")))

        val attempt = plan.attempts.single()
        assertEquals("hevc_mediacodec", attempt.config.encoderName)
        assertEquals(mapOf("bitrate_mode" to "cbr", "codec_name" to "c2.exynos.hevc.encoder"), attempt.config.encoderOptions)
        assertEquals("c2.exynos.hevc.encoder", attempt.platformEncoder)
    }

    @Test
    fun aComponentTheCallerPinsAndOtherEncodersOpenAsTheyAre() {
        val pinned = config(encoderName = "h264_mediacodec", options = mapOf("codec_name" to "c2.android.avc.encoder"), excluded = setOf("c2.*"))
        val pinnedPlan = mediaCodecEncoderPlan(pinned, listOf(C2_AVC))
        assertSame(pinned, pinnedPlan.attempts.single().config)
        assertEquals("c2.android.avc.encoder", pinnedPlan.attempts.single().platformEncoder)

        for (asIs in listOf(config(NativePlayerDecoderPreference.SOFTWARE), config(encoderName = "libaom-av1", codec = NativeVideoCodec.AV1))) {
            val plan = mediaCodecEncoderPlan(asIs, listOf(C2_AVC, GOOGLE))
            assertSame(asIs, plan.attempts.single().config)
            assertNull(plan.attempts.single().platformEncoder)
        }
    }

    private fun config(
        preference: NativePlayerDecoderPreference = NativePlayerDecoderPreference.AUTO,
        encoderName: String? = null,
        options: Map<String, String> = emptyMap(),
        excluded: Set<String> = emptySet(),
        codec: NativeVideoCodec = NativeVideoCodec.H264,
    ) = NativeVideoEncoderConfig(
        width = 64, height = 64, frameRateNumerator = 30, frameRateDenominator = 1, codec = codec,
        dynamicRange = NativeDynamicRange.SDR, preference = preference, bitRate = 0, keyframeIntervalMicros = 1_000_000,
        hdrMetadata = null, encoderName = encoderName, encoderOptions = options, excludedEncoders = excluded,
    )

    private companion object {
        val QCOM = PlatformEncoderComponent("OMX.qcom.video.encoder.avc")
        val EXYNOS = PlatformEncoderComponent("OMX.Exynos.AVC.Encoder")
        val GOOGLE = PlatformEncoderComponent("OMX.google.h264.encoder")
        val C2_AVC = PlatformEncoderComponent("c2.android.avc.encoder")
    }
}
