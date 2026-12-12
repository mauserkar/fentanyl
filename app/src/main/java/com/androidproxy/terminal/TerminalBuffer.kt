package com.fentanyl.terminal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Immutable point-in-time snapshot of a [TerminalBuffer] for safe UI rendering.
 */
data class TerminalSnapshot(
    val cols: Int,
    val rows: Int,
    val cursorRow: Int,
    val cursorCol: Int,
    val scrollbackLines: List<List<TerminalCell>>,
    val screenLines: List<List<TerminalCell>>,
    val revision: Long
)

/**
 * Thread-safe, resizable 2D VT100/ANSI terminal grid with a bounded scrollback ring buffer.
 */
class TerminalBuffer(
    initialCols: Int = DEFAULT_COLS,
    initialRows: Int = DEFAULT_ROWS,
    val maxScrollbackLines: Int = DEFAULT_MAX_SCROLLBACK
) {
    init {
        require(initialCols >= 1) { "Columns must be >= 1, got $initialCols" }
        require(initialRows >= 1) { "Rows must be >= 1, got $initialRows" }
        require(maxScrollbackLines >= 0) { "Max scrollback must be >= 0, got $maxScrollbackLines" }
    }

    private val lock = Any()

    private var _cols: Int = initialCols
    private var _rows: Int = initialRows
    private var _cursorRow: Int = 0
    private var _cursorCol: Int = 0
    private var savedCursorRow: Int = 0
    private var savedCursorCol: Int = 0
    private var wrapPending: Boolean = false
    private var _currentStyle: CellStyle = CellStyle.DEFAULT

    private var screen: Array<Array<TerminalCell>> = Array(initialRows) { blankRow(initialCols) }
    private val scrollback: ArrayDeque<Array<TerminalCell>> = ArrayDeque()

    private var revision: Long = 0L
    private val _updates = MutableStateFlow(0L)

    /**
     * Emits monotonically increasing revision numbers whenever [notifyChanged] is called.
     */
    val updates: StateFlow<Long> = _updates.asStateFlow()

    val cols: Int
        get() = synchronized(lock) { _cols }

    val rows: Int
        get() = synchronized(lock) { _rows }

    val cursorRow: Int
        get() = synchronized(lock) { _cursorRow }

    val cursorCol: Int
        get() = synchronized(lock) { _cursorCol }

    val scrollbackSize: Int
        get() = synchronized(lock) { scrollback.size }

    var currentStyle: CellStyle
        get() = synchronized(lock) { _currentStyle }
        set(value) = synchronized(lock) { _currentStyle = value }

    fun putChar(ch: Char) = synchronized(lock) {
        if (wrapPending) {
            wrapPending = false
            _cursorCol = 0
            if (_cursorRow < _rows - 1) {
                _cursorRow++
            } else {
                scrollUpLocked(1)
            }
        }
        screen[_cursorRow][_cursorCol] = TerminalCell(ch, _currentStyle)
        if (_cursorCol < _cols - 1) {
            _cursorCol++
        } else {
            wrapPending = true
        }
    }

    fun carriageReturn() = synchronized(lock) {
        wrapPending = false
        _cursorCol = 0
    }

    fun lineFeed() = synchronized(lock) {
        wrapPending = false
        if (_cursorRow < _rows - 1) {
            _cursorRow++
        } else {
            scrollUpLocked(1)
        }
    }

    fun reverseIndex() = synchronized(lock) {
        wrapPending = false
        if (_cursorRow > 0) {
            _cursorRow--
        } else {
            scrollDownLocked(1)
        }
    }

    fun backspace() = synchronized(lock) {
        wrapPending = false
        if (_cursorCol > 0) {
            _cursorCol--
        }
    }

    fun tab() = synchronized(lock) {
        wrapPending = false
        val nextStop = ((_cursorCol / TAB_WIDTH) + 1) * TAB_WIDTH
        _cursorCol = nextStop.coerceAtMost(_cols - 1)
    }

    fun moveCursorUp(count: Int = 1) = synchronized(lock) {
        wrapPending = false
        _cursorRow = (_cursorRow - count.coerceAtLeast(1)).coerceAtLeast(0)
    }

    fun moveCursorDown(count: Int = 1) = synchronized(lock) {
        wrapPending = false
        _cursorRow = (_cursorRow + count.coerceAtLeast(1)).coerceAtMost(_rows - 1)
    }

    fun moveCursorForward(count: Int = 1) = synchronized(lock) {
        wrapPending = false
        _cursorCol = (_cursorCol + count.coerceAtLeast(1)).coerceAtMost(_cols - 1)
    }

    fun moveCursorBackward(count: Int = 1) = synchronized(lock) {
        wrapPending = false
        _cursorCol = (_cursorCol - count.coerceAtLeast(1)).coerceAtLeast(0)
    }

    fun setCursorPosition(row: Int, col: Int) = synchronized(lock) {
        wrapPending = false
        _cursorRow = row.coerceIn(0, _rows - 1)
        _cursorCol = col.coerceIn(0, _cols - 1)
    }

    fun saveCursor() = synchronized(lock) {
        savedCursorRow = _cursorRow
        savedCursorCol = _cursorCol
    }

    fun restoreCursor() = synchronized(lock) {
        wrapPending = false
        _cursorRow = savedCursorRow.coerceIn(0, _rows - 1)
        _cursorCol = savedCursorCol.coerceIn(0, _cols - 1)
    }

    fun scrollUp(lines: Int = 1) = synchronized(lock) {
        if (lines <= 0) return@synchronized
        scrollUpLocked(lines)
    }

    fun scrollDown(lines: Int = 1) = synchronized(lock) {
        if (lines <= 0) return@synchronized
        scrollDownLocked(lines)
    }

    /**
     * Erases part or all of the screen (CSI J / ED).
     * - 0: cursor to end of screen
     * - 1: start of screen to cursor
     * - 2: entire screen
     * - 3: entire screen and scrollback buffer
     */
    fun eraseInDisplay(mode: Int) = synchronized(lock) {
        val eraseCell = eraseCellLocked()
        when (mode) {
            0 -> {
                for (c in _cursorCol until _cols) {
                    screen[_cursorRow][c] = eraseCell
                }
                for (r in (_cursorRow + 1) until _rows) {
                    screen[r].fill(eraseCell)
                }
            }
            1 -> {
                for (r in 0 until _cursorRow) {
                    screen[r].fill(eraseCell)
                }
                for (c in 0.._cursorCol) {
                    screen[_cursorRow][c] = eraseCell
                }
            }
            2 -> {
                for (r in 0 until _rows) {
                    screen[r].fill(eraseCell)
                }
            }
            3 -> {
                for (r in 0 until _rows) {
                    screen[r].fill(eraseCell)
                }
                scrollback.clear()
            }
        }
    }

    /**
     * Erases part or all of the current line (CSI K / EL).
     * - 0: cursor to end of line
     * - 1: start of line to cursor
     * - 2: entire line
     */
    fun eraseInLine(mode: Int) = synchronized(lock) {
        val eraseCell = eraseCellLocked()
        when (mode) {
            0 -> {
                for (c in _cursorCol until _cols) {
                    screen[_cursorRow][c] = eraseCell
                }
            }
            1 -> {
                for (c in 0.._cursorCol) {
                    screen[_cursorRow][c] = eraseCell
                }
            }
            2 -> {
                screen[_cursorRow].fill(eraseCell)
            }
        }
    }

    /**
     * Resizes the visible grid to [newCols] x [newRows], pushing overflowed top lines into
     * scrollback when shrinking vertically so the cursor row remains visible.
     */
    fun resize(newCols: Int, newRows: Int) = synchronized(lock) {
        require(newCols >= 1) { "Columns must be >= 1, got $newCols" }
        require(newRows >= 1) { "Rows must be >= 1, got $newRows" }
        if (newCols == _cols && newRows == _rows) return@synchronized

        val sourceRows: List<Array<TerminalCell>> = when {
            newRows < _rows -> {
                if (_cursorRow >= newRows) {
                    val overflow = _cursorRow - newRows + 1
                    for (i in 0 until overflow) {
                        pushScrollbackLocked(screen[i])
                    }
                    _cursorRow = newRows - 1
                    (overflow until (overflow + newRows)).map { screen[it] }
                } else {
                    (0 until newRows).map { screen[it] }
                }
            }
            else -> {
                val list = ArrayList<Array<TerminalCell>>(newRows)
                for (r in 0 until _rows) {
                    list.add(screen[r])
                }
                for (r in _rows until newRows) {
                    list.add(blankRow(newCols))
                }
                list
            }
        }

        screen = Array(newRows) { r ->
            val oldRow = sourceRows[r]
            if (oldRow.size == newCols) {
                oldRow.copyOf()
            } else {
                Array(newCols) { c -> if (c < oldRow.size) oldRow[c] else TerminalCell.BLANK }
            }
        }

        _cols = newCols
        _rows = newRows
        _cursorRow = _cursorRow.coerceIn(0, _rows - 1)
        _cursorCol = _cursorCol.coerceIn(0, _cols - 1)
        savedCursorRow = savedCursorRow.coerceIn(0, _rows - 1)
        savedCursorCol = savedCursorCol.coerceIn(0, _cols - 1)
        wrapPending = false
        notifyChangedLocked()
    }

    fun reset() = synchronized(lock) {
        screen = Array(_rows) { blankRow(_cols) }
        scrollback.clear()
        _cursorRow = 0
        _cursorCol = 0
        savedCursorRow = 0
        savedCursorCol = 0
        wrapPending = false
        _currentStyle = CellStyle.DEFAULT
        notifyChangedLocked()
    }

    /**
     * Signals observers of [updates] that a batch of buffer mutations has completed.
     */
    fun notifyChanged() = synchronized(lock) {
        notifyChangedLocked()
    }

    fun getCell(row: Int, col: Int): TerminalCell = synchronized(lock) {
        require(row in 0 until _rows) { "Row $row out of bounds 0 until $_rows" }
        require(col in 0 until _cols) { "Col $col out of bounds 0 until $_cols" }
        screen[row][col]
    }

    fun getLineText(row: Int): String = synchronized(lock) {
        require(row in 0 until _rows) { "Row $row out of bounds 0 until $_rows" }
        rowToText(screen[row])
    }

    fun getScrollbackLine(index: Int): List<TerminalCell> = synchronized(lock) {
        scrollback[index].toList()
    }

    fun getScrollbackLineText(index: Int): String = synchronized(lock) {
        rowToText(scrollback[index])
    }

    fun snapshot(): TerminalSnapshot = synchronized(lock) {
        TerminalSnapshot(
            cols = _cols,
            rows = _rows,
            cursorRow = _cursorRow,
            cursorCol = _cursorCol,
            scrollbackLines = scrollback.map { it.toList() },
            screenLines = screen.map { it.toList() },
            revision = revision
        )
    }

    private fun scrollUpLocked(lines: Int) {
        val count = lines.coerceAtMost(_rows)
        for (i in 0 until count) {
            pushScrollbackLocked(screen[i])
        }
        for (r in 0 until (_rows - count)) {
            screen[r] = screen[r + count]
        }
        for (r in (_rows - count) until _rows) {
            screen[r] = blankRow(_cols)
        }
    }

    private fun scrollDownLocked(lines: Int) {
        val count = lines.coerceAtMost(_rows)
        for (r in (_rows - 1) downTo count) {
            screen[r] = screen[r - count]
        }
        for (r in 0 until count) {
            screen[r] = blankRow(_cols)
        }
    }

    private fun pushScrollbackLocked(row: Array<TerminalCell>) {
        if (maxScrollbackLines == 0) return
        if (scrollback.size >= maxScrollbackLines) {
            scrollback.removeFirst()
        }
        scrollback.addLast(row.copyOf())
    }

    private fun eraseCellLocked(): TerminalCell {
        val bg = _currentStyle.background
        return if (bg == TerminalColor.Default) {
            TerminalCell.BLANK
        } else {
            TerminalCell(' ', CellStyle(background = bg))
        }
    }

    private fun notifyChangedLocked() {
        revision++
        _updates.value = revision
    }

    private fun blankRow(width: Int): Array<TerminalCell> = Array(width) { TerminalCell.BLANK }

    private fun rowToText(row: Array<TerminalCell>): String {
        val sb = StringBuilder(row.size)
        for (cell in row) {
            sb.append(cell.char)
        }
        return sb.toString().trimEnd(' ')
    }

    companion object {
        const val DEFAULT_COLS = 80
        const val DEFAULT_ROWS = 24
        const val DEFAULT_MAX_SCROLLBACK = 2_000
        private const val TAB_WIDTH = 8
    }
}
