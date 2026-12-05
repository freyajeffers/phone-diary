package com.jeffers.phonediary.consent

/**
 * Collection is opt-in per category. Accepting the disclosure explains the choice but does not
 * silently enable recording; the child must choose Enable collection for each requested category.
 */
internal object ConsentDefaults {
    const val CATEGORY_OPTED_IN_BY_DEFAULT = false
}
