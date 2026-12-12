package com.fentanyl.terminal

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * Special terminal keys exposed on [SpecialKeysBar].
 */
enum class SpecialKey {
    ESC,
    TAB,
    UP,
    DOWN,
    LEFT,
    RIGHT
}

/**
 * Pure-Kotlin VT100/ANSI key sequence mapper for special keys and sticky Ctrl combinations.
 */
object SpecialKeyMapper {

    fun mapSpecialKey(key: SpecialKey): String = when (key) {
        SpecialKey.ESC -> "\u001B"
        SpecialKey.TAB -> "\t"
        SpecialKey.UP -> "\u001B[A"
        SpecialKey.DOWN -> "\u001B[B"
        SpecialKey.RIGHT -> "\u001B[C"
        SpecialKey.LEFT -> "\u001B[D"
    }

    /**
     * Maps an ASCII character with the Ctrl modifier active to its corresponding C0 control code.
     * Maps `a`..`z` and `A`..`Z` to `0x01`..`0x1A`. Returns `null` if [ch] has no Ctrl mapping.
     */
    fun mapCtrlChar(ch: Char): String? = when (ch) {
        in 'a'..'z' -> ((ch.code - 'a'.code) + 1).toChar().toString()
        in 'A'..'Z' -> ((ch.code - 'A'.code) + 1).toChar().toString()
        '@', ' ' -> "\u0000"
        '[' -> "\u001B"
        '\\' -> "\u001C"
        ']' -> "\u001D"
        '^' -> "\u001E"
        '_' -> "\u001F"
        else -> null
    }

    /**
     * Applies sticky [ctrlActive] modifier to the first character of [input].
     *
     * @return Pair of `(transformedSequence, nextCtrlActive)`. Sticky Ctrl is automatically
     * cleared once an input sequence is processed.
     */
    fun applyCtrlModifier(input: String, ctrlActive: Boolean): Pair<String, Boolean> {
        if (!ctrlActive || input.isEmpty()) {
            return input to ctrlActive
        }
        val mappedFirst = mapCtrlChar(input[0])
        val result = if (mappedFirst != null) {
            mappedFirst + input.substring(1)
        } else {
            input
        }
        return result to false
    }
}

/**
 * Horizontal terminal accessory bar providing a sticky `Ctrl` modifier, `Esc`, `Tab`,
 * and directional arrow keys.
 */
@Composable
fun SpecialKeysBar(
    ctrlActive: Boolean,
    onCtrlToggle: () -> Unit,
    onKeySequence: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        tonalElevation = 3.dp,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val buttonPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            val buttonModifier = Modifier.height(36.dp)

            if (ctrlActive) {
                Button(
                    onClick = onCtrlToggle,
                    modifier = buttonModifier.semantics { contentDescription = "Ctrl active" },
                    contentPadding = buttonPadding,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Text(text = "Ctrl")
                }
            } else {
                FilledTonalButton(
                    onClick = onCtrlToggle,
                    modifier = buttonModifier.semantics { contentDescription = "Ctrl" },
                    contentPadding = buttonPadding
                ) {
                    Text(text = "Ctrl")
                }
            }

            SpecialKeyButton(
                label = "Esc",
                description = "Escape",
                modifier = buttonModifier,
                contentPadding = buttonPadding,
                onClick = { onKeySequence(SpecialKeyMapper.mapSpecialKey(SpecialKey.ESC)) }
            )
            SpecialKeyButton(
                label = "Tab",
                description = "Tab",
                modifier = buttonModifier,
                contentPadding = buttonPadding,
                onClick = { onKeySequence(SpecialKeyMapper.mapSpecialKey(SpecialKey.TAB)) }
            )
            SpecialKeyButton(
                label = "←",
                description = "Left Arrow",
                modifier = buttonModifier,
                contentPadding = buttonPadding,
                onClick = { onKeySequence(SpecialKeyMapper.mapSpecialKey(SpecialKey.LEFT)) }
            )
            SpecialKeyButton(
                label = "↑",
                description = "Up Arrow",
                modifier = buttonModifier,
                contentPadding = buttonPadding,
                onClick = { onKeySequence(SpecialKeyMapper.mapSpecialKey(SpecialKey.UP)) }
            )
            SpecialKeyButton(
                label = "↓",
                description = "Down Arrow",
                modifier = buttonModifier,
                contentPadding = buttonPadding,
                onClick = { onKeySequence(SpecialKeyMapper.mapSpecialKey(SpecialKey.DOWN)) }
            )
            SpecialKeyButton(
                label = "→",
                description = "Right Arrow",
                modifier = buttonModifier,
                contentPadding = buttonPadding,
                onClick = { onKeySequence(SpecialKeyMapper.mapSpecialKey(SpecialKey.RIGHT)) }
            )
        }
    }
}

@Composable
private fun SpecialKeyButton(
    label: String,
    description: String,
    modifier: Modifier,
    contentPadding: PaddingValues,
    onClick: () -> Unit
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier.semantics { contentDescription = description },
        contentPadding = contentPadding
    ) {
        Text(text = label)
    }
}
