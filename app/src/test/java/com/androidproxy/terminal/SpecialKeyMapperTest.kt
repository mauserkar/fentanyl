package com.fentanyl.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpecialKeyMapperTest {

    @Test
    fun mapsCtrlLettersToC0ControlCodes() {
        assertEquals("\u0001", SpecialKeyMapper.mapCtrlChar('a'))
        assertEquals("\u0001", SpecialKeyMapper.mapCtrlChar('A'))
        assertEquals("\u0003", SpecialKeyMapper.mapCtrlChar('c'))
        assertEquals("\u0003", SpecialKeyMapper.mapCtrlChar('C'))
        assertEquals("\u0004", SpecialKeyMapper.mapCtrlChar('d'))
        assertEquals("\u0004", SpecialKeyMapper.mapCtrlChar('D'))
        assertEquals("\u001A", SpecialKeyMapper.mapCtrlChar('z'))
        assertEquals("\u001A", SpecialKeyMapper.mapCtrlChar('Z'))
        assertNull(SpecialKeyMapper.mapCtrlChar('5'))
    }

    @Test
    fun mapsEscTabAndDirectionalArrowKeys() {
        assertEquals("\u001B", SpecialKeyMapper.mapSpecialKey(SpecialKey.ESC))
        assertEquals("\t", SpecialKeyMapper.mapSpecialKey(SpecialKey.TAB))
        assertEquals("\u001B[A", SpecialKeyMapper.mapSpecialKey(SpecialKey.UP))
        assertEquals("\u001B[B", SpecialKeyMapper.mapSpecialKey(SpecialKey.DOWN))
        assertEquals("\u001B[C", SpecialKeyMapper.mapSpecialKey(SpecialKey.RIGHT))
        assertEquals("\u001B[D", SpecialKeyMapper.mapSpecialKey(SpecialKey.LEFT))
    }

    @Test
    fun stickyCtrlAppliesOnceAndDisarms() {
        val (ctrlC, nextActive) = SpecialKeyMapper.applyCtrlModifier("c", ctrlActive = true)
        assertEquals("\u0003", ctrlC)
        assertFalse(nextActive)

        val (ctrlDWithRest, nextActive2) = SpecialKeyMapper.applyCtrlModifier("dxy", ctrlActive = true)
        assertEquals("\u0004xy", ctrlDWithRest)
        assertFalse(nextActive2)

        val (plain, stillInactive) = SpecialKeyMapper.applyCtrlModifier("c", ctrlActive = false)
        assertEquals("c", plain)
        assertFalse(stillInactive)

        val (empty, staysActive) = SpecialKeyMapper.applyCtrlModifier("", ctrlActive = true)
        assertEquals("", empty)
        assertTrue(staysActive)
    }
}
