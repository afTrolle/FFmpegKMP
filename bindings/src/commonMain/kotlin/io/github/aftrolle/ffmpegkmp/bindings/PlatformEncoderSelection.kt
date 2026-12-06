// SPDX-License-Identifier: LGPL-2.1-or-later
@file:OptIn(io.github.aftrolle.ffmpegkmp.bindings.InternalFFmpegKmpApi::class)

package io.github.aftrolle.ffmpegkmp.bindings

/** Whether [patterns] exclude the encoder [name]: one equal to it, or one ending in `*` whose rest begins it. */
internal fun isExcludedEncoder(name: String, patterns: Collection<String>): Boolean =
    patterns.any { pattern -> if (pattern.endsWith('*')) name.startsWith(pattern.dropLast(1)) else name == pattern }

/** An encoder component as the platform lists it, with the other names it is listed under, such as Android 10's aliases. */
internal class PlatformEncoderComponent(val name: String, val aliases: List<String> = emptyList())

/** One encoder to open for a track: the config the writer opens, and the platform component it pins, where it pins one. */
internal class EncoderAttempt(val config: NativeVideoEncoderConfig, val platformEncoder: String?)

/** The encoders to open in turn, the first that opens winning, and why there are none where the platform has none left. */
internal class EncoderPlan(val attempts: List<EncoderAttempt>, val unavailable: String? = null)

/** [config] opened as it is. */
internal fun directEncoderPlan(config: NativeVideoEncoderConfig): EncoderPlan = EncoderPlan(listOf(EncoderAttempt(config, null)))

/**
 * The encoders to open for [config] on Android, where [components] are the MediaCodec encoders for its codec in
 * `MediaCodecList`'s order, which is the platform's preference.
 *
 * Where MediaCodec would choose the component, under a hardware-first preference or for a named `*_mediacodec`
 * encoder without `codec_name`, each component the config's [NativeVideoEncoderConfig.excludedEncoders] do not exclude
 * is pinned with `codec_name` in turn, as `createEncoderByType` tries them; `AUTO` then falls back to the software encoders. A component the caller pins
 * itself, and a software preference, are opened as they are.
 */
internal fun mediaCodecEncoderPlan(
    config: NativeVideoEncoderConfig,
    components: List<PlatformEncoderComponent>,
): EncoderPlan {
    val named = config.encoderName
    val pinned = config.encoderOptions[CODEC_NAME]?.takeIf { named?.endsWith(MEDIACODEC_SUFFIX) == true }
    val platformChooses = if (named == null) config.preference != NativePlayerDecoderPreference.SOFTWARE else named.endsWith(MEDIACODEC_SUFFIX) && pinned == null
    if (!platformChooses) return EncoderPlan(listOf(EncoderAttempt(config, pinned)))
    val wrapper = named ?: "${FFMPEG_CODEC_NAMES.getValue(config.codec)}$MEDIACODEC_SUFFIX"
    val allowed = components.filterNot { component -> (listOf(component.name) + component.aliases).any { isExcludedEncoder(it, config.excludedEncoders) } }
    val attempts = allowed.map { component ->
        EncoderAttempt(config.with(encoderName = wrapper, encoderOptions = config.encoderOptions + (CODEC_NAME to component.name)), component.name)
    }
    val software = if (named == null && config.preference == NativePlayerDecoderPreference.AUTO) {
        listOf(EncoderAttempt(config.with(preference = NativePlayerDecoderPreference.SOFTWARE), null))
    } else {
        emptyList()
    }
    val unavailable = when {
        attempts.isNotEmpty() -> null
        components.isEmpty() -> "the device lists no MediaCodec encoder for ${config.codec}"
        else -> "every MediaCodec encoder for ${config.codec} is excluded: ${components.joinToString { it.name }}"
    }
    return EncoderPlan(attempts + software, unavailable)
}

private fun NativeVideoEncoderConfig.with(
    preference: NativePlayerDecoderPreference = this.preference,
    encoderName: String? = this.encoderName,
    encoderOptions: Map<String, String> = this.encoderOptions,
): NativeVideoEncoderConfig = NativeVideoEncoderConfig(
    width, height, frameRateNumerator, frameRateDenominator, codec, dynamicRange, preference, bitRate, keyframeIntervalMicros,
    hdrMetadata, bitDepth, encoderName, encoderOptions, excludedEncoders,
)

private const val CODEC_NAME = "codec_name"
private const val MEDIACODEC_SUFFIX = "_mediacodec"
private val FFMPEG_CODEC_NAMES = mapOf(NativeVideoCodec.H264 to "h264", NativeVideoCodec.HEVC to "hevc", NativeVideoCodec.AV1 to "av1")
