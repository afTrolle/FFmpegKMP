// SPDX-License-Identifier: Apache-2.0
package io.github.aftrolle.ffmpegkmp.codec

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.HardwareBufferRenderer
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.os.Build
import io.github.aftrolle.ffmpegkmp.core.CommandIo
import io.github.aftrolle.ffmpegkmp.core.MediaSource
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue

/** [VideoOutput.GpuBuffers] on a device: MediaCodec's frames in the HardwareBuffers of a ring of three. */
class VideoDecoderGpuBuffersDeviceTest {
    @Test
    fun everyFrameLiesInAGpuSampledBufferCroppedToThePicture() = runBlocking {
        assumeGpuBuffers()
        open("cfr-30-h264-128.mp4").use { decoder ->
            assertEquals(DecoderKind.HARDWARE, decoder.decoderKind, "MediaCodec decodes H.264 on every device")
            for (index in listOf(0, 1, 2, 30, 31, 90, 12, 149)) {
                decoder.frameAt(index.seconds / 30).use { frame ->
                    assertEquals(framePts(index), frame.pts, "frame $index")
                    assertNull(frame.format, "A frame in GPU memory has no pixels in memory")
                    assertNull(frame.usePlanes { it })
                    assertFailsWith<IllegalStateException> { frame.convert(FrameFormat.Rgba8) }
                    val buffer = assertNotNull(frame.hardwareBuffer, "frame $index")
                    assertTrue(buffer.usage and HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE != 0L, "GPU-sampled")
                    val crop = assertNotNull(frame.hardwareBufferCrop)
                    assertEquals(128 to 128, crop.width() to crop.height(), "the picture in a ${buffer.width}x${buffer.height} buffer")
                    assertTrue(crop.right <= buffer.width && crop.bottom <= buffer.height)
                }
            }
        }
    }

    @Test
    fun aResizeScalesTheSoftwareFramesInMemoryAndMediaCodecsOnTheGpu() = runBlocking {
        assumeGpuBuffers()
        val output = VideoOutput.GpuBuffers(VideoOutput.Memory(FrameFormat.Rgba8))
        open("cfr-30-h264-128.mp4", CodecPreference.SOFTWARE, output = output).use { decoder ->
            assertEquals(DecoderKind.SOFTWARE, decoder.decoderKind)
            decoder.resize(FrameSize(64, 32))
            decoder.frameAt(1.seconds).use { frame ->
                assertNull(frame.hardwareBuffer)
                assertEquals(FrameFormat.Rgba8, frame.format)
                assertEquals(64 to 32, frame.width to frame.height)
            }
        }
        open("cfr-30-h264-128.mp4", output = output).use { decoder ->
            assertEquals(DecoderKind.HARDWARE, decoder.decoderKind, "MediaCodec decodes H.264 on every device")
            decoder.frameAt(1.seconds).use { frame ->
                assertEquals(128 to 128, frame.width to frame.height, "MediaCodec's own buffer until a size is asked for")
            }
            // Any size: a frame on the GPU is RGB, and needs no format.
            decoder.resize(FrameSize(63, 31))
            decoder.frameAt(1.seconds).use { frame ->
                assertNull(frame.format)
                val buffer = assertNotNull(frame.hardwareBuffer)
                val crop = assertNotNull(frame.hardwareBufferCrop)
                assertEquals(63 to 31, frame.width to frame.height)
                assertEquals(63 to 31, buffer.width to buffer.height, "the picture fills its buffer")
                assertEquals(Rect(0, 0, 63, 31), crop)
                assertEquals(HardwareBuffer.RGBA_8888, buffer.format)
                assertTrue(buffer.usage and HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE != 0L, "GPU-sampled")
                // A square picture squeezed to 63x31 keeps its display aspect through its pixels' shape.
                assertEquals(31.0 / 63.0, frame.sampleAspectRatio, 1e-9)
            }
            decoder.resize(null)
            val own = decoder.frameAt(1.seconds).use { frame ->
                assertEquals(128 to 128, frame.width to frame.height)
                assertEquals(1.0, frame.sampleAspectRatio)
                assertNotNull(frame.hardwareBuffer).format
            }
            // A size that is not below the source's would only copy the frame: it stays MediaCodec's buffer.
            for (size in listOf(FrameSize(128, 128), FrameSize(256, 300))) {
                decoder.resize(size)
                decoder.frameAt(1.seconds).use { frame ->
                    assertEquals(128 to 128, frame.width to frame.height, "$size")
                    assertEquals(own, assertNotNull(frame.hardwareBuffer).format, "MediaCodec's buffer, not a scaled one, at $size")
                    assertEquals(1.0, frame.sampleAspectRatio)
                }
            }
            // The ring was freed with the size; a new one scales again.
            decoder.resize(FrameSize(64, 64))
            decoder.frameAt(1.seconds).use { frame ->
                assertEquals(64 to 64, frame.width to frame.height)
                assertEquals(HardwareBuffer.RGBA_8888, assertNotNull(frame.hardwareBuffer).format)
            }
        }
    }

    @Test
    fun aSizeAtOpenScalesEveryHardwareFrameAsTheAverageOfThePixelsItCovers() = runBlocking {
        assumeGpuBuffers()
        val positions = listOf(0, 1, 30, 90, 149).map { it.seconds / 30 }
        val full = open("cfr-30-h264-128.mp4").use { decoder -> positions.map { decoder.frameAt(it).use { frame -> frame.readPixels() } } }
        open("cfr-30-h264-128.mp4", output = VideoOutput.GpuBuffers(VideoOutput.Memory(FrameFormat.Rgba8, FrameSize(32, 32)))).use { decoder ->
            assertEquals(DecoderKind.HARDWARE, decoder.decoderKind, "MediaCodec decodes H.264 on every device")
            positions.forEachIndexed { index, position ->
                decoder.frameAt(position).use { frame ->
                    assertEquals(32 to 32, frame.width to frame.height)
                    assertBoxAverage(full[index], frame.readPixels(), "the frame at $position")
                }
            }
        }
    }

    @Test
    fun aTenBitSourceScalesOnTheGpuInTenBitsWithItsCodesAsTheyAre() = runBlocking<Unit> {
        assumeGpuBuffers()
        val full = open("hdr10-pq-large.mp4").use { decoder ->
            assumeTrue("a hardware decoder takes the 320x192 HDR10 fixture", decoder.decoderKind == DecoderKind.HARDWARE)
            decoder.frameAt(0.5.seconds).use { it.readPixels() }
        }
        open("hdr10-pq-large.mp4", output = VideoOutput.GpuBuffers(VideoOutput.Memory(FrameFormat.Rgba8, FrameSize(80, 48)))).use { decoder ->
            assumeTrue("a hardware decoder takes the 320x192 HDR10 fixture", decoder.decoderKind == DecoderKind.HARDWARE)
            decoder.frameAt(0.5.seconds).use { frame ->
                val buffer = assertNotNull(frame.hardwareBuffer)
                assertEquals(HardwareBuffer.RGBA_1010102, buffer.format, "10 bits a component")
                assertEquals(80 to 48, frame.width to frame.height)
                assertNull(frame.format)
                assertBoxAverage(full, frame.readPixels(), "the HDR10 frame")
            }
        }
    }

    @Test
    fun scaledFramesComeFromARingOfTheirOwnThatGivesMediaCodecItsBuffersBack() = runBlocking<Unit> {
        assumeGpuBuffers()
        open("cfr-30-h264-128.mp4", output = VideoOutput.GpuBuffers(VideoOutput.Memory(FrameFormat.Rgba8, FrameSize(64, 64)))).use { decoder ->
            decoder.frameAt(1.seconds).use { first ->
                decoder.frameAt(1.seconds + 10.milliseconds).use { again -> assertSame(first.hardwareBuffer, again.hardwareBuffer) }
            }
            // The ring reuses its buffers: thirty frames lie in no more than its three.
            val buffers = HashSet<Long>()
            for (index in 0 until 30) decoder.frameAt(index.seconds / 30).use { buffers += assertNotNull(it.hardwareBuffer).id }
            assertTrue(buffers.size <= 3, "30 frames in ${buffers.size} buffers")
            val held = (0 until 3).map { decoder.frameAt(it.seconds / 30) }
            assertEquals(3, held.map { assertNotNull(it.hardwareBuffer).id }.toSet().size, "each held frame has a buffer of its own")
            val failure = assertFailsWith<IllegalStateException> { decoder.frameAt(3.seconds / 30) }
            assertTrue(failure.message!!.contains("holds every frame"), failure.message)
            held.first().close()
            decoder.frameAt(3.seconds / 30).use { frame -> assertEquals(64 to 64, frame.width to frame.height) }
            // A new size while frames of the old one are held: theirs stay as they are.
            decoder.resize(FrameSize(16, 16))
            decoder.frameAt(3.seconds / 30).use { frame -> assertEquals(16 to 16, frame.width to frame.height) }
            assertEquals(64, assertNotNull(held[1].hardwareBuffer).width)
            held.drop(1).forEach(VideoFrame::close)
            val pts = mutableListOf<Duration>()
            decoder.frames().collect { frame -> frame.use { pts += it.pts } }
            assertEquals((0 until 150).map(::framePts), pts)
        }
    }

    @Test
    fun theSamePositionAgainGivesTheSameBuffer() = runBlocking {
        assumeGpuBuffers()
        open("cfr-30-h264-128.mp4").use { decoder ->
            decoder.frameAt(1.seconds).use { first ->
                decoder.frameAt(1.seconds + 10.milliseconds).use { again -> assertSame(first.hardwareBuffer, again.hardwareBuffer) }
            }
        }
    }

    @Test
    fun aFourthFrameFailsAtOnceWhileThreeAreHeldAndTheDecoderGoesOnOnceOneCloses() = runBlocking<Unit> {
        assumeGpuBuffers()
        open("cfr-30-h264-128.mp4").use { decoder ->
            val held = (0 until 3).map { decoder.frameAt(it.seconds / 30) }
            val asked = TimeSource.Monotonic.markNow()
            val failure = assertFailsWith<IllegalStateException> { decoder.frameAt(3.seconds / 30) }
            val took = asked.elapsedNow()
            println("VideoDecoderGpuBuffersDeviceTest: the fourth frame failed after $took: ${failure.message}")
            assertTrue(failure.message!!.contains("holds every frame"), failure.message)
            assertTrue(took < 2.seconds, "failed after $took, well before the 10 s timeout")
            held.first().close()
            decoder.frameAt(3.seconds / 30).use { frame -> assertNotNull(frame.hardwareBuffer) }
            held.drop(1).forEach(VideoFrame::close)
            decoder.frameAt(10.seconds / 30).use { frame -> assertNotNull(frame.hardwareBuffer) }
        }
    }

    @Test
    fun framesDeliversEveryFrameInOrder() = runBlocking {
        assumeGpuBuffers()
        open("cfr-30-h264-128.mp4").use { decoder ->
            val pts = mutableListOf<Duration>()
            decoder.frames().collect { frame ->
                frame.use {
                    assertNotNull(it.hardwareBuffer)
                    pts += it.pts
                }
            }
            assertEquals((0 until 150).map(::framePts), pts)
        }
    }

    @Test
    fun theSoftwareDecoderGivesFramesInMemory() = runBlocking<Unit> {
        assumeGpuBuffers()
        open("cfr-30-h264-128.mp4", CodecPreference.SOFTWARE).use { decoder ->
            assertEquals(DecoderKind.SOFTWARE, decoder.decoderKind)
            decoder.frameAt(1.seconds).use { frame ->
                assertNull(frame.hardwareBuffer)
                assertNotNull(frame.format)
            }
        }
    }

    @Test
    fun aTenBitSourceStaysInGpuMemoryWhenAHardwareDecoderTakesIt() = runBlocking<Unit> {
        assumeGpuBuffers()
        open("hdr10-pq-large.mp4").use { decoder ->
            assumeTrue("a hardware decoder takes the 320x192 HDR10 fixture", decoder.decoderKind == DecoderKind.HARDWARE)
            decoder.frameAt(0.5.seconds).use { frame ->
                val buffer = assertNotNull(frame.hardwareBuffer)
                val crop = assertNotNull(frame.hardwareBufferCrop)
                println("VideoDecoderGpuBuffersDeviceTest: HDR10 frame in a ${buffer.width}x${buffer.height} buffer of format ${buffer.format}")
                assertNull(frame.format)
                assertEquals(320 to 192, crop.width() to crop.height())
            }
        }
    }

    @Test
    fun beforeAndroid14OpeningFails() = runBlocking<Unit> {
        assumeTrue(Build.VERSION.SDK_INT < 34)
        assertFailsWith<IllegalArgumentException> { open("cfr-30-h264-128.mp4") }
    }

    /** The emulator's decoders reject FFmpeg's input, so these need a real device of Android 14 or later. */
    private fun assumeGpuBuffers() {
        assumeTrue("GpuBuffers needs Android 14", Build.VERSION.SDK_INT >= 34)
        assumeFalse("no emulator decoder renders to a Surface through FFmpeg", Build.HARDWARE == "ranchu")
    }

    /**
     * The picture's pixels as ARGB, read back from the GPU: the frame's buffer, which a decoder's own is YUV and
     * cannot be copied out of, is drawn pixel for pixel into an RGBA buffer the CPU reads, both labelled sRGB so that
     * its values arrive as they are.
     */
    private fun VideoFrame.readPixels(): Pixels {
        val buffer = assertNotNull(hardwareBuffer)
        val crop = assertNotNull(hardwareBufferCrop)
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        val wrap = assertNotNull(Bitmap.wrapHardwareBuffer(buffer, srgb))
        val target = HardwareBuffer.create(
            crop.width(), crop.height(), HardwareBuffer.RGBA_8888, 1,
            HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_CPU_READ_OFTEN,
        )
        val node = RenderNode("readPixels").also { it.setPosition(0, 0, crop.width(), crop.height()) }
        val canvas = node.beginRecording()
        canvas.drawBitmap(wrap, -crop.left.toFloat(), -crop.top.toFloat(), Paint().apply { isFilterBitmap = false })
        node.endRecording()
        val renderer = HardwareBufferRenderer(target).apply { setContentRoot(node) }
        val drawn = ArrayBlockingQueue<HardwareBufferRenderer.RenderResult>(1)
        renderer.obtainRenderRequest().setColorSpace(srgb).draw(Runnable::run) { drawn.add(it) }
        val result = assertNotNull(drawn.poll(5, TimeUnit.SECONDS), "the GPU drew the frame")
        assertEquals(HardwareBufferRenderer.RenderResult.SUCCESS, result.status)
        result.fence.use { if (it.isValid) assertTrue(it.await(java.time.Duration.ofSeconds(5))) }
        val read = assertNotNull(Bitmap.wrapHardwareBuffer(target, srgb))
        val copy = assertNotNull(read.copy(Bitmap.Config.ARGB_8888, false))
        val argb = IntArray(crop.width() * crop.height())
        copy.getPixels(argb, 0, crop.width(), 0, 0, crop.width(), crop.height())
        copy.recycle()
        read.recycle()
        renderer.close()
        node.discardDisplayList()
        wrap.recycle()
        target.close()
        return Pixels(crop.width(), crop.height(), argb)
    }

    private class Pixels(val width: Int, val height: Int, val argb: IntArray)

    /**
     * Fails unless [scaled] is [full] with each pixel the average of the block of [full] it covers, a whole number
     * of pixels a side: there the GPU's samples lie on the source's pixels, and their average is that box filter.
     */
    private fun assertBoxAverage(full: Pixels, scaled: Pixels, what: String) {
        val stepX = full.width / scaled.width
        val stepY = full.height / scaled.height
        assertEquals(full.width to full.height, scaled.width * stepX to scaled.height * stepY, "a whole reduction")
        var total = 0L
        var worst = 0
        for (y in 0 until scaled.height) for (x in 0 until scaled.width) for (shift in intArrayOf(16, 8, 0)) {
            var sum = 0
            for (sy in 0 until stepY) for (sx in 0 until stepX) {
                sum += full.argb[(y * stepY + sy) * full.width + x * stepX + sx] ushr shift and 0xff
            }
            val error = abs((scaled.argb[y * scaled.width + x] ushr shift and 0xff) - (sum + stepX * stepY / 2) / (stepX * stepY))
            total += error
            worst = maxOf(worst, error)
        }
        val mean = total.toDouble() / (scaled.width * scaled.height * 3)
        println("VideoDecoderGpuBuffersDeviceTest: $what scaled ${stepX}x$stepY differs from the box average by $mean a component, at most $worst")
        assertTrue(mean < 1.0, "$what: a mean error of $mean")
        assertTrue(worst <= 6, "$what: an error of $worst")
        assertEquals(0xff, scaled.argb[0] ushr 24, "opaque")
        assertTrue(scaled.argb.toSet().size > 1, "$what: a picture, not one colour")
    }

    private suspend fun open(
        name: String,
        preference: CodecPreference = CodecPreference.AUTO,
        timeout: Duration = 5.seconds,
        output: VideoOutput.GpuBuffers = VideoOutput.GpuBuffers(),
    ): VideoDecoder {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/video-decoder/$name")) { "Missing fixture $name" }
            .use { it.readBytes() }
        return VideoDecoder.open(MediaSource(name, CommandIo { input(name, Buffer().write(bytes)) }), output, preference, timeout)
    }
}
