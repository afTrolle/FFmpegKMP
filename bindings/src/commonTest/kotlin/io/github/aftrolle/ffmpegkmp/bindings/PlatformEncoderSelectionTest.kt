// SPDX-License-Identifier: LGPL-2.1-or-later
@file:OptIn(io.github.aftrolle.ffmpegkmp.bindings.InternalFFmpegKmpApi::class)

package io.github.aftrolle.ffmpegkmp.bindings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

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
        assertTrue(PlatformEncoderComponent("c2.qti.avc.encoder", listOf("OMX.qcom.video.encoder.avc")).isExcludedBy(listOf("OMX.qcom.*")))
    }

    @Test
    fun anEmptySetOpensTheConfigAsItIsWithoutListingComponents() {
        for (preference in NativePlayerDecoderPreference.entries) {
            val asIs = config(preference)
            val plan = mediaCodecEncoderPlan(asIs) { fail("Components listed with nothing excluded") }
            assertSame(asIs, plan.configs.single())
            assertNull(plan.unavailable)
        }
    }

    @Test
    fun aNonEmptySetPinsEachComponentLeftInTheListsOrderThenSoftwareForAuto() {
        val components = listOf(QCOM, EXYNOS, PlatformEncoderComponent("OMX.MTK.VIDEO.ENCODER.AVC", takesFormat = false), GOOGLE)
        val hardware = mediaCodecEncoderPlan(config(NativePlayerDecoderPreference.REQUIRE_HARDWARE, excluded = setOf("OMX.qcom.*"))) { components }
        assertEquals(listOf("OMX.Exynos.AVC.Encoder", "OMX.google.h264.encoder"), hardware.configs.map { it.encoderOptions["codec_name"] })
        assertTrue(hardware.configs.all { it.encoderName == "h264_mediacodec" })
        assertNull(hardware.unavailable)

        val auto = mediaCodecEncoderPlan(config(excluded = setOf("OMX.qcom.*"))) { components }
        assertEquals(listOf("OMX.Exynos.AVC.Encoder", "OMX.google.h264.encoder", null), auto.configs.map { it.encoderOptions["codec_name"] })
        assertEquals(NativePlayerDecoderPreference.SOFTWARE, auto.configs.last().preference)
        assertNull(auto.configs.last().encoderName)

        val named = config(encoderName = "hevc_mediacodec", options = mapOf("bitrate_mode" to "cbr"), codec = NativeVideoCodec.HEVC, excluded = setOf("x"))
        val namedPinned = mediaCodecEncoderPlan(named) { listOf(PlatformEncoderComponent("c2.exynos.hevc.encoder")) }.configs.single()
        assertEquals("hevc_mediacodec", namedPinned.encoderName)
        assertEquals(mapOf("bitrate_mode" to "cbr", "codec_name" to "c2.exynos.hevc.encoder"), namedPinned.encoderOptions)
    }

    @Test
    fun withNoComponentLeftHardwareHasNoEncoderAndAutoOnlySoftware() {
        val components = listOf(C2_AVC, PlatformEncoderComponent("OMX.google.h264.encoder", takesFormat = false))
        val required = mediaCodecEncoderPlan(config(NativePlayerDecoderPreference.REQUIRE_HARDWARE, excluded = setOf("c2.*"))) { components }
        assertEquals(emptyList(), required.configs)
        assertEquals(
            "no MediaCodec encoder for H264 is left to try (excluded: c2.android.avc.encoder; not taking the format: OMX.google.h264.encoder)",
            required.unavailable,
        )
        val failure = assertFailsWith<NativeMediaWriterException> { required.firstThatOpens<Unit>("add a track") { fail("Nothing to open") } }
        assertEquals("Could not add a track: ${required.unavailable}", failure.message)

        val auto = mediaCodecEncoderPlan(config(excluded = setOf("*"))) { components }
        assertEquals(listOf(NativePlayerDecoderPreference.SOFTWARE), auto.configs.map { it.preference })
    }

    @Test
    fun theWalkStopsAtTheFirstConfigThatOpensAndNamesEachThatDidNot() {
        val plan = mediaCodecEncoderPlan(config(excluded = setOf("OMX.qcom.*"))) { listOf(QCOM, EXYNOS, GOOGLE, C2_AVC) }
        val tried = mutableListOf<String?>()
        val opened = plan.firstThatOpens("add a track") { attempt ->
            val name = attempt.encoderOptions["codec_name"].also(tried::add)
            if (name == "OMX.Exynos.AVC.Encoder") throw NativeMediaWriterException("Could not configure", -22, "configure failed")
            name
        }
        assertEquals("OMX.google.h264.encoder", opened)
        assertEquals<List<String?>>(listOf("OMX.Exynos.AVC.Encoder", "OMX.google.h264.encoder"), tried)

        val failure = assertFailsWith<NativeMediaWriterException> {
            plan.firstThatOpens<Unit>("add a track") { throw NativeMediaWriterException("Could not open", -1, null) }
        }
        assertEquals(
            "Could not add a track: OMX.Exynos.AVC.Encoder: Could not open; OMX.google.h264.encoder: Could not open; " +
                "c2.android.avc.encoder: Could not open; software: Could not open",
            failure.message,
        )
        assertEquals(-1, failure.errorCode)
    }

    @Test
    fun aFailureOfTheWriterEndsTheWalkAtOnce() {
        val plan = mediaCodecEncoderPlan(config(excluded = setOf("OMX.qcom.*"))) { listOf(QCOM, EXYNOS, GOOGLE, C2_AVC) }
        for (code in listOf(AVERROR_EXIT, NativePlayerError.INVALID_STATE)) {
            val writerFailure = NativeMediaWriterException("The writer takes no track", code)
            var tried = 0
            val thrown = assertFailsWith<NativeMediaWriterException> {
                plan.firstThatOpens<Unit>("add a track") {
                    tried++
                    throw writerFailure
                }
            }
            assertSame(writerFailure, thrown)
            assertEquals(1, tried)
        }
    }

    @Test
    fun aComponentTheCallerPinsAndOtherEncodersOpenAsTheyAre() {
        val pinned = config(encoderName = "h264_mediacodec", options = mapOf("codec_name" to "c2.android.avc.encoder"), excluded = setOf("c2.*"))
        val software = config(NativePlayerDecoderPreference.SOFTWARE, excluded = setOf("*"))
        val libaom = config(encoderName = "libaom-av1", codec = NativeVideoCodec.AV1, excluded = setOf("*"))
        for (asIs in listOf(pinned, software, libaom)) {
            assertSame(asIs, mediaCodecEncoderPlan(asIs) { listOf(C2_AVC, GOOGLE) }.configs.single())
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
        const val AVERROR_EXIT = -0x54495845
        val QCOM = PlatformEncoderComponent("OMX.qcom.video.encoder.avc")
        val EXYNOS = PlatformEncoderComponent("OMX.Exynos.AVC.Encoder")
        val GOOGLE = PlatformEncoderComponent("OMX.google.h264.encoder")
        val C2_AVC = PlatformEncoderComponent("c2.android.avc.encoder")
    }
}
