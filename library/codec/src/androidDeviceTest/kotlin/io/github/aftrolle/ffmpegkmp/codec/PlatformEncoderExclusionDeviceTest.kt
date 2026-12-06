// SPDX-License-Identifier: Apache-2.0
@file:OptIn(
    io.github.aftrolle.ffmpegkmp.bindings.InternalFFmpegKmpApi::class,
    io.github.aftrolle.ffmpegkmp.core.InternalFFmpegKmpApi::class,
)

package io.github.aftrolle.ffmpegkmp.codec

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import io.github.aftrolle.ffmpegkmp.bindings.allocateNativeFrame
import io.github.aftrolle.ffmpegkmp.bindings.convertFromBitmap
import io.github.aftrolle.ffmpegkmp.core.MediaSource
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import okio.FileSystem

/**
 * The MediaCodec encoders a config excludes, read back from what the writer encoded. The Android 9 emulator image lists
 * only `c2.android.avc.encoder` for AVC, which encodes every frame black however it is fed, so these tests exclude it
 * there as an app would exclude a faulty encoder, and H.264 then has none.
 */
class PlatformEncoderExclusionDeviceTest {
    private val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "encoder-exclusion-${Random.nextLong().toULong()}"

    init {
        FileSystem.SYSTEM.createDirectories(directory)
    }

    @AfterTest
    fun cleanUp() {
        FileSystem.SYSTEM.deleteRecursively(directory)
    }

    @Test
    fun theDefaultH264ConfigEncodesThePictureItIsGiven() = runBlocking {
        val config = VideoEncoderConfig(SIZE, SIZE, FrameRate(30), excludedPlatformEncoders = brokenOnThisImage())
        println("AVC encoders, in MediaCodecList's order: ${avcEncoders()}")
        if (!MediaWriter.canEncode(config)) {
            assertTrue(
                avcEncoders().all { it in config.excludedPlatformEncoders },
                "Only a device whose AVC encoders are all excluded has none",
            )
            val failure = MediaWriter.open(MediaOutput.File((directory / "none.mp4").toString()), timeout = TIMEOUT).use { writer ->
                assertFailsWith<MediaWritingException> { writer.addVideoTrack(config) }
            }
            println("As expected, no H.264 encoder: ${failure.message}")
            assertContains(failure.message.orEmpty(), "excluded")
            return@runBlocking
        }
        val output = directory / "colour.mp4"
        timesOutOnTheEmulatorFromAndroid10 {
            val track = encodeColour(output, config)
            println("${track.encoderName} on ${track.platformEncoderName} encoded the colour")
            val component = assertNotNull(track.platformEncoderName)
            assertFalse(component in config.excludedPlatformEncoders, component)
            assertThePictureCameBack(output)
        }
    }

    @Test
    fun excludingTheChosenComponentMovesToTheNextOrToNoEncoder() = runBlocking {
        val config = VideoEncoderConfig(SIZE, SIZE, FrameRate(30), encoder = CodecPreference.REQUIRE_HARDWARE, excludedPlatformEncoders = brokenOnThisImage())
        if (!MediaWriter.canEncode(config)) return@runBlocking println("Skipped: no platform H.264 encoder (API ${Build.VERSION.SDK_INT})")
        val listed = avcEncoders()
        val first = assertNotNull(openedComponent(config))
        val excluded = config.copy(excludedPlatformEncoders = config.excludedPlatformEncoders + first)
        if (MediaWriter.canEncode(excluded)) {
            val next = assertNotNull(openedComponent(excluded))
            println("Excluding $first moved H.264 to $next; listed: $listed")
            assertNotEquals(first, next)
            assertTrue(listed.indexOf(next) > listed.indexOf(first), "$next comes after $first in $listed")
        } else {
            println("Excluding $first left H.264 no encoder; listed: $listed")
            MediaWriter.open(MediaOutput.File((directory / "excluded.mp4").toString()), timeout = TIMEOUT).use { writer ->
                assertContains(assertFailsWith<MediaWritingException> { writer.addVideoTrack(excluded) }.message.orEmpty(), "excluded")
            }
        }
    }

    @Test
    fun withEveryComponentExcludedHardwareHasNoEncoderAndAutoKeepsSoftware() = runBlocking {
        val everything = setOf("*")
        val hardware = VideoEncoderConfig(SIZE, SIZE, FrameRate(30), encoder = CodecPreference.REQUIRE_HARDWARE, excludedPlatformEncoders = everything)
        assertFalse(MediaWriter.canEncode(hardware))
        MediaWriter.open(MediaOutput.File((directory / "none.mp4").toString()), timeout = TIMEOUT).use { writer ->
            val failure = assertFailsWith<MediaWritingException> { writer.addVideoTrack(hardware) }
            println("As expected: ${failure.message}")
            assertContains(failure.message.orEmpty(), "excluded")
        }

        val av1 = VideoEncoderConfig(SIZE, SIZE, FrameRate(30), VideoCodec.AV1, excludedPlatformEncoders = everything)
        assertTrue(MediaWriter.canEncode(av1), "AUTO falls back to libaom")
        MediaWriter.open(MediaOutput.File((directory / "av1.mp4").toString()), timeout = TIMEOUT).use { writer ->
            val track = writer.addVideoTrack(av1)
            assertEquals("libaom-av1", track.encoderName)
            assertNull(track.platformEncoderName)
            assertFalse(track.isHardware)
        }

        // A component the caller pins is the caller's choice, excluded or not.
        val pinned = assertNotNull(avcEncoders().firstOrNull())
        val named = VideoEncoderConfig(SIZE, SIZE, FrameRate(30), encoder = NamedCodec("h264_mediacodec", mapOf("codec_name" to pinned)), excludedPlatformEncoders = everything)
        if (MediaWriter.canEncode(named)) assertEquals(pinned, openedComponent(named))
    }

    @Test
    fun theInputSurfaceSkipsAnExcludedEncoder() = runBlocking {
        if (Build.VERSION.SDK_INT < 34) return@runBlocking println("Skipped: the encoder's input surface is Android 14 and later")
        val config = VideoEncoderConfig(SIZE, SIZE, FrameRate(30), encoder = CodecPreference.REQUIRE_HARDWARE)
        if (!MediaWriter.canEncode(config)) return@runBlocking println("Skipped: no platform H.264 encoder")
        val surface = surfaceComponent(config) ?: return@runBlocking println("Skipped: no hardware encoder takes the input surface")
        val excluded = config.copy(excludedPlatformEncoders = setOf(surface))
        if (!MediaWriter.canEncode(excluded)) return@runBlocking println("Excluding $surface left H.264 no encoder at all")
        val other = surfaceComponent(excluded)
        println("The input surface took $surface; with it excluded, ${other ?: "none, so frames come from memory"}")
        assertNotEquals(surface, other)
    }

    private suspend fun openedComponent(config: VideoEncoderConfig): String? =
        MediaWriter.open(MediaOutput.File((directory / "probe.mp4").toString()), timeout = TIMEOUT).use { writer ->
            writer.addVideoTrack(config).platformEncoderName
        }

    private suspend fun surfaceComponent(config: VideoEncoderConfig): String? =
        MediaWriter.open(MediaOutput.File((directory / "surface.mp4").toString()), timeout = TIMEOUT).use { writer ->
            val track = writer.addVideoTrack(config)
            if (track.openInputSurface()) track.platformEncoderName.also { assertEquals(track.inputSurfaceEncoderName, it) } else null
        }

    private suspend fun encodeColour(output: okio.Path, config: VideoEncoderConfig): VideoTrack =
        MediaWriter.open(MediaOutput.File(output.toString()), timeout = TIMEOUT).use { writer ->
            val track = writer.addVideoTrack(config)
            val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888).apply { eraseColor(COLOUR) }
            for (index in 0 until FRAMES) {
                val frame = VideoFrame.of(allocateNativeFrame(FrameFormat.Rgba8.toNative(), SIZE, SIZE), 1.seconds * index / 30, Duration.ZERO)
                frame.useNative { convertFromBitmap(bitmap, checkNotNull(it)) }
                track.write(frame)
            }
            assertEquals(FRAMES.toLong(), writer.finish().videoFrames)
            track
        }

    private suspend fun assertThePictureCameBack(output: okio.Path) {
        VideoDecoder.open(MediaSource(output.toString()), VideoOutput.Memory(FrameFormat.Rgba8), CodecPreference.SOFTWARE).use { decoder ->
            decoder.frameAt(Duration.ZERO).use { frame ->
                val (red, green, blue) = assertNotNull(
                    frame.usePlanes { planes ->
                        val plane = planes.single()
                        val pixels = (0 until frame.height).flatMap { y -> (0 until frame.width).map { x -> y * plane.rowBytes + x * 4 } }
                        (0 until 3).map { channel -> pixels.sumOf { plane.bytes[it + channel].toInt() and 0xff } / pixels.size }
                    },
                )
                println("Decoded average colour $red, $green, $blue; encoded ${Color.red(COLOUR)}, ${Color.green(COLOUR)}, ${Color.blue(COLOUR)}")
                assertTrue(
                    abs(red - Color.red(COLOUR)) <= 12 && abs(green - Color.green(COLOUR)) <= 12 && abs(blue - Color.blue(COLOUR)) <= 12,
                    "The decoded picture is $red, $green, $blue, not the colour encoded",
                )
            }
        }
    }

    /** Runs [block]; on an emulator from Android 10, whose encoders take frames without giving packets, timing out passes too. */
    private suspend fun timesOutOnTheEmulatorFromAndroid10(block: suspend () -> Unit) {
        if (Build.HARDWARE != "ranchu" || Build.VERSION.SDK_INT < 29) return block()
        try {
            block()
        } catch (failure: MediaWritingException) {
            assertTrue("timed out" in failure.message.orEmpty(), "Unexpected $failure")
            println("The emulator's encoder timed out: ${failure.message}")
        }
    }

    private fun brokenOnThisImage(): Set<String> =
        if (Build.VERSION.SDK_INT < 29 && Build.HARDWARE == "ranchu") setOf("c2.android.avc.encoder") else emptySet()

    private fun avcEncoders(): List<String> = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { it.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in it.supportedTypes && !(Build.VERSION.SDK_INT >= 29 && it.isAlias) }
        .map { it.name }

    private fun abs(value: Int) = kotlin.math.abs(value)

    private companion object {
        const val SIZE = 256
        const val FRAMES = 15
        val TIMEOUT = 5.seconds
        val COLOUR = Color.rgb(200, 120, 60)
    }
}
