// @ts-check
// The Device Owner page.

import { escapeHtml } from "../lib/format.js";
import { deviceNavigation } from "./frame.js";

/**
 * How a parent gets a phone the app can actually hold on to.
 *
 * Without Device Owner, "time limits" are an accessibility service anybody can switch off,
 * and the app can only say so. Provisioning is the one operation that changes that — and it
 * costs a factory reset, so the page has to say what will be lost and what will be gained
 * before it says how.
 */
export function deviceOwnerPage({ device, family, email, isOwner }) {
  if (isOwner) {
    return `<h1>Managed phone · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "status")}
<div class="notice ok" role="status">
  <p><strong>This phone is managed by Phone Diary.</strong></p>
  <p class="meta">If the accessibility service is switched off, the app turns it back on and
  records that it did — the child sees the entry in their own list.</p>
</div>
<p>To stop managing this phone, use the remote offboarding action below. It preserves the diary,
restores only settings Phone Diary recorded, and waits for the phone to check in before removing
Device Owner management.</p>
<p><a class="button" href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}#unenroll">Stop managing this phone</a></p>
<p><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}">Back to the phone</a></p>`;
  }

  const command = "adb shell dpm set-device-owner com.jeffers.phonediary/.admin.PhoneDiaryAdmin";
  return `<h1>Make limits enforceable · ${escapeHtml(device.nickname)}</h1>
${deviceNavigation(family, device, "status")}
<p class="lede">This phone has not reported that it is managed. Until it does, anyone holding it
can switch time limits off in Settings, and the app can only tell you that it happened.
Managing the phone lets the app switch them back on.</p>

<h2>What it costs, before the steps</h2>
<ul>
  <li><strong>A factory reset.</strong> Android only accepts a Device Owner on a phone with no
  accounts, so this has to happen during setup — not on a phone already in use.</li>
  <li><strong>The phone becomes managed.</strong> This app can block its own uninstall and
  re-enable the accessibility service. It cannot see anything new: the diary is unchanged.</li>
  <li><strong>Undoing it needs the same care.</strong> Removing a Device Owner is the same
  command plus <code>--remove</code>, or another factory reset.</li>
</ul>

<h2>What to do</h2>
<ol>
  <li>Move anything off the phone you want to keep — photos, messages, downloads.</li>
  <li>Set the phone up from a factory reset, and <strong>skip adding a Google account</strong>
  when it offers.</li>
  <li>Turn on Developer options (tap Build number seven times) and USB debugging.</li>
  <li>Connect it to a computer with the Android tools and run:</li>
</ol>
<pre class="command" tabindex="0"><code>${escapeHtml(command)}</code></pre>
<p class="meta">It should answer <code>Success: Device owner set to package
com.jeffers.phonediary</code>. If it answers that the phone already has accounts, start again
at the reset.</p>
<ol start="5">
  <li>Install Phone Diary and pair it with a code from the family page.</li>
</ol>

<div class="notice warn">
  <p><strong>This page cannot tell whether it worked.</strong> Once the phone checks in, its
  page says <em>managed by Phone Diary</em> — until then the only evidence is the command's own
  answer.</p>
</div>

<p><a href="/f/${escapeHtml(family.id)}/devices/${escapeHtml(device.id)}">Back to the phone</a></p>`;
}
