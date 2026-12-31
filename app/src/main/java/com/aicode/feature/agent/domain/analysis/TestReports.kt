package com.aicode.feature.agent.domain.analysis

import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.Locator
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal abstract class ProjectXmlHandler : DefaultHandler() {
    private var locator: Locator? = null
    private var elements = 0
    private var depth = 0
    lateinit var checkpoint: () -> Unit
    val line get() = locator?.lineNumber ?: 0
    override fun setDocumentLocator(locator: Locator) { this.locator = locator }
    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException("External entity")
    final override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
        if (++elements > 100_000 || ++depth > 96 || attributes.length > 512) throw AnalysisLimit()
        if (elements % 128 == 0) checkpoint()
        start(qName, attributes)
    }
    final override fun endElement(uri: String?, localName: String?, qName: String) {
        end(qName)
        depth--
    }
    abstract fun start(tag: String, attrs: Attributes)
    open fun end(tag: String) = Unit
}

internal fun parseProjectXml(text: String, checkpoint: () -> Unit, handler: ProjectXmlHandler) {
    checkpoint()
    if ("<!DOCTYPE" in text || "<!ENTITY" in text) throw AnalysisInput()
    handler.checkpoint = checkpoint
    try {
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = false; isValidating = false }.newSAXParser()
        parser.parse(InputSource(StringReader(text.removePrefix("\uFEFF"))), handler)
    } catch (_: SAXException) {
        throw AnalysisInput()
    }
}

private data class TestCase(
    val path: String, val line: Int, val className: String, val name: String,
    var status: String = "passed", var message: String? = null, var location: String? = null,
)
private data class SuiteTotals(val name: String, val expected: Map<String, Int>, val before: Map<String, Int>)
private val sourceLocation = Regex("""\(([\w.$-]+\.(?:java|kt|kts)):(\d{1,9})\)""")

internal class TestReports(private val page: AnalysisPage, private val checkpoint: () -> Unit) {
    private val cases = mutableListOf<TestCase>()
    private var reports = 0
    private var inconsistentReports = 0
    private var textLeft = 2_000_000
    private val counts = linkedMapOf("failed" to 0, "error" to 0, "skipped" to 0, "passed" to 0)

    fun accept(path: String, text: String) {
        val parsed = mutableListOf<TestCase>()
        var root = false
        val suites = ArrayDeque<SuiteTotals>()
        val totals = mutableMapOf("tests" to 0, "failures" to 0, "errors" to 0, "skipped" to 0)
        var inconsistent = false
        var current: TestCase? = null
        var trace: StringBuilder? = null
        var remaining = textLeft
        parseProjectXml(text, checkpoint, object : ProjectXmlHandler() {
            override fun start(tag: String, attrs: Attributes) {
                if (!root && tag != "testsuites" && tag != "testsuite") throw AnalysisInput()
                root = true
                when (tag) {
                    "testsuite", "testsuites" -> {
                        val expected = buildMap {
                            for (key in totals.keys) {
                                val value = attrs.getValue(key) ?: continue
                                val count = value.toIntOrNull()
                                if (count == null || count < 0) inconsistent = true else put(key, count)
                            }
                        }
                        suites.addLast(SuiteTotals(attrs.getValue("name").orEmpty().summary(), expected, totals.toMap()))
                    }
                    "testcase" -> {
                        if (current != null || cases.size + parsed.size >= 30_000) throw AnalysisLimit()
                        val name = attrs.getValue("name")?.summary() ?: throw AnalysisInput()
                        val cls = attrs.getValue("classname")?.summary() ?: suites.lastOrNull()?.name.orEmpty()
                        remaining -= name.length + cls.length
                        current = TestCase(path, line, cls, name)
                    }
                    "failure", "error", "skipped" -> {
                        val test = current ?: run { inconsistent = true; return }
                        if (test.status != "passed" && tag == "skipped") { inconsistent = true; return }
                        test.status = if (tag == "failure") "failed" else tag
                        test.message = (attrs.getValue("message") ?: attrs.getValue("type"))?.summary()
                        trace = StringBuilder()
                    }
                }
            }
            override fun characters(chars: CharArray, start: Int, length: Int) {
                val buffer = trace ?: return
                buffer.append(chars, start, minOf(4096 - buffer.length, length))
            }
            override fun end(tag: String) {
                when (tag) {
                    "failure", "error", "skipped" -> {
                        val test = current ?: return
                        val body = trace?.toString().orEmpty()
                        if (test.message.isNullOrBlank()) test.message = body.trim().lineSequence().firstOrNull()?.summary()
                        test.location = sourceLocation.find(body)?.value?.removeSurrounding("(", ")")?.summary()
                        trace = null
                    }
                    "testcase" -> {
                        val test = current ?: throw AnalysisInput()
                        remaining -= test.message.orEmpty().length + test.location.orEmpty().length
                        if (remaining < 0) throw AnalysisLimit()
                        totals["tests"] = totals.getValue("tests") + 1
                        val key = when (test.status) {
                            "failed" -> "failures"
                            "error" -> "errors"
                            "skipped" -> "skipped"
                            else -> null
                        }
                        if (key != null) totals[key] = totals.getValue(key) + 1
                        parsed.add(test)
                        current = null
                    }
                    "testsuite", "testsuites" -> {
                        val suite = suites.removeLast()
                        if (suite.expected.any { (key, count) -> totals.getValue(key) - suite.before.getValue(key) != count }) {
                            inconsistent = true
                        }
                    }
                }
            }
        })
        if (!root) throw AnalysisInput()
        reports++
        if (inconsistent) {
            inconsistentReports++
            page.incomplete = true
        }
        textLeft = remaining
        cases.addAll(parsed)
    }

    fun finish() {
        for (status in counts.keys) {
            for ((index, test) in cases.withIndex()) {
                if (index % 512 == 0) checkpoint()
                if (test.status != status) continue
                counts[status] = counts.getValue(status) + 1
                page.add {
                    put("path", test.path)
                    put("reportLine", test.line)
                    put("className", test.className)
                    put("name", test.name)
                    put("status", status)
                    test.message?.let { put("message", it) }
                    test.location?.let { put("location", it) }
                }
            }
        }
    }

    fun metadata(out: JsonObjectBuilder) = with(out) {
        put("reports", reports)
        put("inconsistentReports", inconsistentReports)
        put("tests", cases.size)
        for ((status, count) in counts) put(status, count)
    }
}
