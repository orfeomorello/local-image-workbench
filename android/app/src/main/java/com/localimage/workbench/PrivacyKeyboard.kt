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
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.security.SecureRandom
import java.util.UUID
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
 * Controller globale singolo per la Tastiera Privata in-app.
 * Garantisce che sia visibile AL MASSIMO UNA sola tastiera alla volta in tutta l'app,
 * ancorata in basso come una vera tastiera mobile (mai duplicata su due campi).
 */
class PrivacyKeyboardController {
    var activeFieldId by mutableStateOf<String?>(null)
        private set
    var label by mutableStateOf("")
        private set
    var text by mutableStateOf("")
        private set
    var allowNewline by mutableStateOf(true)
        private set

    private var onTextChange: ((String) -> Unit)? = null

    val isOpen: Boolean get() = activeFieldId != null

    fun isActive(fieldId: String): Boolean = activeFieldId == fieldId

    fun open(
        fieldId: String,
        fieldLabel: String,
        currentText: String,
        multiline: Boolean,
        onChange: (String) -> Unit,
    ) {
        activeFieldId = fieldId
        label = fieldLabel
        text = currentText
        allowNewline = multiline
        onTextChange = onChange
    }

    fun toggle(
        fieldId: String,
        fieldLabel: String,
        currentText: String,
        multiline: Boolean,
        onChange: (String) -> Unit,
    ) {
        if (activeFieldId == fieldId) {
            dismiss()
        } else {
            open(fieldId, fieldLabel, currentText, multiline, onChange)
        }
    }

    fun syncText(fieldId: String, currentText: String) {
        if (activeFieldId == fieldId && text != currentText) {
            text = currentText
        }
    }

    fun applyText(newText: String) {
        text = newText
        onTextChange?.invoke(newText)
    }

    fun dismiss() {
        activeFieldId = null
        onTextChange = null
    }
}

val LocalPrivacyKeyboard = compositionLocalOf<PrivacyKeyboardController?> { null }

/**
 * Campo prompt con opzione Tastiera Privata integrata.
 * Quando [usePrivacyKeyboard] è attivo, non viene aperto alcun IME di sistema:
 * nessun InputConnection, nessun dizionario, nessuna telemetria di tastiere esterne.
 * La tastiera viene resa UNA SOLA VOLTA in basso tramite [LocalPrivacyKeyboard].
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
    val controller = LocalPrivacyKeyboard.current
    val softwareKeyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val fieldId = remember { UUID.randomUUID().toString() }

    if (!usePrivacyKeyboard || controller == null) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            placeholder = { Text(placeholder) },
            singleLine = singleLine,
            minLines = minLines,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            shape = RoundedCornerShape(12.dp),
            modifier = modifier,
        )
        return
    }

    val active = controller.isActive(fieldId)
    LaunchedEffect(value, active) {
        if (active) controller.syncText(fieldId, value)
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            width = if (active) 2.dp else 1.dp,
            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        ),
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier
            .fillMaxWidth()
            .clickable {
                softwareKeyboard?.hide()
                focusManager.clearFocus()
                controller.toggle(
                    fieldId = fieldId,
                    fieldLabel = label,
                    currentText = value,
                    multiline = !singleLine,
                    onChange = onValueChange,
                )
            },
    ) {
        Column(
            modifier = Modifier
                .padding(14.dp)
                .heightIn(min = (minLines * 22).dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.kbd_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            if (value.isEmpty()) {
                Text(
                    if (active) "▌ $placeholder" else stringResource(R.string.kbd_tap_to_type),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    if (active) "$value▌" else value,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun InAppPrivacyKeyboard(
    fieldLabel: String,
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
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        tonalElevation = 8.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (fieldLabel.isNotBlank()) fieldLabel else stringResource(R.string.kbd_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextButton(
                        onClick = {
                            shuffled = !shuffled
                            if (shuffled) shuffleSeed = SecureRandom().nextLong()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            if (shuffled) "✓ ${stringResource(R.string.kbd_shuffle)}"
                            else stringResource(R.string.kbd_shuffle),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    TextButton(
                        onClick = { onTextChange("") },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(stringResource(R.string.kbd_clear), style = MaterialTheme.typography.labelSmall)
                    }
                    FilledTonalButton(
                        onClick = onClose,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        modifier = Modifier.height(30.dp),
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
                            modifier = Modifier.weight(1.35f),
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
                            modifier = Modifier.weight(1.45f),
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
            shape = RoundedCornerShape(8.dp),
            contentPadding = PaddingValues(0.dp),
            modifier = modifier.height(42.dp),
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            shape = RoundedCornerShape(8.dp),
            contentPadding = PaddingValues(0.dp),
            colors = ButtonDefaults.outlinedButtonColors(),
            modifier = modifier.height(42.dp),
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
        }
    }
}
