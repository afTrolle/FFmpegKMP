# Codec

`codec` holds what FFmpegKMP's decoders and players share, without Compose, so an exporter or a
plain JVM server can decode video without depending on it:

- the frame model: `VideoFrame`, one reference to a frame whose memory FFmpeg owns, described by a
  `FrameFormat` (a `PixelLayout` and a `FrameColor`), with its pixels read through `FramePlane`s
  of `FrameBytes`;
- `VideoDecoder`, frame-accurate pull decoding;
- `MediaWriter`, encoding video and audio tracks into an MP4, with the export's
  `DynamicRange` (`SDR`, `HDR10` or `HLG`) deciding every format along the way;
- `CodecSelection`, which decoder or encoder to open: a `CodecPreference` (`AUTO`,
  `REQUIRE_HARDWARE`, `SOFTWARE`) or a `NamedCodec`, one FFmpeg codec by name with its options; the
  `DecoderKind` that actually took a source; `DecoderThreads`, the software decoder's threads and
  their `DecoderThreadType`; and `DecoderBudget`, how many hardware decoders the process's decoders
  and players keep open at once;
- `VideoInfo`, a stream's size, aspect ratio, rotation, pixel format, bit depth and its colour as
  the same `FrameColor` a frame carries, with the `HdrMetadata` it carries: HDR10's mastering
  display and content light levels, which an HDR10 export takes, and Dolby Vision and HDR10+ as
  flags. Whether a stream is HDR, and which kind, follows from its `color.transfer` alone.

`ffplay` depends on `codec` and adds `VideoFrame.toImageBitmap()` for Compose. It uses the
`codec` types (`VideoInfo`, `CodecPreference`) as they are. `VideoDecoder.open` takes a `core`
`MediaSource`: a path, URL or mounted `CommandIo` input. Binaries built against
0.2 need recompiling.

`codec` publishes every target the other library modules do, including tvOS and watchOS.

## Frames

A `VideoFrame` is shown from `pts` for `duration`, and reports its `rotationDegrees` and
`sampleAspectRatio` without applying them. Its `format` says how its memory is laid out and what
colour it holds:

| Preset | Layout | Colour |
| --- | --- | --- |
| `FrameFormat.Rgba8` | `RGBA8` | `FrameColor.Srgb` |
| `FrameFormat.RgbaF16` | `RGBA_F16` | `FrameColor.LinearExtendedSrgb`: linear light, 1.0 at 203 nits (BT.2408), values beyond 0..1 kept |
| `FrameFormat.Nv12` | `NV12` | `FrameColor.Bt709` |
| `FrameFormat.P010Hdr10` | `P010` | `FrameColor.Bt2020Pq` |
| `FrameFormat.P010Hlg` | `P010` | `FrameColor.Bt2020Hlg` |

The layouts are `RGBA8`, `BGRA8`, `RGBA_1010102`, `RGBA_F16`, `NV12`, `P010`, `YUV420P` and
`YUV420P10`; RGB layouts take `ColorMatrix.RGB` and YUV ones a YUV matrix (`BT709`, `BT2020_NCL`
or `BT601`). `format` is null for a frame in GPU memory (Android's `GpuBuffers` output), and for
one decoded in another layout, such as 4:2:2, whose planes `usePlanes` still reaches. Colour values
FFmpeg has but the enums do not name are reported as the converter takes them: unknown primaries as
BT.709, SDR curves as BT.709, an unspecified YUV matrix as BT.709. `VideoInfo.color` reads a
stream's colour the same way, so decoding a frame as it is gives the colour `info` reports.

Each `VideoFrame` is one reference to its memory:

- `close()` releases it; the memory goes back to its pool when the last reference closes. Closing
  twice does nothing.
- `retain()` makes another reference to the same memory, which needs a `close()` of its own.
- A function that takes a frame takes its reference; `retain()` first to keep using it.
- `usePlanes { planes -> … }` reads the pixels in place, one `FramePlane` (`bytes`, `rowBytes`,
  `rows`) per plane. The views are valid only inside the block; `FrameBytes` read after it throw.
  `FrameBytes` is a direct `ByteBuffer` on JVM and Android (`asByteBuffer()`), a `CPointer` on
  Kotlin/Native (`pointer`), and the frame's bytes in the page in the browser.
- Using a closed frame throws `IllegalStateException`; closing a frame while another thread is inside
  `usePlanes` releases the memory once the block returns.

Frames change format in one place, the bridge's converter (see
[Architecture](../../docs/architecture.md)):

- `convert(to)` makes a new pooled frame in one threaded pass, or returns a `retain()` when the
  frame already is in `to`. HDR survives wherever the target can hold it: PQ or HLG into
  `RgbaF16` keeps highlights above 1.0 and the negative components of colours outside sRGB, and
  into an SDR format is tone mapped. SDR curves convert as they are shown, so BT.709 video becomes
  sRGB without a curve change.
- The tone map is BT.2390's EETF with SDR white, 203 nits, as its target peak, on each pixel's
  brightest component so colours keep their hue. Shadows and mid-tones keep their nits (100 nits
  comes out at 73% of white, as on an HDR screen) and highlights roll off to white at the clip's
  peak: the lower of its MaxCLL and its mastering display's peak, or 1,000 nits when it gives
  neither. A 1,000-nit master puts reference white at about 90%, a 4,000-nit one at about 82%.
  Colours outside BT.709 are then compressed into it with swscale's perceptual mapping rather than
  clipped, sampled once per pair of primaries, so a frame tone-mapped into a new size costs no more
  than one of the same size. Decoder frames, `convert`, the player's Compose canvas and SDR exports
  all share it.
- `convertInto(target)` converts into memory another frame owns, such as a render target or an
  encoder input; the target keeps its format and size. A target of another size is scaled into,
  bilinearly in the same pass, except from one `RgbaF16` frame into another.

Frames come from pools keyed by layout and size, which decide where the memory lives: pooled
AVBuffers, and on Apple, for `NV12`, `P010`, `BGRA8` and `RGBA_F16`, IOSurface-backed buffers from a
`CVPixelBufferPool`. Those frames, and VideoToolbox's own, have a `VideoFrame.cvPixelBuffer`
(Apple source sets), which Metal and VideoToolbox take without a copy.

## Frame-accurate decoding

`VideoDecoder` returns the frame shown at a position, for exporters and tests that walk their own
clock. It has no clock or scheduler and never drops a frame: each call decodes on the decoder's own
thread (MediaCodec sessions are bound to one), outside the command FIFO.

```kotlin
VideoDecoder.open(MediaSource("clip.mp4"), VideoOutput.Memory(FrameFormat.Rgba8)).use { decoder ->
    decoder.seekTo(trimStart)
    for (tick in 0 until ticks) {
        decoder.frameAt(trimStart + tick.seconds / 30).use { frame ->
            frame.usePlanes { planes -> encode(planes.single()) }
        }
    }
}
```

The frame at position s is the decoded frame with the largest pts <= s, held until the next frame's
pts; before the first frame the first is returned and past the end the last is held. Positions
count from the input's start time, as FFplay and `-ss` do, and match a pts to the nearest unit of
the stream's time base, which absorbs the container's own timestamp rounding (Matroska stores
milliseconds). A frame's end is the next frame's pts, found by decoding one frame ahead, so
variable frame rates are exact. `frameAt` returns the current frame without decoding or converting
it again while it covers the position, decodes forward to a later one, and seeks to the keyframe
before an earlier one.

Each `frameAt` returns a new reference, which the caller closes; calls the same decoded frame covers
share its memory. Frames stay valid past the decoder's next call and past `close()`, so a frame
can be drawn or encoded while the next one decodes.

A decoder hands out its frames from a ring of three per layout and size, made once and handed out
again as they close, so nothing allocates per frame: the frame the caller works on, the one decoded
ahead, and one so the caller can keep the previous frame while taking the next. Holding more than
three frames from one decoder fails the next `frameAt` that needs a new frame with an
`IllegalStateException`, after a short grace for a frame closing on another thread; the decoder
stays usable, so closing a frame and calling again continues. `frames()` is the exception: its
frame ahead waits out a full ring, since the collector that fills it closes frames at its own pace.
To keep more, keep conversions into
another format (`convert(format)`), which copy into the process-wide pool, which has no bound; a
`retain()` shares its frame's place in the ring, so it costs no other place but keeps that one
taken. The ring covers:

- `Memory(format)`, on every native platform: the frames the decoder's thread converts into.
- `Memory()` on Apple, whose software frames are copies into pooled `CVPixelBuffer`s.

Elsewhere `Memory()` hands out avcodec's own buffers, which avcodec reuses, or a hardware frame read
into memory of its own; VideoToolbox's frames are VideoToolbox's. A `GpuBuffers` output's ring is the three images of its `ImageReader` (see below).
The browser copies each frame into page memory and has no ring.

### One frame: posters and thumbnails

`VideoDecoder.extractFrame` opens a decoder, takes the frame `frameAt` returns at a position, and
closes everything but that frame, which the caller closes:

```kotlin
val poster = VideoDecoder.extractFrame(MediaSource("clip.mp4"), 2.seconds, FrameSize(256, 256), FrameScale.CROP)
```

The frame is RGBA8 sRGB (HDR tone mapped, as `Memory(FrameFormat.Rgba8)` gives it), upright (the
frame's display matrix applied with libavfilter's `transpose`, `hflip` and `vflip`, mirrors
included, exactly as FFmpeg's tools autorotate) and with square pixels (an anamorphic source at its
display aspect). The size is a box in upright pixels that never enlarges: `FIT` gives the whole
picture inside it, `CROP` covers it and cuts the centre; null is the upright source at its display
size. The decoder is resized before it converts anything, so a 4K source tone maps and scales once,
straight to the thumbnail's size, and the turn and cut work on that small frame, off the caller's
thread. `timeout` bounds each attempt: under `AUTO`, an attempt that timed out or failed on a
hardware decoder is made once more in software, within the same timeout (the first attempt gets half of it); any
other `decoder`, a `NamedCodec` included, makes one attempt. On a timeout or cancellation the frame
and the decoder are closed. The browser does not extract frames yet and throws
`UnsupportedOperationException`.

### Frame flows

`frames()` walks a video as a `Flow`, decoding ahead of its collector on the decoder's thread:

```kotlin
decoder.frames(from = trimStart, until = trimEnd, step = FrameStep.Rate(FrameRate(30))).collect { frame ->
    frame.use { encode(it) }
}
```

`FrameStep.Decoded`, the default, delivers each decoded frame once. `FrameStep.Rate(rate)`
delivers the frame shown at each frame time of `rate`, as a constant-rate export samples the video,
so a frame that covers several ticks comes once for each. `Rate` computes every tick from its
fraction, so 30 fps or 30000/1001 stays exact over any length, where `1.seconds / 30` rounds to a
nanosecond and drifts by one every three frames. The flow ends at `until` or at the end of the
video. One frame is decoded ahead while the collector works, and a frame it never takes, because it
stopped early or failed, is closed. That keeps the next frame ready while the collector works on
the current one, and leaves two frames of the ring for the collector's own.

On the JVM, with a collector that spends 7 ms on each of 72 frames of 1080p MPEG-4 Part 2 into
`Rgba8`, which decode well within that, the collector finds most frames already decoded, waiting
6 to 44 ms in all while other work loads the machine, against about 200 ms with no decoding ahead.
A decoder slower than its collector gains nothing beyond one frame ahead: 4K H.264 written as one
slice a frame decodes in about 29 ms, and the same collector waits 2.15 s with none ahead and
1.42 s with one.

### Concurrency and cancellation

The decoder's calls run one at a time on its thread; calls from several coroutines queue in order.
Cancelling a call stops its native work instead of letting it run to its end. The call returns at
once, and the next call waits for the interrupted work to unwind, then seeks to its own position,
so `positions.collectLatest { decoder.frameAt(it) }` drops stale work instead of queueing it. On
the JVM and Android the decoder's thread is interrupted as well, which ends an Okio read the call is
blocked in; elsewhere such a read has to return on its own first.

- `VideoOutput.Memory(format)` converts each frame into a pooled frame of `format` on the decoder's
  thread, so conversion overlaps with the caller's work. `FrameFormat.Rgba8` tone maps PQ and HLG
  to BT.709, and `FrameFormat.RgbaF16` keeps HDR, HLG shown as on a 1000-nit display.
- `VideoOutput.Memory(format, FrameSize(960, 540))` also scales each frame to that size, bilinearly
  and in the same pass, so a 4K source shown as a small tile converts, and tone maps, at the
  small size. On an M4 Pro a 4K PQ frame converts into a 960x540 `Rgba8` frame in 1.9 ms, against
  23.6 ms at full size. SDR is swscale alone and fast either way, 0.4 ms scaled against 0.2 ms at
  4K, so there the gain is the smaller frame everything after the decoder handles. The source
  still decodes at its own size, and hardware frames, VideoToolbox's included, are read into memory
  before they scale. Frames keep their rotation and report the sample aspect ratio of the new size,
  so an anamorphic source scaled to its display aspect comes out with square pixels. A size needs a
  format and is even for the 4:2:0 layouts. The size is not fixed for the decoder's life:
  `decoder.resize(FrameSize(640, 360))` changes it on the open decoder (`null` for the source's
  size). The next `frameAt`, at the same position too, converts the decoded frame again at the new
  size, without decoding or seeking, and gives byte for byte what a decoder opened at that size
  gives; frames already handed out keep theirs, and `frames()` may still deliver its one frame
  decoded ahead at the old size. The decoder frees the old size's ring, so a decoder resized again
  and again holds one size's frames, and a resize back allocates again. It throws
  `UnsupportedOperationException` in the browser, which does not resize yet. On a `GpuBuffers`
  decoder it scales the frames the decoder hands out, whichever decoder took the source: MediaCodec's
  on the GPU, as `GpuBuffers(Memory(format, size))` does, and a software decoder's in memory, into
  `GpuBuffers(memory)`'s format.

  ```kotlin
  // A tile that grows while the decoder stays open.
  decoder.resize(FrameSize(1280, 720))
  decoder.frameAt(position).use(image::update)
  ```
- `VideoOutput.Memory()`, with no format and the default, hands out frames as decoded, in the
  source's own layout and colour, and hardware frames downloaded. On Apple every frame is then a
  `CVPixelBuffer`, whatever the source's bit depth: VideoToolbox's own, or for software decoding a
  pooled IOSurface-backed, Metal-compatible NV12 (`'420v'`/`'420f'`) buffer for 8-bit sources,
  P010 (`'x420'`/`'xf20'`) for deeper ones such as HDR10, or BGRA for RGB, in the source's range
  and colour (4:2:2 and 4:4:4 are subsampled). Its colour attachments match the frame's format.
- On Android, `Memory` output decodes 8-bit sources with MediaCodec straight into memory (its
  ByteBuffer mode, as NV12 or YUV420P), with the software decoder as the `AUTO` fallback. The
  MediaCodec decoder is found by codec id among FFmpeg's `mediacodec` wrappers, so AV1 decodes in
  hardware where the device has a decoder for it, also in builds with libaom. Deeper
  sources such as HDR10 decode in software, because MediaCodec's memory output would drop their
  precision, so `REQUIRE_HARDWARE` fails on them.
- `VideoOutput.GpuBuffers` (Android 14, API 34, and later) has MediaCodec decode each frame into GPU
  memory, a `HardwareBuffer` from an `ImageReader` the decoder keeps: `frame.hardwareBuffer`, with
  the picture in `frame.hardwareBufferCrop`, since the buffer can be larger. Such a frame has no
  CPU-visible pixels: its `format` and `usePlanes` are null and `convert` fails. The reader's three images are the decoder's ring, and a frame's buffer
  goes back to MediaCodec when its last reference closes. The decoder keeps the latest frame's, so
  the same position again gives the same buffer, and `frames()` holds its one frame ahead, which is
  that latest frame: the caller may hold two more, which is what ffplay's `FrameImage`, which draws
  these frames with no copy, holds. So `frames()` into one `FrameImage` uses exactly the three. Holding more fails the next `frameAt` that needs a new frame with an
  `IllegalStateException`, as above; these frames cannot be converted, so hold fewer.
  Sources deeper than 8 bits stay in GPU memory in 10 bits, an HDR10 or HLG one's buffer holding
  its PQ or HLG codes, which ffplay's `FrameImage` draws as linear light. Sources no MediaCodec
  decoder takes under `AUTO` come in memory as decoded and `decoderKind` reports `SOFTWARE`. Elsewhere, and before Android 14, `open` fails
  with an `IllegalArgumentException`.
- `VideoOutput.GpuBuffers(Memory(format, size))` scales MediaCodec's frames down on the GPU, for a
  clip drawn smaller than its source: `memory`'s size is the size of the frames whichever decoder
  takes the clip, a software decoder's in memory, in `format`, and MediaCodec's in GPU memory. A hardware bitmap is drawn with one bilinear sample and no mipmaps, so a
  1080p frame drawn 270 pixels wide reads two of every four source pixels along each axis and skips
  the rest: fine detail shimmers from frame to frame. With a size, each frame is drawn once more on
  the GPU, by HWUI through a shader that averages one bilinear sample for every two source pixels a
  target pixel covers along each axis, each between the two it reads (at most 8, which still reads
  every pixel down to a sixteenth of the source's size), into a buffer of that size: `RGBA_8888`, or `RGBA_1010102` for a source
  deeper than 8 bits. Nothing is read into memory. The frame is that buffer, which the picture
  fills: its `width` and `height` are that size, its `hardwareBufferCrop` the whole buffer, and its
  `sampleAspectRatio` the one that keeps the source's display aspect. It holds what MediaCodec's
  buffer holds, an SDR frame's codes in its own primaries and a PQ or HLG frame's PQ or HLG codes
  (averaged as codes, as the memory frames' scaler averages them), so whatever wraps and draws
  MediaCodec's buffer draws this one the same way. The scaled buffers are a ring of the decoder's
  own, as large as `ringSize`, with the same rule: the decoder keeps the latest, and a `frameAt`
  that needs a new one while the caller holds them all fails with an `IllegalStateException`.
  MediaCodec gets each of its own buffers back as soon as the next frame is taken. `resize` changes
  the size, or with `null` goes back to MediaCodec's buffers, on the open decoder, and scales the
  current frame again without decoding: the size can follow the place a clip is drawn in, read
  from `decoder.info` after opening, with no second open. At `open` the size is one `Memory` takes (it needs a format, and is even for
  the 4:2:0 layouts), since the software decoder may be the one to use it; `resize` on a decoder
  that opened in hardware takes any size. A size that is not below the source's on
  either axis would only copy the frame, so that frame stays MediaCodec's buffer at the source's
  size, and the ring is freed whenever frames go back to MediaCodec's buffers. On a Galaxy S25 a 4K H.264 frame scaled to
  960x540 or 480x270 takes as long as the unscaled one, about 4.6 ms with its decode; a 4K 10-bit
  HEVC frame takes 5 to 6 ms where the unscaled one takes 3, and 12 to 21 ms decoded and scaled in
  memory, which for 10 bits is a software decode. Those are one decoder with nothing else drawing.
  The pass runs on HWUI's render thread, the one the app's windows are drawn on and every other
  decoder's frames are scaled on, and the decoder's thread waits for it, so next to other drawing
  it costs far more. On a Galaxy S25 at 120 Hz, four decoders each showing a 4K clip at 24 fps in a 270x151 tile
  over a list that scrolls every frame: a `frameAt` took 2.5 ms at the median unscaled and 16 to
  18 ms scaled (95th percentile 22 against 28 ms for H.264, 16 against 34 ms for 10-bit HEVC), and
  the window's frames took 8.8 ms at the 95th percentile unscaled and 19.6 ms scaled for H.264 (24
  and 27 ms for HEVC, whose 4K PQ buffers are costly to draw unscaled too). Under 1% of the
  window's frames passed their deadline scaled, against 0.3% (H.264) and 5.2% (HEVC) unscaled.
  `GpuFrameScaleScrollDeviceTest` measures it.

  ```kotlin
  // One open, whichever decoder takes the clip; its frames come at the size they are drawn at.
  val decoder = VideoDecoder.open(source, VideoOutput.GpuBuffers(VideoOutput.Memory(FrameFormat.Rgba8)))
  // A frame's size is the stored picture's, before its rotation: a clip turned 90 or 270 degrees
  // takes the drawn size turned back.
  val sideways = decoder.info.rotationDegrees.roundToInt() % 180 != 0
  decoder.resize(if (sideways) FrameSize(drawn.height, drawn.width) else FrameSize(drawn.width, drawn.height))
  ```

```kotlin
VideoDecoder.open(MediaSource("clip.mp4")).use { decoder ->
    decoder.frameAt(position).use { frame ->
        val buffer = frame.cvPixelBuffer!! // Apple: for CVMetalTextureCacheCreateTextureFromImage
    }
}
```

Rotation and sample aspect ratio are reported on `info` and every frame, never applied to pixels.

### In the browser

FFmpeg demuxes in a worker of the decoder's own and WebCodecs decodes there. Frames are counted as
the native decoder counts them, from the stream's own timestamps, so positions, `frames()` and
seeking behave the same. Differences:

- Only mounted inputs (`CommandIo`) decode: the worker takes the whole input as bytes.
- Frames come as decoded, typically `YUV420P` or `NV12`, or as `Rgba8` or `Bgra8` in sRGB or
  Display P3, which WebCodecs converts to. Other formats, `RgbaF16` included, fail at `open`.
  Each frame is copied once, into a buffer the worker hands the page, and on Kotlin/Wasm once
  more into Kotlin's heap; `convert` works between
  RGBA8 frames only.
- A `Memory` size scales `Rgba8` and `Bgra8` by drawing each frame into a canvas of that size,
  with the canvas's high-quality smoothing, so the pixels differ slightly from the native bilinear
  scale.
- `decoderKind` is `UNKNOWN`: WebCodecs takes a preference but does not say which decoder it
  chose, so `REQUIRE_HARDWARE` fails and `SOFTWARE` asks for a software decoder.
- A browser without WebCodecs fails at `open`; there is no Wasm software fallback yet.

### Decoder threads

`threads` on `VideoDecoder.open` and on `FFplayConfiguration` sets a software decoder's threads
with FFmpeg's two knobs, `thread_count` and `thread_type`:

- `DecoderThreads.Auto`, `VideoDecoder`'s default: FFmpeg's own automatic count (one more than the
  CPU cores, at most 16) and thread types, as `ffmpeg -threads 0`. A player's default is
  `Fixed(2, setOf(DecoderThreadType.FRAME))`.
- `DecoderThreads.Fixed(count, types)` uses exactly `count` threads of the `DecoderThreadType`s
  allowed, as `ffmpeg -threads count` with `thread_type` set. The default allows `FRAME` and
  `SLICE`, as `ffmpeg` does; `Fixed(1)` decodes on the decoder's own thread.

The two kinds cost different things:

- Frame threads (`FRAME`) decode a frame each, so several are in progress at once. They speed up
  every codec FFmpeg has them for, however the stream was written, and each holds one decoded
  picture (about 24 MB for 4K 10-bit video) and reads one packet further ahead, also after a seek.
- Slice threads (`SLICE`) share one frame, so memory stays at one picture whatever the count. They
  split what the stream lets them: HEVC with wavefront rows, x265's default, keeps most of its
  speed; HEVC recorded on phones often has none, and H.264 written as one slice a frame decodes as
  if on one thread.
- Hardware decoders (MediaCodec, VideoToolbox and the desktop hwaccels), which ignore the count,
  and libaom, which threads AV1 its own way, are unaffected.

`Auto` is the fastest and, with frame threads, holds a decoded picture per thread: in a composite of
several large videos give each a `Fixed` count or slice threads. A player defaults to two frame
threads because it decodes about a frame ahead of real time, not as fast as it can, and several
players should leave the other cores to the app. The count is the budget for every thread working on that video's frames:
converting them, on any decoder, takes at most as many. To keep one frame in progress with more
threads, pass `Fixed(n, setOf(DecoderThreadType.SLICE))`.

Threading changes how far ahead the decoder reads, not what it returns: `frameAt`, `seekTo`, the
end-of-stream hold, the AUTO fallback and the timeouts behave the same for every count, and the
software fallback under AUTO gets the same threads. The browser ignores the types.
`scripts/bench-video-decoder.sh` measures the settings, and its `parallel` mode several decoders at
once.

### Timeouts

`open(..., timeout = 10.seconds)` bounds `open`, `seekTo` and `frameAt` each. A call that runs out
of time, whether its input stalls or a MediaCodec decoder takes input and never outputs, throws a
`VideoDecodingException` ("… timed out after …"); the decoder is then unusable, and `close()`
returns promptly and releases the codec once the stuck call has unwound. Under `AUTO` a hardware
decoder that fails to open, or fails or times out before its first frame, is replaced once by the
software one, with a timeout of its own, `decoderKind` reports `SOFTWARE` and `decoderFallback`
`FAILED`. FFmpeg's I/O and decoding stop at the
deadline by themselves; only a mounted `Source` blocked in `read` needs the watchdog, which on the
JVM and Android interrupts the thread (ending an Okio `Pipe` read) and elsewhere leaves the read to
finish on its own. A frame decoded for a call nobody waits for any more is closed.

### Named decoders

`decoder = NamedCodec(name, options)` opens exactly the FFmpeg decoder of that name, as `ffmpeg
-c:v name` before an input does, with its AVOptions, and nothing in its place:

```kotlin
// FFmpeg's own H.264 decoder, never MediaCodec or VideoToolbox.
VideoDecoder.open(source, VideoOutput.Memory(FrameFormat.Rgba8), decoder = NamedCodec("h264"))
```

An unknown name, a decoder for another codec, an option it does not recognise (each is named), an
option that is no decoding option, or a value it does not take fails `open` with a
`VideoDecodingException` giving the reason. A MediaCodec decoder named this way counts as hardware
and takes a `DecoderBudget` place. The browser fails a `NamedCodec` as unsupported.

### Hardware decoder budget

`DecoderBudget.hardwareDecoders` caps the hardware decoders open at once in the process, shared by
every `VideoDecoder` and every `FFplayPlayer` (0 for no limit). A hardware decoder takes a place
when it opens and gives it back when it closes: a `VideoDecoder` at `close()`, a player once it has
been idle for its `decoderIdleRelease` grace. Nothing waits for a place: with every place
taken, `AUTO` opens the software decoder at once and `decoderFallback` reports
`DecoderFallbackReason.BUDGET`, and `REQUIRE_HARDWARE` fails with a `VideoDecodingException`.
`decoderFallback` is fixed when the decoder opens, like `decoderKind`; `hardwareDecodersInUse`
says how many places are taken.

The limit defaults to 8 on macOS and other desktops and 4 on Android and iOS.
`DecoderBudget.hardwareSupport(codec, width, height)` asks the platform what to set it to, for a
codec by FFmpeg's name: Android's `MediaCodecList` says whether the decoder FFmpeg would open takes
the size and how many may be open at once (`maxInstances`, the platform's hint); VideoToolbox, on iOS
and macOS and the JVM there, says only whether it decodes the codec; other desktops and the browser
say neither, and answer null.

Hardware decoders do not degrade gracefully past what the device sustains. On an M4 Pro,
VideoToolbox plays fourteen 4K H.264 players at their full 24 frames a second, fifteen at 10 and
sixteen at under 5 each, so the default there, 8, leaves room for higher frame rates and other
apps. A Galaxy S25 Ultra opens eight 4K MediaCodec decoders at once and refuses the ninth (its
`getMaxSupportedInstances` says 16), and eight 4K H.264 decoders share about 235 frames a second,
29 each; the default on Android, 4, gives each about 58 and leaves MediaCodec instances for
encoders and other apps. iOS takes 4 as well, unmeasured, and other desktops 8; the browser has no
budget, since its player decodes in software and WebCodecs keeps its own decoders. Without a
budget, a MediaCodec decoder past the device's limit fails to open and `AUTO` falls back with
`FAILED`, for good on that source; with one it reports `BUDGET` and asks again later.

## Encoding

`MediaWriter` encodes tracks into one output on FFmpeg's libraries directly, alongside commands,
decoders and other writers. An export chooses its dynamic range and bit depth once, and each
track reports the formats that follow from them:

```kotlin
MediaWriter.open(MediaOutput.File("export.mp4")).use { writer ->
    val track = writer.addVideoTrack(VideoEncoderConfig(3840, 2160, FrameRate(30), VideoCodec.HEVC, DynamicRange.HDR10))
    VideoDecoder.open(source, VideoOutput.Memory(track.config.canvasFormat)).use { decoder ->
        decoder.frames(step = FrameStep.Rate(FrameRate(30))).collect { track.write(it) }
    }
    writer.finish()
}
```

| | `SDR`, 8-bit | `SDR`, `bitDepth = 10` | `HDR10` | `HLG` |
|---|---|---|---|---|
| `config.canvasFormat`, what to draw into and decode to | `Rgba8`, sRGB | `RGBA_1010102`, sRGB | `RgbaF16`, linear, 1.0 at 203 nits | `RgbaF16` |
| `inputFormat`, what the encoder takes | NV12 (or YUV420P), BT.709 | P010 (or YUV420P10), BT.709 | P010 (or YUV420P10), BT.2020 PQ | the same with HLG |
| Codecs | H.264, HEVC, AV1 | HEVC Main10, AV1 | HEVC Main10, AV1 | HEVC Main10, AV1 |

`bitDepth` is 8 or 10, or null, the default, to follow the dynamic range: SDR is 8-bit, HDR 10-bit
and takes 10 only. 10-bit SDR keeps the gradients smooth that 8 bits band; `canEncode` answers whether
an encoder takes it, as for HDR.

- `write(frame)` takes ownership of the frame and suspends only while its encoder is full, two
  frames deep. A frame in `inputFormat` goes to the encoder as it is; another, such as one in
  `config.canvasFormat`, is converted once on the track's thread, so conversion overlaps with drawing the
  next frame. Each track encodes on a thread of its own, since MediaCodec binds an encoder to one.
  On Apple, pooled frames are `CVPixelBuffer`s, which VideoToolbox takes without a copy.
- On Android 14 (API 34) and later an 8-bit SDR H.264 or HEVC track, or an HDR10 or HLG HEVC track, on a
  hardware encoder can take its frames with no copy at all. `ComposeFrameRenderer(track)` asks for it as it
  renders its first frame: the writer opens a `MediaCodec` encoder of the platform's own with an input
  surface in place of FFmpeg's, the renderer draws on the GPU into buffers an `ImageWriter` takes from that
  surface, and `write(frame)` queues each stamped with its pts. The encoder's packets reach the muxer through
  the same packet tracks the browser uses, the codec's config buffer as the track's parameter sets, so the
  header and the container, with the config's HDR10 metadata, are the ones FFmpeg's encoder would have made.
  An SDR track's buffers are sRGB `RGBA_8888`; an HDR track's are `RGBA_1010102` holding the PQ or HLG codes
  the renderer's own GPU pass makes of its F16 canvas, in a BT.2020 data space, and the HDR10 metadata also
  reaches the encoder as `KEY_HDR_STATIC_INFO`. `track.zeroCopy` says whether a track took it, false until a
  renderer asks. Every other track keeps the path above: 10-bit SDR, AV1, software encoders, Android before
  14, a renderer on its software path, and a track that has already taken a frame. A `zeroCopy` track takes only the frames its renderer drew, which lie in GPU
  memory like `GpuBuffers` ones (`format` is null, `hardwareBuffer` is the encoder's), and its buffers
  go back to the encoder as the frames are written or closed, so a caller holds at most four at a time (a fifth `render` fails after the writer's timeout) and `write`s each. Frames
  from memory then fail the track; use a track no renderer has been made for.
- A source keeps its colour through `DynamicRange.of(decoder.info)`, which follows the transfer
  function: PQ is `HDR10`, HLG is `HLG` and the rest `SDR`. Dolby Vision and HDR10+ are flags over
  one of those, so an iPhone's Dolby Vision 8.4 clip, which is HLG, stays HLG. An SDR source in an
  HDR export sits at 203 nits, BT.2408's graphics white; an HDR source in an SDR export is tone
  mapped.
- HDR10 metadata comes from `VideoEncoderConfig.hdrMetadata`, or else from the first frame, as a
  decoded HDR10 source carries it, and reaches both the encoder and the container's `mdcv` and
  `clli` boxes. Other dynamic ranges ignore `hdrMetadata`, and its Dolby Vision and HDR10+ flags
  are never written. VideoToolbox adds Dolby Vision 8.4 metadata to HLG, which players without
  Dolby Vision ignore. HEVC in MP4 is tagged `hvc1`, which Apple's players need.
- A source reports its metadata as `VideoInfo.hdrMetadata`, the type the config takes, with a
  `MasteringDisplay` only when the stream gives both its primaries and its luminance, as the writer
  needs. Frames drawn for a composite carry none, and nothing fills the config for you: pass
  `HdrMetadata.combine(main, others)`, the main source's mastering display and the highest MaxCLL
  and MaxFALL of them all, which makes MaxFALL an upper bound.
- `CodecPreference.AUTO` tries the platform's hardware encoders (MediaCodec, VideoToolbox, and on
  Windows NVENC, Quick Sync, AMF and Media Foundation), then a software one. The default LGPL builds
  have no software H.264 or HEVC encoder, libx264 and libx265 being GPL, so `SOFTWARE` H.264 fails;
  the Android standard build has libaom for AV1. `MediaWriter.canEncode(config)` answers before
  opening, and `addVideoTrack` fails with the reason, HDR10 without a 10-bit encoder included:
  falling back to SDR is the caller's choice. `SOFTWARE` never opens a MediaCodec encoder, whatever
  its component: naming one is the caller's choice, below.
- `encoder = NamedCodec(name, options)` opens exactly one FFmpeg encoder, by the name `ffmpeg -c:v`
  takes, with AVOptions as `ffmpeg` takes them after it: no ranking and no fallback. A MediaCodec
  component is FFmpeg's `codec_name` option, and libaom's speed is its own options:

  ```kotlin
  val softwareAvc = NamedCodec("h264_mediacodec", mapOf("codec_name" to "c2.android.avc.encoder"))
  val realtimeAv1 = NamedCodec("libaom-av1", mapOf("usage" to "realtime", "cpu-used" to "8"))
  ```

  Each option is set on the encoder as `avcodec_open2` sets its options dictionary's, after the
  writer has set the encoder's fields from the config, so an option overrides a field: `b` the bit
  rate, `g` the keyframe interval, `profile` the profile. The size, the pixel format, the colour the
  dynamic range calls for and the container's global header are the writer's, which its frames and
  muxer rely on, and an option that changes one fails the track, naming which. `addVideoTrack`
  fails, saying why, when this build has no encoder of that name, when it encodes another codec
  than the config's, when it does not recognise an option (each is named, as `ffmpeg` names them),
  when an option is no video encoding option (a decoder's or an audio one), when it does not take a
  value, and when it does not open; `canEncode` is false for each. `encoderName` is the name.
  `isHardware` is true for the platform codec wrappers `AUTO` tries as hardware, except that a
  MediaCodec encoder reports Android's own answer for its component, the one `codec_name` pins or
  else the one MediaCodec opens by default for the type, so `c2.android.avc.encoder` is software;
  FFmpeg tells no more of VideoToolbox, so VideoToolbox with `require_sw`
  still reports true. A series of tries, varying the encoder and anything else, stays in the app:

  ```kotlin
  val base = VideoEncoderConfig(1920, 1080, FrameRate(30))
  val tries = listOf(
      base.copy(codec = VideoCodec.HEVC, encoder = CodecPreference.REQUIRE_HARDWARE),
      base.copy(codec = VideoCodec.H264, encoder = CodecPreference.REQUIRE_HARDWARE),
      base.copy(codec = VideoCodec.H264, encoder = softwareAvc),
      base.copy(codec = VideoCodec.AV1, encoder = realtimeAv1),
  )
  val config = tries.firstOrNull { MediaWriter.canEncode(it) }
  ```

  `canEncode` opens the encoder to answer, but an encoder can still fail later; an app that wants
  to go on to the next try wraps the export, `finish()` included, and catches
  `MediaWritingException`.

  On Android 14 a named MediaCodec encoder with no option but `codec_name` takes the input surface
  through that same component; any other named encoder keeps FFmpeg's and takes frames from memory.
- `excludedPlatformEncoders` keeps faulty MediaCodec encoders out where the platform would choose
  one, as a list from remote config. An entry matches a component name exactly
  (`OMX.qcom.video.encoder.avc`) or as a prefix ending in `*` (`OMX.qcom.*`), and Android 10's
  aliases too. Under `AUTO` and `REQUIRE_HARDWARE`, and for a named `*_mediacodec` encoder without
  `codec_name`, a non-empty set walks the components `MediaCodecList` lists, in its order, as
  `createEncoderByType` does, skipping the excluded ones and those that do not take the format, and
  opens the first that opens; the input surface skips the excluded ones too. With none left or none
  opening, `AUTO` goes on to the software encoders and the others have no encoder. Empty, it
  changes nothing; off Android it has no effect. `VideoTrack.platformEncoderName` names the
  component a track encodes with, which is what to report and to put in the list.

  ```kotlin
  val config = VideoEncoderConfig(1920, 1080, FrameRate(30), excludedPlatformEncoders = remoteConfig.badEncoders.toSet())
  ```
- Outputs are a `File`, or a seekable read-write `Handle`, which an MP4's fast start reads back to
  put its index first. The container is an MP4; `open(..., fastStart = true)` moves its index to
  the front.
- `open(..., timeout = 10.seconds)` bounds each write and each track's draining at `finish()`: an
  encoder that takes frames without giving packets, as the Android emulator's MediaCodec encoders
  do through FFmpeg, fails its track with a `MediaWritingException` instead of blocking; a surface
  encoder that holds frames for that long without a packet fails the same way. `close()`
  without `finish()` abandons the output and returns promptly.
- `progress` reports frames taken so far; `finish()` returns the size, duration and frame counts.
  A track whose encoder took frames and produced no packets fails `finish()` with a
  `MediaWritingException` ("encoder X took N frames and produced no packets") instead of leaving an
  empty track in the output, so a broken encoder is a failure the app can fall back from. A track
  never given a frame finishes as before, and MP4 leaves it out. The browser's writer does not check
  this.
- An `AudioTrack` encodes interleaved float PCM as AAC.

In the browser WebCodecs encodes the video and FFmpeg's AAC encoder the audio, in a worker of the
writer's own, where FFmpeg's muxer writes the output into memory; `finish()` then writes it to the
`Handle`. There is no file system, so a `File` output fails. The browser encodes 8-bit
SDR only: its frames are 8-bit RGB, so `canEncode` is false for HDR10, HLG and `bitDepth = 10`, and
for a `NamedCodec`, which WebCodecs cannot open: `addVideoTrack` fails saying so. Each frame is copied
into a buffer the worker takes, once on Kotlin/JS and twice on Kotlin/Wasm, and WebCodecs copies it
again into its `VideoFrame`; the tracks take `Rgba8`, as `ComposeFrameRenderer` draws it, without a
conversion.

## Tests

```shell
./gradlew :library:codec:commonTestAllTargets
```

The frame model's reference counting and scoping run on every target (`src/commonTest`).
`VideoDecoder` and the frames' conversions and pools run against the real bridge on the JVM and
Kotlin/Native (`src/systemTest`, e.g. `./gradlew :library:codec:jvmTest
:library:codec:macosArm64Test`), over the clips in `src/commonTest/resources/video-decoder`;
`generate.py` there rebuilds them, and `golden/` holds the conversion references that
`scripts/test-converter.sh` records and checks. The `CVPixelBuffer` tests (`src/pixelBufferTest`)
run on `iosSimulatorArm64Test` and `macosArm64Test`. The Android Memory, GpuBuffers, writer and timeout tests
are device tests (`./gradlew :library:codec:connectedAndroidDeviceTest`). The MediaCodec checks need
a real device: the emulator's decoders reject FFmpeg's input, and there the GpuBuffers tests are
skipped.
`GpuFrameScaleCostDeviceTest` measures a 4K frame's cost unscaled, scaled on the GPU, and scaled in
memory, over the same clips, with `gpuScaleCost=true`.
`ParallelDecoderBudgetDeviceTest` measures several 4K software decoders at once on a phone, over a
clip that `scripts/generate-budget-clip.sh` makes, since it is too large to commit; it takes about
ten minutes, so it runs only with the `parallelBudget=true` instrumentation argument (see the test
for the command). Its `measureHardware` opens up to sixteen MediaCodec decoders at once, with no
`DecoderBudget` limit, to find where the phone's hardware decoders run out, with
`hardwareBudget=true`.
