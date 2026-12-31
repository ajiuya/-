package com.aicode.feature.agent.domain.tool.engineering

import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import org.yaml.snakeyaml.nodes.Tag

private val integer = Regex("-?(?:0|[1-9][0-9]*)")
private val decimal = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[Ee][+-]?[0-9]+)?")
private fun scalar(tag: Tag, value: String): String = when (tag) {
    Tag.STR -> JsonPrimitive(value).toString()
    Tag.BOOL -> value.also { require(it == "true" || it == "false") }
    Tag.INT -> value.also { require(integer.matches(it)) }
    Tag.FLOAT -> value.also { require(decimal.matches(it) && !integer.matches(it)) }
    else -> throw IllegalArgumentException()
}

private fun yamlValue(text: String, fields: List<String>, json: Boolean): ScalarNode {
    val options = LoaderOptions().apply {
        codePointLimit = 1024 * 1024
        maxAliasesForCollections = 0
        nestingDepthLimit = 48
        isAllowDuplicateKeys = false
    }
    var root = requireNotNull(Yaml(options).compose(StringReader(text)))
    if (json) Json.parseToJsonElement(text)
    fun checkTree(node: Node) {
        require(node.anchor == null)
        when (node) {
            is MappingNode -> {
                val seen = HashSet<String>()
                node.value.forEach { entry ->
                    val key = entry.keyNode as? ScalarNode ?: throw IllegalArgumentException()
                    require(key.tag == Tag.STR && key.anchor == null && seen.add(key.value))
                    checkTree(entry.valueNode)
                }
            }
            is SequenceNode -> node.value.forEach(::checkTree)
            else -> require(node is ScalarNode)
        }
    }
    checkTree(root)
    for (field in fields) {
        root = when (val node = root) {
            is MappingNode -> node.value.singleOrNull { (it.keyNode as ScalarNode).value == field }?.valueNode
            is SequenceNode -> field.toIntOrNull()?.takeIf { it.toString() == field }?.let { node.value.getOrNull(it) }
            else -> null
        } ?: throw IllegalArgumentException()
    }
    require(root is ScalarNode && root.startMark.line == root.endMark.line)
    return root
}

private fun yamlEdit(text: String, fields: List<String>, value: String, json: Boolean): String {
    val node = yamlValue(text, fields, json)
    val start = text.offsetByCodePoints(0, node.startMark.index)
    val end = text.offsetByCodePoints(0, node.endMark.index)
    require(start < end && text[start] !in "!&*|>")
    val replacement = scalar(node.tag, value)
    val result = text.replaceRange(start, end, replacement)
    if (json) {
        // Only a scalar changed. The original tree already passed duplicate key and depth checks.
        var verified = Json.parseToJsonElement(result)
        for (field in fields) {
            verified = when (val parent = verified) {
                is JsonObject -> parent.getValue(field)
                is JsonArray -> parent[field.toInt()]
                else -> throw IllegalArgumentException()
            }
        }
        require(verified is JsonPrimitive && verified.content == value && verified.isString == (node.tag == Tag.STR))
    } else {
        val verified = yamlValue(result, fields, false)
        require(verified.value == value && verified.tag == node.tag)
    }
    return result
}

private val section = Regex("""^\s*\[([\w.-]+)]\s*(?:#.*)?$""")
private val assignment = Regex("""^\s*([\w.-]+)\s*=\s*("(?:[^"\\]|\\.)*"|'[^']*'|[^\s#"'\[\]{}]+)\s*(?:#.*)?$""")
private fun tomlEdit(text: String, fields: List<String>, value: String): String {
    var table = emptyList<String>()
    val tables = mutableSetOf<List<String>>()
    val keys = mutableSetOf<List<String>>()
    var offset = 0
    var result: String? = null
    for (raw in text.split('\n')) {
        val line = raw.removeSuffix("\r")
        val heading = section.matchEntire(line)
        if (heading != null) {
            table = heading.groupValues[1].split('.')
            require(table.none(String::isBlank) && tables.add(table))
        } else if (line.isNotBlank() && !line.trimStart().startsWith('#')) {
            val item = assignment.matchEntire(line)
            if (item == null) {
                require("\"\"\"" !in line && "'''" !in line)
                require(Regex("""^\s*[\w.-]+\s*=\s*(?:\{[^{}]*\}|\[[^\[\]]*\])\s*(?:#.*)?$""").matches(line))
                require(keys.add(table + line.substringBefore('=').trim().split('.')))
            } else {
                val key = table + item.groupValues[1].split('.')
                require(keys.add(key))
                val part = requireNotNull(item.groups[2])
                val token = part.value
                require(!token.startsWith("\"\"\"") && !token.startsWith("'''"))
                if (key == fields) {
                    val tag = when {
                        token.startsWith('"') && token.endsWith('"') || token.startsWith('\'') && token.endsWith('\'') -> Tag.STR
                        token == "true" || token == "false" -> Tag.BOOL
                        integer.matches(token) -> Tag.INT
                        decimal.matches(token) -> Tag.FLOAT
                        else -> throw IllegalArgumentException()
                    }
                    result = text.replaceRange(offset + part.range.first, offset + part.range.last + 1, scalar(tag, value))
                }
            }
        }
        offset += raw.length + 1
    }
    return requireNotNull(result)
}

private val elementSelector = Regex("""([\w.:-]+)(?:\[([\w.:-]+)=([^\]]+)])?""")
private val xmlTags = Regex("""(?s)<!--.*?-->|<\?.*?\?>|</?[\w.:-]+(?:[^<>"']|"[^"]*"|'[^']*')*>""")
private fun parseXml(text: String): Element {
    require(!text.contains("<!DOCTYPE", true) && !text.contains("<!ENTITY", true) && "<![CDATA[" !in text)
    return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true; isExpandEntityReferences = false }
        .newDocumentBuilder().parse(InputSource(StringReader(text))).documentElement
}
private fun xmlEdit(text: String, fields: List<String>, value: String): String {
    val root = parseXml(text)
    var current = root
    val attribute = fields.last().takeIf { it.startsWith('@') }?.drop(1)
    val steps = if (attribute == null) fields else fields.dropLast(1)
    require(steps.isNotEmpty())
    for ((i, step) in steps.withIndex()) {
        val parts = requireNotNull(elementSelector.matchEntire(step)).groupValues
        val candidates = if (i == 0) listOf(root) else (0 until current.childNodes.length).mapNotNull { current.childNodes.item(it) as? Element }
        current = requireNotNull(candidates.singleOrNull {
            it.tagName == parts[1] && (parts[2].isEmpty() || it.hasAttribute(parts[2]) && it.getAttribute(parts[2]) == parts[3])
        })
    }
    val elements = root.ownerDocument.getElementsByTagName("*")
    val index = (0 until elements.length).first { elements.item(it) === current }
    val opening = xmlTags.findAll(text).filter { it.value[1] !in "/!?" }.drop(index).first()
    val escaped = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
    val result = if (attribute != null) {
        require(current.hasAttribute(attribute))
        val attr = Regex("""([\w.:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""").findAll(opening.value).single { it.groupValues[1] == attribute }
        val range = requireNotNull(attr.groups[2] ?: attr.groups[3]).range
        text.replaceRange(opening.range.first + range.first, opening.range.first + range.last + 1, escaped)
    } else {
        require(!opening.value.endsWith("/>"))
        val start = opening.range.last + 1
        val end = text.indexOf('<', start)
        require(end >= start && text.startsWith("</${current.tagName}", end))
        text.replaceRange(start, end, escaped)
    }
    val verified = parseXml(result).ownerDocument.getElementsByTagName("*").item(index) as Element
    require((if (attribute == null) verified.textContent else verified.getAttribute(attribute)) == value)
    return result
}

internal fun updateField(path: String, text: String, fields: List<String>, value: String): String {
    val prefix = if (text.startsWith('\uFEFF')) "\uFEFF" else ""
    val body = text.removePrefix(prefix)
    return prefix + when (val ext = path.substringAfterLast('.').lowercase()) {
        "json", "yaml", "yml" -> yamlEdit(body, fields, value, ext == "json")
        "xml" -> xmlEdit(body, fields, value)
        "toml" -> tomlEdit(body, fields, value)
        else -> throw IllegalArgumentException()
    }
}
