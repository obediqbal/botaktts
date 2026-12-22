package dev.botak.client

import java.awt.Color
import java.awt.geom.PathIterator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Unit tests for [parseSvgPath] and the [SpeakerIcon] built on it. */
class ThemeTest {
    /** Collects the segment types of the path described by [data], in order. */
    private fun segmentTypes(data: String): List<Int> {
        val iterator = parseSvgPath(data).getPathIterator(null)
        val types = mutableListOf<Int>()
        val coordinates = DoubleArray(6)
        while (!iterator.isDone) {
            types += iterator.currentSegment(coordinates)
            iterator.next()
        }
        return types
    }

    @Test
    fun `parseSvgPath handles move, line, horizontal, vertical, curve and close`() {
        val path = parseSvgPath("M10 20L30 20H50V40C50 60 30 60 10 40Z")

        assertEquals(
            listOf(
                PathIterator.SEG_MOVETO,
                PathIterator.SEG_LINETO,
                PathIterator.SEG_LINETO,
                PathIterator.SEG_LINETO,
                PathIterator.SEG_CUBICTO,
                PathIterator.SEG_CLOSE,
            ),
            segmentTypes("M10 20L30 20H50V40C50 60 30 60 10 40Z"),
        )
        val bounds = path.bounds2D
        assertEquals(10.0, bounds.minX)
        assertEquals(50.0, bounds.maxX)
        assertEquals(20.0, bounds.minY)
    }

    @Test
    fun `parseSvgPath treats repeated coordinates as the same command`() {
        // "V43.9921V60.4131" style data also appears without the repeated letter.
        assertEquals(
            listOf(PathIterator.SEG_MOVETO, PathIterator.SEG_LINETO, PathIterator.SEG_LINETO, PathIterator.SEG_LINETO),
            segmentTypes("M0 0 5 5L1 1 2 2"),
        )
    }

    @Test
    fun `parseSvgPath parses negative and fractional numbers`() {
        val bounds = parseSvgPath("M-1.5 .5L2.25 -3").bounds2D

        assertEquals(-1.5, bounds.minX)
        assertEquals(2.25, bounds.maxX)
        assertEquals(-3.0, bounds.minY)
        assertEquals(0.5, bounds.maxY)
    }

    @Test
    fun `parseSvgPath rejects unsupported commands`() {
        val ex = assertFailsWith<IllegalArgumentException> { parseSvgPath("M0 0l5 5") }
        assertTrue(ex.message!!.contains("'l'"))
        assertFailsWith<IllegalArgumentException> { parseSvgPath("M0 0A5 5 0 0 1 10 10") }
    }

    @Test
    fun `parseSvgPath rejects data that starts with coordinates`() {
        assertFailsWith<IllegalArgumentException> { parseSvgPath("10 10L5 5") }
    }

    @Test
    fun `speaker icon image has the requested size and paints the glyph in the given color`() {
        val image = SpeakerIcon.image(32, Color.RED)

        assertEquals(32, image.width)
        assertEquals(32, image.height)
        var opaqueRed = 0
        for (y in 0 until 32) {
            for (x in 0 until 32) {
                val argb = image.getRGB(x, y)
                if (argb ushr 24 == 0xFF && argb and 0xFFFFFF == 0xFF0000) opaqueRed++
            }
        }
        // The glyph covers a good part of the icon; the corners stay transparent.
        assertTrue(opaqueRed > 100, "expected a painted glyph, got $opaqueRed opaque pixels")
        assertEquals(0, image.getRGB(0, 0) ushr 24)
    }
}
