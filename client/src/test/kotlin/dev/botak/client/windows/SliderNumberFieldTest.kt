package dev.botak.client.windows

import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.ui.FlatArrowButton
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import javax.swing.JSlider
import javax.swing.JTextField
import javax.swing.SwingConstants
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Unit tests for [SliderNumberField], driving its slider and number field directly. */
class SliderNumberFieldTest {
    private val changes = mutableListOf<Pair<Double, Boolean>>()
    private val control =
        SliderNumberField(NumberRange(min = 0.25, max = 4.0, decimals = 2, sliderStep = 0.05), unit = "x") { value, committed ->
            changes += value to committed
        }
    private val slider = (control.component as Container).components.filterIsInstance<JSlider>().single()
    private val field = (control.component as Container).components.filterIsInstance<JTextField>().single()
    private val arrows =
        descendants(field.getClientProperty(FlatClientProperties.TEXT_FIELD_TRAILING_COMPONENT) as Component)
            .filterIsInstance<FlatArrowButton>()
    private val upButton = arrows.single { it.direction == SwingConstants.NORTH }
    private val downButton = arrows.single { it.direction == SwingConstants.SOUTH }

    /** Returns [component] and everything nested inside it. */
    private fun descendants(component: Component): List<Component> =
        listOf(component) + ((component as? Container)?.components?.flatMap { descendants(it) } ?: emptyList())

    /** Sends a left mouse button event of [type] to [button]. */
    private fun mouse(
        button: FlatArrowButton,
        type: Int,
    ) {
        button.dispatchEvent(MouseEvent(button, type, 0L, InputEvent.BUTTON1_DOWN_MASK, 1, 1, 1, false, MouseEvent.BUTTON1))
    }

    /** Presses and releases [button] without holding it long enough to repeat. */
    private fun click(button: FlatArrowButton) {
        mouse(button, MouseEvent.MOUSE_PRESSED)
        mouse(button, MouseEvent.MOUSE_RELEASED)
    }

    /** Types [text] into the number field and presses Enter. */
    private fun type(text: String) {
        field.text = text
        field.postActionEvent()
    }

    /** Presses the field key bound under [key] (`UP`, `DOWN` or `ESCAPE`). */
    private fun press(key: String) {
        field.actionMap.get(key).actionPerformed(ActionEvent(field, ActionEvent.ACTION_PERFORMED, key))
    }

    @Test
    fun `assigning value updates both parts without notifying`() {
        control.value = 1.03

        assertEquals("1.03", field.text)
        assertEquals(21, slider.value)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `typed value is kept exactly and moves the slider to the nearest step`() {
        type("1.03")

        assertEquals(1.03, control.value)
        assertEquals(21, slider.value)
        assertEquals(listOf(1.03 to true), changes)
    }

    @Test
    fun `out-of-range input is clamped`() {
        type("9")

        assertEquals(4.0, control.value)
        assertEquals("4.00", field.text)
        assertEquals(listOf(4.0 to true), changes)
    }

    @Test
    fun `invalid input restores the previous value without notifying`() {
        control.value = 1.5
        type("abc")

        assertEquals(1.5, control.value)
        assertEquals("1.50", field.text)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `retyping the same value does not notify`() {
        control.value = 1.5
        type("1.5")

        assertEquals("1.50", field.text)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `moving the slider updates the field and reports drag state`() {
        slider.valueIsAdjusting = true
        slider.value = 40
        slider.valueIsAdjusting = false

        assertEquals(2.0, control.value)
        assertEquals("2.00", field.text)
        assertFalse(changes.first().second)
        assertEquals(2.0 to true, changes.last())
    }

    @Test
    fun `grabbing the slider thumb without moving keeps an exact typed value`() {
        control.value = 1.03
        slider.valueIsAdjusting = true
        slider.valueIsAdjusting = false

        assertEquals(1.03, control.value)
        assertEquals("1.03", field.text)
    }

    @Test
    fun `arrow keys nudge by the fine step and stop at the range limits`() {
        control.value = 3.99
        press("UP")
        press("UP")

        assertEquals(4.0, control.value)
        assertEquals(listOf(4.0 to true), changes)

        press("DOWN")
        assertEquals(3.99, control.value)
    }

    @Test
    fun `escape discards the text being typed`() {
        control.value = 1.5
        field.text = "3"
        press("ESCAPE")

        assertEquals("1.50", field.text)
        assertEquals(1.5, control.value)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `disabling applies to both parts`() {
        control.isEnabled = false

        assertFalse(slider.isEnabled)
        assertFalse(field.isEnabled)
    }

    @Test
    fun `arrow buttons step by the fine step and commit once per click`() {
        control.value = 1.0
        click(upButton)
        click(upButton)
        click(downButton)

        assertEquals(1.01, control.value)
        assertEquals("1.01", field.text)
        assertEquals(
            listOf(1.01 to false, 1.01 to true, 1.02 to false, 1.02 to true, 1.01 to false, 1.01 to true),
            changes,
        )
    }

    @Test
    fun `arrow buttons apply typed text before stepping`() {
        control.value = 1.0
        field.text = "2.5"
        click(upButton)

        assertEquals(2.51, control.value)
    }

    @Test
    fun `arrow buttons are disabled at the ends of the range and with the control`() {
        control.value = 4.0
        assertFalse(upButton.isEnabled)
        assertTrue(downButton.isEnabled)

        control.value = 0.25
        assertTrue(upButton.isEnabled)
        assertFalse(downButton.isEnabled)

        control.value = 1.0
        control.isEnabled = false
        assertFalse(upButton.isEnabled)
        assertFalse(downButton.isEnabled)

        click(upButton)
        assertEquals(1.0, control.value)
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `arrow buttons do not take focus`() {
        assertFalse(upButton.isFocusable)
        assertFalse(downButton.isFocusable)
    }
}
