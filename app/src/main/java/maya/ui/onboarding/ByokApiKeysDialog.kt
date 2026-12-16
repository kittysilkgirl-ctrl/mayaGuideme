package maya.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import maya.ui.base.FormFactorPreviews

/**
 * Release BYOK Settings dialog exposing strictly optional Personal Gemini API Key and
 * Personal what3words API Key inputs (zero Edge URL or Edge Bearer override fields).
 */
@Composable
fun ByokApiKeysDialog(
    initialValues: ByokFormValues = ByokFormValues(),
    onSave: (ByokFormValues) -> Unit,
    onSkip: () -> Unit
) {
    var geminiKeyInput by rememberSaveable(initialValues.geminiApiKey) {
        mutableStateOf(initialValues.geminiApiKey.orEmpty())
    }
    var what3wordsKeyInput by rememberSaveable(initialValues.what3wordsApiKey) {
        mutableStateOf(initialValues.what3wordsApiKey.orEmpty())
    }

    AlertDialog(
        onDismissRequest = onSkip,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = "Personal API Keys (Optional)",
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            ByokApiKeysFormContent(
                values = ByokFormValues(
                    geminiApiKey = geminiKeyInput,
                    what3wordsApiKey = what3wordsKeyInput
                ),
                onChange = { updated ->
                    geminiKeyInput = updated.geminiApiKey.orEmpty()
                    what3wordsKeyInput = updated.what3wordsApiKey.orEmpty()
                }
            )
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        ByokFormValues(
                            geminiApiKey = geminiKeyInput.trim().ifEmpty { null },
                            what3wordsApiKey = what3wordsKeyInput.trim().ifEmpty { null }
                        )
                    )
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onSkip) {
                Text("Skip")
            }
        }
    )
}

@Composable
private fun ByokApiKeysFormContent(
    values: ByokFormValues,
    onChange: (ByokFormValues) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Maya Guide Me works out of the box using shared free keys. " +
                "You can optionally add or clear your own personal keys below. " +
                "Keys are encrypted at rest on your device.",
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium
        )

        ApiKeyInputField(
            value = values.geminiApiKey.orEmpty(),
            onValueChange = { onChange(values.copy(geminiApiKey = it)) },
            label = "Personal Gemini API Key (Optional)",
            supportingText = "Get a free key at https://aistudio.google.com/apikey " +
                "or leave blank to use shared free keys",
            imeAction = ImeAction.Next
        )

        ApiKeyInputField(
            value = values.what3wordsApiKey.orEmpty(),
            onValueChange = { onChange(values.copy(what3wordsApiKey = it)) },
            label = "Personal what3words API Key (Optional)",
            supportingText = "Resolves ///word.word.word addresses, or leave blank " +
                "to use shared free keys",
            imeAction = ImeAction.Done
        )
    }
}

@Composable
private fun ApiKeyInputField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    supportingText: String,
    imeAction: ImeAction
) {
    var isKeyVisible by rememberSaveable { mutableStateOf(false) }

    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        supportingText = { Text(supportingText) },
        singleLine = true,
        visualTransformation = if (isKeyVisible) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = imeAction
        ),
        trailingIcon = {
            TextButton(onClick = { isKeyVisible = !isKeyVisible }) {
                Text(if (isKeyVisible) "Hide" else "Show")
            }
        }
    )
}

@Preview
@FormFactorPreviews
@Composable
private fun ByokApiKeysDialogPreview() {
    maya.ui.theme.MayaTheme {
        Surface {
            ByokApiKeysDialog(
                initialValues = ByokFormValues(),
                onSave = {},
                onSkip = {}
            )
        }
    }
}
