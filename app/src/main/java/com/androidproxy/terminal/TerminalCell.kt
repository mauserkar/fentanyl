package com.fentanyl.terminal

/**
 * Represents a terminal foreground or background color.
 * Supports default terminal theme color, 16-color ANSI palette, 256-color indexed palette,
 * and 24-bit truecolor RGB.
 */
sealed interface TerminalColor {
    data object Default : TerminalColor

    data class Ansi16(val index: Int) : TerminalColor {
        init {
            require(index in 0..15) { "ANSI 16-color index must be in 0..15, got $index" }
        }
    }

    data class Ansi256(val index: Int) : TerminalColor {
        init {
            require(index in 0..255) { "ANSI 256-color index must be in 0..255, got $index" }
        }
    }

    data class Rgb(val r: Int, val g: Int, val b: Int) : TerminalColor {
        init {
            require(r in 0..255 && g in 0..255 && b in 0..255) {
                "RGB components must be in 0..255, got ($r, $g, $b)"
            }
        }
    }

    /**
     * Converts this color to a 32-bit ARGB integer (`0xAARRGGBB`).
     */
    fun toArgb(defaultArgb: Int): Int = when (this) {
        Default -> defaultArgb
        is Ansi16 -> ANSI_16_PALETTE[index]
        is Ansi256 -> ansi256ToArgb(index)
        is Rgb -> rgbToArgb(r, g, b)
    }

    companion object {
        private val ANSI_16_PALETTE = intArrayOf(
            0xFF000000.toInt(), // 0: Black
            0xFFCD3131.toInt(), // 1: Red
            0xFF0DBC79.toInt(), // 2: Green
            0xFFE5E510.toInt(), // 3: Yellow
            0xFF2472C8.toInt(), // 4: Blue
            0xFFBC3FBC.toInt(), // 5: Magenta
            0xFF11A8CD.toInt(), // 6: Cyan
            0xFFE5E5E5.toInt(), // 7: White
            0xFF666666.toInt(), // 8: Bright Black
            0xFFF14C4C.toInt(), // 9: Bright Red
            0xFF23D18B.toInt(), // 10: Bright Green
            0xFFF5F543.toInt(), // 11: Bright Yellow
            0xFF3B8EEA.toInt(), // 12: Bright Blue
            0xFFD670D6.toInt(), // 13: Bright Magenta
            0xFF29B8DB.toInt(), // 14: Bright Cyan
            0xFFFFFFFF.toInt()  // 15: Bright White
        )

        private val CUBE_LEVELS = intArrayOf(0, 95, 135, 175, 215, 255)

        private fun ansi256ToArgb(index: Int): Int = when {
            index < 16 -> ANSI_16_PALETTE[index]
            index < 232 -> {
                val cube = index - 16
                val r = CUBE_LEVELS[cube / 36]
                val g = CUBE_LEVELS[(cube / 6) % 6]
                val b = CUBE_LEVELS[cube % 6]
                rgbToArgb(r, g, b)
            }
            else -> {
                val gray = 8 + (index - 232) * 10
                rgbToArgb(gray, gray, gray)
            }
        }

        private fun rgbToArgb(r: Int, g: Int, b: Int): Int =
            0xFF000000.toInt() or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    }
}

/**
 * Immutable SGR text attributes applied to a [TerminalCell].
 */
data class CellStyle(
    val foreground: TerminalColor = TerminalColor.Default,
    val background: TerminalColor = TerminalColor.Default,
    val bold: Boolean = false,
    val underline: Boolean = false,
    val inverse: Boolean = false
) {
    companion object {
        val DEFAULT = CellStyle()
    }
}

/**
 * Immutable character cell in the terminal grid.
 */
data class TerminalCell(
    val char: Char = ' ',
    val style: CellStyle = CellStyle.DEFAULT
) {
    companion object {
        val BLANK = TerminalCell()
    }
}
