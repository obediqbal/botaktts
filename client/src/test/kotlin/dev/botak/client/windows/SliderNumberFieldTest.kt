package dev.botak.client.windows

import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.ui.FlatArrowButton
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import java.awt.event.FocusEvent
import java.awt.event.HierarchyEvent
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.WindowEvent
import java.lang.reflect.InvocationTargetException
import javax.swing.JFrame
import javax.swing.JSlider
import javax.swing.JTextField
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Unit tests for [SliderNumberField], driving its slider and number field directly on the EDT. */
class SliderNumberFieldTest {
    private lateinit var changes: MutableList<Pair<Double, Boolean>>
    private lateinit var control: SliderNumberField
    private lateinit var slider: JSlider
    private lateinit var field: JTextField
    private lateinit var upButton: FlatArrowButton
    private lateinit var downButton: FlatArrowButton

    @BeforeTest
    fun setUp() =
        onEdt {
            changes = mutableListOf()
            control =
                SliderNumberField(
                    NumberRange(min = 0.25, max = 4.0, decimals = 2, sliderStep = 0.05),
                    unit = "x",
                ) { value, committed ->
                    changes += value to committed
                }
            slider = (control.component as Container).components.filterIsInstance<JSlider>().single()
            field = (control.component as Container).components.filterIsInstance<JTextField>().single()
            val arrows =
                descendants(field.getClientProperty(FlatClientProperties.TEXT_FIELD_TRAILING_COMPONENT) as Component)
                    .filterIsInstance<FlatArrowButton>()
            upButton = arrows.single { it.direction == SwingConstants.NORTH }
            downButton = arrows.single { it.direction == SwingConstants.SOUTH }
        }

    @AfterTest
    fun tearDown() =
        onEdt {
            control.isEnabled = false
        }

    /** Runs [block] on the Swing event dispatch thread, rethrowing any failure directly. */
    private fun onEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) {
            block()
        } else {
            try {
                SwingUtilities.invokeAndWait(block)
            } catch (e: InvocationTargetException) {
                throw e.cause ?: e
            }
        }
    }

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
    fun `assigning value updates both parts without notifying`() =
        onEdt {
            control.value = 1.03

            assertEquals("1.03", field.text)
            assertEquals(21, slider.value)
            assertTrue(changes.isEmpty())
        }

    @Test
    fun `typed value is kept exactly and moves the slider to the nearest step`() =
        onEdt {
            type("1.03")

            assertEquals(1.03, control.value)
            assertEquals(21, slider.value)
            assertEquals(listOf(1.03 to true), changes)
        }

    @Test
    fun `out-of-range input is clamped`() =
        onEdt {
            type("9")

            assertEquals(4.0, control.value)
            assertEquals("4.00", field.text)
            assertEquals(listOf(4.0 to true), changes)
        }

    @Test
    fun `invalid input restores the previous value without notifying`() =
        onEdt {
            control.value = 1.5
            type("abc")

            assertEquals(1.5, control.value)
            assertEquals("1.50", field.text)
            assertTrue(changes.isEmpty())
        }

    @Test
    fun `malformed number with valid prefix restores the previous value`() =
        onEdt {
            control.value = 1.5
            type("1.2.5")

            assertEquals(1.5, control.value)
            assertEquals("1.50", field.text)
            assertTrue(changes.isEmpty())
        }

    @Test
    fun `retyping the same value does not notify`() =
        onEdt {
            control.value = 1.5
            type("1.5")

            assertEquals("1.50", field.text)
            assertTrue(changes.isEmpty())
        }

    @Test
    fun `explicit edit replaces a higher-precision assigned value`() =
        onEdt {
            control.value = 1.034
            assertEquals("1.03", field.text)

            type("1.03")

            assertEquals(1.03, control.value)
            assertEquals(listOf(1.03 to true), changes)

            type("1.03")
            assertEquals(listOf(1.03 to true), changes)
        }

    @Test
    fun `leaving an unedited field does not overwrite a higher-precision value`() =
        onEdt {
            control.value = 1.034
            field.dispatchEvent(FocusEvent(field, FocusEvent.FOCUS_LOST, false))

            assertTrue(changes.isEmpty())
        }

    @Test
    fun `window deactivation commits a pending edit after temporary focus loss`() =
        onEdt {
            val frame = JFrame()
            try {
                frame.contentPane.add(control.component)
                frame.pack()
                control.value = 1.0
                field.text = "2.5"
                field.dispatchEvent(FocusEvent(field, FocusEvent.FOCUS_LOST, true))

                assertTrue(changes.isEmpty())
                assertTrue(frame.windowListeners.isNotEmpty(), "expected a WindowListener to be attached to the ancestor frame")

                val event = WindowEvent(frame, WindowEvent.WINDOW_DEACTIVATED)
                frame.windowListeners.forEach { it.windowDeactivated(event) }

                assertEquals(2.5, control.value)
                assertEquals("2.50", field.text)
                assertEquals(listOf(2.5 to true), changes)

                frame.contentPane.remove(control.component)
                assertTrue(frame.windowListeners.isEmpty(), "expected the WindowListener to be detached on removal")
            } finally {
                frame.dispose()
            }
        }

    @Test
    fun `window deactivation without editing does not overwrite a higher-precision value`() =
        onEdt {
            val frame = JFrame()
            try {
                frame.contentPane.add(control.component)
                frame.pack()
                control.value = 1.034

                val event = WindowEvent(frame, WindowEvent.WINDOW_DEACTIVATED)
                frame.windowListeners.forEach { it.windowDeactivated(event) }

                assertTrue(changes.isEmpty())
            } finally {
                frame.dispose()
            }
        }

    @Test
    fun `moving the slider updates the field and reports drag state`() =
        onEdt {
            slider.valueIsAdjusting = true
            slider.value = 40
            slider.valueIsAdjusting = false

            assertEquals(2.0, control.value)
            assertEquals("2.00", field.text)
            assertFalse(changes.first().second)
            assertEquals(2.0 to true, changes.last())
        }

    @Test
    fun `grabbing the slider thumb without moving keeps an exact typed value`() =
        onEdt {
            control.value = 1.03
            slider.valueIsAdjusting = true
            slider.valueIsAdjusting = false

            assertEquals(1.03, control.value)
            assertEquals("1.03", field.text)
        }

    @Test
    fun `arrow keys nudge by the fine step and stop at the range limits`() =
        onEdt {
            control.value = 3.99
            press("UP")
            press("UP")

            assertEquals(4.0, control.value)
            assertEquals(listOf(4.0 to true), changes)

            press("DOWN")
            assertEquals(3.99, control.value)
        }

    @Test
    fun `escape discards the text being typed`() =
        onEdt {
            control.value = 1.5
            field.text = "3"
            press("ESCAPE")

            assertEquals("1.50", field.text)
            assertEquals(1.5, control.value)
            assertTrue(changes.isEmpty())
        }

    @Test
    fun `disabling applies to both parts`() =
        onEdt {
            control.isEnabled = false

            assertFalse(slider.isEnabled)
            assertFalse(field.isEnabled)
        }

    @Test
    fun `arrow buttons step by the fine step and commit once per click`() =
        onEdt {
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
    fun `arrow buttons apply typed text before stepping`() =
        onEdt {
            control.value = 1.0
            field.text = "2.5"
            click(upButton)

            assertEquals(2.51, control.value)
        }

    @Test
    fun `arrow button availability follows the pending draft text`() =
        onEdt {
            val volumeChanges = mutableListOf<Pair<Double, Boolean>>()
            val volume =
                SliderNumberField(
                    NumberRange(min = 0.0, max = 200.0, decimals = 0, sliderStep = 5.0),
                    unit = "%",
                ) { value, committed ->
                    volumeChanges += value to committed
                }
            val volumeField = (volume.component as Container).components.filterIsInstance<JTextField>().single()
            val volumeArrows =
                descendants(volumeField.getClientProperty(FlatClientProperties.TEXT_FIELD_TRAILING_COMPONENT) as Component)
                    .filterIsInstance<FlatArrowButton>()
            val volumeDown = volumeArrows.single { it.direction == SwingConstants.SOUTH }

            volume.value = 0.0
            assertFalse(volumeDown.isEnabled)

            volumeField.text = "50"
            assertTrue(volumeDown.isEnabled)

            click(volumeDown)
            assertEquals(49.0, volume.value)
            assertEquals(listOf(49.0 to false, 49.0 to true), volumeChanges)
        }

    @Test
    fun `arrow buttons are disabled at the ends of the range and with the control`() =
        onEdt {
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
    fun `arrow buttons do not take focus`() =
        onEdt {
            assertFalse(upButton.isFocusable)
            assertFalse(downButton.isFocusable)
        }

    @Test
    fun `disabling stops an active arrow repeat`() {
        onEdt {
            control.value = 1.0
            mouse(upButton, MouseEvent.MOUSE_PRESSED)
        }
        Thread.sleep(520)

        var countWhenDisabled = 0
        onEdt {
            assertTrue(changes.size > 1, "expected repeat timer to fire while held")
            control.isEnabled = false
            countWhenDisabled = changes.size
            assertTrue(changes.last().second, "expected disabling to commit the active hold")
        }
        Thread.sleep(150)

        onEdt {
            assertEquals(countWhenDisabled, changes.size)
        }
    }

    @Test
    fun `hiding stops an active arrow repeat`() {
        onEdt {
            control.value = 1.0
            mouse(upButton, MouseEvent.MOUSE_PRESSED)
        }
        Thread.sleep(520)

        var countWhenHidden = 0
        onEdt {
            assertTrue(changes.size > 1, "expected repeat timer to fire while held")
            upButton.dispatchEvent(
                HierarchyEvent(upButton, HierarchyEvent.HIERARCHY_CHANGED, upButton, null, HierarchyEvent.SHOWING_CHANGED.toLong()),
            )
            countWhenHidden = changes.size
            assertTrue(changes.last().second, "expected hiding to commit the active hold")
        }
        Thread.sleep(150)

        onEdt {
            assertEquals(countWhenHidden, changes.size)
        }
    }

    @Test
    fun `preferred width accommodates the widest value, insets and trailing controls as font grows`() =
        onEdt {
            val pitch =
                SliderNumberField(
                    NumberRange(min = -20.0, max = 20.0, decimals = 1, sliderStep = 0.5),
                    unit = "st",
                ) { _, _ -> }
            val pitchField = (pitch.component as Container).components.filterIsInstance<JTextField>().single()
            val trailing = pitchField.getClientProperty(FlatClientProperties.TEXT_FIELD_TRAILING_COMPONENT) as Component

            pitchField.font = pitchField.font.deriveFont(pitchField.font.size2D * 1.5f)
            val preferred = pitchField.preferredSize
            val fm = pitchField.getFontMetrics(pitchField.font)
            val availableForText = preferred.width - pitchField.insets.left - pitchField.insets.right - trailing.preferredSize.width
            val neededForText = fm.stringWidth("-20.0")

            assertTrue(
                availableForText >= neededForText,
                "expected at least ${neededForText}px for '-20.0', got ${availableForText}px (field=${preferred.width}px)",
            )
        }
}
