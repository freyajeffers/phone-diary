package com.jeffers.phonediary.screens

// The last deterrence gap on an ordinary install: nothing asks a question when the app is
// removed or switched off. This card offers the one thing Android gives a non-owner for
// that — an active device admin — and says, in the child's own copy, what it does and does
// not do. It draws nothing on a Device Owner phone, nothing once accepted, and nothing
// before a family has published rules.

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jeffers.phonediary.R
import com.jeffers.phonediary.admin.UserSpaceAdminOffer
import com.jeffers.phonediary.ui.PdActionFlow
import com.jeffers.phonediary.ui.PdCard
import com.jeffers.phonediary.ui.PdPrimaryButton
import com.jeffers.phonediary.ui.TextAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The device-admin offer, as one card under the phone's management state.
 *
 * It is re-read on every resume because the answer arrives in Android's own dialog and comes
 * back as a changed device-admin list, not as an activity result: a card that trusted a
 * remembered "I pressed the button" would keep asking after the child accepted, or keep quiet
 * after they backed out.
 *
 * "Not now" lasts for this visit only. The question is about the phone rather than a
 * preference, and a dismissal stored forever would be a control that silently removed a
 * protection the family may be relying on.
 */
@Composable
internal fun UserSpaceAdminSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var offer by remember { mutableStateOf(false) }
    var declined by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(context) {
        offer =
            withContext(Dispatchers.IO) {
                runCatching { UserSpaceAdminOffer.shouldOffer(context) }.getOrDefault(false)
            }
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    scope.launch {
                        offer =
                            withContext(Dispatchers.IO) {
                                runCatching { UserSpaceAdminOffer.shouldOffer(context) }.getOrDefault(false)
                            }
                    }
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (!offer || declined) return

    PdCard(modifier = modifier, title = stringResource(R.string.user_admin_title)) {
        Text(
            stringResource(R.string.user_admin_sentence),
            style = MaterialTheme.typography.bodySmall,
        )
        PdActionFlow {
            PdPrimaryButton(
                label = stringResource(R.string.user_admin_action),
                onClick = {
                    runCatching { context.startActivity(UserSpaceAdminOffer.activationIntent(context)) }
                },
            )
            TextAction(label = stringResource(R.string.user_admin_later)) { declined = true }
        }
        Text(
            stringResource(R.string.user_admin_active_note),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
