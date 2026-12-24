/**
 * A slider paired with a number field, so a setting can be dragged roughly or typed exactly.
 *
 * [NumberRange] holds the pure value rules (range, precision, parsing and formatting) and
 * [SliderNumberField] is the Swing control built on it.
 */

package dev.botak.client.windows

import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.ui.FlatArrowButton
import com.formdev.flatlaf.util.UIScale
import dev.botak.client.Theme
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FontMetrics
import java.awt.GridLayout
import java.awt.Window
import java.awt.event.ActionEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.HierarchyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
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
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import kotlin.math.pow
import kotlin.math.roundToInt

/** Width of the up/down arrow buttons at 100% UI scale, in pixels. */
private const val ARROW_BUTTON_WIDTH = 16

/** Gap between the unit label and the arrow buttons at 100% UI scale, in pixels. */
private const val TRAILING_GAP = 4

/** Extra horizontal breathing room in the number field at 100% UI scale, in pixels. */
private const val FIELD_EXTRA_PADDING = 8

/** Matches a single ASCII digit, used when estimating the widest formatted value. */
private val DIGIT_PATTERN = Regex("\\d")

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
     * Accepts a decimal point or a decimal comma, a leading sign, surrounding whitespace, and an
     * optional trailing [unit] (matched case-insensitively after optional whitespace). The entire
     * input must match that form; malformed numbers such as `1.2.5`, scientific notation such as
     * `1e2`, and unrecognized suffixes return `null`. The result is brought into range and rounded
     * with [normalize], so out-of-range input is clamped rather than rejected.
     *
     * @param text The field text.
     * @param unit The allowed trailing unit (e.g. `%`), or an empty string to reject any suffix.
     * @return The allowed value nearest to the typed number, or `null` if [text] is not a valid
     *   number with an optional recognized [unit].
     */
    fun parse(
        text: String,
        unit: String = "",
    ): Double? {
        val normalized = text.trim().replace(',', '.').replace('−', '-')
        val match = NUMBER.find(normalized) ?: return null
        val remainder = normalized.substring(match.range.last + 1).trim()
        val expectedUnit = unit.trim()
        if (remainder.isNotEmpty() && (expectedUnit.isEmpty() || !remainder.equals(expectedUnit, ignoreCase = true))) {
            return null
        }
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
 * In the field, Enter applies the text, leaving the field or switching to another window applies
 * pending edits, Escape discards it, and the Up and Down arrow keys nudge the value by
 * [NumberRange.fineStep]. Out-of-range input is clamped to the range, and text that is not a valid
 * number with an optional recognized [unit] restores the previous value.
 *
 * The field also has up/down arrow buttons that step by [NumberRange.fineStep], so the value can be
 * fine-tuned without typing. Holding a button repeats the step; the change is reported as
 * uncommitted while held and committed once on release (or when the control is disabled or hidden),
 * like a slider drag. Each button is enabled based on the parsed draft text (or the current value
 * when the draft is invalid) and disabled at that end of the range.
 *
 * All members must be used on the event dispatch thread.
 *
 * @param range Value rules for the setting.
 * @param unit Short unit shown at the end of the field (e.g. `%`), or an empty string for none.
 * @param onChange Called when the user changes the value. `committed` is `false` while the slider
 *   is still being dragged or an arrow button is held (the value may be applied live but should not
 *   be persisted yet) and `true` once the change is final. Not called for assignments to [value].
 */
class SliderNumberField(
    private val range: NumberRange,
    private val unit: String,
    private val onChange: (value: Double, committed: Boolean) -> Unit,
) {
    private val slider = JSlider(range.sliderMin, range.sliderMax)
    private val textField: JTextField =
        object : JTextField() {
            override fun getPreferredSize(): Dimension {
                val size = super.getPreferredSize()
                val textWidth = maxValueTextWidth(getFontMetrics(font))
                val trailingWidth =
                    (getClientProperty(FlatClientProperties.TEXT_FIELD_TRAILING_COMPONENT) as? JComponent)
                        ?.preferredSize
                        ?.width
                        ?: 0
                val fieldInsets = insets
                val width = textWidth + fieldInsets.left + fieldInsets.right + trailingWidth + UIScale.scale(FIELD_EXTRA_PADDING)
                return Dimension(width, size.height)
            }
        }
    private val stopHolds = mutableListOf<() -> Unit>()
    private val upButton = arrowButton(SwingConstants.NORTH, range.fineStep)
    private val downButton = arrowButton(SwingConstants.SOUTH, -range.fineStep)

    /** `true` while the slider is being moved by code, so its listener ignores the change. */
    private var syncing = false

    /** `true` while [show] is writing the field text, so its document listener ignores the update. */
    private var updatingText = false

    /** `true` once the field text has been edited since the last [show]. */
    private var dirty = false

    /** The window currently holding this control, tracked to commit edits on deactivation. */
    private var trackedWindow: Window? = null
    private val windowListener =
        object : WindowAdapter() {
            override fun windowDeactivated(e: WindowEvent) {
                stopAllHolds()
                if (dirty) {
                    commitText()
                }
            }
        }

    /** The row to add to a layout: the slider with the number field at its trailing edge. */
    val component: JComponent =
        JPanel(BorderLayout(UIScale.scale(8), 0)).apply {
            add(slider, BorderLayout.CENTER)
            add(textField, BorderLayout.EAST)
        }

    /**
     * The unrounded value most recently assigned or applied (clamped to [range]), so explicit edits
     * can replace higher-precision saved values even when they format to the same text.
     */
    private var appliedValue: Double = range.normalize(range.min)

    /**
     * The current value, within [range]. Assigning brings the value into range (remembering any
     * higher precision for comparison with explicit edits), updates the slider and the field
     * (discarding any text being typed), and does not call the change callback.
     */
    var value: Double = range.normalize(range.min)
        set(newValue) {
            appliedValue = newValue.coerceIn(range.min, range.max)
            field = range.normalize(newValue)
            show()
        }

    /** Whether the user can change the value. Disabling stops any active arrow-button repeat. */
    var isEnabled: Boolean
        get() = slider.isEnabled
        set(enabled) {
            slider.isEnabled = enabled
            textField.isEnabled = enabled
            if (!enabled) {
                stopAllHolds()
            }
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
        val trailing = JPanel(BorderLayout(UIScale.scale(TRAILING_GAP), 0))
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
        show()

        textField.document.addDocumentListener(
            object : DocumentListener {
                override fun insertUpdate(e: DocumentEvent) = onTextEdited()

                override fun removeUpdate(e: DocumentEvent) = onTextEdited()

                override fun changedUpdate(e: DocumentEvent) = onTextEdited()
            },
        )
        textField.addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.PARENT_CHANGED.toLong() != 0L ||
                e.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L
            ) {
                updateTrackedWindow()
            }
        }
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
                    if (!e.isTemporary && dirty) {
                        commitText()
                    }
                }
            },
        )
        bindKey("ESCAPE") { show() }
        bindKey("UP") { nudge(range.fineStep, committed = true) }
        bindKey("DOWN") { nudge(-range.fineStep, committed = true) }
    }

    /** Computes the widest pixel width needed to display any formatted boundary value. */
    private fun maxValueTextWidth(fm: FontMetrics): Int =
        listOf(range.format(range.min), range.format(range.max))
            .flatMap { listOf(it, it.replace(DIGIT_PATTERN, "8")) }
            .maxOf { fm.stringWidth(it) }

    /** Marks the draft as edited and updates arrow availability from the parsed text. */
    private fun onTextEdited() {
        if (!updatingText) {
            dirty = true
            updateArrowButtons()
        }
    }

    /** Moves [windowListener] onto the current ancestor [Window] of [textField]. */
    private fun updateTrackedWindow() {
        val newWindow = SwingUtilities.getWindowAncestor(textField)
        if (newWindow === trackedWindow) return
        trackedWindow?.removeWindowListener(windowListener)
        trackedWindow = newWindow
        trackedWindow?.addWindowListener(windowListener)
    }

    /** Ends any active arrow-button hold and commits its stepped value if it changed. */
    private fun stopAllHolds() {
        stopHolds.forEach { it() }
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
        button.preferredSize = Dimension(UIScale.scale(ARROW_BUTTON_WIDTH), 0)
        button.toolTipText = (if (delta > 0) "Increase by " else "Decrease by ") + range.format(range.fineStep)

        /** `true` between a left press on the enabled button and the end of that hold. */
        var holding = false

        /** `true` once a step during the current hold changed the value. */
        var changedWhileHeld = false

        /** `true` if the hold started while the button was showing on screen. */
        var startedWhileShowing = false
        lateinit var repeat: Timer
        val stopHold = {
            repeat.stop()
            if (holding) {
                holding = false
                if (changedWhileHeld) {
                    changedWhileHeld = false
                    onChange(value, true)
                }
            }
        }
        repeat =
            Timer(REPEAT_INTERVAL_MS) {
                if (!slider.isEnabled || (startedWhileShowing && !button.isShowing)) {
                    stopHold()
                    return@Timer
                }
                if (!button.isEnabled) {
                    // Reached the end of the range; keep the hold alive until release/disable/hide commits.
                    repeat.stop()
                    return@Timer
                }
                if (nudge(delta, committed = false)) {
                    changedWhileHeld = true
                }
            }
        repeat.initialDelay = REPEAT_INITIAL_DELAY_MS
        stopHolds += stopHold
        button.addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && !button.isShowing) {
                stopHold()
            }
        }
        button.addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e) && button.isEnabled && slider.isEnabled) {
                        holding = true
                        startedWhileShowing = button.isShowing
                        changedWhileHeld = nudge(delta, committed = false)
                        if (button.isEnabled && slider.isEnabled) {
                            repeat.restart()
                        }
                    }
                }

                override fun mouseReleased(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e)) {
                        stopHold()
                    }
                }
            },
        )
        return button
    }

    /** Disables each arrow button when the control is disabled or the draft/value is at that limit. */
    private fun updateArrowButtons() {
        val enabled = slider.isEnabled
        val current = range.parse(textField.text, unit) ?: value
        upButton.isEnabled = enabled && current < range.max
        downButton.isEnabled = enabled && current > range.min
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
        updatingText = true
        try {
            textField.text = range.format(value)
        } finally {
            updatingText = false
        }
        dirty = false
        updateArrowButtons()
        syncing = true
        try {
            slider.value = range.toSliderPosition(value)
        } finally {
            syncing = false
        }
    }

    /**
     * Applies the field text as the new value. Text that is not a valid number with an optional
     * recognized [unit] restores the current value; the callback is notified whenever the parsed
     * value differs from [appliedValue].
     */
    private fun commitText() {
        if (!slider.isEnabled) {
            show()
            return
        }
        val parsed = range.parse(textField.text, unit)
        val changed = parsed != null && parsed != appliedValue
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
        if (!slider.isEnabled) return false
        val base = range.parse(textField.text, unit) ?: value
        val next = range.normalize(base + delta)
        val changed = next != appliedValue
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
