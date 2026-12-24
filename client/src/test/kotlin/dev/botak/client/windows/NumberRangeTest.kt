package dev.botak.client.windows

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Unit tests for [NumberRange]. */
class NumberRangeTest {
    private val speed = NumberRange(min = 0.25, max = 4.0, decimals = 2, sliderStep = 0.05)
    private val pitch = NumberRange(min = -20.0, max = 20.0, decimals = 1, sliderStep = 0.5)
    private val volume = NumberRange(min = 0.0, max = 200.0, decimals = 0, sliderStep = 5.0)

    @Test
    fun `parse keeps exact values between slider steps`() {
        assertEquals(1.03, speed.parse("1.03"))
        assertEquals(-3.2, pitch.parse("-3.2"))
        assertEquals(137.0, volume.parse("137"))
    }

    @Test
    fun `parse accepts decimal comma, whitespace, sign and recognized trailing unit`() {
        assertEquals(1.5, speed.parse(" 1,5 ", unit = "x"))
        assertEquals(1.5, speed.parse("1.5x", unit = "x"))
        assertEquals(1.5, speed.parse("1.5 X", unit = "x"))
        assertEquals(0.5, speed.parse(".5", unit = "x"))
        assertEquals(2.0, pitch.parse("+2 st", unit = "st"))
        assertEquals(-2.0, pitch.parse("−2", unit = "st"))
        assertEquals(80.0, volume.parse("80 %", unit = "%"))
        assertEquals(80.0, volume.parse("80%", unit = "%"))
    }

    @Test
    fun `parse rounds to the configured precision`() {
        assertEquals(1.24, speed.parse("1.235"))
        assertEquals(1.2, pitch.parse("1.24"))
        assertEquals(51.0, volume.parse("50.5"))
    }

    @Test
    fun `parse clamps out-of-range values`() {
        assertEquals(4.0, speed.parse("99"))
        assertEquals(0.25, speed.parse("0"))
        assertEquals(-20.0, pitch.parse("-45"))
        assertEquals(200.0, volume.parse("1000000"))
    }

    @Test
    fun `parse rejects text that is not a valid number with an optional recognized unit`() {
        assertNull(speed.parse(""))
        assertNull(speed.parse("   "))
        assertNull(speed.parse("fast"))
        assertNull(speed.parse("-"))
        assertNull(speed.parse("x2", unit = "x"))
        assertNull(speed.parse("1.2.5", unit = "x"))
        assertNull(speed.parse("1,2,3", unit = "x"))
        assertNull(volume.parse("1e2", unit = "%"))
        assertNull(speed.parse("1.5e2", unit = "x"))
        assertNull(speed.parse("1.5x"))
        assertNull(speed.parse("1.5st", unit = "x"))
        assertNull(volume.parse("50%%", unit = "%"))
        assertNull(speed.parse("1 2", unit = "x"))
    }

    @Test
    fun `format uses a fixed number of decimals and a decimal point`() {
        assertEquals("1.00", speed.format(1.0))
        assertEquals("-3.5", pitch.format(-3.5))
        assertEquals("100", volume.format(100.0))
    }

    @Test
    fun `format output parses back to the same value`() {
        for (value in listOf(0.25, 0.3, 1.03, 2.55, 4.0)) {
            assertEquals(value, speed.parse(speed.format(value)))
        }
    }

    @Test
    fun `slider positions cover the range and round to the nearest step`() {
        assertEquals(5, speed.sliderMin)
        assertEquals(80, speed.sliderMax)
        assertEquals(21, speed.toSliderPosition(1.03))
        assertEquals(1.05, speed.fromSliderPosition(21))
        assertEquals(0.25, speed.fromSliderPosition(speed.sliderMin))
        assertEquals(-40, pitch.sliderMin)
        assertEquals(-20.0, pitch.fromSliderPosition(-40))
        assertEquals(40, volume.toSliderPosition(200.0))
    }

    @Test
    fun `fineStep matches the precision`() {
        assertEquals(0.01, speed.fineStep)
        assertEquals(0.1, pitch.fineStep)
        assertEquals(1.0, volume.fineStep)
    }

    @Test
    fun `invalid ranges are rejected`() {
        assertFailsWith<IllegalArgumentException> { NumberRange(1.0, 1.0, 1, 0.5) }
        assertFailsWith<IllegalArgumentException> { NumberRange(0.0, 1.0, -1, 0.5) }
        assertFailsWith<IllegalArgumentException> { NumberRange(0.0, 1.0, 1, 0.0) }
    }
}
