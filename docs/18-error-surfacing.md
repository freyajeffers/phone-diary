# Errors on screen: the dialog rule

Written for `t_a2f61fc8` (surface errors as dialogs where appropriate), and applied by the
shared `PdErrorDialog` in `android/core-ui/.../ui/PdError.kt`.

## The rule

**A blocking failure is a dialog. A field mistake is inline text.**

| What happened | Where it goes | Why |
|---|---|---|
| Pairing refused, recovery refused, re-pair refused | Dialog, one sentence, one action | The attempt is over and nothing else on the screen can be pressed until the person has read it. |
| A sync or check-in refused, a save failed | Dialog, one sentence, one action | Same: the action the person took did not happen, and a line under the button is read as a hint rather than as the answer. |
| The code field is the wrong length, or holds a character that cannot be in a code | Inline, under the field | The person is still typing. The sentence names the position to fix, and a dialog on every keystroke would have to be dismissed before the fix. |
| A scanned square was refused before anything was sent | Inline, under the field | The code was not spent and the field is where the correction happens. |
| Progress ("Working…", "Saving…") | Inline | It is not an error, and a dialog for it would block the controls the person needs (Cancel). |
| Success | Inline | The screen the person is returned to shows it; a dialog for good news is one more tap. |

Two tests hold the line: a blocking failure is never only a line of text, and a field
problem never becomes a dialog.

## The dialog

`PdErrorDialog(sentence, onDismiss, actionLabel = null, onAction = null)`

- **One sentence.** It is the `ErrorText` sentence for the failure, unchanged. This is not
  the place to invent copy: `ErrorText` already maps each `ApiError`/`RecoveryRefusal` to a
  sentence with an action in it ("That code has expired. Codes last 15 minutes — ask the
  parent for a fresh one."), and `ErrorTextTest` fails if one leaks a `PT…` code, a
  `SCREAMING_CONSTANT`, or duplicates another's sentence.
- **One action.** The acknowledgement (`OK`, the default) dismisses. When the failure is
  retryable the action is `Retry` and the sentence says so; the caller's `onAction` runs the
  same attempt again. [pairFailure] is the one decision of which it is, and [isRetryable]
  is the rule: a rate limit, an unclassified server answer or a transport failure can be
  retried with the same code; a refused code, a refused session and a conflict cannot,
  because the sentence names a *different* code (or a parent's page) as the next step, and
  presenting a refused refresh token again is what trips reuse detection.
- **Accessible by construction.**
  - `AlertDialog` is a modal window: focus moves into it when it opens and returns to the
    control that opened it when it closes, so nothing behind it can be reached while it is
    up, and nothing is trapped after it is dismissed.
  - The sentence is a live region at the tone's politeness (`pdLiveRegion(PdBadgeTone.Bad)`
    → assertive), so TalkBack announces it even though focus lands on the dialog rather
    than on the text.
  - The dismiss action is a labelled `TextAction` (`OK` / `Retry`), which carries the 48dp
    floor; the platform back gesture and a tap outside also dismiss it.
  - It is a `secureDialogProperties()` window with `SecureDialogWindow()` inside, like
    every other dialog in the app: a dialog is a second window, and the activity's
    defences do not reach it.

## Where it is applied

| Screen | Blocking failure → dialog | Field mistake → inline |
|---|---|---|
| Pairing (`OnboardingScreen`, Pair tab) | A refused pairing (`PairState.Failed`) | The code field's diagnosis and a refused scan |
| Recovery (same screen, Recover tab) | A refused recovery (`PairState.Failed`) | The same field |
| Re-pair (same screen, a phone that still holds an enrollment) | A refused re-pair (`PairState.Failed`) | The same field |
| Device settings (`PairedScreen`) | A failed rename (`DeviceNameCard`) and a refused check-in (`SyncNowSection`) | The name field's own empty state |

The three pairing flows are one dialog rather than three, because they share this screen
and share `PairState`: `PdErrorDialog` is drawn from `pairFailure(state, code)`, so a later
change to the rule reaches all three at once.

Dismissing a dialog returns the screen to the state it was in before the attempt: the
failure is cleared from `PairState` (back to `Idle`) so the same code can be corrected and
sent again, and the code stays in the field. The dialog's payload is ordinary composition
state (`remember`), the same lifetime as the message it replaced, so nothing is restored
after state loss and re-shown over a screen it no longer describes.

The portal's own error surfaces are out of scope here: this is the Android app. The
diary's error sentences are plain text in a plain window either way, and no part of this
rule depends on JavaScript.

## What is deliberately not a dialog

- The `unreadableEnrollment` callout on the setup screen: standing state, not an answer to
  an action.
- The status banner on the paired screen (`SyncProblem.sentence`): it is the page's `h1`,
  and it describes a state that persists, not a failure of the last tap.
- The transfer screen's notice line (`BackupNoticeLine`): it carries progress, success and
  failure in one live region, and its failure case is the one place where a line is still
  correct because the screen's controls stay usable afterwards. Moving a diary is a
  separate flow from the four screens above; the rule for a refusal that stops them is the
  same and is already met by the live region's assertive tone.
