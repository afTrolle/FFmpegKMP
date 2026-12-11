// SPDX-License-Identifier: LGPL-2.1-or-later
package io.github.aftrolle.ffmpegkmp.bindings

import kotlin.math.roundToLong

/**
 * The most samples along one axis that the GPU averages for one pixel of a frame it scales down.
 * Each is a bilinear sample, which reads two source pixels, so eight cover every source pixel down
 * to a sixteenth of the source's size; below that the samples stay evenly spread over the area a
 * pixel covers and skip some of it.
 */
internal const val GPU_SCALE_MAX_TAPS: Int = 8

/**
 * How many bilinear samples along one axis the GPU averages for each pixel of a frame scaled from
 * [source] pixels to [target]: one for every two source pixels a target pixel covers, rounded up,
 * and at most [GPU_SCALE_MAX_TAPS]. One, a plain bilinear sample, down to half the source's size
 * and where the frame is not made smaller.
 *
 * The samples lie at the centres of as many equal parts of the source area the pixel covers, a
 * box of `source / target` pixels, so they are at most two source pixels apart, which is what one
 * bilinear sample reads: every source pixel under the box counts, where the single bilinear sample
 * of an ordinary draw reads two of them and skips the rest, which is what aliases. At a whole even
 * reduction each sample lies between two source pixels and reads both equally, and the average is
 * exactly the box filter; in between, the pixels' weights differ a little.
 *
 * One sample for two pixels rather than one each, because a sample is what costs: a decoder's
 * 10-bit buffer takes about five times an 8-bit one's time to read on a phone's GPU. A frame so
 * costs a quarter of its source's pixels in samples at a whole even reduction, however far down,
 * and never more than its source's pixels.
 */
internal fun gpuScaleTaps(source: Int, target: Int): Int {
    require(source > 0 && target > 0) { "Sizes must be positive: $source to $target" }
    if (target >= source) return 1
    return minOf(GPU_SCALE_MAX_TAPS.toLong(), (source.toLong() + 2L * target - 1) / (2L * target)).toInt()
}

/**
 * The sample aspect ratio, as a reduced numerator and denominator, of a [sourceWidth] × [sourceHeight]
 * picture of [numerator] / [denominator] scaled to [width] × [height], which keeps its display
 * aspect: a ratio that is not positive counts as square pixels.
 */
internal fun scaledSampleAspectRatio(
    numerator: Int,
    denominator: Int,
    sourceWidth: Int,
    sourceHeight: Int,
    width: Int,
    height: Int,
): Pair<Int, Int> {
    require(sourceWidth > 0 && sourceHeight > 0 && width > 0 && height > 0) {
        "Sizes must be positive: ${sourceWidth}x$sourceHeight to ${width}x$height"
    }
    val square = numerator <= 0 || denominator <= 0
    // Reduced a factor at a time, so that no product leaves a Long.
    var scaledNumerator = (if (square) 1L else numerator.toLong()) * sourceWidth
    var scaledDenominator = (if (square) 1L else denominator.toLong()) * sourceHeight
    gcd(scaledNumerator, scaledDenominator).let {
        scaledNumerator /= it
        scaledDenominator /= it
    }
    scaledNumerator *= height
    scaledDenominator *= width
    gcd(scaledNumerator, scaledDenominator).let {
        scaledNumerator /= it
        scaledDenominator /= it
    }
    // A ratio no Int pair holds exactly is rounded to one that fits, as a rational of that size may be.
    val largest = maxOf(scaledNumerator, scaledDenominator)
    if (largest > Int.MAX_VALUE) {
        val shrink = largest.toDouble() / Int.MAX_VALUE
        scaledNumerator = (scaledNumerator / shrink).roundToLong().coerceIn(1, Int.MAX_VALUE.toLong())
        scaledDenominator = (scaledDenominator / shrink).roundToLong().coerceIn(1, Int.MAX_VALUE.toLong())
    }
    return scaledNumerator.toInt() to scaledDenominator.toInt()
}

private tailrec fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)
