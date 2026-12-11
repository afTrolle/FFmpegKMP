// SPDX-License-Identifier: LGPL-2.1-or-later
@file:OptIn(io.github.aftrolle.ffmpegkmp.bindings.InternalFFmpegKmpApi::class)

package io.github.aftrolle.ffmpegkmp.bindings

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.ColorSpace
import android.graphics.HardwareBufferRenderer
import android.graphics.Paint
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.HardwareBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Scales a decoder's GPU frames down on the GPU, each into a buffer of a ring it keeps, so that a
 * frame drawn far below its source's size does not alias: HWUI draws a hardware bitmap with one
 * bilinear sample and no mipmaps, which reads two source pixels along each axis however many the
 * drawn pixel covers.
 *
 * HWUI draws each frame, as `ComposeFrameRenderer` draws its canvas: the frame's buffer, wrapped in
 * a bitmap, through a shader that averages [gpuScaleTaps] bilinear samples along each axis for every
 * pixel, each between two of the source pixels the pixel covers, into a `HardwareBufferRenderer`
 * over the target. That is one pass with no pixel read into
 * memory. Both ends are labelled sRGB, so Skia hands the shader the buffer's values as the GPU's YUV
 * to RGB conversion left them and writes the average back untouched: an SDR frame keeps the codes of
 * its own primaries and a PQ or HLG frame its PQ or HLG codes, for whoever draws the target to read
 * exactly as it reads the decoder's own buffer. The codes are averaged as they are, not as light,
 * as the memory frames' scaler averages them.
 *
 * Targets are `RGBA_8888`, or `RGBA_1010102` for sources deeper than 8 bits, and their own size:
 * the picture fills them. At most [maxBuffers] are handed out at once, as many as the decoder's
 * ring, and one goes back to the ring when its last reference is released; a change of size frees
 * the old ones as they come back. Android 14 (API 34) and later, as the decoder's GPU frames are.
 *
 * [scale] and [close] run on the decoder's thread; a target's release may come from any.
 */
internal class GpuFrameScaler(private val maxBuffers: Int) : AutoCloseable {
    /** Guards the ring; [changed] is signalled when a target comes back, and on [wake]. */
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val free = ArrayDeque<Target>()

    /** Targets handed out and not yet released, of any size. */
    private var held = 0
    private var closed = false

    private val shaders = HashMap<Int, RuntimeShader>()
    private val paint = Paint()

    /**
     * The wraps of the last two frames scaled: a wrap made once for a buffer would go on showing its
     * first frame, since HWUI caches the texture it makes of a hardware bitmap, and a target's
     * display list names its wrap until the target is drawn again.
     */
    private val wraps = ArrayDeque<Bitmap>(3)

    /**
     * A new buffer of [width] × [height] holding [source]'s picture scaled to it, once the GPU has
     * finished it; [source] stays the caller's. [deepColor] is whether the source is deeper than 8 bits.
     *
     * Waits until [deadline], in [System.nanoTime], for the GPU, and while every target is held a
     * short grace for one to come back. Throws [NativeVideoDecoderException]:
     * [NativePlayerError.TIMED_OUT] past the deadline, [NativePlayerError.RING_FULL] past the grace,
     * `AVERROR_EXIT` once [cancelled] says so, and [NativePlayerError.UNSUPPORTED] where the GPU
     * does not draw the frame.
     */
    fun scale(
        source: NativeGpuBuffer,
        width: Int,
        height: Int,
        deepColor: Boolean,
        deadline: Long,
        cancelled: () -> Boolean = { false },
    ): NativeGpuBuffer {
        val format = if (deepColor) HardwareBuffer.RGBA_1010102 else HardwareBuffer.RGBA_8888
        val target = acquire(width, height, format, deadline, cancelled)
        try {
            draw(source, target, deadline)
        } catch (failure: Throwable) {
            release(target)
            throw failure
        }
        return NativeGpuBuffer(
            target.buffer, target.buffer.id, 0, 0, width, height, source.colorTransfer, source.colorPrimaries,
        ) { release(target) }
    }

    /** Wakes a [scale] that is waiting for a target, for it to ask whether it is cancelled. Any thread. */
    fun wake() {
        lock.withLock { changed.signalAll() }
    }

    /** Frees the targets in the ring; those handed out are freed as they are released. */
    override fun close() {
        lock.withLock {
            closed = true
            free.forEach(Target::close)
            free.clear()
            changed.signalAll()
        }
        wraps.forEach(Bitmap::recycle)
        wraps.clear()
    }

    /** A target of [width] × [height] and [format] nobody holds: one of the ring, or a new one. */
    private fun acquire(width: Int, height: Int, format: Int, deadline: Long, cancelled: () -> Boolean): Target = lock.withLock {
        check(!closed) { "The GPU frame scaler is closed" }
        var ringFullBy = 0L
        while (held >= maxBuffers) {
            if (cancelled() || closed) {
                throw NativeVideoDecoderException("The wait for a buffer to scale a frame into was interrupted", AVERROR_EXIT)
            }
            val now = System.nanoTime()
            if (ringFullBy == 0L) ringFullBy = now + SCALE_RING_GRACE_NANOS
            val until = minOf(deadline, ringFullBy)
            if (now >= until) {
                throw NativeVideoDecoderException(
                    "Could not take a buffer to scale a frame into: all $maxBuffers are held",
                    NativePlayerError.RING_FULL,
                )
            }
            changed.awaitNanos(until - now)
        }
        // Targets of a size no longer asked for go as they are found.
        while (true) {
            val target = free.removeFirstOrNull() ?: break
            if (target.holds(width, height, format)) {
                held++
                return@withLock target
            }
            target.close()
        }
        val target = try {
            Target(width, height, format)
        } catch (failure: RuntimeException) {
            throw NativeVideoDecoderException(
                "Could not make a ${width}x$height GPU buffer to scale a frame into: ${failure.message}",
                NativePlayerError.UNSUPPORTED,
            )
        }
        held++
        target
    }

    private fun release(target: Target) {
        lock.withLock {
            held--
            if (closed) target.close() else free.addLast(target)
            changed.signalAll()
        }
    }

    private fun draw(source: NativeGpuBuffer, target: Target, deadline: Long) {
        val buffer = source.handle as HardwareBuffer
        val cropWidth = source.cropRight - source.cropLeft
        val cropHeight = source.cropBottom - source.cropTop
        val scaleX = cropWidth.toFloat() / target.width
        val scaleY = cropHeight.toFloat() / target.height
        val wrap = Bitmap.wrapHardwareBuffer(buffer, srgb)
            ?: throw NativeVideoDecoderException("Could not wrap the frame's buffer in a bitmap", NativePlayerError.UNSUPPORTED)
        wraps.addLast(wrap)
        while (wraps.size > 2) wraps.removeFirst().recycle()
        val shader = shader(gpuScaleTaps(cropWidth, target.width), gpuScaleTaps(cropHeight, target.height))
        shader.setInputShader("image", BitmapShader(wrap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            filterMode = BitmapShader.FILTER_MODE_LINEAR
        })
        shader.setFloatUniform("origin", source.cropLeft.toFloat(), source.cropTop.toFloat())
        shader.setFloatUniform("scale", scaleX, scaleY)
        shader.setFloatUniform(
            "crop", source.cropLeft.toFloat(), source.cropTop.toFloat(), source.cropRight.toFloat(), source.cropBottom.toFloat(),
        )
        paint.shader = shader
        target.render(paint, deadline)
    }

    /** The shader averaging [tapsX] × [tapsY] samples; the counts are constants of its source, as a shader's loops need. */
    private fun shader(tapsX: Int, tapsY: Int): RuntimeShader =
        shaders.getOrPut(tapsX * (GPU_SCALE_MAX_TAPS + 1) + tapsY) {
            RuntimeShader(scaleShader(tapsX, tapsY)).apply { setFloatUniform("one", 1f) }
        }

    /** One buffer of the ring, with the renderer and display list that draw into it. */
    private class Target(val width: Int, val height: Int, val format: Int) {
        val buffer: HardwareBuffer = HardwareBuffer.create(
            width, height, format, 1, HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
        )

        // Positioned through `also`: inside `apply` the node's own zero-sized width and height would shadow these.
        private val node = RenderNode("FFmpegKMP GpuFrameScaler").also { it.setPosition(0, 0, width, height) }
        private val renderer = HardwareBufferRenderer(buffer).apply { setContentRoot(node) }

        fun holds(width: Int, height: Int, format: Int): Boolean = this.width == width && this.height == height && this.format == format

        /** Fills the buffer with [paint], and waits until the GPU has finished it. */
        fun render(paint: Paint, deadline: Long) {
            val canvas = node.beginRecording()
            try {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            } finally {
                node.endRecording()
            }
            val drawn = ArrayBlockingQueue<HardwareBufferRenderer.RenderResult>(1)
            renderer.obtainRenderRequest().setColorSpace(srgb).draw(Runnable::run) { drawn.add(it) }
            val result = drawn.poll(nanosLeft(deadline), TimeUnit.NANOSECONDS)
                ?: throw NativeVideoDecoderException("The GPU did not scale the frame in time", NativePlayerError.TIMED_OUT)
            if (result.status != HardwareBufferRenderer.RenderResult.SUCCESS) {
                throw NativeVideoDecoderException("The GPU could not scale the frame (${result.status})", NativePlayerError.UNSUPPORTED)
            }
            result.fence.use { fence ->
                if (fence.isValid && !fence.await(java.time.Duration.ofNanos(nanosLeft(deadline)))) {
                    throw NativeVideoDecoderException("The GPU did not finish scaling the frame in time", NativePlayerError.TIMED_OUT)
                }
            }
        }

        fun close() {
            renderer.close()
            node.discardDisplayList()
            buffer.close()
        }
    }
}

/** How long is left until [deadline], in [System.nanoTime], and at most [GPU_WAIT_NANOS], which bounds a call without one. */
private fun nanosLeft(deadline: Long): Long = (deadline - System.nanoTime()).coerceIn(0, GPU_WAIT_NANOS)

/**
 * The average of [tapsX] × [tapsY] bilinear samples of `image` spread evenly over the area one pixel
 * covers: `scale` source pixels a pixel from `origin`, each sample held inside `crop`, the picture.
 * With one sample along an axis it is the plain bilinear sample. `one` is 1: a GPU that would sum
 * what it reads from an RGBA or 10-bit texture in half floats, which hold a 10-bit code only to
 * half a code, keeps full floats for a product with a uniform.
 */
internal fun scaleShader(tapsX: Int, tapsY: Int): String = """
uniform shader image;
uniform float2 origin;
uniform float2 scale;
uniform float4 crop;
uniform float one;

half4 main(float2 coord) {
    float2 centre = coord * scale + origin;
    float3 sum = float3(0.0);
    for (int y = 0; y < $tapsY; y++) {
        for (int x = 0; x < $tapsX; x++) {
            float2 offset = (float2(float(x), float(y)) + 0.5) / float2($tapsX.0, $tapsY.0) - 0.5;
            float2 at = clamp(centre + offset * scale, crop.xy + 0.5, crop.zw - 0.5);
            sum += float3(image.eval(at).rgb) * one;
        }
    }
    return half4(half3(sum / ${tapsX * tapsY}.0), 1.0);
}
"""

private val srgb: ColorSpace by lazy { ColorSpace.get(ColorSpace.Named.SRGB) }

/** As long as a frame waits for an image of the decoder's while the caller holds them all. */
private const val SCALE_RING_GRACE_NANOS = 250_000_000L

/** How long the GPU gets for one frame where the call has no deadline. */
private const val GPU_WAIT_NANOS = 5_000_000_000L

/** `AVERROR_EXIT`, what an interrupted native call returns. */
private const val AVERROR_EXIT = -0x54495845
