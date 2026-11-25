package com.jeffers.phonediary.admin

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context

/**
 * The device-administration half, used only when a family chooses to make this app the
 * phone's Device Owner.
 *
 * Why it exists: the accessibility service is the thing that enforces time limits, and any
 * app can be switched off in Settings in two taps. A Device Owner is the only Android role
 * that may write `Settings.Secure.ACCESSIBILITY_ENABLED`, so it is the only way this product
 * can put the switch back — see [DeviceOwnerGuard].
 *
 * What it deliberately does not do: nothing is requested unless the app *is* the owner, and
 * becoming one requires provisioning a fresh device (a factory reset), which is a decision a
 * parent makes once, knowingly. A normal install never asks for device-admin rights.
 */
class PhoneDiaryAdmin : DeviceAdminReceiver() {
    companion object {
        fun component(context: Context): ComponentName =
            ComponentName(context, PhoneDiaryAdmin::class.java)
    }
}
