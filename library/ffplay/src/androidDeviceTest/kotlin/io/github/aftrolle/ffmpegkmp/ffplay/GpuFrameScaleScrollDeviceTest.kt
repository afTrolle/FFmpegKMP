// SPDX-License-Identifier: Apache-2.0
package io.github.aftrolle.ffmpegkmp.ffplay

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.platform.app.InstrumentationRegistry
import io.github.aftrolle.ffmpegkmp.codec.FrameFormat
import io.github.aftrolle.ffmpegkmp.codec.FrameSize
import io.github.aftrolle.ffmpegkmp.codec.VideoDecoder
import io.github.aftrolle.ffmpegkmp.codec.VideoDecodingException
import io.github.aftrolle.ffmpegkmp.codec.VideoOutput
import io.github.aftrolle.ffmpegkmp.core.MediaSource
import java.io.File
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue

/**
 * What frames scaled on the GPU cost the app's own drawing: a list that scrolls a fixed distance every display
 * frame, under a row of tiles that each show a 4K clip from a decoder of its own at the clip's rate. A scaled frame
 * is one more pass on HWUI's render thread, which also draws the window, so the question is whether the window's
 * frames get later. For each clip it runs the list alone, then with the decoders handing out MediaCodec's buffers
 * as they are, then with them scaled to the tile's size, and logs under [TAG] the window's frames as `FrameMetrics`
 * reports them (their whole time, the render thread's part of it, the GPU's, and how many passed their deadline)
 * and the time a `frameAt` took. It measures rather than checks, so it runs only when asked, after
 * `scripts/generate-budget-clip.sh` has made its clips:
 *
 * ```
 * ./gradlew :library:ffplay:connectedAndroidDeviceTest \
 *   -Pandroid.testInstrumentationRunnerArguments.class=io.github.aftrolle.ffmpegkmp.ffplay.GpuFrameScaleScrollDeviceTest \
 *   -Pandroid.testInstrumentationRunnerArguments.gpuScaleScroll=true
 * ```
 *
 * `sources` sets how many decoders (4), and `rounds` how often each case runs (3); a case's rounds are pooled.
 */
class GpuFrameScaleScrollDeviceTest {
    @Test
    fun measure() = runBlocking<Unit> {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("Runs only with the gpuScaleScroll=true instrumentation argument", arguments.getString("gpuScaleScroll") == "true")
        assumeTrue("GPU buffer output needs Android 14", Build.VERSION.SDK_INT >= 34)
        assumeFalse("no emulator decoder renders to a Surface through FFmpeg", Build.HARDWARE == "ranchu")
        // JavaCPP's default limit, twice the heap, stops four 4K decoders; the measurement lifts it.
        System.setProperty("org.bytedeco.javacpp.maxPhysicalBytes", "0")
        System.setProperty("org.bytedeco.javacpp.maxBytes", "0")
        val sources = arguments.getString("sources")?.toInt() ?: 4
        val rounds = arguments.getString("rounds")?.toInt() ?: 3
        TimingHost().use { host ->
            val images = List(sources) { FrameImage() }
            host.show { Screen(images) }
            delay(2.seconds)
            val width = host.onMain { host.activity.window.decorView.width }
            // The tile's size in pixels, which is the size the frames are drawn at.
            val tile = FrameSize(width / sources, width / sources * 9 / 16)
            Log.i(TAG, "${host.display()}, $sources tiles of ${tile.width}x${tile.height}")
            val clips = arguments.getString("clips")?.split('+') ?: listOf("h264-2160p-4s.mp4", "hevc-2160p-pq-4s.mp4")
            for (name in clips) {
                val resource = javaClass.getResourceAsStream("/budget/$name")
                assumeTrue("Generate the clips first with scripts/generate-budget-clip.sh", resource != null)
                val clip = File.createTempFile("gpu-scale-scroll", ".mp4")
                checkNotNull(resource).use { input -> clip.outputStream().use { input.copyTo(it) } }
                try {
                    val cases = listOf(
                        "the list alone" to null,
                        "MediaCodec's buffers, unscaled" to VideoOutput.GpuBuffers(),
                        "scaled on the GPU to the tile" to VideoOutput.GpuBuffers(VideoOutput.Memory(FrameFormat.Rgba8, tile)),
                    )
                    for ((what, output) in cases) {
                        val window = ArrayList<Frame>()
                        val decodes = ArrayList<Duration>()
                        var kinds = ""
                        repeat(rounds) {
                            // The last round's decoders close on their own threads; MediaCodec has them back first.
                            delay(2.seconds)
                            // Four 4K 10-bit decoders at once are more than MediaCodec always keeps up: a round one fails in is left out.
                            val round = try {
                                round(host, clip, images, output)
                            } catch (failure: VideoDecodingException) {
                                Log.w(TAG, "$name, $what: a round failed and is left out: ${failure.message}")
                                return@repeat
                            }
                            window += round.window
                            decodes += round.decodes
                            kinds = round.kinds
                        }
                        report("$name, $sources decoders, $what$kinds", window, decodes)
                    }
                } finally {
                    clip.delete()
                }
            }
            images.forEach(FrameImage::close)
        }
    }

    private class Frame(val total: Long, val renderThread: Long, val gpu: Long, val deadline: Long)

    private class Round(val window: List<Frame>, val decodes: List<Duration>, val kinds: String)

    /**
     * One pass over the clip: each decoder takes the frame of each frame time as that time comes, and the window's
     * frames are collected from the end of the warm-up until the last frame. With no [output], the same time passes
     * with the list alone.
     */
    private suspend fun round(host: TimingHost, clip: File, images: List<FrameImage>, output: VideoOutput?): Round {
        val decoders = if (output == null) emptyList() else images.map { VideoDecoder.open(MediaSource(clip.path), output, timeout = 20.seconds) }
        val metrics = WindowFrames(host.activity.window)
        try {
            val started = TimeSource.Monotonic.markNow()
            val decodes = coroutineScope {
                val playing = decoders.mapIndexed { index, decoder ->
                    async(Dispatchers.Default) {
                        val times = ArrayList<Duration>()
                        for (frame in 0 until FRAMES) {
                            delay(frame.seconds / FRAME_RATE - started.elapsedNow())
                            val asked = TimeSource.Monotonic.markNow()
                            decoder.frameAt(frame.seconds / FRAME_RATE).use(images[index]::update)
                            if (frame >= WARM_UP) times += asked.elapsedNow()
                        }
                        times
                    }
                }
                delay(WARM_UP.seconds / FRAME_RATE - started.elapsedNow())
                host.onMain { metrics.start() }
                delay(FRAMES.seconds / FRAME_RATE - started.elapsedNow())
                host.onMain { metrics.stop() }
                playing.awaitAll().flatten()
            }
            val kinds = if (decoders.isEmpty()) "" else " (${decoders.map { it.decoderKind }.distinct().joinToString()})"
            return Round(metrics.frames(), decodes, kinds)
        } finally {
            decoders.forEach(VideoDecoder::close)
            metrics.close()
        }
    }

    private fun report(what: String, window: List<Frame>, decodes: List<Duration>) {
        fun List<Long>.at(percent: Int): String = sorted().let { "%.2f".format(it[(it.size * percent / 100).coerceAtMost(it.size - 1)] / 1e6) }
        fun figures(values: List<Long>): String = if (values.isEmpty()) "none" else "${values.at(50)}/${values.at(95)}/${values.at(99)}/${values.at(100)} ms"
        val late = window.count { it.total > it.deadline }
        val line = buildString {
            append("$what: ${window.size} window frames, ${"%.1f".format(late * 100.0 / window.size)}% past their deadline ($late); ")
            append("median/p95/p99/max: whole frame ${figures(window.map { it.total })}, ")
            append("render thread ${figures(window.map { it.renderThread })}, GPU ${figures(window.map { it.gpu })}")
            if (decodes.isNotEmpty()) append("; frameAt ${figures(decodes.map { it.inWholeNanoseconds })} over ${decodes.size}")
        }
        Log.i(TAG, line)
    }

    /** The window's frames from [start] to [stop], as its `FrameMetrics` report them on a thread of their own. */
    private class WindowFrames(private val window: Window) : AutoCloseable {
        private val thread = HandlerThread("GpuFrameScaleScroll metrics").apply { start() }
        private val frames = ArrayList<Frame>()
        private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val frame = Frame(
                total = metrics.getMetric(FrameMetrics.TOTAL_DURATION),
                renderThread = metrics.getMetric(FrameMetrics.SYNC_DURATION) + metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION) +
                    metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION),
                gpu = metrics.getMetric(FrameMetrics.GPU_DURATION),
                deadline = metrics.getMetric(FrameMetrics.DEADLINE),
            )
            synchronized(frames) { frames += frame }
        }

        fun start() = window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))

        fun stop() = window.removeOnFrameMetricsAvailableListener(listener)

        fun frames(): List<Frame> = synchronized(frames) { frames.toList() }

        override fun close() {
            thread.quitSafely()
        }
    }

    private companion object {
        const val TAG = "GpuFrameScaleScroll"
        const val FRAME_RATE = 24
        const val FRAMES = 96
        const val WARM_UP = 12
    }
}

/** The tiles in a row over a list of rows that moves a fixed distance every display frame. */
@androidx.compose.runtime.Composable
private fun Screen(images: List<FrameImage>) {
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(Modifier.fillMaxWidth()) {
            for (image in images) {
                Canvas(Modifier.weight(1f).aspectRatio(16f / 9f)) { drawFrameImage(image) }
            }
        }
        val list = rememberLazyListState()
        LaunchedEffect(list) {
            while (true) {
                withFrameNanos { }
                list.scrollBy(14f)
            }
        }
        LazyColumn(Modifier.fillMaxSize(), state = list) {
            items(1_000_000) { index ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Box(Modifier.size(48.dp).background(Color(0xFF000000 or (index * 2654435761L and 0xFFFFFF))))
                    Column(Modifier.padding(start = 16.dp)) {
                        BasicText("Row $index of the list", style = TextStyle(fontSize = 18.sp))
                        BasicText("Scrolls under ${images.size} clips, a fixed distance a frame", style = TextStyle(fontSize = 14.sp, color = Color.Gray))
                    }
                }
            }
        }
    }
}
