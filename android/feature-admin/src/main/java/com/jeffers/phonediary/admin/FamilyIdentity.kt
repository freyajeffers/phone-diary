package com.jeffers.phonediary.admin

import com.jeffers.phonediary.data.ManagedDevicePolicy

/**
 * The words Android shows about this app when it is the phone's manager.
 *
 * A managed phone normally talks like a corporate laptop: "your IT administrator" in a
 * system dialog, an organisation name in Settings, a support message nobody wrote. This is
 * a family phone, and the person reading those words is a child. The strings are held here,
 * apart from the platform calls, so their wording is testable and their length is checked
 * before the platform truncates them silently.
 *
 * Nothing here is content: an organisation name, a support sentence, and — on the lock
 * screen — one contact a finder may call. The contact is the one thing a parent writes,
 * and it is capped on the way in (`MAX_ICE_CONTACT_LENGTH`) and again on the way out.
 */
object FamilyIdentity {
    const val ORGANIZATION = "Phone Diary — Family"

    const val SUPPORT_MESSAGE =
        "A parent set this phone up with Phone Diary. What is recorded, and the family's rules, are on the Phone Diary screen."

    /** Cap the platform applies to short support messages; longer text is cut mid-word. */
    const val SUPPORT_MESSAGE_LIMIT = 200

    private const val LOCK_SCREEN_PREFIX = "This phone belongs to a family using Phone Diary."

    /**
     * The ordinary lock-screen line, with the family's contact when there is one.
     *
     * A missing contact is not an empty sentence: the line still says the phone is a
     * family phone, so a finder knows to look for a way to call, rather than reading a
     * blank strip where a name would be.
     */
    fun lockScreen(iceContact: String?): String {
        val contact = boundedContact(iceContact)
        return if (contact == null) {
            LOCK_SCREEN_PREFIX
        } else {
            "$LOCK_SCREEN_PREFIX If found, please call $contact."
        }
    }

    /**
     * What the lock screen says while the phone is reported lost.
     *
     * It is deliberately different from the everyday line: the point of Lost Mode is that a
     * person holding the phone is told what to do, not that the family is reminded to call
     * themselves. Without a contact it still asks the finder to leave the phone alone.
     */
    fun lostScreen(iceContact: String?): String {
        val contact = boundedContact(iceContact)
        return if (contact == null) {
            "This phone is lost. Please take it to a police station or leave it where it was found; a parent is looking for it."
        } else {
            "This phone is lost. Please call $contact; a parent is looking for it."
        }
    }

    /** Whitespace collapsed and the length capped, so a pasted address cannot fill the screen. */
    fun boundedContact(iceContact: String?): String? {
        val collapsed =
            iceContact
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: return null
        return collapsed.take(ManagedDevicePolicy.MAX_ICE_CONTACT_LENGTH)
    }

    /** The support message as the platform will store it. */
    fun supportMessage(): String = SUPPORT_MESSAGE.take(SUPPORT_MESSAGE_LIMIT)
}
