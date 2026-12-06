// SPDX-License-Identifier: Apache-2.0
@file:OptIn(
    io.github.aftrolle.ffmpegkmp.bindings.InternalFFmpegKmpApi::class,
    io.github.aftrolle.ffmpegkmp.core.InternalFFmpegKmpApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package io.github.aftrolle.ffmpegkmp.codec

import io.github.aftrolle.ffmpegkmp.bindings.DECODER_THREAD_CLOSE_BOUND
import io.github.aftrolle.ffmpegkmp.bindings.DecoderThread
import io.github.aftrolle.ffmpegkmp.bindings.NativeBridgeUnavailableException
import io.github.aftrolle.ffmpegkmp.bindings.NativeContainer
import io.github.aftrolle.ffmpegkmp.bindings.NativeEncoderSurface
import io.github.aftrolle.ffmpegkmp.bindings.NativeFileResource
import io.github.aftrolle.ffmpegkmp.bindings.NativeGpuBuffer
import io.github.aftrolle.ffmpegkmp.bindings.NativeIoAccess
import io.github.aftrolle.ffmpegkmp.bindings.NativeMediaWriter
import io.github.aftrolle.ffmpegkmp.bindings.NativeMediaWriterException
import io.github.aftrolle.ffmpegkmp.bindings.NativePlayerError
import io.github.aftrolle.ffmpegkmp.bindings.NativeWriterOutput
import io.github.aftrolle.ffmpegkmp.bindings.createPlatformMediaWriter
import io.github.aftrolle.ffmpegkmp.bindings.openOnDecoderThread
import io.github.aftrolle.ffmpegkmp.bindings.platformVideoEncoderFor
import io.github.aftrolle.ffmpegkmp.core.FFmpegKmpException
import io.github.aftrolle.ffmpegkmp.core.InternalFFmpegKmpApi
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.update
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import okio.FileHandle

/** Where a [MediaWriter] writes. */
public sealed interface MediaOutput {
    public data class File(val path: String) : MediaOutput

    /** A seekable handle opened for reading and writing, which an MP4's fast start reads back. */
    public data class Handle(val fileHandle: FileHandle) : MediaOutput {
        init {
            require(fileHandle.readWrite) { "The output handle must be opened for reading and writing" }
        }
    }
}

/** What a writer has taken so far. */
public data class WriterProgress(
    val videoFrames: Long = 0,
    val audioFrames: Long = 0,
    /** The end of the latest frame any track has encoded. */
    val position: Duration = Duration.ZERO,
)

public data class WriterResult(
    /** Null where the output could not tell its size. */
    val bytes: Long?,
    val duration: Duration,
    val videoFrames: Long,
    val audioFrames: Long,
)

public class MediaWritingException(message: String, cause: Throwable? = null) : FFmpegKmpException(message, cause)

/**
 * Encodes video and audio tracks into one output, on FFmpeg's libraries directly, so a writer
 * runs alongside `FFmpegClient` commands, decoders and other writers.
 *
 * Add every track first, then write to them, from any number of coroutines, and [finish]. Each
 * track encodes on a thread of its own (MediaCodec binds an encoder to one), and [VideoTrack.write]
 * suspends only while its encoder is full, so encoding overlaps with decoding and drawing the next
 * frame. A failure in a track is thrown by its next write and by [finish].
 *
 * [close] without [finish] abandons the output, which is left incomplete; it returns promptly even
 * while an encoder is busy. Cancelling a write or [finish] leaves the writer to [close].
 */
public class MediaWriter private constructor(
    private val native: NativeMediaWriter,
    private val thread: DecoderThread,
    private val description: String,
) : AutoCloseable {
    private val tracks = AtomicReference(emptyList<WriterTrack>())
    private val mutableProgress = MutableStateFlow(WriterProgress())
    private val closed = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)

    /** Frames taken by the encoders so far, updated as each is encoded. */
    public val progress: StateFlow<WriterProgress> = mutableProgress.asStateFlow()

    /**
     * Opens an encoder for a video track, on the track's own thread. Throws
     * [MediaWritingException] when no encoder in this build and on this device takes [config], for
     * example HDR10 without a 10-bit encoder; falling back to another config is the caller's
     * choice. Tracks are added before the first write; a writer takes at most 8.
     *
     * A [NamedCodec] opens that encoder only, and the exception names it and says why it did not
     * open: no encoder of that name in this build, one for another codec, an option it does not
     * recognise or a value it does not take, or the encoder's own failure.
     */
    public suspend fun addVideoTrack(config: VideoEncoderConfig): VideoTrack = addTrack("FFmpegKMP MediaWriter video") { thread ->
        val added = writing("add a video track: $config") { native.addVideoTrack(config.toNative()) }
        VideoTrack(
            this, thread, added.index, config, checkNotNull(added.info.inputFormat.toFrameFormat()), added.info.encoder, added.info.hardware,
            added.info.platformEncoder,
        )
    }

    /** Adds an AAC track for interleaved float PCM. */
    public suspend fun addAudioTrack(config: AudioEncoderConfig = AudioEncoderConfig()): AudioTrack =
        addTrack("FFmpegKMP MediaWriter audio") { thread ->
            val index = writing("add an audio track: $config") {
                native.addAudioTrack(config.sampleRate, config.channels, config.bitRate ?: 0L)
            }
            AudioTrack(this, thread, index, config)
        }

    /**
     * Drains every track's encoder and writes the output's index, then closes the output. With
     * `fastStart` this moves the index to the front, which rewrites the file.
     *
     * Throws [MediaWritingException] for a track whose encoder took frames and, drained, produced
     * no packets, as some MediaCodec encoders do, rather than writing an output with an empty
     * track; the output is then left unfinished. A track that was never given a frame is not one,
     * and finishes as before: MP4 leaves a track with no samples out of the output.
     */
    public suspend fun finish(): WriterResult {
        checkOpen()
        check(!finished.load()) { "The writer has already finished" }
        val all = tracks.load()
        all.forEach { it.end() }
        all.forEach { it.rethrowFailure() }
        val result = withContext(NonCancellable) {
            thread.submit {
                all.forEach { it.checkProducedPackets(description) }
                writing("finish $description") { native.finish() }
            }.await()
        }
        finished.store(true)
        val progress = mutableProgress.value
        return WriterResult(
            bytes = result.bytes.takeIf { it >= 0 },
            duration = result.durationMicros.microseconds,
            videoFrames = progress.videoFrames,
            audioFrames = progress.audioFrames,
        )
    }

    /** Frees the writer; an output that has not finished is left incomplete. */
    override fun close() {
        if (!closed.compareAndSet(expectedValue = false, newValue = true)) return
        if (!finished.load()) native.abort()
        val all = tracks.load()
        // The last thread to wind down frees the writer, so no track is still using it.
        val remaining = AtomicInt(all.size + 1)
        fun release() {
            if (remaining.decrementAndFetch() == 0) native.close()
        }
        all.forEach { track -> track.thread.finish(DECODER_THREAD_CLOSE_BOUND) { native.releaseTrack(track.index).also { release() } } }
        thread.finish(DECODER_THREAD_CLOSE_BOUND) { release() }
    }

    private suspend fun <T : WriterTrack> addTrack(name: String, open: suspend (DecoderThread) -> T): T {
        checkOpen()
        // Opening an encoder cannot be interrupted; a cancelled caller's track still belongs to the writer.
        val (_, track) = openOnDecoderThread(name, open)
        tracks.update { it + track }
        return track
    }

    internal fun checkOpen() {
        check(!closed.load()) { "The media writer is closed" }
    }

    internal fun encoded(video: Long, audio: Long, end: Duration) {
        mutableProgress.update {
            WriterProgress(it.videoFrames + video, it.audioFrames + audio, maxOf(it.position, end))
        }
    }

    internal fun native(): NativeMediaWriter = native

    public companion object {
        /**
         * Opens [output] for writing as an MP4. With [fastStart] the index moves to the front when
         * the writer finishes, so playback can start before the whole file has arrived.
         *
         * [timeout] bounds the encoding of each write and the draining of each track at
         * [finish]: an encoder that takes frames without ever giving packets, as some emulators'
         * MediaCodec encoders do, fails its track instead of blocking; [Duration.INFINITE] waits
         * indefinitely. It does not bound a [MediaOutput.Handle] that blocks; [close] does.
         */
        public suspend fun open(
            output: MediaOutput,
            fastStart: Boolean = true,
            timeout: Duration = 10.seconds,
        ): MediaWriter {
            require(timeout.isPositive()) { "The timeout must be positive: $timeout" }
            val nativeOutput = when (output) {
                is MediaOutput.File -> NativeWriterOutput.Path(output.path)
                is MediaOutput.Handle ->
                    NativeWriterOutput.Mounted("output.mp4", NativeFileResource(output.fileHandle, NativeIoAccess.READ_WRITE, truncate = true))
            }
            val description = (output as? MediaOutput.File)?.path?.let { "'$it'" } ?: "the output"
            val (thread, native) = openOnDecoderThread("FFmpegKMP MediaWriter") {
                writing("open $description") {
                    createPlatformMediaWriter(
                        nativeOutput,
                        NativeContainer.MP4,
                        fastStart = fastStart,
                        timeoutMicros = if (timeout.isInfinite()) 0L else timeout.inWholeMicroseconds,
                    )
                }
            }
            return MediaWriter(native, thread, description)
        }

        /**
         * Whether this platform and build have an encoder for [config], HDR included; it opens one
         * to find out. For a [NamedCodec], whether that encoder exists, encodes the config's codec,
         * and opens with the config and its options.
         */
        public suspend fun canEncode(config: VideoEncoderConfig): Boolean {
            val thread = DecoderThread("FFmpegKMP MediaWriter probe")
            return try {
                thread.submit { platformVideoEncoderFor(config.toNative()) != null }.await()
            } catch (_: NativeBridgeUnavailableException) {
                false
            } finally {
                thread.finish(Duration.ZERO) {}
            }
        }
    }
}

/** One track of a [MediaWriter], encoding on [thread] behind a bounded queue. */
public sealed class WriterTrack(
    internal val writer: MediaWriter,
    internal val thread: DecoderThread,
    internal val index: Int,
) {
    private val queue = Semaphore(QUEUED_WRITES)
    private val failure = AtomicReference<Throwable?>(null)
    private val ended = AtomicBoolean(false)

    /** Frames the track's encoder took: video frames, or audio sample frames. */
    private val taken = AtomicLong(0)

    /** The encoder named in a failure, such as `h264_videotoolbox`. */
    internal abstract val encoder: String

    internal fun took(frames: Long) {
        taken.addAndFetch(frames)
    }

    /** After the track has ended: fails it if its encoder took frames and produced no packets. */
    internal fun checkProducedPackets(output: String) {
        val frames = taken.load()
        if (frames == 0L) return
        val packets = writer.native().packetsWritten(index) ?: return
        if (packets == 0L) {
            throw MediaWritingException("Could not finish $output: encoder $encoder took $frames frames and produced no packets")
        }
    }

    /** For tests: the track's packets are dropped, not written, as an encoder that gives none. Before the first write. */
    internal fun discardPacketsForTesting() {
        check(writer.native().discardPacketsForTesting(index)) { "The writer cannot drop track $index's packets" }
    }

    /** Runs [encode] on the track's thread once the queue has room; [discard] frees the input if it never runs. */
    internal suspend fun enqueue(discard: () -> Unit, encode: suspend () -> Unit) {
        try {
            writer.checkOpen()
            check(!ended.load()) { "The track has ended" }
            rethrowFailure()
            queue.acquire()
        } catch (failure: Throwable) {
            discard()
            throw failure
        }
        val call: Deferred<Unit> = thread.submit {
            try {
                encode()
            } finally {
                discard()
            }
        }
        call.invokeOnCompletion { cause ->
            if (cause != null) failure.compareAndSet(null, cause)
            queue.release()
        }
    }

    internal suspend fun end() {
        if (!ended.compareAndSet(expectedValue = false, newValue = true)) return
        rethrowFailure()
        thread.submit { writing("finish track $index") { writer.native().endTrack(index) } }.await()
    }

    internal fun rethrowFailure() {
        failure.load()?.let { cause ->
            throw cause as? MediaWritingException ?: MediaWritingException("Track $index failed: ${cause.message}", cause)
        }
    }
}

public class VideoTrack internal constructor(
    writer: MediaWriter,
    thread: DecoderThread,
    index: Int,
    public val config: VideoEncoderConfig,
    /** Frames in this format reach the encoder without a conversion. */
    public val inputFormat: FrameFormat,
    /** The FFmpeg encoder that took the track, such as `hevc_videotoolbox`: a [NamedCodec]'s name. */
    public val encoderName: String,
    /**
     * Whether the encoder runs on the platform's codec hardware. The library's choice under a
     * [CodecPreference] knows which kind it tried. For a [NamedCodec] it is true for the platform
     * codec wrappers that [CodecPreference.AUTO] tries as hardware (MediaCodec, VideoToolbox,
     * NVENC, Quick Sync, AMF, Media Foundation) and false for the rest, such as libaom, with one
     * correction: a MediaCodec encoder reports Android's own answer for its component, the one
     * `codec_name` pins or else the first `MediaCodecList` lists for the type, which MediaCodec
     * opens by default (`MediaCodecInfo.isHardwareAccelerated` from Android 10; before, Android's
     * software components are known by their `OMX.google.` and `c2.android.` prefixes). So
     * `c2.android.avc.encoder` is software. The same holds under a [CodecPreference] for the component
     * the writer opened past [VideoEncoderConfig.excludedPlatformEncoders]. FFmpeg does not say which
     * implementation VideoToolbox runs, so VideoToolbox with `require_sw` still reports true.
     */
    public val isHardware: Boolean,
    private val copyPathPlatformEncoder: String?,
) : WriterTrack(writer, thread, index) {
    override val encoder: String get() = encoderName

    private val surface = AtomicReference<NativeEncoderSurface?>(null)

    /**
     * Whether this track's frames reach the encoder with no copy at all, drawn by a
     * `ComposeFrameRenderer` on the GPU straight into the hardware encoder's input surface, which
     * Android 14 (API 34) and later give 8-bit SDR H.264 and HEVC tracks and HDR10 and HLG HEVC
     * ones. A renderer made for the
     * track asks for it as it renders its first frame, so this is true from then on, and false for
     * every other track, whose frames the writer converts once (see [write]). Such a track takes
     * only frames from its renderer; [inputFormat] describes the other kind.
     */
    public val zeroCopy: Boolean get() = surface.load() != null

    /**
     * The platform component encoding the track's frames, such as the MediaCodec component `c2.qti.avc.encoder`
     * behind [encoderName] `h264_mediacodec`, so that an app can tell which one wrote a faulty file and exclude it
     * with [VideoEncoderConfig.excludedPlatformEncoders]. For a [zeroCopy] track it is the input surface's encoder;
     * otherwise the one `codec_name` pins or the writer opened past the excluded ones, or else the first
     * `MediaCodecList` lists for the type, which MediaCodec opens by default. Null where no component is known: off
     * Android, and for FFmpeg's own encoders such as libaom.
     */
    public val platformEncoderName: String? get() = inputSurfaceEncoderName ?: copyPathPlatformEncoder

    /** The platform encoder behind a [zeroCopy] track's input surface, such as a MediaCodec component; null otherwise. */
    @InternalFFmpegKmpApi
    public val inputSurfaceEncoderName: String? get() = surface.load()?.encoderName

    /**
     * Turns the track into a [zeroCopy] one if the platform allows it, before it takes a frame,
     * and tells whether it is one. Renderers call this.
     */
    @InternalFFmpegKmpApi
    public suspend fun openInputSurface(): Boolean {
        if (zeroCopy) return true
        writer.checkOpen()
        // An encoder the call opens belongs to the track, whatever happens to its caller.
        withContext(NonCancellable) {
            thread.submit {
                writing("open the encoder's input surface") { writer.native().openInputSurface(index) }
                    ?.let { surface.compareAndSet(null, it) }
            }.await()
        }
        return zeroCopy
    }

    /** A buffer of a [zeroCopy] track to draw into, waiting until the encoder has room; [write] a frame over it, or close that. */
    @InternalFFmpegKmpApi
    public fun dequeueFrameBuffer(): NativeGpuBuffer {
        writer.checkOpen()
        rethrowFailure()
        val surface = checkNotNull(surface.load()) { "The track takes frames in memory, not drawn into the encoder's input surface" }
        return writing("take a buffer from the encoder") { surface.dequeue() }
    }

    /**
     * Encodes [frame], shown from [pts], and takes ownership of it: the writer closes it once it has
     * encoded it. Suspends while the encoder is full. A frame in [inputFormat] goes to the encoder
     * as it is; another is converted once, on the track's thread. It must have the track's size,
     * and each frame's [pts] must be later than the one before.
     *
     * A [zeroCopy] track takes only the frames its renderer drew, which it queues to the encoder
     * as they are.
     */
    public suspend fun write(frame: VideoFrame, pts: Duration = frame.pts) {
        require(!pts.isNegative()) { "Timestamps must not be negative: $pts" }
        enqueue(discard = frame::close) {
            val surface = surface.load()
            if (surface != null) {
                val buffer = requireNotNull(frame.gpuBuffer) {
                    "The track takes the frames its ComposeFrameRenderer draws into the encoder's input surface, not frames from memory"
                }
                writing("queue the frame at $pts") { surface.queue(buffer, pts.inWholeNanoseconds) }
            } else {
                // A reference of its own, since the browser's encoder suspends while it has the pixels.
                val pixels = frame.useNative { native ->
                    requireNotNull(native?.takeIf { it.mappable }) {
                        "The frame has no pixels to encode: it lies in GPU memory"
                    }.retain()
                }
                try {
                    writing("encode the frame at $pts") { writer.native().writeVideo(index, pixels, pts.inWholeNanoseconds) }
                } finally {
                    pixels.close()
                }
            }
            val end = pts + (frame.duration.takeIf { it.isPositive() } ?: config.frameRate?.timeOf(1) ?: Duration.ZERO)
            took(1)
            writer.encoded(video = 1, audio = 0, end = end)
        }
    }
}

public class AudioTrack internal constructor(
    writer: MediaWriter,
    thread: DecoderThread,
    index: Int,
    public val config: AudioEncoderConfig,
) : WriterTrack(writer, thread, index) {
    override val encoder: String get() = "AAC"

    private var written = 0L

    /**
     * Encodes [frames] frames of interleaved float PCM from [pcm], each [AudioEncoderConfig.channels]
     * samples wide. They are copied, so [pcm] can be reused once this returns.
     */
    public suspend fun write(pcm: FloatArray, frames: Int = pcm.size / config.channels) {
        require(frames >= 0 && frames * config.channels <= pcm.size) {
            "$frames frames of ${config.channels} channels do not fit an array of ${pcm.size} samples"
        }
        if (frames == 0) return
        val samples = pcm.copyOf(frames * config.channels)
        enqueue(discard = {}) {
            writing("encode audio") { writer.native().writeAudio(index, samples, 0, frames) }
            took(frames.toLong())
            written += frames
            writer.encoded(video = 0, audio = frames.toLong(), end = (written * 1_000_000_000L / config.sampleRate).nanoseconds)
        }
    }
}

/** Writes a track's encoder may have queued before it suspends a caller. */
private const val QUEUED_WRITES = 2

private inline fun <T> writing(action: String, block: () -> T): T = try {
    block()
} catch (failure: NativeMediaWriterException) {
    val reason = failure.reason ?: when (failure.errorCode) {
        NativePlayerError.UNSUPPORTED -> "no encoder in this build and on this device takes it"
        NativePlayerError.INVALID_STATE -> "the writer is not in a state to do it"
        NativePlayerError.INVALID_ARGUMENT -> "the input does not fit the track"
        NativePlayerError.TIMED_OUT -> "the encoder timed out: it took input without giving output"
        else -> "error ${failure.errorCode}"
    }
    throw MediaWritingException("Could not $action: $reason", failure)
} catch (failure: NativeBridgeUnavailableException) {
    throw MediaWritingException(failure.message ?: "The FFmpegKMP native runtime is unavailable", failure)
}
