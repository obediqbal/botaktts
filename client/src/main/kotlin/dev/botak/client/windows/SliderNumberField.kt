/**
 * A slider paired with a number field, so a setting can be dragged roughly or typed exactly.
 *
 * [NumberRange] holds the pure value rules (range, precision, parsing and formatting) and
 * [SliderNumberField] is the Swing control built on it.
 */

package dev.botak.client.windows

import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.ui.FlatArrowButton
import dev.botak.client.Theme
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridLayout
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import kotlin.math.pow
import kotlin.math.roundToInt

/** Width of the number field in pixels; fits the longest value (`-20.0`), the unit and the arrows. */
private const val FIELD_WIDTH = 100

/** Width of the up/down arrow buttons in pixels. */
private const val ARROW_BUTTON_WIDTH = 16

/** How long an arrow button must be held before it starts repeating, in milliseconds. */
private const val REPEAT_INITIAL_DELAY_MS = 400

/** Time between repeated steps while an arrow button is held, in milliseconds. */
private const val REPEAT_INTERVAL_MS = 50

/**
 * The value rules of a numeric setting: its allowed range, its precision, and how it is shown and
 * read as text.
 *
 * @property min Smallest allowed value, inclusive.
 * @property max Largest allowed value, inclusive; must be greater than [min].
 * @property decimals Number of decimal places kept and shown, in `0..6`. Values are rounded to this
 *   precision.
 * @property sliderStep Distance between two neighbouring slider positions; must be positive. The
 *   slider is coarser than the field, which accepts any value at [decimals] precision.
 * @throws IllegalArgumentException if a constraint above is violated.
 */
data class NumberRange(
    val min: Double,
    val max: Double,
    val decimals: Int,
    val sliderStep: Double,
) {
    init {
        require(min < max) { "min must be less than max" }
        require(decimals in 0..6) { "decimals must be between 0 and 6" }
        require(sliderStep > 0.0) { "sliderStep must be positive" }
    }

    /** Smallest change the field can express, e.g. `0.01` for two decimals. */
    val fineStep: Double = 10.0.pow(-decimals)

    /** Slider position of [min]. */
    val sliderMin: Int = (min / sliderStep).roundToInt()

    /** Slider position of [max]. */
    val sliderMax: Int = (max / sliderStep).roundToInt()

    /**
     * Brings [value] into the range and rounds it to [decimals] places (half away from zero).
     *
     * @param value Any finite number.
     * @return The nearest allowed value.
     */
    fun normalize(value: Double): Double =
        BigDecimal
            .valueOf(value.coerceIn(min, max))
            .setScale(decimals, RoundingMode.HALF_UP)
            .toDouble()
            .coerceIn(min, max)

    /**
     * Formats [value] with exactly [decimals] places and a decimal point, independent of the
     * system locale, so that [parse] always reads it back.
     *
     * @param value The value to show.
     * @return The text for the number field, without a unit.
     */
    fun format(value: Double): String = "%.${decimals}f".format(Locale.ROOT, value)

    /**
     * Reads a value typed by the user.
     *
     * Accepts a decimal point or a decimal comma, a leading sign, surrounding whitespace, and a
     * trailing unit (anything that is not part of the number, such as `%` or `x`). The result is
     * brought into range and rounded with [normalize], so out-of-range input is clamped rather than
     * rejected.
     *
     * @param text The field text.
     * @return The allowed value nearest to the typed number, or `null` if [text] does not start
     *   with a number.
     */
    fun parse(text: String): Double? {
        val match = NUMBER.find(text.trim().replace(',', '.').replace('−', '-')) ?: return null
        val number = match.value.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        return normalize(number)
    }

    /**
     * Returns the slider position nearest to [value].
     *
     * @param value A value in the range.
     * @return A position in [sliderMin]..[sliderMax].
     */
    fun toSliderPosition(value: Double): Int = (value / sliderStep).roundToInt().coerceIn(sliderMin, sliderMax)

    /**
     * Returns the value at slider [position].
     *
     * @param position A position in [sliderMin]..[sliderMax].
     * @return The normalized value at that position.
     */
    fun fromSliderPosition(position: Int): Double = normalize(position * sliderStep)

    private companion object {
        /** A leading, optionally signed decimal number such as `1`, `-2.5`, `.5` or `+3.`. */
        val NUMBER = Regex("""^[+-]?(\d+\.?\d*|\.\d+)""")
    }
}

/**
 * A slider with a number field next to it, both editing the same value.
 *
 * The slider moves in coarse [NumberRange.sliderStep] steps; the field accepts any value at
 * [NumberRange.decimals] precision. A typed value is kept exactly and the slider thumb only moves
 * to the nearest position, so `1.03` stays `1.03`.
 *
 * In the field, Enter or leaving the field applies the text, Escape discards it, and the Up and
 * Down arrow keys nudge the value by [NumberRange.fineStep]. Out-of-range input is clamped to the
 * range, and text that is not a number restores the previous value.
 *
 * The field also has up/down arrow buttons that step by [NumberRange.fineStep], so the value can be
 * fine-tuned without typing. Holding a button repeats the step; the change is reported as
 * uncommitted while held and committed once on release, like a slider drag. Each button is
 * disabled when the value is at that end of the range.
 *
 * All members must be used on the event dispatch thread.
 *
 * @param range Value rules for the setting.
 * @param unit Short unit shown at the end of the field (e.g. `%`), or an empty string for none.
 * @param onChange Called when the user changes the value. `committed` is `false` while the slider
 *   is still being dragged (the value may be applied live but should not be persisted yet) and
 *   `true` once the change is final. Not called for assignments to [value].
 */
class SliderNumberField(
    private val range: NumberRange,
    unit: String,
    private val onChange: (value: Double, committed: Boolean) -> Unit,
) {
    private val slider = JSlider(range.sliderMin, range.sliderMax)
    private val textField = JTextField()
    private val upButton = arrowButton(SwingConstants.NORTH, range.fineStep)
    private val downButton = arrowButton(SwingConstants.SOUTH, -range.fineStep)

    /** `true` while the slider is being moved by code, so its listener ignores the change. */
    private var syncing = false

    /** The row to add to a layout: the slider with the number field at its trailing edge. */
    val component: JComponent =
        JPanel(BorderLayout(8, 0)).apply {
            add(slider, BorderLayout.CENTER)
            add(textField, BorderLayout.EAST)
        }

    /**
     * The current value, within [range]. Assigning brings the value into range, updates the slider
     * and the field (discarding any text being typed), and does not call the change callback.
     */
    var value: Double = range.normalize(range.min)
        set(newValue) {
            field = range.normalize(newValue)
            show()
        }

    /** Whether the user can change the value. */
    var isEnabled: Boolean
        get() = slider.isEnabled
        set(enabled) {
            slider.isEnabled = enabled
            textField.isEnabled = enabled
            updateArrowButtons()
        }

    /**
     * Tooltip explaining the control's state (e.g. why it is disabled), or `null` to show the
     * allowed range on the field.
     */
    var toolTipText: String? = null
        set(text) {
            field = text
            slider.toolTipText = text
            textField.toolTipText = text ?: rangeHint
        }

    private val rangeHint = "${range.format(range.min)} to ${range.format(range.max)}$unit"

    init {
        textField.horizontalAlignment = SwingConstants.TRAILING
        textField.toolTipText = rangeHint
        val trailing = JPanel(BorderLayout(4, 0))
        trailing.isOpaque = false
        if (unit.isNotEmpty()) {
            val unitLabel = JLabel(unit)
            unitLabel.foreground = Theme.muted
            trailing.add(unitLabel, BorderLayout.CENTER)
        }
        val arrows = JPanel(GridLayout(2, 1))
        arrows.isOpaque = false
        arrows.add(upButton)
        arrows.add(downButton)
        trailing.add(arrows, BorderLayout.EAST)
        textField.putClientProperty(FlatClientProperties.TEXT_FIELD_TRAILING_COMPONENT, trailing)
        textField.preferredSize = Dimension(FIELD_WIDTH, textField.preferredSize.height)
        show()

        slider.addChangeListener {
            if (!syncing) {
                // Grabbing the thumb without moving it must not snap an exact typed value.
                if (slider.value != range.toSliderPosition(value)) {
                    value = range.fromSliderPosition(slider.value)
                }
                onChange(value, !slider.valueIsAdjusting)
            }
        }
        textField.addActionListener {
            commitText()
            textField.selectAll()
        }
        textField.addFocusListener(
            object : FocusAdapter() {
                override fun focusGained(e: FocusEvent) {
                    textField.selectAll()
                }

                override fun focusLost(e: FocusEvent) {
                    if (!e.isTemporary) {
                        commitText()
                    }
                }
            },
        )
        bindKey("ESCAPE") { show() }
        bindKey("UP") { nudge(range.fineStep, committed = true) }
        bindKey("DOWN") { nudge(-range.fineStep, committed = true) }
    }

    /**
     * Creates a spinner-style arrow button that steps the value by [delta] when pressed and keeps
     * stepping while held. The button never takes focus, so text being typed stays in the field.
     *
     * @param direction [SwingConstants.NORTH] or [SwingConstants.SOUTH].
     * @param delta Amount added to the value per step.
     */
    private fun arrowButton(
        direction: Int,
        delta: Double,
    ): FlatArrowButton {
        val button =
            FlatArrowButton(
                direction,
                UIManager.getString("Component.arrowType"),
                UIManager.getColor("Spinner.buttonArrowColor"),
                UIManager.getColor("Spinner.buttonDisabledArrowColor"),
                UIManager.getColor("Spinner.buttonHoverArrowColor"),
                null,
                UIManager.getColor("Spinner.buttonPressedArrowColor"),
                null,
            )
        button.isFocusable = false
        button.preferredSize = Dimension(ARROW_BUTTON_WIDTH, 0)
        button.toolTipText = (if (delta > 0) "Increase by " else "Decrease by ") + range.format(range.fineStep)

        /** `true` once a step during the current hold changed the value. */
        var changedWhileHeld = false
        val repeat = Timer(REPEAT_INTERVAL_MS) { if (nudge(delta, committed = false)) changedWhileHeld = true }
        repeat.initialDelay = REPEAT_INITIAL_DELAY_MS
        button.addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e) && button.isEnabled) {
                        changedWhileHeld = nudge(delta, committed = false)
                        repeat.restart()
                    }
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (!repeat.isRunning) return
                    repeat.stop()
                    if (changedWhileHeld) {
                        onChange(value, true)
                    }
                }
            },
        )
        return button
    }

    /** Disables each arrow button when the value is at its end of the range. */
    private fun updateArrowButtons() {
        val enabled = slider.isEnabled
        upButton.isEnabled = enabled && value < range.max
        downButton.isEnabled = enabled && value > range.min
    }

    /** Runs [action] when [keyStroke] is pressed in the field. */
    private fun bindKey(
        keyStroke: String,
        action: () -> Unit,
    ) {
        textField.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(keyStroke), keyStroke)
        textField.actionMap.put(
            keyStroke,
            object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent) = action()
            },
        )
    }

    /** Shows [value] in the field and moves the slider to it without notifying the callback. */
    private fun show() {
        textField.text = range.format(value)
        updateArrowButtons()
        syncing = true
        try {
            slider.value = range.toSliderPosition(value)
        } finally {
            syncing = false
        }
    }

    /**
     * Applies the field text as the new value. Text that is not a number restores the current
     * value; the callback is only notified when the value actually changed.
     */
    private fun commitText() {
        val parsed = range.parse(textField.text)
        val changed = parsed != null && parsed != value
        if (parsed != null) {
            value = parsed
        } else {
            show()
        }
        if (changed) {
            onChange(value, true)
        }
    }

    /**
     * Applies the field text, then moves the value by [delta] and keeps the text selected.
     *
     * @param delta Amount added to the value; the result is clamped to the range.
     * @param committed Passed to the change callback; `false` while an arrow button is held.
     * @return `true` if the value changed and the callback was notified.
     */
    private fun nudge(
        delta: Double,
        committed: Boolean,
    ): Boolean {
        val base = range.parse(textField.text) ?: value
        val next = range.normalize(base + delta)
        val changed = next != value
        value = next
        if (textField.hasFocus()) {
            textField.selectAll()
        }
        if (changed) {
            onChange(value, committed)
        }
        return changed
    }
}
