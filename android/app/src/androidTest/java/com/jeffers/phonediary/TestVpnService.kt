package com.jeffers.phonediary

import android.net.VpnService

/** No-op VPN provider used only to exercise Device Owner state transitions on Waydroid. */
class TestVpnService : VpnService()
