package com.localimage.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.security.SecureRandom
import kotlin.random.Random

/** Motore puro della tastiera privata in-app (testabile su JVM). */
object PrivacyKeyboardEngine {
    enum class Layer { LETTERS, SYMBOLS, ACCENTS }

    private val baseRows = listOf(
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
        listOf("z", "x", "c", "v", "b", "n", "m"),
    )

    val symbolRows: List<List<String>> = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("-", "/", ":", ";", "(", ")", "'", "\"", "&", "@"),
        listOf("_", "+", "=", "!", "?", "#", "%", "*", "~"),
    )

    val accentRows: List<List<String>> = listOf(
        listOf("à", "è", "é", "ì", "ò", "ù", "á", "í", "ó", "ú"),
        listOf("ä", "ë", "ï", "ö", "ü", "ç", "ñ", "ß"),
        listOf("«", "»", "“", "”", "—", "…", "[", "]"),
    )

    fun append(text: String, token: String): String = text + token

    fun backspace(text: String): String {
        if (text.isEmpty()) return text
        val prev = Character.offsetByCodePoints(text, text.length, -1)
        return text.substring(0, prev)
    }

    fun letterRows(uppercase: Boolean, shuffled: Boolean, seed: Long = 0L): List<List<String>> {
        val letters = baseRows.flatten().let { list ->
            if (!shuffled) list
            else list.shuffled(if (seed != 0L) Random(seed) else Random(SecureRandom().nextLong()))
        }.map { if (uppercase) it.uppercase() else it }

        return listOf(
            letters.subList(0, 10),
            letters.subList(10, 19),
            letters.subList(19, 26),
        )
    }
}

/**
 * Campo prompt con opzione Tastiera Privata integrata.
 * Quando [usePrivacyKeyboard] è attivo, non viene aperto alcun IME di sistema:
 * nessun InputConnection, nessun dizionario, nessuna telemetria di tastiere esterne.
 */
@Composable
fun SecurePromptField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    usePrivacyKeyboard: Boolean,
    singleLine: Boolean = false,
    minLines: Int = 1,
    modifier: Modifier = Modifier,
) {
    if (!usePrivacyKeyboard) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            placeholder = { Text(placeholder) },
            singleLine = singleLine,
            minLines = minLines,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            modifier = modifier,
        )
        return
    }

    var open by remember { mutableStateOf(false) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(
                width = if (open) 2.dp else 1.dp,
                color = if (open) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            ),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth().clickable { open = !open },
        ) {
            Column(
                modifier = Modifier.padding(12.dp).heightIn(min = (minLines * 22).dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    Text(
                        stringResource(R.string.kbd_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                if (value.isEmpty()) {
                    Text(
                        if (open) "▌ $placeholder" else stringResource(R.string.kbd_tap_to_type),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        if (open) "$value▌" else value,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (open) {
            InAppPrivacyKeyboard(
                text = value,
                onTextChange = onValueChange,
                allowNewline = !singleLine,
                onClose = { open = false },
            )
        }
    }
}

@Composable
fun InAppPrivacyKeyboard(
    text: String,
    onTextChange: (String) -> Unit,
    allowNewline: Boolean,
    onClose: () -> Unit,
) {
    var layer by remember { mutableStateOf(PrivacyKeyboardEngine.Layer.LETTERS) }
    var uppercase by remember { mutableStateOf(false) }
    var shuffled by remember { mutableStateOf(false) }
    var shuffleSeed by remember { mutableLongStateOf(0L) }

    val rows = remember(layer, uppercase, shuffled, shuffleSeed) {
        when (layer) {
            PrivacyKeyboardEngine.Layer.LETTERS -> PrivacyKeyboardEngine.letterRows(uppercase, shuffled, shuffleSeed)
            PrivacyKeyboardEngine.Layer.SYMBOLS -> PrivacyKeyboardEngine.symbolRows
            PrivacyKeyboardEngine.Layer.ACCENTS -> PrivacyKeyboardEngine.accentRows
        }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        tonalElevation = 4.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.kbd_title),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextButton(
                        onClick = {
                            shuffled = !shuffled
                            if (shuffled) shuffleSeed = SecureRandom().nextLong()
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            if (shuffled) "✓ ${stringResource(R.string.kbd_shuffle)}"
                            else stringResource(R.string.kbd_shuffle),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    TextButton(
                        onClick = { onTextChange("") },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(stringResource(R.string.kbd_clear), style = MaterialTheme.typography.labelSmall)
                    }
                    TextButton(
                        onClick = onClose,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(stringResource(R.string.kbd_done), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            rows.forEachIndexed { idx, row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    if (idx == 2 && layer == PrivacyKeyboardEngine.Layer.LETTERS) {
                        KeyButton(
                            label = if (uppercase) "⬆" else "⇧",
                            highlighted = uppercase,
                            modifier = Modifier.weight(1.3f),
                            onClick = { uppercase = !uppercase },
                        )
                    }
                    row.forEach { key ->
                        KeyButton(
                            label = key,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                onTextChange(PrivacyKeyboardEngine.append(text, key))
                                if (uppercase && layer == PrivacyKeyboardEngine.Layer.LETTERS) {
                                    uppercase = false
                                }
                            },
                        )
                    }
                    if (idx == 2) {
                        KeyButton(
                            label = "⌫",
                            modifier = Modifier.weight(1.4f),
                            onClick = { onTextChange(PrivacyKeyboardEngine.backspace(text)) },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                KeyButton(
                    label = if (layer == PrivacyKeyboardEngine.Layer.SYMBOLS) "ABC" else "123",
                    highlighted = layer == PrivacyKeyboardEngine.Layer.SYMBOLS,
                    modifier = Modifier.weight(1.4f),
                    onClick = {
                        layer = if (layer == PrivacyKeyboardEngine.Layer.SYMBOLS) {
                            PrivacyKeyboardEngine.Layer.LETTERS
                        } else {
                            PrivacyKeyboardEngine.Layer.SYMBOLS
                        }
                    },
                )
                KeyButton(
                    label = if (layer == PrivacyKeyboardEngine.Layer.ACCENTS) "abc" else "àè",
                    highlighted = layer == PrivacyKeyboardEngine.Layer.ACCENTS,
                    modifier = Modifier.weight(1.1f),
                    onClick = {
                        layer = if (layer == PrivacyKeyboardEngine.Layer.ACCENTS) {
                            PrivacyKeyboardEngine.Layer.LETTERS
                        } else {
                            PrivacyKeyboardEngine.Layer.ACCENTS
                        }
                    },
                )
                KeyButton(
                    label = ",",
                    modifier = Modifier.weight(0.9f),
                    onClick = { onTextChange(PrivacyKeyboardEngine.append(text, ",")) },
                )
                KeyButton(
                    label = stringResource(R.string.kbd_space),
                    modifier = Modifier.weight(3.2f),
                    onClick = { onTextChange(PrivacyKeyboardEngine.append(text, " ")) },
                )
                KeyButton(
                    label = ".",
                    modifier = Modifier.weight(0.9f),
                    onClick = { onTextChange(PrivacyKeyboardEngine.append(text, ".")) },
                )
                KeyButton(
                    label = if (allowNewline) "↵" else "✓",
                    highlighted = !allowNewline,
                    modifier = Modifier.weight(1.3f),
                    onClick = {
                        if (allowNewline) {
                            onTextChange(PrivacyKeyboardEngine.append(text, "\n"))
                        } else {
                            onClose()
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun KeyButton(
    label: String,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    onClick: () -> Unit,
) {
    if (highlighted) {
        FilledTonalButton(
            onClick = onClick,
            shape = RoundedCornerShape(6.dp),
            contentPadding = PaddingValues(0.dp),
            modifier = modifier.height(38.dp),
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            shape = RoundedCornerShape(6.dp),
            contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.outlinedButtonColors(),
            modifier = modifier.height(38.dp),
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
        }
    }
}
