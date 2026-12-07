package com.jeffers.phonediary.admin

import android.app.Activity
import android.os.Bundle
import com.jeffers.phonediary.security.SecureWindow

class PolicyComplianceActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Provisioning hands the phone a management role and can show a QR: no overlays,
        // no obscured touches, and no screenshots of the secret on screen.
        SecureWindow.apply(this, secure = true)
        setResult(RESULT_OK)
        finish()
    }
}
