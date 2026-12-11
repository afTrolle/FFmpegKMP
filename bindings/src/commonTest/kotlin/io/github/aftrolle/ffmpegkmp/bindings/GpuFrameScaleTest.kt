// SPDX-License-Identifier: LGPL-2.1-or-later
package io.github.aftrolle.ffmpegkmp.bindings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GpuFrameScaleTest {
    @Test
    fun aFrameNotMadeSmallerThanHalfTakesOneSample() {
        assertEquals(1, gpuScaleTaps(1920, 1920))
        assertEquals(1, gpuScaleTaps(1920, 3840))
        assertEquals(1, gpuScaleTaps(1, 1))
        assertEquals(1, gpuScaleTaps(1920, 1919))
        assertEquals(1, gpuScaleTaps(1920, 960))
    }

    @Test
    fun aSmallerFrameTakesASampleForEveryTwoSourcePixelsItsPixelsCoverRoundedUp() {
        assertEquals(2, gpuScaleTaps(1920, 959))
        assertEquals(2, gpuScaleTaps(1920, 640))
        assertEquals(2, gpuScaleTaps(3840, 960))
        assertEquals(3, gpuScaleTaps(3840, 959))
        assertEquals(4, gpuScaleTaps(3840, 549))
        assertEquals(4, gpuScaleTaps(3840, 480))
        assertEquals(8, gpuScaleTaps(3840, 240))
    }

    @Test
    fun theSamplesStopAtEightWhichStillReadEveryPixelDownToASixteenth() {
        assertEquals(GPU_SCALE_MAX_TAPS, gpuScaleTaps(3840, 239))
        assertEquals(GPU_SCALE_MAX_TAPS, gpuScaleTaps(3840, 100))
        assertEquals(GPU_SCALE_MAX_TAPS, gpuScaleTaps(7680, 1))
        assertEquals(GPU_SCALE_MAX_TAPS, gpuScaleTaps(Int.MAX_VALUE, Int.MAX_VALUE / 20))
        // Samples no more than two source pixels apart leave none between them, since each reads two.
        for (target in 240..3840) {
            val spacing = 3840.0 / target / gpuScaleTaps(3840, target)
            assertTrue(spacing <= 2.0, "$target: samples $spacing pixels apart")
        }
    }

    @Test
    fun aFrameCostsAQuarterOfItsSourcesPixelsInSamplesAtAWholeEvenReductionAndNeverMoreThanAllOfThem() {
        fun samples(width: Int, height: Int): Long =
            gpuScaleTaps(3840, width).toLong() * gpuScaleTaps(2160, height) * width * height
        for (reduction in listOf(2, 4, 8, 16)) {
            assertEquals(3840L * 2160 / 4, samples(3840 / reduction, 2160 / reduction), "a reduction of $reduction")
        }
        for (width in 240..3840 step 7) {
            val height = width * 9 / 16
            assertTrue(samples(width, height) <= 3840L * 2160, "${width}x$height: ${samples(width, height)} samples")
        }
    }

    @Test
    fun sizesMustBePositive() {
        assertFailsWith<IllegalArgumentException> { gpuScaleTaps(0, 10) }
        assertFailsWith<IllegalArgumentException> { gpuScaleTaps(10, 0) }
        assertFailsWith<IllegalArgumentException> { scaledSampleAspectRatio(1, 1, 10, 10, 0, 10) }
    }

    @Test
    fun aFrameScaledAtItsOwnAspectKeepsItsSampleAspectRatio() {
        assertEquals(1 to 1, scaledSampleAspectRatio(1, 1, 3840, 2160, 960, 540))
        assertEquals(4 to 3, scaledSampleAspectRatio(4, 3, 1440, 1080, 480, 360))
        assertEquals(4 to 3, scaledSampleAspectRatio(8, 6, 1440, 1080, 1440, 1080))
    }

    @Test
    fun aFrameScaledToAnotherAspectReportsTheRatioThatKeepsItsDisplayAspect() {
        // An anamorphic 1440x1080 of 4:3 pixels is 16:9; scaled to 16:9 its pixels are square.
        assertEquals(1 to 1, scaledSampleAspectRatio(4, 3, 1440, 1080, 1920, 1080))
        // A square-pixel 16:9 picture squeezed into a square shows 16:9 through pixels 16:9 wide.
        assertEquals(16 to 9, scaledSampleAspectRatio(1, 1, 1920, 1080, 500, 500))
        assertEquals(9 to 16, scaledSampleAspectRatio(1, 1, 1080, 1920, 500, 500))
    }

    @Test
    fun aRatioThatIsNotPositiveCountsAsSquarePixels() {
        assertEquals(1 to 1, scaledSampleAspectRatio(0, 1, 1920, 1080, 960, 540))
        assertEquals(1 to 1, scaledSampleAspectRatio(0, 0, 1920, 1080, 960, 540))
        assertEquals(2 to 1, scaledSampleAspectRatio(-1, 1, 1920, 1080, 480, 540))
    }

    @Test
    fun aRatioPastAnIntIsRoundedToOneThatFits() {
        val (numerator, denominator) = scaledSampleAspectRatio(65536, 65535, 7919, 7907, 7901, 7883)
        val expected = 65536.0 * 7919 * 7883 / (65535.0 * 7907 * 7901)
        assertEquals(1.0, numerator.toDouble() / denominator / expected, 1e-8)
        // A ratio near the largest Int still comes out positive and close.
        val (large, one) = scaledSampleAspectRatio(Int.MAX_VALUE, 1, 7919, 7907, 7901, 7883)
        assertTrue(large > 0 && one > 0)
        assertEquals(1.0, large.toDouble() / one / (Int.MAX_VALUE.toDouble() * 7919 * 7883 / (7907.0 * 7901)), 1e-2)
    }
}
