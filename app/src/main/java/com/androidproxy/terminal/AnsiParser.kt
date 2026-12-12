package com.fentanyl.terminal

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin streaming VT100/ANSI escape sequence parser.
 *
 * Accepts arbitrary UTF-8 byte chunks (including split multi-byte characters and split
 * escape sequences) and mutates the target [TerminalBuffer].
 */
class AnsiParser(
    private val buffer: TerminalBuffer,
    private val onBell: (() -> Unit)? = null
) {
    private enum class State {
        GROUND,
        ESCAPE,
        ESCAPE_INTERMEDIATE,
        CSI_PARAM,
        OSC_STRING,
        DCS_STRING,
        STRING_ESC
    }

    private var state: State = State.GROUND
    private val csiParams = StringBuilder()
    private val csiIntermediates = StringBuilder()

    private val utf8Decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private val decodeCharBuffer = CharBuffer.allocate(DECODE_BUFFER_SIZE)
    private var pendingBytes = ByteArray(0)

    /**
     * Feeds a slice of UTF-8 encoded bytes into the parser and notifies [buffer] once complete.
     */
    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "Invalid slice offset=$offset length=$length for array size=${bytes.size}"
        }
        if (length == 0) return

        val inBuf = if (pendingBytes.isEmpty()) {
            ByteBuffer.wrap(bytes, offset, length)
        } else {
            val combined = ByteArray(pendingBytes.size + length)
            System.arraycopy(pendingBytes, 0, combined, 0, pendingBytes.size)
            System.arraycopy(bytes, offset, combined, pendingBytes.size, length)
            ByteBuffer.wrap(combined)
        }

        while (true) {
            decodeCharBuffer.clear()
            val result = utf8Decoder.decode(inBuf, decodeCharBuffer, false)
            decodeCharBuffer.flip()
            while (decodeCharBuffer.hasRemaining()) {
                processChar(decodeCharBuffer.get())
            }
            if (result.isUnderflow) break
        }

        pendingBytes = if (inBuf.hasRemaining()) {
            ByteArray(inBuf.remaining()).also { inBuf.get(it) }
        } else {
            ByteArray(0)
        }

        buffer.notifyChanged()
    }

    /**
     * Feeds a [String] directly into the parser and notifies [buffer] once complete.
     */
    fun feed(text: String) {
        if (text.isEmpty()) return
        for (ch in text) {
            processChar(ch)
        }
        buffer.notifyChanged()
    }

    /**
     * Resets parser and UTF-8 decoder state without clearing [buffer].
     */
    fun reset() {
        state = State.GROUND
        csiParams.setLength(0)
        csiIntermediates.setLength(0)
        utf8Decoder.reset()
        pendingBytes = ByteArray(0)
    }

    private fun processChar(ch: Char) {
        when (state) {
            State.GROUND -> handleGround(ch)
            State.ESCAPE -> handleEscape(ch)
            State.ESCAPE_INTERMEDIATE -> handleEscapeIntermediate(ch)
            State.CSI_PARAM -> handleCsiParam(ch)
            State.OSC_STRING -> handleOscString(ch)
            State.DCS_STRING -> handleDcsString(ch)
            State.STRING_ESC -> handleStringEsc(ch)
        }
    }

    private fun handleGround(ch: Char) {
        when (ch.code) {
            0x1B -> state = State.ESCAPE
            0x0D -> buffer.carriageReturn()
            0x0A, 0x0B, 0x0C -> buffer.lineFeed()
            0x08 -> buffer.backspace()
            0x09 -> buffer.tab()
            0x07 -> onBell?.invoke()
            in 0x00..0x1F, 0x7F -> {
                // Ignore unsupported C0 control characters and DEL.
            }
            else -> buffer.putChar(ch)
        }
    }

    private fun handleEscape(ch: Char) {
        when (ch) {
            '[' -> {
                csiParams.setLength(0)
                csiIntermediates.setLength(0)
                state = State.CSI_PARAM
            }
            ']' -> state = State.OSC_STRING
            'P', '_', '^', 'X' -> state = State.DCS_STRING
            '7' -> {
                buffer.saveCursor()
                state = State.GROUND
            }
            '8' -> {
                buffer.restoreCursor()
                state = State.GROUND
            }
            'D' -> {
                buffer.lineFeed()
                state = State.GROUND
            }
            'M' -> {
                buffer.reverseIndex()
                state = State.GROUND
            }
            'E' -> {
                buffer.carriageReturn()
                buffer.lineFeed()
                state = State.GROUND
            }
            'c' -> {
                buffer.reset()
                state = State.GROUND
            }
            '\u001B' -> state = State.ESCAPE
            else -> {
                state = if (ch.code in 0x20..0x2F) {
                    State.ESCAPE_INTERMEDIATE
                } else {
                    State.GROUND
                }
            }
        }
    }

    private fun handleEscapeIntermediate(ch: Char) {
        when (ch.code) {
            in 0x20..0x2F -> { /* Stay in ESCAPE_INTERMEDIATE */ }
            0x1B -> state = State.ESCAPE
            else -> state = State.GROUND
        }
    }

    private fun handleCsiParam(ch: Char) {
        when (ch.code) {
            in 0x30..0x3F -> {
                if (csiParams.length < MAX_CSI_PARAM_LENGTH) {
                    csiParams.append(ch)
                }
            }
            in 0x20..0x2F -> {
                if (csiIntermediates.length < MAX_CSI_INTERMEDIATE_LENGTH) {
                    csiIntermediates.append(ch)
                }
            }
            in 0x40..0x7E -> {
                dispatchCsi(ch)
                state = State.GROUND
            }
            0x18, 0x1A -> {
                // CAN / SUB abort CSI sequence.
                state = State.GROUND
            }
            0x1B -> state = State.ESCAPE
            0x0D -> buffer.carriageReturn()
            0x0A, 0x0B, 0x0C -> buffer.lineFeed()
            0x08 -> buffer.backspace()
            0x09 -> buffer.tab()
            0x07 -> onBell?.invoke()
            else -> {
                // Ignore other control bytes inside CSI.
            }
        }
    }

    private fun handleOscString(ch: Char) {
        when (ch.code) {
            0x07 -> state = State.GROUND
            0x1B -> state = State.STRING_ESC
            0x18, 0x1A -> state = State.GROUND
            else -> { /* Safely ignore OSC payload */ }
        }
    }

    private fun handleDcsString(ch: Char) {
        when (ch.code) {
            0x1B -> state = State.STRING_ESC
            0x18, 0x1A -> state = State.GROUND
            else -> { /* Safely ignore DCS/APC/PM/SOS payload */ }
        }
    }

    private fun handleStringEsc(ch: Char) {
        when (ch) {
            '\\' -> state = State.GROUND
            '\u001B' -> state = State.STRING_ESC
            else -> {
                state = State.ESCAPE
                handleEscape(ch)
            }
        }
    }

    private fun dispatchCsi(finalChar: Char) {
        val rawParams = csiParams.toString()
        // Ignore private-mode CSI sequences (e.g. ?25l, ?1049h, >0c) and intermediate-modified CSI.
        if (csiIntermediates.isNotEmpty()) return
        if (rawParams.isNotEmpty() && rawParams[0] in charArrayOf('?', '>', '<', '=')) return

        val params = parseCsiParams(rawParams)
        when (finalChar) {
            'A' -> buffer.moveCursorUp(positiveParam(params, 0, default = 1))
            'B' -> buffer.moveCursorDown(positiveParam(params, 0, default = 1))
            'C' -> buffer.moveCursorForward(positiveParam(params, 0, default = 1))
            'D' -> buffer.moveCursorBackward(positiveParam(params, 0, default = 1))
            'E' -> {
                buffer.moveCursorDown(positiveParam(params, 0, default = 1))
                buffer.carriageReturn()
            }
            'F' -> {
                buffer.moveCursorUp(positiveParam(params, 0, default = 1))
                buffer.carriageReturn()
            }
            'G' -> {
                val col = (positiveParam(params, 0, default = 1) - 1).coerceAtLeast(0)
                buffer.setCursorPosition(buffer.cursorRow, col)
            }
            'H', 'f' -> {
                val row = (positiveParam(params, 0, default = 1) - 1).coerceAtLeast(0)
                val col = (positiveParam(params, 1, default = 1) - 1).coerceAtLeast(0)
                buffer.setCursorPosition(row, col)
            }
            'J' -> buffer.eraseInDisplay(paramOrDefault(params, 0, default = 0))
            'K' -> buffer.eraseInLine(paramOrDefault(params, 0, default = 0))
            'S' -> buffer.scrollUp(positiveParam(params, 0, default = 1))
            'T' -> buffer.scrollDown(positiveParam(params, 0, default = 1))
            'm' -> applySgr(params)
            's' -> buffer.saveCursor()
            'u' -> buffer.restoreCursor()
            else -> { /* Safely ignore unsupported CSI commands */ }
        }
    }

    private fun applySgr(params: IntArray) {
        if (params.isEmpty()) {
            buffer.currentStyle = CellStyle.DEFAULT
            return
        }

        var style = buffer.currentStyle
        var i = 0
        while (i < params.size) {
            when (val code = params[i]) {
                0 -> style = CellStyle.DEFAULT
                1 -> style = style.copy(bold = true)
                4 -> style = style.copy(underline = true)
                7 -> style = style.copy(inverse = true)
                22 -> style = style.copy(bold = false)
                24 -> style = style.copy(underline = false)
                27 -> style = style.copy(inverse = false)
                in 30..37 -> style = style.copy(foreground = TerminalColor.Ansi16(code - 30))
                38 -> {
                    val (color, consumed) = parseExtendedColor(params, i)
                    if (color != null) {
                        style = style.copy(foreground = color)
                    }
                    i += consumed
                }
                39 -> style = style.copy(foreground = TerminalColor.Default)
                in 40..47 -> style = style.copy(background = TerminalColor.Ansi16(code - 40))
                48 -> {
                    val (color, consumed) = parseExtendedColor(params, i)
                    if (color != null) {
                        style = style.copy(background = color)
                    }
                    i += consumed
                }
                49 -> style = style.copy(background = TerminalColor.Default)
                in 90..97 -> style = style.copy(foreground = TerminalColor.Ansi16(code - 90 + 8))
                in 100..107 -> style = style.copy(background = TerminalColor.Ansi16(code - 100 + 8))
            }
            i++
        }
        buffer.currentStyle = style
    }

    private fun parseExtendedColor(params: IntArray, startIndex: Int): Pair<TerminalColor?, Int> {
        if (startIndex + 1 >= params.size) return null to 0
        return when (params[startIndex + 1]) {
            5 -> {
                if (startIndex + 2 < params.size) {
                    val idx = params[startIndex + 2].coerceIn(0, 255)
                    TerminalColor.Ansi256(idx) to 2
                } else {
                    null to 1
                }
            }
            2 -> {
                if (startIndex + 4 < params.size) {
                    val r = params[startIndex + 2].coerceIn(0, 255)
                    val g = params[startIndex + 3].coerceIn(0, 255)
                    val b = params[startIndex + 4].coerceIn(0, 255)
                    TerminalColor.Rgb(r, g, b) to 4
                } else {
                    null to (params.size - 1 - startIndex)
                }
            }
            else -> null to 0
        }
    }

    private fun parseCsiParams(raw: String): IntArray {
        if (raw.isEmpty()) return IntArray(0)
        val parts = raw.split(';', ':')
        return IntArray(parts.size) { idx ->
            parts[idx].toIntOrNull()?.coerceAtLeast(0) ?: 0
        }
    }

    private fun paramOrDefault(params: IntArray, index: Int, default: Int): Int {
        return if (index < params.size) params[index] else default
    }

    private fun positiveParam(params: IntArray, index: Int, default: Int): Int {
        val value = if (index < params.size) params[index] else 0
        return if (value <= 0) default else value
    }

    companion object {
        private const val DECODE_BUFFER_SIZE = 1024
        private const val MAX_CSI_PARAM_LENGTH = 256
        private const val MAX_CSI_INTERMEDIATE_LENGTH = 16
    }
}
