// SPDX-License-Identifier: LGPL-2.1-or-later
@file:OptIn(io.github.aftrolle.ffmpegkmp.bindings.InternalFFmpegKmpApi::class)

package io.github.aftrolle.ffmpegkmp.bindings

/** Whether [patterns] exclude the encoder [name]: one equal to it, or one ending in `*` whose rest begins it. */
internal fun isExcludedEncoder(name: String, patterns: Collection<String>): Boolean =
    patterns.any { pattern -> if (pattern.endsWith('*')) name.startsWith(pattern.dropLast(1)) else name == pattern }

/**
 * An encoder component as the platform lists it, with the other names it is listed under, such as Android 10's aliases,
 * and whether its capabilities take the track's format.
 */
internal class PlatformEncoderComponent(val name: String, val aliases: List<String> = emptyList(), val takesFormat: Boolean = true) {
    fun isExcludedBy(patterns: Collection<String>): Boolean = (aliases + name).any { isExcludedEncoder(it, patterns) }
}

/**
 * The configs to open for a track in turn, the first that opens winning, and, where no platform component is left to
 * try, why.
 */
internal class EncoderPlan(val configs: List<NativeVideoEncoderConfig>, val unavailable: String? = null)

/** [config] opened as it is. */
internal fun directEncoderPlan(config: NativeVideoEncoderConfig): EncoderPlan = EncoderPlan(listOf(config))

/**
 * The configs to open for [config] on Android, where [components] lists the MediaCodec encoders for its codec in
 * `MediaCodecList`'s order, read only when the config excludes any.
 *
 * Where MediaCodec would choose the component, under `AUTO` or `REQUIRE_HARDWARE` or for a named `*_mediacodec`
 * encoder without `codec_name`, and the config excludes any, each component neither excluded nor unable to take the
 * format is pinned with `codec_name` in turn, as `createEncoderByType` walks its list, and `AUTO` then keeps its
 * fallback to the software encoders. Anything else is opened as it is.
 */
internal fun mediaCodecEncoderPlan(config: NativeVideoEncoderConfig, components: () -> List<PlatformEncoderComponent>): EncoderPlan {
    val named = config.encoderName
    val platformChooses = when {
        named == null -> config.preference != NativePlayerDecoderPreference.SOFTWARE
        else -> named.endsWith(MEDIACODEC_SUFFIX) && CODEC_NAME !in config.encoderOptions
    }
    if (config.excludedEncoders.isEmpty() || !platformChooses) return directEncoderPlan(config)
    val (excluded, allowed) = components().partition { it.isExcludedBy(config.excludedEncoders) }
    val (candidates, unsupported) = allowed.partition { it.takesFormat }
    val wrapper = named ?: "${FFMPEG_CODEC_NAMES.getValue(config.codec)}$MEDIACODEC_SUFFIX"
    val pinned = candidates.map { config.with(encoderName = wrapper, encoderOptions = config.encoderOptions + (CODEC_NAME to it.name)) }
    val software = config.with(preference = NativePlayerDecoderPreference.SOFTWARE)
        .takeIf { named == null && config.preference == NativePlayerDecoderPreference.AUTO }
    val unavailable = if (candidates.isNotEmpty()) null else {
        "no MediaCodec encoder for ${config.codec} is left to try (excluded: ${excluded.joinToString { it.name }.ifEmpty { "none" }}; " +
            "not taking the format: ${unsupported.joinToString { it.name }.ifEmpty { "none" }})"
    }
    return EncoderPlan(pinned + listOfNotNull(software), unavailable)
}

/**
 * The first of the plan's configs that [open] opens, trying them in turn as `createEncoderByType` walks its list; where
 * none opens, a failure to [action] naming each tried and why it failed. Each config is tried once, and a failure of
 * the writer rather than of an encoder ends the walk at once, as no other encoder would fare better.
 */
internal fun <T> EncoderPlan.firstThatOpens(action: String, open: (NativeVideoEncoderConfig) -> T): T {
    val failures = listOfNotNull(unavailable).toMutableList()
    var code = NativePlayerError.UNSUPPORTED
    for (attempt in configs) {
        try {
            return open(attempt)
        } catch (failure: NativeMediaWriterException) {
            if (failure.errorCode in WRITER_FAILURES) throw failure
            code = failure.errorCode
            failures += "${attempt.encoderOptions[CODEC_NAME] ?: "software"}: ${failure.reason ?: failure.message}"
        }
    }
    val reason = failures.joinToString("; ")
    throw NativeMediaWriterException("Could not $action: $reason", code, reason)
}

private fun NativeVideoEncoderConfig.with(
    preference: NativePlayerDecoderPreference = this.preference,
    encoderName: String? = this.encoderName,
    encoderOptions: Map<String, String> = this.encoderOptions,
): NativeVideoEncoderConfig = NativeVideoEncoderConfig(
    width, height, frameRateNumerator, frameRateDenominator, codec, dynamicRange, preference, bitRate, keyframeIntervalMicros,
    hdrMetadata, bitDepth, encoderName, encoderOptions, excludedEncoders,
)

/** `AVERROR_EXIT`, what adding a track returns once the writer is aborted. */
private const val AVERROR_EXIT = -0x54495845

/** The writer aborted, or past adding tracks. */
private val WRITER_FAILURES = setOf(AVERROR_EXIT, NativePlayerError.INVALID_STATE)

private const val CODEC_NAME = "codec_name"
private const val MEDIACODEC_SUFFIX = "_mediacodec"
private val FFMPEG_CODEC_NAMES = mapOf(NativeVideoCodec.H264 to "h264", NativeVideoCodec.HEVC to "hevc", NativeVideoCodec.AV1 to "av1")
