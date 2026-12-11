// SPDX-License-Identifier: LGPL-2.1-or-later
@file:OptIn(io.github.aftrolle.ffmpegkmp.bindings.InternalFFmpegKmpApi::class)

package io.github.aftrolle.ffmpegkmp.bindings

/** The images in a GPU buffer decoder's `ImageReader`: its ring. */
internal const val GPU_BUFFER_RING = 3

/**
 * A [NativeVideoDecoderOutput.GPU_BUFFERS] decoder: [decoder] renders each hardware frame into
 * [images]' Surface, stamped with its pts, and [frameAt] hands it out as the image with that
 * timestamp, in a [NativeGpuBuffer] that closes the image with the frame's last reference.
 * Software frames, from the `AUTO` fallback, pass through in memory, converted and scaled as the
 * memory format says. Sources deeper than 8 bits stay
 * on the GPU when a hardware decoder takes them, 10 bits per component, and their frames carry the
 * source's transfer and primaries for the drawing to read them by.
 *
 * The reader's [GPU_BUFFER_RING] images are the ring. This keeps a reference to the latest frame's
 * buffer, so the same position again returns the same buffer. While the caller holds every image,
 * a new frame's fails with [NativePlayerError.RING_FULL] after a short grace, and the next call
 * takes the image the frame was rendered into.
 *
 * With a size from [setGpuSize], each hardware frame is handed out scaled to it instead, in a buffer
 * of a [GpuFrameScaler]'s ring of as many: the image goes back to MediaCodec once the next frame is
 * taken, whatever the caller holds, and the ring the caller's frames fill is the scaler's. The latest
 * image stays with this decoder, so a new size scales the current frame again without decoding.
 *
 * It needs Android 14 (API 34), which [createPlatformVideoDecoder] checks.
 */
internal class GpuBufferVideoDecoder(
    private val decoder: NativeVideoDecoder,
    private val images: GpuBufferImages,
    private val timeoutMicros: Long,
    private val frameRing: Int = GPU_BUFFER_RING,
) : NativeVideoDecoder {
    /** Guards the fields below, which [frameAt] and [close] use. */
    private val lock = Any()

    /** The image the latest frame was rendered into, and that frame's serial. */
    private var latest: NativeGpuBuffer? = null
    private var latestSerial = 0L

    /** [latest] scaled to [scaledSize], while the frames are handed out at that size. */
    private var scaled: NativeGpuBuffer? = null
    private var scaledSize: GpuSize? = null
    @Volatile
    private var scaler: GpuFrameScaler? = null
    private var colorTransfer = 0
    private var colorPrimaries = AVCOL_PRI_BT709
    private var deepColor = false

    /** The size hardware frames are scaled to; null for MediaCodec's own buffers. */
    @Volatile
    private var gpuSize: GpuSize? = null

    @Volatile
    private var interrupted = false

    @Volatile
    private var aborted = false

    override suspend fun start(): NativeVideoStream = decoder.start().also {
        colorTransfer = it.info.colorTransfer
        colorPrimaries = it.info.colorPrimaries
        deepColor = it.info.bitDepth > 8
    }

    override suspend fun seek(positionNanos: Long) = decoder.seek(positionNanos)

    override suspend fun frameAt(positionNanos: Long): NativeDecodedFrame {
        val deadline = if (timeoutMicros > 0) System.nanoTime() + timeoutMicros * 1000 else Long.MAX_VALUE
        interrupted = false
        val frame = decoder.frameAt(positionNanos)
        if (frame.frame != null) return frame
        // A size that is not below the source's on either axis would only copy the frame: it stays MediaCodec's buffer.
        val size = gpuSize?.takeUnless { it.width >= frame.width && it.height >= frame.height }
        val gpu = buffer(frame, size, deadline)
        if (size == null) {
            return NativeDecodedFrame(
                frame.serial, frame.ptsNanos, frame.durationNanos, frame.width, frame.height,
                frame.sampleAspectRatioNumerator, frame.sampleAspectRatioDenominator, frame.rotationDegrees, frame.hardware,
                frame = null,
                gpu = gpu,
            )
        }
        val (numerator, denominator) = scaledSampleAspectRatio(
            frame.sampleAspectRatioNumerator, frame.sampleAspectRatioDenominator, frame.width, frame.height, size.width, size.height,
        )
        return NativeDecodedFrame(
            frame.serial, frame.ptsNanos, frame.durationNanos, size.width, size.height, numerator, denominator,
            frame.rotationDegrees, frame.hardware,
            frame = null,
            gpu = gpu,
        )
    }

    // Scales the software frames; [setGpuSize] scales MediaCodec's.
    override suspend fun setSize(width: Int, height: Int) = decoder.setSize(width, height)

    override suspend fun setGpuSize(width: Int, height: Int) {
        require((width == 0 && height == 0) || (width > 0 && height > 0)) { "A GPU frame's size is positive: ${width}x$height" }
        gpuSize = if (width == 0) null else GpuSize(width, height)
    }

    override suspend fun setFormat(memoryFormat: NativeFrameFormat?, width: Int, height: Int) = decoder.setFormat(memoryFormat, width, height)

    override fun interrupt() {
        interrupted = true
        decoder.interrupt()
        images.wake()
        scaler?.wake()
    }

    override fun abort() {
        aborted = true
        decoder.abort()
        images.wake()
        scaler?.wake()
    }

    override fun timeLeftMicros(): Long = images.waitLeftMicros() ?: decoder.timeLeftMicros()

    /** Closes the decoder; the reader and the scaler's buffers close once the frames still open have closed too. */
    override fun close() {
        decoder.close()
        synchronized(lock) {
            scaled?.release()
            scaled = null
            latest?.release()
            latest = null
            scaler?.close()
            scaler = null
        }
        images.close()
    }

    /**
     * A new reference to the buffer that holds [frame]: the image stamped with its pts, the latest one again for the
     * same frame, or with a [size] that image scaled to it, drawn once for each frame and size.
     */
    private fun buffer(frame: NativeDecodedFrame, size: GpuSize?, deadline: Long): NativeGpuBuffer = synchronized(lock) {
        if (latest == null || latestSerial != frame.serial) {
            // The caller's references keep the previous buffers; these no longer count against their rings.
            scaled?.release()
            scaled = null
            latest?.release()
            latest = null
            latest = images.take(frame.ptsNanos, frame.width, frame.height, colorTransfer, colorPrimaries, deadline) {
                interrupted || aborted
            }
            latestSerial = frame.serial
        }
        val image = checkNotNull(latest)
        if (size == null) {
            // Frames are no longer scaled: the ring goes, and the targets still handed out as they are released.
            scaled?.release()
            scaled = null
            scaler?.close()
            scaler = null
            return image.retain()
        }
        if (scaled == null || scaledSize != size) {
            scaled?.release()
            scaled = null
            val scaler = scaler ?: GpuFrameScaler(frameRing).also { scaler = it }
            scaled = scaler.scale(image, size.width, size.height, deepColor, deadline) { interrupted || aborted }
            scaledSize = size
        }
        checkNotNull(scaled).retain()
    }
}

/** The size a decoder's hardware frames are scaled to on the GPU. */
private data class GpuSize(val width: Int, val height: Int)
