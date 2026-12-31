package com.aicode.feature.agent.domain.analysis

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import org.xml.sax.Attributes

internal class ResourceTrace(
    private val resource: String, private val page: AnalysisPage, private val checkpoint: () -> Unit,
) {
    private val type = resource.substringBefore('/')
    private val name = resource.substringAfter('/')
    private val codeName = name.replace('.', '_')
    private val reference = Regex("""(?<![\\\w])([@?])([+]?)${Regex.escape(resource)}(?![\w.])""")
    private var definitions = 0
    private var uses = 0

    private fun match(path: String, line: Int?, kind: String) {
        if (kind == "definition") definitions++ else uses++
        page.add {
            put("path", path)
            put("kind", kind)
            if (line != null) put("line", line)
            if ("/res/" in path) put("directory", path.substringAfterLast("/res/").substringBefore('/'))
        }
    }

    fun definesResource(path: String): Boolean {
        if ("/res/" !in path) return false
        val relative = path.substringAfterLast("/res/")
        val folder = relative.substringBefore('/').substringBefore('-')
        val file = relative.substringAfter('/', "")
        return folder != "values" && folder == type && '/' !in file && file.substringBefore('.') == name
    }

    fun accept(path: String, text: String) {
        if (definesResource(path)) match(path, null, "definition")
        if (sourceLanguage(path) != null) {
            if (codeName !in text) return
            val source = parseSource(path, text, checkpoint)
            if (!source.complete) page.incomplete = true
            for ((i, t) in source.tokens.withIndex()) {
                if (i % 1024 == 0) checkpoint()
                if (t.text == "R" && source.word(i - 2) != "android" && source.word(i + 1) == "." &&
                    source.word(i + 2) == type && source.word(i + 3) == "." && source.word(i + 4) == codeName) {
                    match(path, t.line, "source")
                }
            }
            return
        }
        if (name !in text) return
        val values = "/res/values" in path
        parseProjectXml(text, checkpoint, object : ProjectXmlHandler() {
            val content = StringBuilder()
            fun references(value: String) {
                for (hit in reference.findAll(value)) {
                    if ((definitions + uses) % 512 == 0) checkpoint()
                    val kind = if (hit.groupValues[2] == "+") "definition" else "xml"
                    match(path, line, kind)
                }
            }
            fun flush() {
                if (content.isNotEmpty()) { references(content.toString()); content.setLength(0) }
            }
            override fun start(tag: String, attrs: Attributes) {
                flush()
                if (values && attrs.getValue("name") == name) {
                    val declared = when (tag) {
                        "item" -> attrs.getValue("type")
                        "integer-array", "string-array" -> "array"
                        "declare-styleable" -> "styleable"
                        else -> tag
                    }
                    if (declared == type) match(path, line, "definition")
                }
                for (i in 0 until attrs.length) references(attrs.getValue(i))
            }
            override fun characters(chars: CharArray, start: Int, length: Int) { content.append(chars, start, length) }
            override fun end(tag: String) = flush()
        })
    }

    fun metadata(out: JsonObjectBuilder) = with(out) {
        put("resource", resource)
        put("definitions", definitions)
        put("references", uses)
        put("candidatesOnly", true)
    }
}
