package dev.botak.client.windows

import kotlin.test.Test
import kotlin.test.assertEquals

/** Unit tests for the settings window height-capping helper [computeCappedViewportHeight]. */
class SettingsWindowLayoutTest {
    /** Verifies content shorter than both height caps is returned unchanged. */
    @Test
    fun `returns content height untouched when total fits under both caps`() {
        val result =
            computeCappedViewportHeight(
                contentHeight = 400,
                chromeHeight = 70,
                usableScreenHeight = 1080,
            )
        assertEquals(400, result)
    }

    /** Verifies large displays cap the viewport so total frame height matches [MAX_WINDOW_HEIGHT]. */
    @Test
    fun `caps viewport so total window height matches maxWindowHeight on large screens`() {
        val chrome = 72
        val result1080p =
            computeCappedViewportHeight(
                contentHeight = 900,
                chromeHeight = chrome,
                usableScreenHeight = 1040,
            )
        val result1440p =
            computeCappedViewportHeight(
                contentHeight = 900,
                chromeHeight = chrome,
                usableScreenHeight = 1400,
            )
        assertEquals(MAX_WINDOW_HEIGHT - chrome, result1080p)
        assertEquals(MAX_WINDOW_HEIGHT - chrome, result1440p)
    }

    /** Verifies smaller or scaled displays cap the viewport at [MAX_SCREEN_HEIGHT_RATIO] of usable height. */
    @Test
    fun `caps viewport using usable screen height ratio on smaller or scaled screens`() {
        val usableScreenHeight = 640
        val chrome = 70
        val expectedCap = (usableScreenHeight * MAX_SCREEN_HEIGHT_RATIO).toInt() - chrome
        val result =
            computeCappedViewportHeight(
                contentHeight = 800,
                chromeHeight = chrome,
                usableScreenHeight = usableScreenHeight,
            )
        assertEquals(expectedCap, result)
    }

    /** Verifies extremely short displays floor the maximum viewport at [MIN_VIEWPORT_HEIGHT]. */
    @Test
    fun `floors viewport height at MIN_VIEWPORT_HEIGHT on extremely short screens`() {
        val result =
            computeCappedViewportHeight(
                contentHeight = 600,
                chromeHeight = 120,
                usableScreenHeight = 300,
            )
        assertEquals(MIN_VIEWPORT_HEIGHT, result)
    }

    /** Verifies zero content height and zero chrome height are handled without underflow. */
    @Test
    fun `handles zero content height and zero chrome height cleanly`() {
        assertEquals(
            0,
            computeCappedViewportHeight(
                contentHeight = 0,
                chromeHeight = 0,
                usableScreenHeight = 1080,
            ),
        )
        assertEquals(
            MAX_WINDOW_HEIGHT,
            computeCappedViewportHeight(
                contentHeight = 900,
                chromeHeight = 0,
                usableScreenHeight = 1080,
            ),
        )
    }

    /** Verifies callers can override the hard window height ceiling via `maxWindowHeight`. */
    @Test
    fun `respects custom maxWindowHeight parameter`() {
        val result =
            computeCappedViewportHeight(
                contentHeight = 700,
                chromeHeight = 50,
                usableScreenHeight = 1080,
                maxWindowHeight = 500,
            )
        assertEquals(450, result)
    }
}
