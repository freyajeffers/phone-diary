# Licence classification

`license-audit.mjs` is the gate; these three files are the policy it applies. Nothing here
is generated: every entry is a decision someone made about a licence, which is why an
unlisted dependency is a failure rather than a default.

| File | What it answers |
| --- | --- |
| `policy.json` | Which licences may ship, which may only be used by tooling, which are refused, and which coordinates are proprietary by name. |
| `android-dependencies.json` | For each `group:artifact` a module declares: its licence expression, and whether it is distributed in the APK. |
| `portal-packages.json` | For each npm package in `portal/package-lock.json`: its licence expression, and whether the portal reaches it at runtime. |
| `gpl-3.0.sha256` | The digest of the FSF's GPL-3.0 text. `LICENSE` must hash to it; an edited licence document is not that licence. |

## Adding a dependency

1. Add it to the build file / `portal/package.json` as usual.
2. Run `node tools/licensing/license-audit.mjs`. It will tell you the coordinate is
   unclassified before it tells you anything else.
3. Add one entry to the matching catalogue:

   ```json
   "androidx.window:window": { "license": "Apache-2.0", "ships": true, "notice": "The Android Open Source Project" }
   ```

   `ships` is not a guess: the audit compares it against how the module declares the
   dependency (`implementation`/`api`/`runtimeOnly` ship; `testImplementation`,
   `androidTestImplementation`, `ksp` and `compileOnly` do not) and against
   `dev` in the portal lockfile. If the two disagree the gate fails, so a dependency that
   moves from test to production has to be re-classified deliberately.
4. If it ships and its licence requires attribution, add `notice` (the exact string
   `NOTICE` must contain) and write that section of [NOTICE](../../NOTICE). Apache-2.0's
   requirement is a copy of the licence and any upstream `NOTICE`; MIT/BSD-style
   licences require the copyright line and the permission text — SQLCipher's Community
   Edition is the strictest here and asks for a user-accessible location, which is why the
   app renders the file from the "Licences and attribution" card on the child's home
   screen.
5. If a licence is not in `policy.json` at all, decide deliberately: add it to
   `distributed`, to `toolingOnly` (tests and build only), or to `incompatible` with a
   comment saying why. The audit refuses an unknown identifier rather than assuming it is
   fine, and that includes a typo.

## Why the lists are explicit rather than computed

A resolver can report the licence of what it resolved, and the release gate does check the
built APK for GMS classes. Neither answers the question this gate exists for: *did a human
look at this licence and decide it may ship?* An automated "all licences are fine" check
passes the day someone adds a library under a licence nobody read.

The split between `distributed` and `toolingOnly` is the part that needs judgement.
EPL-1.0 (JUnit 4) and GPL-2.0-only cannot be combined into a GPL-3.0-or-later work, but a
test runner is not part of the work. GPL-2.0-only is therefore accepted for a
`testImplementation` and refused for an `implementation` — same licence, different answer,
because the question is what reaches the phone.

## What the gate cannot see

- **Transitive licences of transitives.** The catalogue classifies declared coordinates;
  a transitive artifact's licence is not read. The proprietary check does run over every
  component in `android/gradle/verification-metadata.xml`, and that file is generated from
  the resolved graph, so a GMS or Firebase artifact anywhere in the build is caught even
  when nothing declares it.
- **What a tarball actually contains.** The portal cross-check reads the installed
  package's own `license` field when `node_modules` agrees with the lockfile; it does not
  read the licence file inside every artifact.
- **The APK's contents.** A class copied in by hand, or a font or image with its own
  terms, is invisible here. `docs/08-release-engineering.md` §20.7 item 4 is the APK-level
  scan for that.
- **Whether an attribution is *true*.** The audit checks that `NOTICE` names each
  attribution-bearing component and that the shipped copy matches it; it cannot check that
  the sentence beside the name is the right one. That is what review is for.

## Self-tests

`node --test tools/licensing/test_license_audit.mjs` builds a small repository that
passes, then rebuilds it broken in one way per rule — a Firebase artifact in the
verification metadata, a GPL-2.0-only library that ships, an SPDX expression that cannot
be satisfied, a catalogue that disagrees with how a dependency is declared, a tampered
`LICENSE`, a `NOTICE` missing an attribution, a shipped notice that drifted, a bare import
in an Edge Function, an unknown licence identifier. A rule without a case that makes it
fail is a rule nobody has proved.
