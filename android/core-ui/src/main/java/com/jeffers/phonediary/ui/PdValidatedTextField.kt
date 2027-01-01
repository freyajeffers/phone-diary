package com.jeffers.phonediary.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType

/**
 * A string-backed outlined text field that enforces accessible error semantics, the 48dp touch
 * target floor, and IME Done submission by construction.
 *
 * [errorText] is required (pass `null` when valid) so callers cannot forget to wire both visual
 * error styling (`isError`) and TalkBack error announcements (`semantics { error(...) }`).
 */
@Composable
fun PdValidatedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    errorText: String?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    supportingText: (@Composable () -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onSubmit: (() -> Unit)? = null,
) {
    val activeError = errorText?.takeIf { it.isNotBlank() }
    val effectiveKeyboardOptions =
        if (onSubmit != null) {
            keyboardOptions.copy(imeAction = ImeAction.Done)
        } else {
            keyboardOptions
        }
    val effectiveKeyboardActions =
        if (onSubmit != null) {
            KeyboardActions(onDone = { onSubmit() })
        } else {
            KeyboardActions.Default
        }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        modifier =
            modifier
                .fillMaxWidth()
                .minimumTouchTarget()
                .semantics {
                    if (activeError != null) error(activeError)
                },
        enabled = enabled,
        singleLine = singleLine,
        isError = activeError != null,
        supportingText = supportingText,
        keyboardOptions = effectiveKeyboardOptions,
        keyboardActions = effectiveKeyboardActions,
    )
}

/**
 * A [TextFieldState]-backed outlined secure text field that enforces accessible error semantics,
 * the 48dp touch target floor, and IME Done submission by construction.
 *
 * [errorText] is required (pass `null` when valid) so callers cannot forget to wire both visual
 * error styling (`isError`) and TalkBack error announcements (`semantics { error(...) }`).
 */
@Composable
fun PdValidatedSecureTextField(
    state: TextFieldState,
    label: String,
    errorText: String?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    supportingText: (@Composable () -> Unit)? = null,
    textObfuscationMode: TextObfuscationMode = TextObfuscationMode.Hidden,
    keyboardOptions: KeyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    onSubmit: (() -> Unit)? = null,
) {
    val activeError = errorText?.takeIf { it.isNotBlank() }
    val effectiveKeyboardOptions =
        if (onSubmit != null) {
            keyboardOptions.copy(imeAction = ImeAction.Done)
        } else {
            keyboardOptions
        }
    OutlinedSecureTextField(
        state = state,
        modifier =
            modifier
                .fillMaxWidth()
                .minimumTouchTarget()
                .semantics {
                    if (activeError != null) error(activeError)
                },
        label = { Text(label) },
        enabled = enabled,
        isError = activeError != null,
        supportingText = supportingText,
        textObfuscationMode = textObfuscationMode,
        keyboardOptions = effectiveKeyboardOptions,
        onKeyboardAction = onSubmit?.let { submit -> KeyboardActionHandler { submit() } },
    )
}
