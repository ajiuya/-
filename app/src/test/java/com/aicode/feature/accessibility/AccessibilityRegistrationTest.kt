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

    @Test fun declaredConfigurationOnlyRequestsScopedUiTestCapabilities() {
        val metadata = service.elements("meta-data").single { it.attr("name") == "android.accessibilityservice" }
        val resourcePath = metadata.attr("resource").removePrefix("@")
        val config = parse(File(main, "res/$resourcePath.xml"))
        assertEquals("accessibility-service", config.tagName)
        assertEquals("feedbackGeneric", config.attr("accessibilityFeedbackType"))
        assertEquals(setOf(
            "typeWindowStateChanged", "typeWindowsChanged", "typeWindowContentChanged", "typeViewTextChanged",
            "typeViewScrolled", "typeViewClicked", "typeViewSelected", "typeViewFocused", "typeViewTextSelectionChanged",
        ), config.attr("accessibilityEventTypes").split('|').toSet())
        assertEquals(setOf("flagReportViewIds", "flagRetrieveInteractiveWindows", "flagIncludeNotImportantViews"),
            config.attr("accessibilityFlags").split('|').toSet())
        assertEquals("0", config.attr("notificationTimeout"))
        assertEquals("true", config.attr("canRetrieveWindowContent"))
        assertEquals("true", config.attr("canTakeScreenshot"))
        assertEquals("false", config.attr("canPerformGestures"))
        for (index in 0 until config.attributes.length) {
            val attr = config.attributes.item(index)
            if (attr.namespaceURI == androidNamespace && attr.localName.startsWith("can")) {
                assertEquals(attr.localName, if (attr.localName in setOf("canRetrieveWindowContent", "canTakeScreenshot")) {
                    "true"
                } else "false", attr.nodeValue)
            }
        }
        val description = config.attr("description")
        assertTrue(description.startsWith("@string/"))
        for (locale in listOf("values", "values-en")) {
            val strings = parse(File(main, "res/$locale/strings_accessibility.xml"))
            val text = strings.elements("string").single { it.getAttribute("name") == description.removePrefix("@string/") }
            assertTrue("Empty system description in $locale", text.textContent.isNotBlank())
            assertTrue("AI disclosure missing in $locale", text.textContent.contains("AI"))
            assertTrue("Default no-collection disclosure missing in $locale", text.textContent.contains(
                if (locale == "values") "默认不读取或采集" else "No UI is read or collected by default"
            ))
        }
    }

    @Test fun oneExistingServiceOnlyInvalidatesEventsAndNeverActivatesCollection() {
        assertEquals(1, manifest.elements("service").count { candidate ->
            candidate.elements("action").any { it.attr("name") == "android.accessibilityservice.AccessibilityService" }
        })
        val source = File(main, "java/com/aicode/feature/accessibility/AjiuAccessibilityService.kt").readText()
        assertTrue(source.contains("@AndroidEntryPoint"))
        assertTrue(source.contains("uiBridge.attach(this)"))
        assertTrue(source.contains("uiBridge.interrupt(this)"))
        assertTrue(source.contains("uiBridge.detach(this)"))
        assertFalse(source.contains(".activate("))
        assertFalse(source.contains("rootInActiveWindow"))
        assertFalse(source.contains(".windows"))
        val callback = source.substringAfter("override fun onAccessibilityEvent(").substringBefore("override fun onInterrupt(")
        assertTrue(callback.contains("uiBridge.invalidate(this)"))
        assertFalse(Regex("event\\s*\\.").containsMatchIn(callback))
    }

    private fun parse(file: File): Element = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(file).documentElement

    private fun Element.elements(tag: String): List<Element> = getElementsByTagName(tag).let { nodes ->
        List(nodes.length) { nodes.item(it) as Element }
    }

    private fun Element.attr(name: String): String = getAttributeNS(androidNamespace, name)
}
