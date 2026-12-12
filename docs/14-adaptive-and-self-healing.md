# 14 — Adaptive controls, transparency and self-healing (§25)

A parental-control product that only tightens is a product a family abandons. Phase 19 adds
the three things that keep it usable across years: controls that can be relaxed for an hour
or a night, rules the child can read in their own language, and machinery that puts the
phone back the way the family set it after an OEM update quietly changed it.

Nothing here invents a new authority. Every control is either a signed-policy field the
phone already reads, a command the server already authorises, or a read-back of state the
Device Owner already wrote.

## 25.1 Adaptive controls

### New-app quarantine

A Device Owner phone suspends an app that arrives after provisioning and says so, instead of
letting it run unsupervised or blocking it without explanation.

- The rule is `device_owner.quarantine` (`enabled`, `approved[]`). **Absent means on** —
  the safe direction for a new restriction is to keep holding unknown apps — and the portal
  checkbox is the only way to turn it off.
- The phone skips the apps a phone cannot work without: the launcher, the keyboard, the
  dialer, system packages, and itself (`apps/PhoneRoles.kt`). An app the policy already
  names in a limit counts as approved, because a parent who wrote a budget has made a
  decision about that app.
- Approval arrives as a published policy (`quarantine.approved`), never as a live command:
  the release of a suspension is worth the same signature the restriction had. The portal's
  approve button on the limits page republishes with that package appended
  (`portal/src/routes/policy.js`), inside the same optimistic-lock publish every other edit
  uses.
- The phone re-checks its own suspensions on every start and after every policy
  (`QuarantineController.reconcile`), because a suspension outlives the process that set it.

### Time-boxed overrides (`override_allow`)

A parent can allow one blocked app for a bounded window — the school-research case.

- The window is stored on the phone (`data/OverrideStore.kt`, `OverrideWindow`), so it
  survives a reboot and closes without a network round trip.
- The command's TTL *is* the window: `commandTtlSeconds("override_allow", …)` returns
  `minutes × 60`, capped at the backend's pause ceiling, so a payload and a lifetime cannot
  disagree about how long "an hour" is.
- An override is not a bonus: it adds nothing to today's usage, and it releases the app from
  quarantine at the same time, because "you may use this for an hour" and "this is waiting
  for approval" cannot both be true.

### Scheduled camera pause

The camera can be switched off for the whole of bedtime.

- One switch, `device_owner.camera.disabled_during_bedtime`, not a second window. A phone
  has one night; two schedules that can disagree about when it starts is how a camera works
  at 2am on a phone whose rules said otherwise.
- With no bedtime the switch does nothing, and the portal says so beside the checkbox rather
  than pretending to save a control that cannot act.
- It is applied when the policy lands and at each bedtime boundary the existing
  `DeviceOwnerScheduleCoordinator` already schedules, so it opens without a network round
  trip, and it is released in the offboarding step that runs before `clearDeviceOwnerApp()`
  (`CameraPause.release`) — after that call nothing can turn it back on.
- A phone that will not report the switch back records `CAMERA_BEDTIME_UNSUPPORTED`; it does
  not fail the rest of the policy over one control.

### Trust-level presets

Four named levels — guided, balanced, autonomous, graduated — in
`portal/src/lib/trust-presets.js`. Each is a set of field changes over an existing policy,
previewed before publishing: raising or lowering a level never silently drops a control
that the level does not mention, and the diff is shown as sentences. A level is a
*starting point for a publish*, not stored server-side state; the signed policy remains the
only truth about what the phone enforces.

## 25.2 Transparency and portal safety

- **Friendly system copy.** The Device Owner sets an organisation name, a short support
  sentence, and the lock-screen line (`admin/FamilyIdentity.kt`), with lengths checked
  against the platform's own caps before Android truncates them mid-word.
- **Rule-change notices.** When a new signed policy is applied, `PolicyChangeSummary`
  compares it with the *stored body* — what the phone was actually enforcing — and
  `PolicyChangeWording` turns the differences into at most four sentences naming a time or
  an app ("Bedtime is now 21:30–07:00"). An unchanged rule produces no notice at all,
  because restating it reads as a change.
- **ICE lock screen and Lost Mode.** The contact comes from the signed policy, never from a
  command payload. Lost Mode swaps the lock-screen line, calls `lockNow()`, and records
  `LOST_MODE_ENGAGED`/`LOST_MODE_CLEARED` in the child's receipt; the everyday line is not
  written back over a lost-mode message while it is engaged.
- **Pre-publish policy safety linter.** `portal/src/lib/policy-linter.js` refuses or warns
  about combinations that would lock a parent out of their own phone — blocking unknown
  sources while automatic updates are off, a factory-reset block with no FRP account, a
  lock-task allowlist naming nothing. It runs before signing, so the phone never receives a
  policy the portal would have to apologise for.

## 25.3 Self-healing

- **Daily policy drift reconciler.** `PolicyDrift` compares the desired state (from the same
  `DeviceOwnerDecision`/`WifiGuardrails` functions the applier uses) with the live DPM state
  on a daily worker, and heals by re-applying the signed policy — one implementation, so the
  reconciler cannot drift from the applier. The comparison is one-directional: a missing
  restriction is drift, an extra one may belong to another administrator and is left alone.
  A heal writes `POLICY_DRIFT_HEALED` with the field names; a failed heal writes
  `POLICY_DRIFT_HEAL_FAILED` and retries on the worker's own backoff.
- **Last-gasp sync.** `ACTION_BATTERY_LOW` triggers one more sync, rate-limited to ten
  minutes, so a phone that goes flat is not indistinguishable from one switched off on
  purpose.
- **Clock resilience.** `TrustedClock` already refuses to let a moved clock create a false
  budget penalty; the pause and override deadlines are measured against it.

## 25.4 Deliberately not built here

- **User-consented remote bugreport archives.** `dpm.requestBugreport()` produces a zip the
  parent cannot read without a delivery path, and this deployment has no storage bucket.
  Adding one is a new Class-D data path with its own retention and read-audit gates, so the
  archive is deferred rather than half-delivered. The diagnostics that exist today are the
  receipt events, the capability report and the status page.
- **Graduation archive export.** The `graduated` trust level exists and publishes; the
  end-of-life SAF export of the final `UnenrollReport` and policy history waits for the
  offboarding revision that defines what a graduated phone keeps.
- **Storage-pressure cache purge.** Purging under 10% free is a destructive maintenance
  action whose benefit is small (this app's cache is bounded by the update and backup
  scratch files), and the failure mode — a purge during an in-flight backup — costs a
  parent their backup. It is a follow-up with its own guard, not a line in this one.
- **Extra hardware capability keys** (`sdk_int`, `manufacturer`, `supports_2g_toggle`, …).
  The portal has nothing to hide with them: there is no 2G or USB-signalling toggle in this
  product, and `form_factor`, `telephony_capabilities` and `attestation_posture` already
  carry every distinction the pages branch on. Reporting keys nothing renders would be data
  collected for its own sake.

## 25.5 What is verified, and what needs a handset

Unit and portal gates cover every decision above: `QuarantineTest`, `OverrideWindowTest`,
`PolicyChangeSummaryTest`, `PolicyDriftTest`, `CameraPauseTest`, `FamilyIdentityTest`,
`BatteryLowTest`, plus `portal/test/policy-linter.test.mjs`, `trust-presets.test.mjs`,
`policy-editor.test.mjs` and pgTAP `64`. Three things can only be confirmed on a provisioned
phone: that a real `PACKAGE_ADDED` is suspended and released, that `setCameraDisabled` reads
back on the family's handset, and that an OEM update is healed rather than merely detected.
The bench items belong to W11-03.
