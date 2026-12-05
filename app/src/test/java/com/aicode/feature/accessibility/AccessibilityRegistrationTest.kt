package com.aicode.feature.accessibility

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class AccessibilityRegistrationTest {
    private val main = listOf(File("src/main"), File("app/src/main")).first { File(it, "AndroidManifest.xml").isFile }
    private val androidNamespace = "http://schemas.android.com/apk/res/android"
    private val manifest = parse(File(main, "AndroidManifest.xml"))
    private val service = manifest.elements("service").single {
        it.attr("name") == "com.aicode.feature.accessibility.AjiuAccessibilityService"
    }

    @Test fun systemCanDiscoverAndBindOnlyWithTheSystemPermission() {
        val bindPermission = "android.permission.BIND_ACCESSIBILITY_SERVICE"
        assertEquals("true", service.attr("exported"))
        assertEquals(bindPermission, service.attr("permission"))
        assertFalse(manifest.elements("uses-permission").any { it.attr("name") in setOf(
            bindPermission, "android.permission.WRITE_SECURE_SETTINGS"
        ) })
        val filter = service.elements("intent-filter").single()
        assertEquals("android.accessibilityservice.AccessibilityService", filter.elements("action").single().attr("name"))
        assertEquals("@string/app_name", service.attr("label"))
    }

    @Test fun declaredConfigurationRequestsNoEventsOrDeviceControl() {
        val metadata = service.elements("meta-data").single { it.attr("name") == "android.accessibilityservice" }
        val resourcePath = metadata.attr("resource").removePrefix("@")
        val config = parse(File(main, "res/$resourcePath.xml"))
        assertEquals("accessibility-service", config.tagName)
        assertEquals("feedbackGeneric", config.attr("accessibilityFeedbackType"))
        assertFalse(config.hasAttributeNS(androidNamespace, "accessibilityEventTypes"))
        assertFalse(config.hasAttributeNS(androidNamespace, "accessibilityFlags"))
        for (index in 0 until config.attributes.length) {
            val attr = config.attributes.item(index)
            if (attr.namespaceURI == androidNamespace && attr.localName.startsWith("can")) {
                assertEquals(attr.localName, "false", attr.nodeValue)
            }
        }
        val description = config.attr("description")
        assertTrue(description.startsWith("@string/"))
        for (locale in listOf("values", "values-en")) {
            val strings = parse(File(main, "res/$locale/strings_accessibility.xml"))
            val text = strings.elements("string").single { it.getAttribute("name") == description.removePrefix("@string/") }
            assertTrue("Empty system description in $locale", text.textContent.isNotBlank())
        }
    }

    private fun parse(file: File): Element = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(file).documentElement

    private fun Element.elements(tag: String): List<Element> = getElementsByTagName(tag).let { nodes ->
        List(nodes.length) { nodes.item(it) as Element }
    }

    private fun Element.attr(name: String): String = getAttributeNS(androidNamespace, name)
}
