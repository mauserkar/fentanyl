package com.fentanyl.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class AnsiParserTest {

    @Test
    fun parsesC0ControlCharactersAndBell() {
        val buffer = TerminalBuffer(initialCols = 20, initialRows = 4)
        var bellCount = 0
        val parser = AnsiParser(buffer, onBell = { bellCount++ })

        parser.feed("ab\bc\r\n\tX\u0007")

        assertEquals("ac", buffer.getLineText(0))
        assertEquals("        X", buffer.getLineText(1))
        assertEquals(1, bellCount)
    }

    @Test
    fun parsesSgrColorsAndStyles() {
        val buffer = TerminalBuffer(initialCols = 40, initialRows = 4)
        val parser = AnsiParser(buffer)

        // 16-color bold/underline/inverse
        parser.feed("\u001B[1;4;7;31;42mA")
        val cellA = buffer.getCell(0, 0)
        assertEquals('A', cellA.char)
        assertTrue(cellA.style.bold)
        assertTrue(cellA.style.underline)
        assertTrue(cellA.style.inverse)
        assertEquals(TerminalColor.Ansi16(1), cellA.style.foreground)
        assertEquals(TerminalColor.Ansi16(2), cellA.style.background)

        // 256-color fg & bg
        parser.feed("\u001B[0;38;5;202;48;5;24mB")
        val cellB = buffer.getCell(0, 1)
        assertEquals('B', cellB.char)
        assertFalse(cellB.style.bold)
        assertFalse(cellB.style.underline)
        assertFalse(cellB.style.inverse)
        assertEquals(TerminalColor.Ansi256(202), cellB.style.foreground)
        assertEquals(TerminalColor.Ansi256(24), cellB.style.background)

        // 24-bit RGB fg & bg
        parser.feed("\u001B[38;2;10;20;30;48;2;40;50;60mC")
        val cellC = buffer.getCell(0, 2)
        assertEquals('C', cellC.char)
        assertEquals(TerminalColor.Rgb(10, 20, 30), cellC.style.foreground)
        assertEquals(TerminalColor.Rgb(40, 50, 60), cellC.style.background)

        // Empty SGR resets all attributes
        parser.feed("\u001B[mD")
        val cellD = buffer.getCell(0, 3)
        assertEquals('D', cellD.char)
        assertEquals(CellStyle.DEFAULT, cellD.style)
    }

    @Test
    fun parsesCursorMovementAndEraseSequences() {
        val buffer = TerminalBuffer(initialCols = 10, initialRows = 5)
        val parser = AnsiParser(buffer)

        // CUP to row 3, col 4 (1-based => 0-based 2, 3)
        parser.feed("\u001B[3;4H*")
        assertEquals('*', buffer.getCell(2, 3).char)

        // Move up 1, back 2, write '+'
        parser.feed("\u001B[1A\u001B[2D+")
        assertEquals('+', buffer.getCell(1, 2).char)

        // Move down 2, forward 1, write '@'
        parser.feed("\u001B[2B\u001B[1C@")
        assertEquals('@', buffer.getCell(3, 4).char)

        // Erase from cursor to end of line on row 2
        parser.feed("\u001B[3;1H12345\u001B[3;3H\u001B[K")
        assertEquals("12", buffer.getLineText(2))

        // Clear entire screen
        parser.feed("\u001B[2J")
        for (r in 0 until 5) {
            assertEquals("", buffer.getLineText(r))
        }
    }

    @Test
    fun handlesSplitEscapeAndSplitUtf8ByteSequences() {
        val buffer = TerminalBuffer(initialCols = 20, initialRows = 3)
        val parser = AnsiParser(buffer)

        // Split "\u001B[32m€OK" byte-by-byte across individual feed() calls.
        val bytes = "\u001B[32m€OK".toByteArray(StandardCharsets.UTF_8)
        for (b in bytes) {
            parser.feed(byteArrayOf(b))
        }

        assertEquals("€OK", buffer.getLineText(0))
        assertEquals(TerminalColor.Ansi16(2), buffer.getCell(0, 0).style.foreground)
        assertEquals(TerminalColor.Ansi16(2), buffer.getCell(0, 1).style.foreground)
        assertEquals(TerminalColor.Ansi16(2), buffer.getCell(0, 2).style.foreground)
    }

    @Test
    fun ignoresUnsupportedOscDcsAndPrivateCsiWithoutCorruptingOutput() {
        val buffer = TerminalBuffer(initialCols = 40, initialRows = 3)
        val parser = AnsiParser(buffer)

        // OSC title terminated by BEL, OSC terminated by split ST (ESC \),
        // DCS terminated by ST, and private CSI (?25l / ?1049h).
        parser.feed("A")
        parser.feed("\u001B]0;Window Title\u0007")
        parser.feed("B")
        parser.feed("\u001B]2;Another Title\u001B")
        parser.feed("\\C")
        parser.feed("\u001BPq#0;2;0;0;0\u001B\\D")
        parser.feed("\u001B[?25l\u001B[?1049hE")

        assertEquals("ABCDE", buffer.getLineText(0))
    }
}
