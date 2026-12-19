@file:Suppress("MatchingDeclarationName")

package maya.ui.onboarding

import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import maya.ui.base.FormFactorPreviews

/**
 * Verifiable UI copy constants for [ByokApiKeysDialog] (`rc2-gold-review-hardening` Scenario 2 &
 * `rc4-gold-honesty-and-opsec-hardening` Scenario 4).
 */
object ByokDialogCopy {
    const val TITLE = "Personal API Keys (Optional)"
    const val MANAGED_EDGE_EXPLANATION =
        "Default cloud spatial checks route through the managed maya-spatial-edge service. " +
            "Optional personal API keys entered below are stored locally on-device via Tink AES-256 " +
            "encryption and forwarded only as TLS request headers."
    const val GEMINI_LABEL = "Personal Gemini API Key (Optional)"
    const val GEMINI_SUPPORTING =
        "Get a key at https://aistudio.google.com/apikey or leave blank to use the managed " +
            "maya-spatial-edge service"
    const val WHAT3WORDS_LABEL = "Personal what3words API Key (Optional)"
    const val WHAT3WORDS_SUPPORTING =
        "Resolves ///word.word.word addresses, or leave blank to use the managed " +
            "maya-spatial-edge service"
    const val SAVED_MASKED_STATUS = "Saved (masked) — leave blank to keep"
    const val PENDING_CLEAR_STATUS = "Saved key will be cleared on Save"
    const val CLEAR_KEY_LABEL = "Clear"
    const val KEEP_KEY_LABEL = "Keep"
    const val SAVE_LABEL = "Save"
    const val CANCEL_LABEL = "Cancel"
}

/**
 * Pure intent resolver distinguishing `"leave saved key unchanged"` ([ByokKeyEditIntent.KeepExisting]),
 * `"replace saved key"` ([ByokKeyEditIntent.Replace]), and `"explicitly clear saved key"`
 * ([ByokKeyEditIntent.ClearSaved]) without ever exposing or pre-filling saved plaintext keys.
 */
fun resolveByokEditIntent(
    typedInput: String,
    hasSavedKey: Boolean,
    markedForClear: Boolean
): ByokKeyEditIntent {
    val trimmed = typedInput.trim()
    return when {
        trimmed.isNotEmpty() -> ByokKeyEditIntent.Replace(trimmed)
        markedForClear -> ByokKeyEditIntent.ClearSaved
        hasSavedKey -> ByokKeyEditIntent.KeepExisting
        else -> ByokKeyEditIntent.KeepExisting
    }
}

private data class MaskedChannelFieldSpec(
    val label: String,
    val supportingText: String,
    val value: String,
    val hasSavedKey: Boolean,
    val markedForClear: Boolean,
    val imeAction: ImeAction,
    val onValueChange: (String) -> Unit,
    val onToggleClear: () -> Unit
)

/**
 * Release-hardened Personal API Keys modal (`rc4-gold-honesty-and-opsec-hardening` Scenario 4):
 * applies [WindowManager.LayoutParams.FLAG_SECURE], never pre-fills or reveals saved plaintext keys,
 * enforces [PasswordVisualTransformation] + [KeyboardType.Password] + `autoCorrectEnabled = false`,
 * and provides explicit per-key `"Clear"` actions alongside a `"Saved (masked)"` indicator.
 */
@Composable
fun ByokApiKeysDialog(
    hasSavedGeminiKey: Boolean = false,
    hasSavedWhat3wordsKey: Boolean = false,
    onApplyEdits: (ByokKeyEditIntent, ByokKeyEditIntent) -> Unit,
    onSkip: () -> Unit
) {
    var geminiKeyInput by rememberSaveable { mutableStateOf("") }
    var what3wordsKeyInput by rememberSaveable { mutableStateOf("") }
    var clearGeminiSaved by rememberSaveable(hasSavedGeminiKey) { mutableStateOf(false) }
    var clearW3wSaved by rememberSaveable(hasSavedWhat3wordsKey) { mutableStateOf(false) }

    val geminiSpec = MaskedChannelFieldSpec(
        label = ByokDialogCopy.GEMINI_LABEL,
        supportingText = ByokDialogCopy.GEMINI_SUPPORTING,
        value = geminiKeyInput,
        hasSavedKey = hasSavedGeminiKey,
        markedForClear = clearGeminiSaved,
        imeAction = ImeAction.Next,
        onValueChange = {
            geminiKeyInput = it
            if (it.isNotBlank()) clearGeminiSaved = false
        },
        onToggleClear = { clearGeminiSaved = !clearGeminiSaved }
    )
    val w3wSpec = MaskedChannelFieldSpec(
        label = ByokDialogCopy.WHAT3WORDS_LABEL,
        supportingText = ByokDialogCopy.WHAT3WORDS_SUPPORTING,
        value = what3wordsKeyInput,
        hasSavedKey = hasSavedWhat3wordsKey,
        markedForClear = clearW3wSaved,
        imeAction = ImeAction.Done,
        onValueChange = {
            what3wordsKeyInput = it
            if (it.isNotBlank()) clearW3wSaved = false
        },
        onToggleClear = { clearW3wSaved = !clearW3wSaved }
    )

    AlertDialog(
        onDismissRequest = onSkip,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(text = ByokDialogCopy.TITLE, color = MaterialTheme.colorScheme.onSurface) },
        text = {
            SecureDialogWindowEffect()
            ByokApiKeysFormContent(geminiField = geminiSpec, w3wField = w3wSpec)
        },
        confirmButton = {
            Button(
                onClick = {
                    onApplyEdits(
                        resolveByokEditIntent(geminiKeyInput, hasSavedGeminiKey, clearGeminiSaved),
                        resolveByokEditIntent(what3wordsKeyInput, hasSavedWhat3wordsKey, clearW3wSaved)
                    )
                }
            ) {
                Text(ByokDialogCopy.SAVE_LABEL)
            }
        },
        dismissButton = {
            TextButton(onClick = onSkip) { Text(ByokDialogCopy.CANCEL_LABEL) }
        }
    )
}

@Composable
private fun SecureDialogWindowEffect() {
    val view = LocalView.current
    DisposableEffect(view) {
        val dialogWindow = (view.parent as? DialogWindowProvider)?.window
        val hadSecureFlag = (dialogWindow?.attributes?.flags ?: 0) and
            WindowManager.LayoutParams.FLAG_SECURE != 0
        dialogWindow?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (!hadSecureFlag) {
                dialogWindow?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
}

@Composable
private fun ByokApiKeysFormContent(
    geminiField: MaskedChannelFieldSpec,
    w3wField: MaskedChannelFieldSpec
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = ByokDialogCopy.MANAGED_EDGE_EXPLANATION,
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium
        )
        ApiKeyInputField(spec = geminiField)
        ApiKeyInputField(spec = w3wField)
    }
}

@Composable
private fun ApiKeyInputField(
    spec: MaskedChannelFieldSpec
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (spec.hasSavedKey) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (spec.markedForClear) {
                        ByokDialogCopy.PENDING_CLEAR_STATUS
                    } else {
                        ByokDialogCopy.SAVED_MASKED_STATUS
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.secondary
                )
                TextButton(onClick = spec.onToggleClear) {
                    Text(
                        if (spec.markedForClear) {
                            ByokDialogCopy.KEEP_KEY_LABEL
                        } else {
                            ByokDialogCopy.CLEAR_KEY_LABEL
                        }
                    )
                }
            }
        }

        OutlinedTextField(
            value = spec.value,
            onValueChange = spec.onValueChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(spec.label) },
            supportingText = { Text(spec.supportingText) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
                imeAction = spec.imeAction
            )
        )
    }
}

@Preview
@FormFactorPreviews
@Composable
private fun ByokApiKeysDialogPreview() {
    maya.ui.theme.MayaTheme {
        Surface {
            ByokApiKeysDialog(
                hasSavedGeminiKey = true,
                hasSavedWhat3wordsKey = false,
                onApplyEdits = { _, _ -> },
                onSkip = {}
            )
        }
    }
}
