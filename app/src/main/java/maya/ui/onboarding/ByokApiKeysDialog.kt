package maya.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
    var edgeBaseUrlInput by rememberSaveable(initialValues.edgeBaseUrl) {
        mutableStateOf(initialValues.edgeBaseUrl.orEmpty())
    }
    var edgeApiKeyInput by rememberSaveable(initialValues.edgeApiKey) {
        mutableStateOf(initialValues.edgeApiKey.orEmpty())
    }

    AlertDialog(
        onDismissRequest = onSkip,
        title = { Text(text = "Endpoint & Optional API Keys") },
        text = {
            ByokApiKeysFormContent(
                values = ByokFormValues(
                    geminiApiKey = geminiKeyInput,
                    what3wordsApiKey = what3wordsKeyInput,
                    edgeBaseUrl = edgeBaseUrlInput,
                    edgeApiKey = edgeApiKeyInput
                ),
                onChange = { updated ->
                    geminiKeyInput = updated.geminiApiKey.orEmpty()
                    what3wordsKeyInput = updated.what3wordsApiKey.orEmpty()
                    edgeBaseUrlInput = updated.edgeBaseUrl.orEmpty()
                    edgeApiKeyInput = updated.edgeApiKey.orEmpty()
                }
            )
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        ByokFormValues(
                            geminiApiKey = geminiKeyInput.trim().ifEmpty { null },
                            what3wordsApiKey = what3wordsKeyInput.trim().ifEmpty { null },
                            edgeBaseUrl = edgeBaseUrlInput.trim().ifEmpty { null },
                            edgeApiKey = edgeApiKeyInput.trim().ifEmpty { null }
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
            text = "All values are encrypted at rest on your device. " +
                "Leave Spatial Edge fields blank to use the built-in Cloud Run service."
        )

        PlainUrlInputField(
            value = values.edgeBaseUrl.orEmpty(),
            onValueChange = { onChange(values.copy(edgeBaseUrl = it)) },
            label = "Spatial Edge Base URL (Optional Override)",
            supportingText = "Overrides BuildConfig.MAYA_EDGE_BASE_URL when set",
            imeAction = ImeAction.Next
        )

        ApiKeyInputField(
            value = values.edgeApiKey.orEmpty(),
            onValueChange = { onChange(values.copy(edgeApiKey = it)) },
            label = "Spatial Edge Bearer Key (Optional Override)",
            supportingText = "Overrides BuildConfig.MAYA_EDGE_API_KEY when set",
            imeAction = ImeAction.Next
        )

        ApiKeyInputField(
            value = values.geminiApiKey.orEmpty(),
            onValueChange = { onChange(values.copy(geminiApiKey = it)) },
            label = "Gemini / Vertex AI Key (Optional)",
            supportingText = "Supports Vertex AI (AQ.) and AI Studio (AIza) keys",
            imeAction = ImeAction.Next
        )

        ApiKeyInputField(
            value = values.what3wordsApiKey.orEmpty(),
            onValueChange = { onChange(values.copy(what3wordsApiKey = it)) },
            label = "what3words API Key (Optional)",
            supportingText = "Sends resolved coordinates to api.what3words.com " +
                "to display ///word.word.word when configured",
            imeAction = ImeAction.Done
        )
    }
}

@Composable
private fun PlainUrlInputField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    supportingText: String,
    imeAction: ImeAction
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        supportingText = { Text(supportingText) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Uri,
            autoCorrectEnabled = false,
            imeAction = imeAction
        )
    )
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
