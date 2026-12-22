package dev.botak.client

import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.geom.Path2D
import java.awt.image.BufferedImage

/**
 * Colors shared by the BotakTTS windows.
 *
 * The standard widgets are themed by the FlatLaf dark look and feel; these are the few colors the
 * custom-painted parts (the floating input card, status text and icons) need on top of it.
 */
object Theme {
    /**
     * Fill of the floating input card. Semi-transparent so the always-on-top input window overlays
     * other applications without fully occluding them.
     */
    val cardBackground = Color(0x12, 0x12, 0x12, 0xD0)

    /** Fill of the input card on displays that cannot show per-pixel translucent windows. */
    val cardBackgroundOpaque = Color(0x1E, 0x1E, 0x1E)

    /** Secondary text such as the now-playing line, and idle icons. */
    val muted = Color(0x9E, 0x9E, 0x9E)

    /** Highlight for the speaker icon while audio is playing. */
    val playing = Color(0x66, 0xBB, 0x6A)

    /** Text color for error messages. */
    val error = Color(0xEF, 0x9A, 0x9A)

    /** Accent used by the application icon. */
    val accent = Color(0x90, 0xCA, 0xF9)
}

/** The speaker glyph used for the stop button, the tray icon and the window icons. */
object SpeakerIcon {
    /** Width of the glyph's design box, in path units. */
    private const val DESIGN_WIDTH = 92f

    /** Height of the glyph's design box, in path units. */
    private const val DESIGN_HEIGHT = 88f

    /** Outline of the glyph as SVG path data (absolute `M`, `L`, `H`, `V`, `C` and `Z` commands). */
    private const val PATH_DATA =
        "M31.789 13.7811L18 27.5711V43.9921V60.4131L31.789 74.2031C42.581 84.9941 46.156 87.9921 48.233 87.9921" +
            "C53.924 87.9921 54 87.4031 54 43.4241C54 5.8241 53.885 3.1981 52.171 1.6471" +
            "C48.292 -1.8639 46.174 -0.602904 31.789 13.7811Z" +
            "M58 11.6561C58 13.2121 59.146 13.8291 63.837 14.7971C85.23 19.2161 94.89 44.1501 82 61.6781" +
            "C77.853 67.3161 70.887 71.7301 63.837 73.1871C59.146 74.1551 58 74.7721 58 76.3281" +
            "C58 78.0571 58.498 78.1961 62.669 77.6241C73.587 76.1271 84.041 68.3051 88.906 57.9921" +
            "C91.063 53.4181 91.5 51.0611 91.5 43.9921C91.5 36.9231 91.063 34.5661 88.906 29.9921" +
            "C84.041 19.6791 73.587 11.8571 62.669 10.3601C58.498 9.7881 58 9.9271 58 11.6561Z" +
            "M58 23.7361C58 25.1971 58.878 25.9181 61.234 26.3891C69.083 27.9591 76 36.2041 76 43.9921" +
            "C76 51.7801 69.083 60.0251 61.234 61.5951C58.878 62.0661 58 62.7871 58 64.2481" +
            "C58 66.0001 58.465 66.1781 61.678 65.6571C71.558 64.0541 80 54.0711 80 43.9921" +
            "C80 33.9131 71.558 23.9301 61.678 22.3271C58.465 21.8061 58 21.9841 58 23.7361Z" +
            "M1.655 27.8211C0.275 29.3461 0 32.0621 0 44.1661C0 61.3541 0.325001 61.9921 9.079 61.9921" +
            "H14.5V43.9921V25.9921H8.905C4.755 25.9921 2.883 26.4641 1.655 27.8211Z" +
            "M58 35.8311C58 36.8431 59.113 38.1781 60.472 38.7971C65.002 40.8611 64.687 48.0051 60.001 49.4921" +
            "C58.019 50.1211 57.118 53.9921 58.953 53.9921C63.143 53.9921 68 48.6231 68 43.9921" +
            "C68 40.6861 65.394 36.4931 62.528 35.1871C58.934 33.5491 58 33.6821 58 35.8311Z"

    private val shape: Path2D by lazy { parseSvgPath(PATH_DATA) }

    /**
     * Paints the glyph scaled to fit a [size]-pixel square whose top-left corner is at ([x], [y]).
     *
     * @param g The graphics context to paint on; its transform and paint are left unchanged.
     * @param x Left edge of the target square.
     * @param y Top edge of the target square.
     * @param size Side length of the target square in pixels.
     * @param color Fill color of the glyph.
     */
    fun paint(
        g: Graphics2D,
        x: Int,
        y: Int,
        size: Int,
        color: Color,
    ) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val scale = size / DESIGN_WIDTH
            val transform = AffineTransform.getTranslateInstance(x.toDouble(), y + (size - DESIGN_HEIGHT * scale) / 2.0)
            transform.scale(scale.toDouble(), scale.toDouble())
            g2.color = color
            g2.fill(transform.createTransformedShape(shape))
        } finally {
            g2.dispose()
        }
    }

    /**
     * Renders the glyph into a transparent square image, for use as a tray or window icon.
     *
     * @param size Side length of the image in pixels.
     * @param color Fill color of the glyph.
     * @return the rendered image.
     */
    fun image(
        size: Int,
        color: Color = Theme.accent,
    ): BufferedImage {
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            val inset = size / 8
            paint(g, inset, inset, size - 2 * inset, color)
        } finally {
            g.dispose()
        }
        return image
    }
}

/**
 * Parses SVG path data into a [Path2D] using the even-odd fill rule.
 *
 * Supports the absolute commands `M`, `L`, `H`, `V`, `C` and `Z`, including implicit repetition of
 * a command when further coordinates follow it. Relative commands and arcs are not supported.
 *
 * @param data The SVG path data (the `d` attribute of a `<path>`).
 * @return the parsed path.
 * @throws IllegalArgumentException if [data] contains an unsupported command or starts with
 *   coordinates instead of a command.
 */
internal fun parseSvgPath(data: String): Path2D {
    val unsupported = Regex("[a-zA-Z]").findAll(data).map { it.value }.firstOrNull { it !in "MLHVCZ" }
    require(unsupported == null) { "Unsupported SVG path command '$unsupported'" }
    val tokens = Regex("[MLHVCZ]|-?\\d*\\.?\\d+").findAll(data).map { it.value }.toList()
    val path = Path2D.Double(Path2D.WIND_EVEN_ODD)
    var index = 0
    var command: Char? = null
    var x = 0.0
    var y = 0.0

    fun number(): Double = tokens[index++].toDouble()

    while (index < tokens.size) {
        if (tokens[index][0].isLetter()) {
            command = tokens[index++][0]
            if (command == 'Z') {
                path.closePath()
                continue
            }
        }
        when (command) {
            'M' -> {
                x = number()
                y = number()
                path.moveTo(x, y)
                // Coordinates that follow a moveto without a new command are implicit linetos.
                command = 'L'
            }
            'L' -> {
                x = number()
                y = number()
                path.lineTo(x, y)
            }
            'H' -> {
                x = number()
                path.lineTo(x, y)
            }
            'V' -> {
                y = number()
                path.lineTo(x, y)
            }
            'C' -> {
                val x1 = number()
                val y1 = number()
                val x2 = number()
                val y2 = number()
                x = number()
                y = number()
                path.curveTo(x1, y1, x2, y2, x, y)
            }
            else -> throw IllegalArgumentException("SVG path data must start with a command")
        }
    }
    return path
}
