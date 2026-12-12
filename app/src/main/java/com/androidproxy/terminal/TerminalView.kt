package com.fentanyl.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val INPUT_SENTINEL = " "
private val TERMINAL_PADDING = 8.dp

/**
 * Pure-Kotlin Jetpack Compose VT100/ANSI terminal renderer.
 *
 * Renders scrollback and visible grid lines in a monospace [LazyColumn] that auto-scrolls on new
 * output, captures soft and hardware keyboard input respecting [ctrlActive], and reports terminal
 * `(cols, rows)` dimension changes via [onResize].
 */
@Composable
fun TerminalView(
    buffer: TerminalBuffer,
    onInput: (String) -> Unit,
    onResize: (cols: Int, rows: Int) -> Unit,
    modifier: Modifier = Modifier,
    ctrlActive: Boolean = false,
    onCtrlConsumed: () -> Unit = {},
    fontSize: TextUnit = 13.sp,
    defaultForeground: Color = Color(0xFFE5E5E5),
    defaultBackground: Color = Color(0xFF121212),
    cursorColor: Color = Color(0xFF0DBC79)
) {
    val revision by buffer.updates.collectAsState()
    val snapshot = remember(buffer, revision) { buffer.snapshot() }
    val scrollbackCount = snapshot.scrollbackLines.size
    val totalLineCount = scrollbackCount + snapshot.screenLines.size

    val listState = rememberLazyListState()
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val interactionSource = remember { MutableInteractionSource() }

    val lineHeight = fontSize * 1.25f
    val monoStyle = remember(fontSize, lineHeight) {
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = fontSize,
            lineHeight = lineHeight
        )
    }
    val textMeasurer = rememberTextMeasurer()
    val cellSizePx = remember(textMeasurer, monoStyle) {
        textMeasurer.measure("M", style = monoStyle).size
    }
    val density = LocalDensity.current
    val horizontalPaddingPx = with(density) { (TERMINAL_PADDING * 2).roundToPx() }
    val verticalPaddingPx = with(density) { (TERMINAL_PADDING * 2).roundToPx() }

    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var lastReportedGrid by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    LaunchedEffect(containerSize, cellSizePx) {
        val usableWidth = containerSize.width - horizontalPaddingPx
        val usableHeight = containerSize.height - verticalPaddingPx
        if (usableWidth > 0 && usableHeight > 0 && cellSizePx.width > 0 && cellSizePx.height > 0) {
            val cols = (usableWidth / cellSizePx.width).coerceAtLeast(1)
            val rows = (usableHeight / cellSizePx.height).coerceAtLeast(1)
            val grid = cols to rows
            if (lastReportedGrid != grid) {
                lastReportedGrid = grid
                onResize(cols, rows)
            }
        }
    }

    LaunchedEffect(revision, totalLineCount) {
        if (totalLineCount > 0) {
            listState.scrollToItem(totalLineCount - 1)
        }
    }

    var inputFieldValue by remember {
        mutableStateOf(TextFieldValue(INPUT_SENTINEL, TextRange(INPUT_SENTINEL.length)))
    }

    val defaultFgArgb = remember(defaultForeground) { defaultForeground.toArgb() }
    val defaultBgArgb = remember(defaultBackground) { defaultBackground.toArgb() }

    Box(
        modifier = modifier
            .background(defaultBackground)
            .onSizeChanged { containerSize = it }
            .clickable(
                interactionSource = interactionSource,
                indication = null
            ) {
                focusRequester.requestFocus()
                keyboardController?.show()
            }
            .padding(TERMINAL_PADDING)
    ) {
        // Hidden focusable text field for soft/hardware keyboard capture.
        BasicTextField(
            value = inputFieldValue,
            onValueChange = { updated ->
                val text = updated.text
                if (text.length < INPUT_SENTINEL.length) {
                    onInput("\u007F")
                } else if (text != INPUT_SENTINEL) {
                    val delta = when {
                        text.startsWith(INPUT_SENTINEL) -> text.substring(INPUT_SENTINEL.length)
                        text.endsWith(INPUT_SENTINEL) -> text.removeSuffix(INPUT_SENTINEL)
                        else -> text
                    }
                    if (delta.isNotEmpty()) {
                        val normalized = delta.replace("\r\n", "\r").replace('\n', '\r')
                        val (mapped, nextCtrlActive) = SpecialKeyMapper.applyCtrlModifier(
                            input = normalized,
                            ctrlActive = ctrlActive
                        )
                        onInput(mapped)
                        if (ctrlActive && !nextCtrlActive) {
                            onCtrlConsumed()
                        }
                    }
                }
                inputFieldValue = TextFieldValue(INPUT_SENTINEL, TextRange(INPUT_SENTINEL.length))
            },
            modifier = Modifier
                .size(1.dp)
                .alpha(0f)
                .focusRequester(focusRequester)
                .onPreviewKeyEvent { keyEvent ->
                    if (keyEvent.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (keyEvent.key) {
                        Key.Enter, Key.NumPadEnter -> {
                            onInput("\r")
                            true
                        }
                        Key.Escape -> {
                            onInput(SpecialKeyMapper.mapSpecialKey(SpecialKey.ESC))
                            true
                        }
                        Key.Tab -> {
                            onInput(SpecialKeyMapper.mapSpecialKey(SpecialKey.TAB))
                            true
                        }
                        Key.DirectionUp -> {
                            onInput(SpecialKeyMapper.mapSpecialKey(SpecialKey.UP))
                            true
                        }
                        Key.DirectionDown -> {
                            onInput(SpecialKeyMapper.mapSpecialKey(SpecialKey.DOWN))
                            true
                        }
                        Key.DirectionLeft -> {
                            onInput(SpecialKeyMapper.mapSpecialKey(SpecialKey.LEFT))
                            true
                        }
                        Key.DirectionRight -> {
                            onInput(SpecialKeyMapper.mapSpecialKey(SpecialKey.RIGHT))
                            true
                        }
                        else -> false
                    }
                },
            cursorBrush = SolidColor(Color.Transparent),
            keyboardOptions = KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii,
                imeAction = ImeAction.Send
            ),
            keyboardActions = KeyboardActions(
                onSend = { onInput("\r") }
            )
        )

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize()
        ) {
            items(
                count = totalLineCount,
                key = { index -> index }
            ) { lineIndex ->
                val isScreenLine = lineIndex >= scrollbackCount
                val lineCells = if (isScreenLine) {
                    snapshot.screenLines[lineIndex - scrollbackCount]
                } else {
                    snapshot.scrollbackLines[lineIndex]
                }
                val cursorColOnLine = if (
                    isScreenLine && (lineIndex - scrollbackCount) == snapshot.cursorRow
                ) {
                    snapshot.cursorCol
                } else {
                    -1
                }

                val renderedLine = buildTerminalLineAnnotatedString(
                    cells = lineCells,
                    cursorCol = cursorColOnLine,
                    defaultFgArgb = defaultFgArgb,
                    defaultBgArgb = defaultBgArgb,
                    cursorBgColor = cursorColor,
                    cursorFgColor = defaultBackground
                )

                Text(
                    text = renderedLine,
                    style = monoStyle,
                    color = defaultForeground,
                    softWrap = false,
                    maxLines = 1
                )
            }
        }
    }
}

private fun buildTerminalLineAnnotatedString(
    cells: List<TerminalCell>,
    cursorCol: Int,
    defaultFgArgb: Int,
    defaultBgArgb: Int,
    cursorBgColor: Color,
    cursorFgColor: Color
): AnnotatedString = buildAnnotatedString {
    if (cells.isEmpty()) return@buildAnnotatedString

    var runStart = 0
    var currentSpanStyle = cellToSpanStyle(
        style = cells[0].style,
        isCursor = cursorCol == 0,
        defaultFgArgb = defaultFgArgb,
        defaultBgArgb = defaultBgArgb,
        cursorBgColor = cursorBgColor,
        cursorFgColor = cursorFgColor
    )

    for (col in cells.indices) {
        val cell = cells[col]
        val spanStyle = cellToSpanStyle(
            style = cell.style,
            isCursor = col == cursorCol,
            defaultFgArgb = defaultFgArgb,
            defaultBgArgb = defaultBgArgb,
            cursorBgColor = cursorBgColor,
            cursorFgColor = cursorFgColor
        )
        if (col > 0 && spanStyle != currentSpanStyle) {
            if (currentSpanStyle != null) {
                addStyle(currentSpanStyle, runStart, col)
            }
            runStart = col
            currentSpanStyle = spanStyle
        }
        append(cell.char)
    }

    if (currentSpanStyle != null) {
        addStyle(currentSpanStyle, runStart, cells.size)
    }
}

private fun cellToSpanStyle(
    style: CellStyle,
    isCursor: Boolean,
    defaultFgArgb: Int,
    defaultBgArgb: Int,
    cursorBgColor: Color,
    cursorFgColor: Color
): SpanStyle? {
    if (!isCursor && style == CellStyle.DEFAULT) {
        return null
    }

    val fgColor: Color
    val bgColor: Color

    if (isCursor) {
        fgColor = cursorFgColor
        bgColor = cursorBgColor
    } else {
        val rawFg = Color(style.foreground.toArgb(defaultFgArgb))
        val rawBg = if (style.background == TerminalColor.Default && !style.inverse) {
            Color.Unspecified
        } else {
            Color(style.background.toArgb(defaultBgArgb))
        }
        if (style.inverse) {
            fgColor = Color(style.background.toArgb(defaultBgArgb))
            bgColor = rawFg
        } else {
            fgColor = rawFg
            bgColor = rawBg
        }
    }

    return SpanStyle(
        color = fgColor,
        background = bgColor,
        fontWeight = if (style.bold) FontWeight.Bold else null,
        textDecoration = if (style.underline) TextDecoration.Underline else null
    )
}
