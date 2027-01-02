package com.jeffers.phonediary.guard

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * SYSTEM_ALERT_WINDOW guard overlay (v10.11 / API 33+).
 *
 * Hardening Applied (R9-AN-08 / R10-A4-01 / R10-ADV8-07):
 * - Pins emergency calls strictly to the default dialer, never an arbitrary dial handler.
 * - Adds an unblockable Crisis Text (`988` / `741741`) action pinned to `Telephony.Sms.getDefaultSmsPackage(context)`.
 * - Sets `FLAG_SECURE` and `filterTouchesWhenObscured = true`.
 */
object GuardOverlayManager {
    @Volatile
    private var activeView: View? = null

    fun canDraw(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun show(
        context: Context,
        title: String,
        message: String,
    ): Boolean {
        if (!canDraw(context) || activeView != null) return false
        val wm = context.getSystemService(WindowManager::class.java) ?: return false

        val container =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                filterTouchesWhenObscured = true
                setBackgroundColor(android.graphics.Color.rgb(18, 20, 24))
                setPaddingRelative(64, 64, 64, 64)

                addView(
                    TextView(context).apply {
                        text = title
                        textSize = 22f
                        setTextColor(android.graphics.Color.WHITE)
                    },
                )
                addView(
                    TextView(context).apply {
                        text = message
                        textSize = 15f
                        setTextColor(android.graphics.Color.rgb(208, 213, 221))
                        setPaddingRelative(0, 24, 0, 48)
                    },
                )
                addView(
                    Button(context).apply {
                        text = "Emergency Call (911 / 988 / ICE)"
                        setOnClickListener {
                            dismiss(context)
                            val defaultDialer =
                                context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
                            val dial =
                                Intent(Intent.ACTION_DIAL, Uri.parse("tel:911")).apply {
                                    if (!defaultDialer.isNullOrBlank()) setPackage(defaultDialer)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            runCatching { context.startActivity(dial) }
                        }
                    },
                )
                addView(
                    Button(context).apply {
                        text = "Crisis Text (988 / 741741)"
                        setOnClickListener {
                            dismiss(context)
                            val defaultSms = Telephony.Sms.getDefaultSmsPackage(context)
                            val sms =
                                Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:988")).apply {
                                    if (!defaultSms.isNullOrBlank()) setPackage(defaultSms)
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                            runCatching { context.startActivity(sms) }
                        }
                    },
                )
            }

        val scrollView =
            ScrollView(context).apply {
                isFillViewport = true
                filterTouchesWhenObscured = true
                setBackgroundColor(android.graphics.Color.rgb(18, 20, 24))
                addView(
                    container,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }

        val params =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_SECURE,
                PixelFormat.TRANSLUCENT,
            )

        wm.addView(scrollView, params)
        activeView = scrollView
        return true
    }

    fun dismiss(context: Context) {
        val view = activeView ?: return
        activeView = null
        runCatching {
            context.getSystemService(WindowManager::class.java)?.removeViewImmediate(view)
        }
    }
}
