package dev.botak.client.windows

import dev.botak.client.SpeakerIcon
import dev.botak.client.Theme
import java.awt.BasicStroke
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Arc2D
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * The small icon at the start of the input field that shows the playback state and stops playback.
 *
 * It shows a grey speaker while idle, a spinner while speech is being synthesized, and a green
 * speaker while audio is playing. Clicking it while audio is playing invokes [onStop]; in the
 * other states it is inert.
 *
 * @param onStop Called on the event dispatch thread when the icon is clicked during playback.
 */
class StatusIconButton(
    private val onStop: () -> Unit,
) : JComponent() {
    /** The playback states the icon can show. */
    enum class State {
        /** Nothing is being synthesized or played. */
        IDLE,

        /** Speech is being synthesized. */
        LOADING,

        /** Audio is playing and can be stopped. */
        PLAYING,
    }

    private companion object {
        const val ICON_SIZE = 20
        const val COMPONENT_SIZE = 28
        const val SPINNER_STEP_DEGREES = 30
        const val SPINNER_INTERVAL_MS = 80
    }

    private var spinnerAngle = 0

    /** Advances the spinner; only runs while the state is [State.LOADING]. */
    private val spinnerTimer =
        Timer(SPINNER_INTERVAL_MS) {
            spinnerAngle = (spinnerAngle + SPINNER_STEP_DEGREES) % 360
            repaint()
        }

    /** The state currently shown. Must be set on the event dispatch thread. */
    var state: State = State.IDLE
        set(value) {
            field = value
            if (value == State.LOADING) spinnerTimer.start() else spinnerTimer.stop()
            cursor =
                if (value == State.PLAYING) {
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                } else {
                    Cursor.getDefaultCursor()
                }
            toolTipText = if (value == State.PLAYING) "Stop" else null
            repaint()
        }

    init {
        preferredSize = Dimension(COMPONENT_SIZE, COMPONENT_SIZE)
        addMouseListener(
            object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (SwingUtilities.isLeftMouseButton(e) && state == State.PLAYING) onStop()
                }
            },
        )
    }

    /** Paints the speaker glyph, or the spinner arc while loading, centred in the component. */
    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val x = (width - ICON_SIZE) / 2
            val y = (height - ICON_SIZE) / 2
            if (state == State.LOADING) {
                g2.color = Theme.muted
                g2.stroke = BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.draw(
                    Arc2D.Float(
                        x + 1f,
                        y + 1f,
                        ICON_SIZE - 2f,
                        ICON_SIZE - 2f,
                        -spinnerAngle.toFloat(),
                        270f,
                        Arc2D.OPEN,
                    ),
                )
            } else {
                SpeakerIcon.paint(g2, x, y, ICON_SIZE, if (state == State.PLAYING) Theme.playing else Theme.muted)
            }
        } finally {
            g2.dispose()
        }
    }
}
