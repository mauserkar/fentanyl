package com.fentanyl.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalBufferTest {

    @Test
    fun wrappingAndDeferredWrapAtRightMargin() {
        val buffer = TerminalBuffer(initialCols = 5, initialRows = 3)
        "HELLO".forEach { buffer.putChar(it) }

        // Deferred wrap keeps cursor at last column of row 0 until next printable char.
        assertEquals(0, buffer.cursorRow)
        assertEquals(4, buffer.cursorCol)
        assertEquals("HELLO", buffer.getLineText(0))

        buffer.putChar('!')
        assertEquals(1, buffer.cursorRow)
        assertEquals(1, buffer.cursorCol)
        assertEquals("HELLO", buffer.getLineText(0))
        assertEquals("!", buffer.getLineText(1))
    }

    @Test
    fun scrollingPushesLinesToScrollbackAndCapsAt2000Lines() {
        val buffer = TerminalBuffer(initialCols = 16, initialRows = 2)
        assertEquals(TerminalBuffer.DEFAULT_MAX_SCROLLBACK, buffer.maxScrollbackLines)

        val totalLines = 2_050
        for (i in 0 until totalLines) {
            "line-$i".forEach { buffer.putChar(it) }
            if (i < totalLines - 1) {
                buffer.carriageReturn()
                buffer.lineFeed()
            }
        }

        // 2,050 lines written on a 2-row screen => 2,048 scrolled off, capped at 2,000.
        assertEquals(2_000, buffer.scrollbackSize)
        assertEquals("line-48", buffer.getScrollbackLineText(0))
        assertEquals("line-2047", buffer.getScrollbackLineText(1_999))
        assertEquals("line-2048", buffer.getLineText(0))
        assertEquals("line-2049", buffer.getLineText(1))
    }

    @Test
    fun eraseInLineModes() {
        val buffer = TerminalBuffer(initialCols = 6, initialRows = 1)
        "ABCDEF".forEach { buffer.putChar(it) }

        // Mode 0: cursor to end of line
        buffer.setCursorPosition(0, 3)
        buffer.eraseInLine(0)
        assertEquals("ABC", buffer.getLineText(0))

        // Mode 1: start of line to cursor (inclusive)
        buffer.setCursorPosition(0, 0)
        "ABCDEF".forEach { buffer.putChar(it) }
        buffer.setCursorPosition(0, 2)
        buffer.eraseInLine(1)
        assertEquals("   DEF", buffer.getLineText(0))

        // Mode 2: entire line
        buffer.eraseInLine(2)
        assertEquals("", buffer.getLineText(0))
    }

    @Test
    fun eraseInDisplayModes() {
        val buffer = TerminalBuffer(initialCols = 4, initialRows = 3)
        fun fill() {
            buffer.reset()
            buffer.setCursorPosition(0, 0)
            "AAAA".forEach { buffer.putChar(it) }
            buffer.setCursorPosition(1, 0)
            "BBBB".forEach { buffer.putChar(it) }
            buffer.setCursorPosition(2, 0)
            "CCCC".forEach { buffer.putChar(it) }
        }

        // Mode 0: cursor to end of screen
        fill()
        buffer.setCursorPosition(1, 2)
        buffer.eraseInDisplay(0)
        assertEquals("AAAA", buffer.getLineText(0))
        assertEquals("BB", buffer.getLineText(1))
        assertEquals("", buffer.getLineText(2))

        // Mode 1: start of screen to cursor (inclusive)
        fill()
        buffer.setCursorPosition(1, 1)
        buffer.eraseInDisplay(1)
        assertEquals("", buffer.getLineText(0))
        assertEquals("  BB", buffer.getLineText(1))
        assertEquals("CCCC", buffer.getLineText(2))

        // Mode 2: entire screen (preserves scrollback)
        fill()
        buffer.scrollUp(1)
        assertEquals(1, buffer.scrollbackSize)
        buffer.eraseInDisplay(2)
        assertEquals("", buffer.getLineText(0))
        assertEquals("", buffer.getLineText(1))
        assertEquals("", buffer.getLineText(2))
        assertEquals(1, buffer.scrollbackSize)

        // Mode 3: entire screen + scrollback
        buffer.eraseInDisplay(3)
        assertEquals(0, buffer.scrollbackSize)
    }

    @Test
    fun resizeShrinkAndGrowPreservesContentAndClampsCursor() {
        val buffer = TerminalBuffer(initialCols = 6, initialRows = 4)
        for (r in 0 until 4) {
            buffer.setCursorPosition(r, 0)
            "ROW$r-X".forEach { buffer.putChar(it) }
        }
        buffer.setCursorPosition(3, 5)

        // Shrink from 6x4 to 4x2: top 2 rows move to scrollback so cursor row stays visible.
        buffer.resize(newCols = 4, newRows = 2)
        assertEquals(4, buffer.cols)
        assertEquals(2, buffer.rows)
        assertEquals(1, buffer.cursorRow)
        assertEquals(3, buffer.cursorCol)
        assertEquals(2, buffer.scrollbackSize)
        assertEquals("ROW0-X", buffer.getScrollbackLineText(0))
        assertEquals("ROW1-X", buffer.getScrollbackLineText(1))
        assertEquals("ROW2", buffer.getLineText(0))
        assertEquals("ROW3", buffer.getLineText(1))

        // Grow to 8x4: existing lines preserved and padded, blank rows appended.
        buffer.resize(newCols = 8, newRows = 4)
        assertEquals(8, buffer.cols)
        assertEquals(4, buffer.rows)
        assertEquals("ROW2", buffer.getLineText(0))
        assertEquals("ROW3", buffer.getLineText(1))
        assertEquals("", buffer.getLineText(2))
        assertEquals("", buffer.getLineText(3))
    }

    @Test
    fun terminalColorConversionCoversAllColorModes() {
        val defaultArgb = 0xFF123456.toInt()
        assertEquals(defaultArgb, TerminalColor.Default.toArgb(defaultArgb))
        assertEquals(0xFFCD3131.toInt(), TerminalColor.Ansi16(1).toArgb(defaultArgb))
        assertEquals(0xFFFFFFFF.toInt(), TerminalColor.Ansi16(15).toArgb(defaultArgb))
        // 256-color RGB cube index 196 = pure red (r=5, g=0, b=0 => 255, 0, 0)
        assertEquals(0xFFFF0000.toInt(), TerminalColor.Ansi256(196).toArgb(defaultArgb))
        // 256-color grayscale index 232 => 8, 8, 8
        assertEquals(0xFF080808.toInt(), TerminalColor.Ansi256(232).toArgb(defaultArgb))
        // 24-bit RGB
        assertEquals(0xFF112233.toInt(), TerminalColor.Rgb(0x11, 0x22, 0x33).toArgb(defaultArgb))
    }

    @Test
    fun snapshotIsImmutableCopy() {
        val buffer = TerminalBuffer(initialCols = 5, initialRows = 2)
        "HI".forEach { buffer.putChar(it) }
        val snap = buffer.snapshot()

        buffer.putChar('!')
        assertEquals('H', snap.screenLines[0][0].char)
        assertEquals('I', snap.screenLines[0][1].char)
        assertEquals(' ', snap.screenLines[0][2].char)
        assertTrue(buffer.getCell(0, 2).char == '!')
    }
}
