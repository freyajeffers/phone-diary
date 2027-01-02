package com.jeffers.phonediary

import org.junit.Assert.assertTrue
import org.junit.Test

class CallLogConsentCopyTest {
    @Test
    fun `call log disclosure names its purpose data and opt in choice in both locales`() {
        val expectations =
            mapOf(
                "values/strings.xml" to
                    listOf(
                        "family policy",
                        "phone numbers",
                        "contact names",
                        "call types",
                        "durations",
                        "opt in",
                        "opt out",
                    ),
                "values-es/strings.xml" to
                    listOf(
                        "política familiar",
                        "números de teléfono",
                        "nombres de contactos",
                        "tipos de llamada",
                        "duraciones",
                        "aceptas",
                        "retirar",
                    ),
            )

        expectations.forEach { (relativePath, phrases) ->
            val xml = moduleResFile("app", relativePath).readText()
            assertTrue("$relativePath must define the call-log label", xml.contains("consent_call_log_label"))
            val description =
                Regex("<string name=\"consent_call_log_description\">(.*?)</string>")
                    .find(xml)
                    ?.groupValues
                    ?.get(1)
                    .orEmpty()
            assertTrue("$relativePath must define the call-log description", description.isNotBlank())
            phrases.forEach { phrase ->
                assertTrue("$relativePath call-log copy must include '$phrase'", description.contains(phrase))
            }
        }
    }
}
