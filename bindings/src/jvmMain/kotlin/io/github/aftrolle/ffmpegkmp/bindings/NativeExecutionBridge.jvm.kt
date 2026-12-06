// SPDX-License-Identifier: LGPL-2.1-or-later
@file:OptIn(io.github.aftrolle.ffmpegkmp.bindings.InternalFFmpegKmpApi::class)

package io.github.aftrolle.ffmpegkmp.bindings

/** VideoToolbox says whether on macOS, per codec; no desktop says how many may be open at once. */
@InternalFFmpegKmpApi
public actual fun nativeHardwareDecoderSupport(codec: String, width: Int, height: Int): NativeHardwareDecoderSupport =
    NativeHardwareDecoderSupport(available = javaCppHardwareDecoderAvailable(codec), maxInstances = null)

@InternalFFmpegKmpApi
public actual fun createPlatformPlayerBridge(
    configuration: NativePlayerConfiguration,
    update: (NativePlayerSnapshot) -> Unit,
    frame: NativeVideoFrameSink,
    platformFrame: (NativePlatformVideoFrame) -> Boolean,
): NativePlayerBridge = createJavaCppPlayerBridge(configuration, update, frame, platformFrame)

@InternalFFmpegKmpApi
public actual fun createPlatformVideoDecoder(
    source: NativePlayerSource,
    output: NativeVideoDecoderOutput,
    memoryFormat: NativeFrameFormat?,
    memoryWidth: Int,
    memoryHeight: Int,
    decoderPreference: NativePlayerDecoderPreference,
    decoderThreads: Int,
    timeoutMicros: Long,
    decoderThreadType: Int,
    frameRing: Int,
    decoderName: String?,
    decoderOptions: Map<String, String>,
): NativeVideoDecoder {
    requireMemoryOutput(output)
    return createJavaCppVideoDecoder(
        source, output, memoryFormat, memoryWidth, memoryHeight, decoderPreference, decoderThreads, timeoutMicros,
        decoderThreadType, frameRing, decoderName, decoderOptions,
    ) { 0 }
}

@InternalFFmpegKmpApi
public actual suspend fun createPlatformMediaWriter(
    output: NativeWriterOutput,
    container: NativeContainer,
    fastStart: Boolean,
    timeoutMicros: Long,
): NativeMediaWriter = createJavaCppMediaWriter(output, container, fastStart, timeoutMicros, openEncoder = null)

/** The desktop's encoders have no component names to exclude, so a config's exclusions have no effect. */
@InternalFFmpegKmpApi
public actual suspend fun platformVideoEncoderFor(config: NativeVideoEncoderConfig): NativeVideoTrackInfo? =
    javaCppVideoEncoderFor(config, ::directEncoderPlan)
