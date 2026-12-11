// SPDX-License-Identifier: Apache-2.0
@file:OptIn(
    io.github.aftrolle.ffmpegkmp.bindings.InternalFFmpegKmpApi::class,
    io.github.aftrolle.ffmpegkmp.core.InternalFFmpegKmpApi::class,
)

package io.github.aftrolle.ffmpegkmp.ffplay

import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import io.github.aftrolle.ffmpegkmp.codec.DecoderKind
import io.github.aftrolle.ffmpegkmp.codec.CodecPreference
import io.github.aftrolle.ffmpegkmp.codec.FrameFormat
import io.github.aftrolle.ffmpegkmp.codec.FramePlane
import io.github.aftrolle.ffmpegkmp.codec.FrameSize
import io.github.aftrolle.ffmpegkmp.codec.VideoDecoder
import io.github.aftrolle.ffmpegkmp.codec.VideoFrame
import io.github.aftrolle.ffmpegkmp.codec.VideoOutput
import io.github.aftrolle.ffmpegkmp.codec.hardwareBuffer
import io.github.aftrolle.ffmpegkmp.codec.hardwareBufferCrop
import io.github.aftrolle.ffmpegkmp.core.CommandIo
import io.github.aftrolle.ffmpegkmp.core.MediaSource
import kotlin.math.abs
import kotlin.math.floor
import kotlin.test.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Buffer
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue

/** [FrameImage] on a device, drawn by both of ComposeFrameRenderer's paths, the GPU and the software canvas. */
class FrameImageDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private companion object {
        /** The steps of hdr10-pq-gradient.mp4's ramp, one per column from the left. */
        const val RAMP_STEPS = 256

        /**
         * hdr10-pq-patches.mp4: 80x48 patches of BT.2020 colours, each lit channel at the 10-bit PQ code of 203, 1000
         * or 100 nits, with the light they decode to on sRGB primaries in units of 203 nits (PQ's EOTF, then BT.2020
         * to BT.709), as the CPU converter and the GPU shader compute it.
         */
        val PQ_PATCHES = listOf(
            Patch("red 203", 40, 24, 594, 1.6598, -0.1245, -0.0181),
            Patch("green 203", 120, 24, 594, -0.5874, 1.1324, -0.1005),
            Patch("blue 203", 200, 24, 594, -0.0728, -0.0083, 1.1183),
            Patch("grey 203", 280, 24, 594, 0.9996, 0.9996, 0.9996),
            Patch("cyan 203", 40, 72, 594, -0.6602, 1.1241, 1.0177),
            Patch("magenta 203", 120, 72, 594, 1.5870, -0.1328, 1.1001),
            Patch("yellow 203", 200, 72, 594, 1.0724, 1.0079, -0.1187),
            Patch("grey 100", 280, 72, 520, 0.4937, 0.4937, 0.4937),
            Patch("red 1000", 40, 120, 769, 8.1710, -0.6129, -0.0893),
            Patch("green 1000", 120, 120, 769, -2.8917, 5.5748, -0.4949),
            Patch("blue 1000", 200, 120, 769, -0.3585, -0.0411, 5.5051),
            Patch("grey 1000", 280, 120, 769, 4.9208, 4.9208, 4.9208),
            Patch("cyan 1000", 40, 168, 769, -3.2502, 5.5337, 5.0102),
            Patch("magenta 1000", 120, 168, 769, 7.8125, -0.6540, 5.4158),
            Patch("yellow 1000", 200, 168, 769, 5.2793, 4.9619, -0.5843),
            Patch("black", 280, 168, 0, 0.0, 0.0, 0.0),
        )

        /** hlg-large.mp4: hlg.mp4's quadrants at 320x192, by 10-bit HLG code, through BT.2100's OOTF for 1000 nits. */
        val HLG_PATCHES = listOf(
            Patch("75% grey", 80, 48, 767, 0.9993, 0.9993, 0.9993),
            Patch("white", 240, 48, 1023, 4.9261, 4.9261, 4.9261),
            Patch("75% green", 80, 144, 767, -0.5433, 1.0474, -0.0930),
            Patch("75% red", 240, 144, 767, 1.2700, -0.0953, -0.0139),
        )

        /** Of a patch's largest component, about four PQ codes at 1000 nits, plus a floor for its dark channels. */
        const val PATCH_TOLERANCE = 0.03
        const val PATCH_TOLERANCE_FLOOR = 0.03
    }

    @Test
    fun manyUpdatesWithFewPtsConvertOncePerPtsIntoTwoBitmapsInTurn() = runBlocking<Unit> {
        open("cfr-30.mp4", VideoOutput.Memory()).use { decoder ->
            FrameImage().use { image ->
                val bitmaps = mutableListOf<ImageBitmap>()
                val generations = mutableSetOf<Int>()
                for (index in 0 until 10) {
                    decoder.frameAt(index.seconds / 30).use { frame -> repeat(10) { image.update(frame) } }
                    val shown = assertNotNull(image.shown).image
                    if (index < 2) bitmaps += shown
                    assertSame(bitmaps[index % 2], shown, "the bitmap at frame $index")
                    // AndroidBitmap_unlockPixels gives the bitmap a new generation, which is what HWUI uploads by.
                    generations += shown.asAndroidBitmap().generationId
                }
                assertTrue(bitmaps[0] !== bitmaps[1], "two bitmaps")
                assertEquals(2 to 10, image.allocations to image.conversions)
                assertEquals(10, generations.size)
            }
        }
    }

    @Test
    fun aTargetSizeConvertsFourKFramesIntoBitmapsAtTheStepThatCoversIt() = runBlocking<Unit> {
        open("cfr-30.mp4", VideoOutput.Memory(FrameFormat.Nv12, FrameSize(3840, 2160))).use { decoder ->
            playerFrameImage().use { image ->
                image.targetSize = IntSize(960, 540)
                for (index in 0 until 3) decoder.frameAt(index.seconds / 30).use { assertTrue(image.updateIfOpen(it)) }
                val shown = assertNotNull(image.shown).image.asAndroidBitmap()
                assertEquals(IntSize(960, 540), IntSize(shown.width, shown.height))
                // The clip's 3:2 picture, kept through the scaled frames' sample aspect ratio.
                assertEquals(Size(3240f, 2160f), image.displaySize)
                // A thumbnail: a step of 4K is 240 × 135, and shrinking two steps or more reallocates.
                image.targetSize = IntSize(256, 144)
                for (index in 3 until 6) decoder.frameAt(index.seconds / 30).use { assertTrue(image.updateIfOpen(it)) }
                val small = assertNotNull(image.shown).image.asAndroidBitmap()
                assertEquals(IntSize(480, 270), IntSize(small.width, small.height))
                assertEquals(6 to 6, image.allocations to image.conversions)
            }
        }
    }

    @Test
    fun theSurfaceFallbackConvertsIntoOneBitmapAtTheSizeItDrawsAt() = runBlocking<Unit> {
        val reader = ImageReader.newInstance(480, 270, PixelFormat.RGBA_8888, 2)
        val output = AndroidSurfaceOutput(ContentScale.Fit, 0)
        try {
            output.attachSurface(reader.surface, 480, 270)
            open("cfr-30.mp4", VideoOutput.Memory(FrameFormat.Nv12, FrameSize(3840, 2160))).use { decoder ->
                suspend fun submit(index: Int) {
                    decoder.frameAt(index.seconds / 30).use { assertTrue(output.submitNative(it.retain(), null)) }
                    reader.acquireLatestImage()?.close()
                }
                submit(0)
                assertEquals(IntSize(480, 270), output.bitmapSize, "fitted into 480 × 270")
                // Laid out larger: the next frame grows the bitmap at once.
                output.resize(1920, 1080)
                submit(1)
                assertEquals(IntSize(1920, 1080), output.bitmapSize)
                // One step smaller is not enough to shrink; two are.
                output.resize(1600, 900)
                submit(2)
                assertEquals(IntSize(1920, 1080), output.bitmapSize)
                output.resize(1400, 788)
                submit(3)
                assertEquals(IntSize(1440, 810), output.bitmapSize)
            }
        } finally {
            output.detachSurface()
            reader.close()
        }
    }

    @Test
    fun anUpdateWhileARendererDrawsGivesTheOldFrameOrTheNewOneNeverAMixOnBothPaths() = runBlocking<Unit> {
        for (gpu in listOf(true, false)) {
            // 1080p, so that a conversion and a draw take long enough to overlap.
            open("cfr-30.mp4", VideoOutput.Memory(FrameFormat.Rgba8, FrameSize(1920, 1080))).use { decoder ->
                val images = List(2) { FrameImage() }
                val (image, reference) = images
                // Completed as the renderer under test starts drawing, which is when the update starts.
                var drawing: CompletableDeferred<Unit>? = null
                val renderers = List(2) { index ->
                    renderer<FrameImage>(480, 270, gpu) {
                        Canvas(Modifier.fillMaxSize()) {
                            if (index == 0) drawing?.complete(Unit)
                            drawFrameImage(it)
                        }
                    }
                }
                try {
                    decoder.frameAt(Duration.ZERO).use { first -> images.forEach { it.update(first) } }
                    var before = renderers[1].render(Duration.ZERO, reference).use(::rgba)
                    var mixes = 0
                    for (index in 1 until 150) {
                        val time = index.seconds / 30
                        decoder.frameAt(time).use { frame ->
                            reference.update(frame)
                            val after = renderers[1].render(time, reference).use(::rgba)
                            val drawn = coroutineScope {
                                val started = CompletableDeferred<Unit>().also { drawing = it }
                                val render = async { renderers[0].render(time, image).use(::rgba) }
                                withContext(Dispatchers.Default) {
                                    withTimeout(5.seconds) { started.await() }
                                    image.update(frame)
                                }
                                render.await()
                            }
                            fun matches(expected: IntArray) = drawn.indices.all { abs(drawn[it] - expected[it]) <= 1 }
                            if (!matches(before) && !matches(after)) mixes++
                            before = after
                        }
                    }
                    assertEquals(0, mixes, "GPU $gpu: drawings that were neither the old frame nor the new one")
                } finally {
                    renderers.forEach { it.close() }
                    images.forEach { it.close() }
                }
            }
        }
    }

    @Test
    fun aRendererDrawingAFrameImageMatchesOneDrawingToImageBitmapOnBothPaths() = runBlocking<Unit> {
        for (gpu in listOf(true, false)) {
            open("cfr-30.mp4", VideoOutput.Memory()).use { decoder ->
                FrameImage().use { image ->
                    renderer<FrameImage>(96, 64, gpu) { Canvas(Modifier.fillMaxSize()) { drawFrameImage(it) } }.use { withImage ->
                        renderer<ImageBitmap>(96, 64, gpu) { Image(it, null, Modifier.fillMaxSize()) }.use { withBitmap ->
                            for (index in listOf(0, 45, 46, 149)) {
                                val time = index.seconds / 30
                                val (drawn, expected) = decoder.frameAt(time).use { frame ->
                                    image.update(frame)
                                    val bitmap = frame.toImageBitmap()
                                    withImage.render(time, image).use(::rgba) to withBitmap.render(time, bitmap).use(::rgba)
                                }
                                assertEquals(gpu && Build.VERSION.SDK_INT >= 34, withImage.drewOnGpu, "GPU $gpu")
                                val differing = drawn.indices.count { abs(drawn[it] - expected[it]) > 1 }
                                assertEquals(0, differing, "GPU $gpu, frame $index: $differing components differ")
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun rotatedAndAnamorphicFramesDrawUprightAtTheirDisplayAspectOnBothPaths() = runBlocking<Unit> {
        for (gpu in listOf(true, false)) {
            open("rotated-90.mp4", VideoOutput.Memory()).use { decoder ->
                decoder.frameAt(13.seconds / 30).use { frame -> assertUpright(frame, Size(64f, 96f), gpu) }
            }
            open("cfr-30.mp4", VideoOutput.Memory()).use { decoder ->
                decoder.frameAt(13.seconds / 30).use { frame ->
                    frame.withDisplay(rotationDegrees = 0.0, sampleAspectRatio = 2.0).use { assertUpright(it, Size(192f, 64f), gpu) }
                    frame.withDisplay(rotationDegrees = -90.0, sampleAspectRatio = 2.0).use { assertUpright(it, Size(64f, 192f), gpu) }
                }
            }
        }
    }

    @Test
    fun aGpuBuffersFrameDrawsAsTheSameFrameFromMemoryCroppedUprightAtItsDisplayAspect() = runBlocking<Unit> {
        assumeGpuBuffers()
        open("cfr-30-h264-128.mp4", VideoOutput.GpuBuffers(), CodecPreference.AUTO).use { gpuDecoder ->
            open("cfr-30-h264-128.mp4", VideoOutput.Memory()).use { memoryDecoder ->
                for (index in listOf(0, 13, 46, 149)) {
                    val time = index.seconds / 30
                    gpuDecoder.frameAt(time).use { frame ->
                        memoryDecoder.frameAt(time).use { memory ->
                            val buffer = assertNotNull(frame.hardwareBuffer, "frame $index lies in a HardwareBuffer")
                            println("FrameImageDeviceTest: frame $index in a ${buffer.width}x${buffer.height} buffer, crop ${frame.hardwareBufferCrop}")
                            assertUpright(frame, Size(128f, 128f), gpu = true, reference = memory, tolerance = 4)
                            for ((rotation, display) in listOf(0.0 to Size(256f, 128f), -90.0 to Size(128f, 256f))) {
                                frame.withDisplay(rotation, 2.0).use { shown ->
                                    memory.withDisplay(rotation, 2.0).use { assertUpright(shown, display, gpu = true, reference = it, tolerance = 4) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun framesUpdatingAFrameImageBeforeEachRenderNeverWaitAndShowEachFramesOwnContentsWrappingOnEveryUpdate() = runBlocking<Unit> {
        assumeGpuBuffers()
        open("cfr-30-h264-128.mp4", VideoOutput.GpuBuffers(), CodecPreference.AUTO).use { decoder ->
            FrameImage().use { image ->
                renderer<FrameImage>(128, 128, gpu = true) { Canvas(Modifier.fillMaxSize()) { drawFrameImage(it) } }.use { renderer ->
                    val buffers = mutableSetOf<Long>()
                    var index = 0
                    // The ordinary loop: the decoder's ring of three is the frame decoded ahead and the FrameImage's two.
                    // Each buffer comes round with a new frame, which a wrap made for its earlier one would not show.
                    decoder.frames().collect { frame ->
                        buffers += assertNotNull(frame.hardwareBuffer).id
                        frame.use(image::update)
                        val drawn = renderer.render(frame.pts, image).use(::rgba)
                        assertEquals(index, number(drawn, 128), "the frame drawn at $index")
                        index++
                    }
                    assertEquals(150, index)
                    assertEquals(0, image.allocations, "bitmaps allocated")
                    println("FrameImageDeviceTest: ${image.wrapCount} wraps over $index updates, ${buffers.size} buffers")
                    assertTrue(buffers.size < index, "the ${buffers.size} buffers take turns, so the frames reuse them")
                    assertEquals(index, image.wrapCount, "one wrap per update")
                }
            }
        }
    }

    @Test
    fun aGpuBuffersFrameFailsClearlyOnTheSoftwarePath() = runBlocking<Unit> {
        assumeGpuBuffers()
        open("cfr-30-h264-128.mp4", VideoOutput.GpuBuffers(), CodecPreference.AUTO).use { decoder ->
            FrameImage().use { image ->
                decoder.frameAt(Duration.ZERO).use(image::update)
                renderer<FrameImage>(128, 128, gpu = false) { Canvas(Modifier.fillMaxSize()) { drawFrameImage(it) } }.use { renderer ->
                    val failure = assertFailsWith<IllegalStateException> { renderer.render(Duration.ZERO, image).close() }
                    assertTrue(failure.message!!.contains("GPU canvas"), failure.message)
                }
            }
        }
    }

    /**
     * The HDR check: an HDR10 source through `GpuBuffers`, drawn into an F16 canvas, keeps its 1,000-nit highlight at
     * 1000/203, as the same frame from memory does. HWUI tone maps a PQ-labelled hardware bitmap to SDR on an offscreen
     * canvas (0.79 here), so the wrap is labelled linear sRGB and the renderer's own shader decodes the PQ codes.
     */
    @Test
    fun anHdr10FrameInAGpuBufferKeepsItsHighlightOnAnF16CanvasAsFromMemory() = runBlocking<Unit> {
        assumeGpuBuffers()
        assumeHdrGpuCheck()
        val highlights = listOf(VideoOutput.GpuBuffers(), VideoOutput.Memory(FrameFormat.RgbaF16)).map { output ->
            drawnOnF16("hdr10-pq-large.mp4", output) { it.half(y = 96, x = 280) }
        }
        println("FrameImageDeviceTest: HDR10 highlight ${highlights[0]} through GpuBuffers, ${highlights[1]} from memory")
        highlights.forEach { assertEquals(1000.0 / 203.0, it, 0.15) }
    }

    /**
     * The precision check: a grey PQ ramp of 256 steps, 4 codes apart across the 10-bit range, through `GpuBuffers` and
     * from memory, drawn on an F16 canvas. Each column's light from the GPU stays within one PQ code, in linear light,
     * of the memory path's, which proves the GPU's sampler keeps the buffer's 10 bits. The tolerance adds the half-float
     * rounding of both values.
     */
    /**
     * The same two checks for frames the GPU scaled down first (`GpuBuffers` with a size): a highlight keeps its light, and
     * the ramp, squeezed to a quarter of its height so that its columns stay, keeps every column within one and a half
     * PQ codes of the unscaled buffer's mean over the rows it averaged, which proves the scaled buffer holds the
     * source's 10-bit codes as they were: the half code is the target's rounding of an average of four codes. A code
     * is the step above the column's, since at black that rounding is most of the light there is.
     */
    @Test
    fun hdr10FramesScaledOnTheGpuKeepTheirHighlightAndTheirTenBitsInEveryColumn() = runBlocking<Unit> {
        assumeGpuBuffers()
        assumeHdrGpuCheck()
        val highlight = drawnOnF16("hdr10-pq-large.mp4", VideoOutput.GpuBuffers(VideoOutput.Memory(FrameFormat.Rgba8, FrameSize(160, 96)))) { it.half(y = 96, x = 280) }
        println("FrameImageDeviceTest: HDR10 highlight $highlight through GpuBuffers scaled to 160x96")
        assertEquals(1000.0 / 203.0, highlight, 0.15)
        val (scaled, unscaled) = listOf(VideoOutput.GpuBuffers(VideoOutput.Memory(FrameFormat.Rgba8, FrameSize(320, 48))), VideoOutput.GpuBuffers()).map { output ->
            drawnOnF16("hdr10-pq-gradient.mp4", output) { plane ->
                // Row 96 of the canvas lies between two rows of the scaled frame, which hold the source's rows 92 to 99.
                val rows = if (output.memory.size == null) 92 until 100 else 96..96
                DoubleArray(RAMP_STEPS * 3) { rows.sumOf { y -> plane.half(y = y, x = it / 3, channel = it % 3) } / rows.count() }
            }
        }
        var worst = 0.0
        var worstColumn = 0
        for (column in 0 until RAMP_STEPS) {
            val code = 4 * column
            val tolerance = pqLight(code + 2) - pqLight(code + 1)
            for (channel in 0 until 3) {
                val expected = unscaled[column * 3 + channel]
                val share = abs(scaled[column * 3 + channel] - expected) / (tolerance + abs(expected) / 512)
                if (share > worst) {
                    worst = share
                    worstColumn = column
                }
            }
        }
        println(
            "FrameImageDeviceTest: PQ ramp scaled on the GPU, worst column $worstColumn (code ${4 * worstColumn}): " +
                "${scaled[worstColumn * 3]} scaled, ${unscaled[worstColumn * 3]} unscaled, $worst of one code",
        )
        assertTrue(worst <= 1.5, "column $worstColumn is $worst PQ codes from the unscaled buffer")
    }

    @Test
    fun aPqRampInAGpuBufferStaysWithinOnePqCodeOfTheMemoryPathInEveryColumn() = runBlocking<Unit> {
        assumeGpuBuffers()
        assumeHdrGpuCheck()
        val (gpu, memory) = listOf(VideoOutput.GpuBuffers(), VideoOutput.Memory(FrameFormat.RgbaF16)).map { output ->
            drawnOnF16("hdr10-pq-gradient.mp4", output) { plane ->
                DoubleArray(RAMP_STEPS * 3) { plane.half(y = 96, x = it / 3, channel = it % 3) }
            }
        }
        var worst = 0.0
        var worstColumn = 0
        for (column in 0 until RAMP_STEPS) {
            val code = 4 * column
            val tolerance = (pqLight(code + 1) - pqLight(code - 1)) / 2
            for (channel in 0 until 3) {
                val expected = memory[column * 3 + channel]
                val share = abs(gpu[column * 3 + channel] - expected) / (tolerance + abs(expected) / 512)
                if (share > worst) {
                    worst = share
                    worstColumn = column
                }
            }
        }
        println(
            "FrameImageDeviceTest: PQ ramp, worst column $worstColumn (code ${4 * worstColumn}): " +
                "${gpu[worstColumn * 3]} through GpuBuffers, ${memory[worstColumn * 3]} from memory, ${worst} of one code",
        )
        assertTrue(worst <= 1.0, "column $worstColumn is $worst of one PQ code from the memory path")
    }

    /**
     * The colour check: BT.2020 colour patches in PQ through `GpuBuffers` and from memory, drawn on an F16 canvas and
     * read at their centres against [PQ_PATCHES]. The grey fixtures pass a GPU that converts with BT.709's matrix or
     * ignores the buffer's data space; saturated patches do not.
     */
    @Test
    fun bt2020ColourPatchesInPqThroughGpuBuffersMatchTheirLinearColoursAsFromMemory() = runBlocking<Unit> {
        assertPatchesMatch("hdr10-pq-patches.mp4", PQ_PATCHES)
    }

    /** hlg.mp4's patches at a size hardware decoders take: HLG through the OOTF on both paths. */
    @Test
    fun hlgPatchesThroughGpuBuffersMatchTheirLinearColoursAsFromMemory() = runBlocking<Unit> {
        assertPatchesMatch("hlg-large.mp4", HLG_PATCHES)
    }

    /** A 4K H.264 update: a wrap of the frame's buffer through `GpuBuffers`, a 4K conversion from memory. */
    @Test
    fun aFourKUpdateFromGpuBuffersTakesUnderAMillisecond() = runBlocking<Unit> {
        assumeGpuBuffers()
        val resource = javaClass.getResourceAsStream("/budget/h264-2160p-4s.mp4")
        assumeTrue("Generate the clip first with scripts/generate-budget-clip.sh", resource != null)
        val clip = File.createTempFile("h264-2160p", ".mp4")
        checkNotNull(resource).use { input -> clip.outputStream().use { input.copyTo(it) } }
        try {
            val medians = listOf(VideoOutput.GpuBuffers(), VideoOutput.Memory()).associateWith { output ->
                VideoDecoder.open(MediaSource(clip.path), output, CodecPreference.AUTO).use { decoder ->
                    FrameImage().use { image ->
                        val times = mutableListOf<Long>()
                        decoder.frames(until = 2.seconds).collect { frame ->
                            val started = System.nanoTime()
                            frame.use(image::update)
                            times += System.nanoTime() - started
                        }
                        // The first updates wrap or allocate.
                        times.drop(3).sorted()[(times.size - 3) / 2] / 1e6
                    }
                }
            }
            println("FrameImageDeviceTest: a 4K H.264 update takes ${medians[VideoOutput.GpuBuffers()]} ms through GpuBuffers, " +
                "${medians[VideoOutput.Memory()]} ms from memory")
            assertTrue(checkNotNull(medians[VideoOutput.GpuBuffers()]) < 1.0, "$medians")
        } finally {
            clip.delete()
        }
    }

    /**
     * Each patch of [name] through `GpuBuffers` and from memory, both drawn on an F16 canvas, against its light in
     * [patches] and against each other, within [PATCH_TOLERANCE] of its largest component plus [PATCH_TOLERANCE_FLOOR].
     */
    private suspend fun assertPatchesMatch(name: String, patches: List<Patch>) {
        assumeGpuBuffers()
        assumeHdrGpuCheck()
        val (gpu, memory) = listOf(VideoOutput.GpuBuffers(), VideoOutput.Memory(FrameFormat.RgbaF16)).map { output ->
            drawnOnF16(name, output) { plane -> patches.map { patch -> DoubleArray(3) { plane.half(patch.y, patch.x, it) } } }
        }
        var worst = 0.0
        var worstCase = ""
        for ((index, patch) in patches.withIndex()) {
            val tolerance = PATCH_TOLERANCE * patch.light.maxOf { abs(it) } + PATCH_TOLERANCE_FLOOR
            for (channel in 0 until 3) {
                val drawn = gpu[index][channel]
                val reference = memory[index][channel]
                val expected = patch.light[channel]
                val errors = listOf(
                    "GpuBuffers against the table" to abs(drawn - expected),
                    "memory against the table" to abs(reference - expected),
                    "GpuBuffers against memory" to abs(drawn - reference),
                )
                for ((case, error) in errors) {
                    if (error / tolerance <= worst) continue
                    worst = error / tolerance
                    worstCase = "${patch.name} channel $channel, $case: $drawn through GpuBuffers, $reference from memory, " +
                        "$expected expected"
                }
            }
        }
        println("FrameImageDeviceTest: $name, worst patch $worstCase, $worst of the tolerance")
        assertTrue(worst <= 1.0, "$name: $worstCase, $worst of the tolerance")
    }

    /**
     * Draws [frame] through a [FrameImage] into a renderer of its display size, which must be
     * [display], and checks each drawn pixel against the [reference] pixel it shows, within
     * [tolerance]: the frame turned anticlockwise by its rotation, as FFmpeg shows it, and stretched
     * by its sample aspect ratio. Only pixels where the frame is flat are compared, since edges
     * blend as they are scaled.
     */
    private suspend fun assertUpright(frame: VideoFrame, display: Size, gpu: Boolean, reference: VideoFrame = frame, tolerance: Int = 3) {
        val image = FrameImage().apply { update(frame) }
        assertEquals(display, image.displaySize, "$frame")
        val width = display.width.toInt()
        val height = display.height.toInt()
        val drawn = renderer<FrameImage>(width, height, gpu) { Canvas(Modifier.fillMaxSize()) { drawFrameImage(it) } }
            .use { renderer -> renderer.render(frame.pts, image).use(::rgba) }
        image.close()
        val pixels = reference.toImageBitmap().asAndroidBitmap()
        val turn = uprightTurn(frame.rotationDegrees)
        val stretchedWidth = frame.width * frame.sampleAspectRatio
        fun source(x: Int, y: Int, channel: Int): Int? =
            if (x !in 0 until frame.width || y !in 0 until frame.height) null else pixels.getPixel(x, y) shr (16 - 8 * channel) and 0xff
        var compared = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                // The display pixel's centre, back through the clockwise turn, then the stretch.
                val (stretchedX, frameY) = when (turn) {
                    0f -> (x + 0.5) to (y + 0.5)
                    90f -> (y + 0.5) to (frame.height - (x + 0.5))
                    270f -> (stretchedWidth - (y + 0.5)) to (x + 0.5)
                    else -> error("Not a turn this test draws: $turn")
                }
                val sourceX = floor(stretchedX / frame.sampleAspectRatio).toInt()
                val sourceY = floor(frameY).toInt()
                val flat = (0 until 3).all { channel ->
                    val centre = source(sourceX, sourceY, channel) ?: return@all false
                    (-1..1).all { dy -> (-1..1).all { dx -> source(sourceX + dx, sourceY + dy, channel)?.let { abs(it - centre) <= 2 } == true } }
                }
                if (!flat) continue
                compared++
                for (channel in 0 until 3) {
                    val actual = drawn[(y * width + x) * 4 + channel]
                    val expected = assertNotNull(source(sourceX, sourceY, channel))
                    assertTrue(
                        abs(actual - expected) <= tolerance,
                        "GPU $gpu, $frame at ($x, $y) channel $channel: $actual, expected $expected",
                    )
                }
            }
        }
        assertTrue(compared > width * height / 2, "$frame: only $compared of ${width * height} pixels are flat")
    }

    private fun <T> renderer(width: Int, height: Int, gpu: Boolean, content: @androidx.compose.runtime.Composable (T) -> Unit) =
        ComposeFrameRenderer(context, width, height, FrameFormat.Rgba8, Density(1f), gpu, content)

    /** Another reference to [this] frame's pixels, reported with another rotation and sample aspect ratio. */
    private fun VideoFrame.withDisplay(rotationDegrees: Double, sampleAspectRatio: Double): VideoFrame {
        gpuBuffer?.let { return VideoFrame.of(it.retain(), pts, duration, width, height, rotationDegrees, sampleAspectRatio) }
        return useNative { native ->
            VideoFrame.of(checkNotNull(native).retain(), pts, duration, width, height, rotationDegrees, sampleAspectRatio)
        }
    }

    /** The 12-bit frame number the fixture generator draws as 16x16 cells in the top rows, read from RGBA8 [pixels]. */
    private fun number(pixels: IntArray, width: Int): Int = (0 until 12).sumOf { bit ->
        val x = (bit % 6) * 16 + 8
        val y = (bit / 6) * 16 + 8
        if (pixels[(y * width + x) * 4 + 1] > 128) 1 shl bit else 0
    }

    /** The half float at [x], [y] in [channel] of an RGBA F16 plane. */
    private fun FramePlane.half(y: Int, x: Int, channel: Int = 0): Double {
        val offset = y * rowBytes + (x * 4 + channel) * 2
        val bits = (bytes[offset].toInt() and 0xff) or (bytes[offset + 1].toInt() and 0xff shl 8)
        val exponent = bits shr 10 and 0x1f
        val magnitude = if (exponent == 0) {
            (bits and 0x3ff) / 1024.0 / 16384.0
        } else {
            (1 + (bits and 0x3ff) / 1024.0) * Math.pow(2.0, exponent - 15.0)
        }
        return if (bits and 0x8000 != 0) -magnitude else magnitude
    }

    /** The frame at 0.5 s of [name] through [output], drawn on a 320x192 F16 canvas and read from the canvas's plane. */
    private suspend fun <T : Any> drawnOnF16(name: String, output: VideoOutput, read: (FramePlane) -> T): T =
        open(name, output, CodecPreference.AUTO).use { decoder ->
            if (output is VideoOutput.GpuBuffers && decoder.decoderKind != DecoderKind.HARDWARE) {
                println("FrameImageDeviceTest: no hardware decoder takes $name, skipping")
                assumeTrue("a hardware decoder takes $name", false)
            }
            FrameImage().use { image ->
                ComposeFrameRenderer<FrameImage>(context, 320, 192, FrameFormat.RgbaF16, Density(1f), true) {
                    Canvas(Modifier.fillMaxSize()) { drawFrameImage(it) }
                }.use { renderer ->
                    decoder.frameAt(0.5.seconds).use { frame ->
                        assertEquals(output is VideoOutput.GpuBuffers, frame.hardwareBuffer != null, "$output")
                        image.update(frame)
                        renderer.render(frame.pts, image).use { drawn ->
                            assertTrue(renderer.drewOnGpu)
                            checkNotNull(drawn.usePlanes { planes -> read(planes.single()) })
                        }
                    }
                }
            }
        }

    /** PQ's light at the 10-bit [code], in units of 203 nits: the EOTF of ST 2084. */
    private fun pqLight(code: Int): Double {
        val m1 = 2610.0 / 16384
        val m2 = 2523.0 / 32
        val c1 = 3424.0 / 4096
        val c2 = 2413.0 / 128
        val c3 = 2392.0 / 128
        val signal = Math.pow(code.coerceIn(0, 1023) / 1023.0, 1 / m2)
        return Math.pow(maxOf(signal - c1, 0.0) / (c2 - c3 * signal), 1 / m1) * 10000 / 203
    }

    /** The HDR checks run only with the `hdrGpuCheck=true` instrumentation argument. */
    private fun assumeHdrGpuCheck() = assumeTrue(
        "Runs only with the hdrGpuCheck=true instrumentation argument",
        InstrumentationRegistry.getArguments().getString("hdrGpuCheck") == "true",
    )

    /** The emulator's decoders reject FFmpeg's input, so `GpuBuffers` needs a real device of Android 14 or later. */
    private fun assumeGpuBuffers() {
        assumeTrue("GpuBuffers needs Android 14", Build.VERSION.SDK_INT >= 34)
        assumeFalse("no emulator decoder renders to a Surface through FFmpeg", Build.HARDWARE == "ranchu")
    }

    /** An RGBA8 frame's components, rows packed. */
    private fun rgba(frame: VideoFrame): IntArray = assertNotNull(
        frame.usePlanes { planes ->
            val plane = planes.single()
            IntArray(frame.width * frame.height * 4) { index ->
                val pixel = index / 4
                plane.bytes[pixel / frame.width * plane.rowBytes + pixel % frame.width * 4 + index % 4].toInt() and 0xff
            }
        },
    )

    /** A patch of a fixture: its centre, the 10-bit code of its lit channels, and its light on sRGB primaries, 1.0 at 203 nits. */
    private class Patch(val name: String, val x: Int, val y: Int, val code: Int, red: Double, green: Double, blue: Double) {
        val light = doubleArrayOf(red, green, blue)
    }

    private suspend fun open(name: String, output: VideoOutput, preference: CodecPreference = CodecPreference.SOFTWARE): VideoDecoder {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/video-decoder/$name")) { "Missing fixture $name" }
            .use { it.readBytes() }
        return VideoDecoder.open(
            MediaSource(name, CommandIo { input(name, Buffer().write(bytes)) }),
            output,
            preference,
        )
    }
}
