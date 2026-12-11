// SPDX-License-Identifier: Apache-2.0
package io.github.aftrolle.ffmpegkmp.codec

import android.os.Build
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.aftrolle.ffmpegkmp.core.MediaSource
import java.io.File
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue

/**
 * What a 4K clip's frames cost at the size they are drawn at, each way a decoder hands them out small: MediaCodec's
 * buffers as they are, those scaled on the GPU ([VideoOutput.GpuBuffers] with a size), and frames in memory scaled by the
 * converter ([VideoOutput.Memory.size]), in RGBA8 and for the HDR clip in RGBA F16 too. It logs the time a
 * frame takes under [TAG], decoding included, over [FRAMES] frames walked forward after a warm-up. It measures rather than
 * checks, so it runs only when asked, after `scripts/generate-budget-clip.sh` has made its clips:
 *
 * ```
 * ./gradlew :library:codec:connectedAndroidDeviceTest \
 *   -Pandroid.testInstrumentationRunnerArguments.class=io.github.aftrolle.ffmpegkmp.codec.GpuFrameScaleCostDeviceTest \
 *   -Pandroid.testInstrumentationRunnerArguments.gpuScaleCost=true
 * ```
 */
class GpuFrameScaleCostDeviceTest {
    @Test
    fun measure() = runBlocking<Unit> {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Runs only with the gpuScaleCost=true instrumentation argument", arguments.getString("gpuScaleCost") == "true")
        assumeTrue("GPU buffer output needs Android 14", Build.VERSION.SDK_INT >= 34)
        assumeFalse("no emulator decoder renders to a Surface through FFmpeg", Build.HARDWARE == "ranchu")
        for (name in listOf("h264-2160p-4s.mp4", "hevc-2160p-pq-4s.mp4")) {
            val resource = javaClass.getResourceAsStream("/budget/$name")
            assumeTrue("Generate the clips first with scripts/generate-budget-clip.sh", resource != null)
            val clip = File.createTempFile("gpu-scale", ".mp4")
            checkNotNull(resource).use { input -> clip.outputStream().use { input.copyTo(it) } }
            try {
                for (size in listOf(FrameSize(960, 540), FrameSize(480, 270))) {
                    val outputs = buildList {
                        add("MediaCodec's buffers, unscaled" to VideoOutput.GpuBuffers())
                        add("GPU buffers scaled on the GPU" to VideoOutput.GpuBuffers(VideoOutput.Memory(FrameFormat.Rgba8, size)))
                        add("memory RGBA8 scaled by the converter" to VideoOutput.Memory(FrameFormat.Rgba8, size))
                        if (name.startsWith("hevc")) add("memory RGBA F16 scaled by the converter" to VideoOutput.Memory(FrameFormat.RgbaF16, size))
                    }
                    for ((what, output) in outputs) measure(clip, name, size, what, output)
                }
            } finally {
                clip.delete()
            }
        }
    }

    private suspend fun measure(clip: File, name: String, size: FrameSize, what: String, output: VideoOutput) {
        VideoDecoder.open(MediaSource(clip.absolutePath), output, timeout = 20.seconds).use { decoder ->
            repeat(WARM_UP) { decoder.frameAt(it.seconds / 24).close() }
            val times = (WARM_UP until WARM_UP + FRAMES).map { index ->
                val started = TimeSource.Monotonic.markNow()
                decoder.frameAt(index.seconds / 24).close()
                started.elapsedNow()
            }.sorted()
            val mean = times.reduce { sum, time -> sum + time } / FRAMES
            val line = "$name at ${size.width}x${size.height}, $what (${decoder.decoderKind}): " +
                "${times[FRAMES / 2]} a frame (median), $mean mean, ${times.last()} at most"
            Log.i(TAG, line)
        }
    }

    private companion object {
        const val TAG = "GpuFrameScaleCost"
        const val WARM_UP = 8
        const val FRAMES = 72
    }
}
