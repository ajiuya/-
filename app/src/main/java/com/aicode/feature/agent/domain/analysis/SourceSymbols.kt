package com.aicode.feature.agent.domain.analysis

import kotlinx.serialization.json.put

internal data class Token(val text: String, val line: Int, val column: Int, val offset: Int, val identifier: Boolean = false) {
    val name get() = text.removeSurrounding("`")
}

private class SourceLexer(val source: String, val kotlin: Boolean, val checkpoint: () -> Unit) {
    private var pos = 0
    private var line = 1
    private var start = 0
    private val tokens = ArrayList<Token>()
    var complete = true

    private fun advance() {
        if (source[pos++] == '\n') { line++; start = pos }
        if (pos % 8192 == 0) checkpoint()
    }

    private fun comment() {
        pos += 2
        var depth = 1
        while (pos < source.length) {
            when {
                source.startsWith("*/", pos) -> { pos += 2; if (--depth == 0) return }
                kotlin && source.startsWith("/*", pos) -> { pos += 2; depth++ }
                else -> advance()
            }
        }
        complete = false
    }

    private fun quoted(quote: Char, depth: Int) {
        val triple = source.startsWith("\"\"\"", pos)
        pos += if (triple) 3 else 1
        while (pos < source.length) {
            val c = source[pos]
            when {
                triple && source.startsWith("\"\"\"", pos) -> {
                    pos += 3
                    if (kotlin) while (source.getOrNull(pos) == '"') pos++
                    return
                }
                !triple && c == quote -> { pos++; return }
                !triple && c == '\n' -> { complete = false; return }
                c == '\\' && (!triple || !kotlin) -> { advance(); if (pos < source.length) advance() }
                kotlin && quote == '"' && c == '$' && source.getOrNull(pos + 1) == '{' -> {
                    pos += 2
                    scan(depth + 1)
                }
                kotlin && quote == '"' && c == '$' && source.getOrNull(pos + 1)?.isJavaIdentifierStart() == true -> {
                    pos++
                    identifier()
                }
                else -> advance()
            }
        }
        complete = false
    }

    private fun identifier() {
        if (tokens.size >= 120_000) throw AnalysisLimit()
        val at = pos
        advance()
        while (pos < source.length && source[pos].isJavaIdentifierPart() && (!kotlin || source[pos] != '$')) advance()
        tokens.add(Token(source.substring(at, pos), line, at - start + 1, at, true))
    }

    private fun number() {
        val at = pos
        val radix = when {
            source.startsWith("0x", pos, true) -> 16
            source.startsWith("0b", pos, true) -> 2
            else -> 10
        }
        if (radix != 10) { advance(); advance() }
        fun digits(base: Int) {
            while (pos < source.length && (source[pos] == '_' || source[pos].digitToIntOrNull(base) != null)) advance()
        }
        digits(radix)
        if (radix == 10 || !kotlin && radix == 16) {
            if (source.getOrNull(pos) == '.' && (!kotlin || source.getOrNull(pos + 1)?.isDigit() == true)) {
                advance()
                digits(radix)
            }
            if (source.getOrNull(pos)?.lowercaseChar() == (if (radix == 10) 'e' else 'p')) {
                advance()
                if (source.getOrNull(pos) == '+' || source.getOrNull(pos) == '-') advance()
                digits(10)
            }
        }
        if (kotlin && source.getOrNull(pos)?.lowercaseChar() == 'u') advance()
        if (pos < source.length && source[pos] in (if (kotlin) "LfF" else "lLfFdD")) advance()
        tokens.add(Token(source.substring(at, pos), line, at - start + 1, at))
    }

    fun scan(depth: Int = 0): MutableList<Token> {
        if (depth > 32) throw AnalysisLimit()
        var braces = 0
        while (pos < source.length) {
            if (tokens.size >= 120_000) throw AnalysisLimit()
            if (pos % 8192 == 0) checkpoint()
            val c = source[pos]
            val col = pos - start + 1
            when {
                c.isWhitespace() -> advance()
                source.startsWith("//", pos) -> while (pos < source.length && source[pos] != '\n') advance()
                source.startsWith("/*", pos) -> comment()
                c == '"' || c == '\'' -> {
                    tokens.add(Token("…", line, col, pos))
                    quoted(c, depth)
                }
                c == '`' && kotlin -> {
                    val at = pos++
                    while (pos < source.length && source[pos] != '`' && source[pos] != '\n') advance()
                    if (source.getOrNull(pos) == '`') pos++ else complete = false
                    tokens.add(Token(source.substring(at, pos), line, col, at, true))
                }
                c in '0'..'9' -> number()
                c.isJavaIdentifierStart() -> identifier()
                else -> {
                    if (c == '}' && depth > 0 && braces == 0) { pos++; return tokens }
                    if (c == '{') braces++ else if (c == '}') braces--
                    tokens.add(Token(c.toString(), line, col, pos))
                    advance()
                }
            }
        }
        if (depth != 0) complete = false
        return tokens
    }
}

internal data class Declaration(
    val kind: String, val start: Int, val end: Int, val owner: String?, val endLine: Int, val bodyEnd: Int?,
) {
    val callable get() = kind == "function" || kind == "method" || kind == "constructor"
}
internal data class Scope(val name: String, val kind: String, val end: Int)
internal class SourceStructure(
    val tokens: List<Token>, val declarations: Map<Int, Declaration>, private val bodies: Map<Int, Scope>,
    val complete: Boolean, private val editable: Boolean,
) {
    fun word(i: Int) = tokens.getOrNull(i)?.text.orEmpty()
    fun uniqueBlock(name: String, line: Int): IntRange? {
        if (!complete || !editable) return null
        val declaration = declarations.entries.singleOrNull { (i, d) ->
            d.callable && tokens[i].line == line && tokens[i].name == name
        }?.value ?: return null
        val end = declaration.bodyEnd ?: return null
        if (word(declaration.end) != "{" || word(end) != "}") return null
        return (tokens[declaration.end].offset + 1) until tokens[end].offset
    }

    fun visit(checkpoint: () -> Unit, action: (Int, Token, Declaration?, List<Scope>) -> Unit) {
        val scopes = ArrayDeque<Scope>()
        for ((i, token) in tokens.withIndex()) {
            if (i % 512 == 0) checkpoint()
            while (scopes.isNotEmpty() && scopes.last().end <= i) scopes.removeLast()
            bodies[i]?.let { scopes.addLast(it) }
            if (token.identifier) action(i, token, declarations[i], scopes)
        }
    }
}

internal fun List<Scope>.owner() = joinToString(".", limit = 12) { it.name.take(128) }.take(256).ifEmpty { null }

private val typeWords = setOf("class", "interface", "object", "enum", "record", "typealias")
private val javaNonTypes = setOf("return", "throw", "new", "case", "package", "import", "instanceof", "extends", "implements", "break", "continue", "yield", "assert", "else", "this", "super")
private val javaModifiers = setOf("public", "private", "protected", "static", "final", "native", "abstract", "synchronized", "default", "transient", "volatile", "strictfp")

internal fun parseSource(path: String, text: String, checkpoint: () -> Unit): SourceStructure {
    val kotlin = sourceLanguage(path) == "kotlin"
    val lexer = SourceLexer(text, kotlin, checkpoint)
    val tokens = lexer.scan()
    var complete = lexer.complete
    fun word(i: Int) = tokens.getOrNull(i)?.text.orEmpty()
    fun id(i: Int) = tokens.getOrNull(i)?.identifier == true
    val pairs = IntArray(tokens.size) { -1 }
    val stack = ArrayDeque<Int>()
    for ((i, t) in tokens.withIndex()) {
        if (i % 2048 == 0) checkpoint()
        when (t.text) {
            "(", "[", "{" -> stack.addLast(i)
            ")", "]", "}" -> {
                val open = stack.removeLastOrNull()
                if (open == null || "([{".indexOf(word(open)) != ")]}".indexOf(t.text)) complete = false
                else { pairs[open] = i; pairs[i] = open }
            }
        }
    }
    if (stack.isNotEmpty()) complete = false
    val declarations = mutableMapOf<Int, Declaration>()
    val bodies = mutableMapOf<Int, Scope>()
    val scopes = ArrayDeque<Scope>()
    fun owner() = scopes.owner()
    fun declare(index: Int, kind: String, start: Int, end: Int, parent: String? = owner(), bodyEnd: Int? = null) {
        if (!id(index)) return
        val last = (end - 1).coerceIn(index, tokens.lastIndex)
        declarations[index] = Declaration(kind, start, last + 1, parent, tokens[bodyEnd ?: last].line, bodyEnd)
    }
    val propertyWords = setOf("val", "var")
    fun parameters(open: Int, name: String) {
        val end = pairs.getOrNull(open) ?: return
        if (end < 0) return
        val parent = listOfNotNull(owner(), name).joinToString(".")
        var i = open + 1
        var inDefault = false
        while (i < end) {
            if (pairs[i] > i) { i = pairs[i] + 1; continue }
            when (word(i)) {
                "=" -> inDefault = true
                "," -> inDefault = false
                else -> if (!inDefault && id(i) && word(i + 1) == ":") {
                    val property = word(i - 1) in propertyWords
                    var last = i + 2
                    var generic = 0
                    while (last < end && last < i + 64) {
                        if (pairs[last] > last) { last = pairs[last] + 1; continue }
                        when (word(last)) {
                            "<" -> generic++
                            ">" -> if (generic > 0 && word(last - 1) != "-") generic--
                            ",", "=" -> if (generic == 0) break
                        }
                        last++
                    }
                    declare(i, if (property) "property" else "parameter", if (property) i - 1 else i, last, parent)
                }
            }
            i++
        }
    }
    val headerStops = setOf("{", "}", ";", "=", "fun", "val", "var", "class", "interface", "object", "typealias")
    val continuationStarts = setOf(":", "where", "<", ".", "(")
    val continuationEnds = setOf(":", ",", "<", ".", "&")
    val expressionContinuations = setOf(".", "?", "+", "-", "*", "/", "&", "|", "else")
    fun header(index: Int, from: Int, kind: String, after: Int) {
        var j = after
        while (j < tokens.size && j < after + 128) {
            val s = word(j)
            if (s in headerStops) break
            if (kotlin && tokens[j].line > tokens[j - 1].line && s !in continuationStarts && word(j - 1) !in continuationEnds) break
            j = if (pairs[j] > j) pairs[j] + 1 else j + 1
        }
        if (kotlin && kind == "function" && word(j) == "=") {
            var end = j + 1
            while (end < tokens.size && end < j + 256 && word(end) != ";" && word(end) != "}") {
                if (end > j + 1 && tokens[end].line > tokens[end - 1].line && word(end) !in expressionContinuations &&
                    word(end - 1) !in expressionContinuations && word(end - 1) != "if" &&
                    !(word(end - 1) == ")" && word(pairs[end - 1] - 1) == "if")) break
                end = if (pairs[end] > end) pairs[end] + 1 else end + 1
            }
            declare(index, kind, from, j, bodyEnd = end - 1)
            bodies[j] = Scope(tokens[index].name, kind, end)
        } else {
            val bodyEnd = if (word(j) == "{" && pairs[j] > j) pairs[j] else null
            declare(index, kind, from, j, bodyEnd = bodyEnd)
            if (bodyEnd != null) bodies[j] = Scope(tokens[index].name, kind, bodyEnd)
        }
    }
    fun javaGenericEnd(index: Int): Boolean {
        var depth = 1
        for (i in index - 1 downTo maxOf(0, index - 96)) {
            when (word(i)) {
                ">" -> depth++
                "<" -> if (--depth == 0) return id(i - 1)
                ".", ",", "?", "[", "]", "@" -> Unit
                else -> if (!id(i)) return false
            }
        }
        return false
    }
    fun javaStart(i: Int): Int {
        var start = i
        while (start > 0 && i - start < 40 && word(start - 1) !in setOf("{", "}", ";", "(", ")", "=")) start--
        return start
    }
    val constructorPrefixes = javaModifiers + setOf("{", "}", ";")
    val variableEnds = setOf("=", ";", ",", ")", "[", ":")
    var parens = 0
    for ((i, t) in tokens.withIndex()) {
        if (i % 512 == 0) checkpoint()
        while (scopes.isNotEmpty() && scopes.last().end <= i) scopes.removeLast()
        bodies[i]?.let { if (scopes.size >= 96) throw AnalysisLimit(); scopes.addLast(it) }
        val s = t.text
        if (s == "(") parens++ else if (s == ")") parens--
        if (!t.identifier) continue
        val prev = word(i - 1)
        val next = word(i + 1)
        val type = s in typeWords && prev != "." && prev != ":" && id(i + 1) &&
            (if (kotlin) s != "enum" && s != "record" else s != "typealias" && s != "object")
        when {
            type -> {
                if (kotlin && prev == "data" && (s == "class" || s == "object") && tokens[i - 1].line == t.line &&
                    word(i - 2) != "." && i - 1 !in declarations) {
                    tokens[i - 1] = tokens[i - 1].copy(identifier = false)
                }
                var open = i + 2
                if (kotlin && word(open) == "<") {
                    var depth = 0
                    do {
                        if (word(open) == "<") depth++ else if (word(open) == ">") depth--
                        open++
                    } while (depth > 0 && open < tokens.size && open < i + 128)
                }
                if (kotlin && s == "class" && word(open) != "(") {
                    var j = open
                    while (j < tokens.size && j < open + 32 && word(j) !in headerStops && word(j) != ":") {
                        if (word(j) == "constructor" && word(j + 1) == "(") { open = j + 1; break }
                        j = if (pairs[j] > j) pairs[j] + 1 else j + 1
                    }
                }
                if (kotlin && word(open) == "(") parameters(open, next)
                header(i + 1, i, s, if (word(open) == "(" && pairs[open] > open) pairs[open] + 1 else open)
            }
            kotlin && s == "fun" && next != "interface" -> {
                var j = i + 1
                while (j < tokens.size && j < i + 128 && word(j) !in setOf("{", "=", ";", "}")) {
                    if (word(j) == "(" && pairs[j] > j) {
                        if (j > i + 1 && id(j - 1)) {
                            parameters(j, tokens[j - 1].name)
                            header(j - 1, i, "function", pairs[j] + 1)
                            break
                        }
                        j = pairs[j]
                    }
                    j++
                }
            }
            kotlin && s in propertyWords && id(i + 1) && i + 1 !in declarations -> {
                var name = i + 1
                while (word(name + 1) == "." && id(name + 2)) name += 2
                var end = name + 1
                if (word(end) == ":") while (end < tokens.size && end < name + 36 && tokens[end].line == tokens[name].line &&
                    word(end) !in setOf("=", "by", ";", "}", ")")) end++
                declare(name, if (scopes.lastOrNull()?.kind == "function") "variable" else "property", i, end)
            }
            !kotlin && i !in declarations && s !in javaModifiers && s !in javaNonTypes && s !in typeWords && prev != "." -> {
                val typed = (id(i - 1) && prev !in javaNonTypes && prev !in javaModifiers && prev !in typeWords) ||
                    prev == "]" || prev == ">" && javaGenericEnd(i - 1)
                val enclosing = scopes.lastOrNull()
                val constructor = enclosing?.kind in typeWords && enclosing?.name == s && prev in constructorPrefixes
                if (next == "(" && (typed || constructor) && pairs[i + 1] > i && parens == 0) {
                    val end = pairs[i + 1] + 1
                    if (word(end) in setOf("{", ";", "throws", "[")) header(i, javaStart(i), if (constructor) "constructor" else "method", end)
                } else if (typed && next in variableEnds) {
                    val kind = when {
                        parens > 0 -> "parameter"
                        scopes.lastOrNull()?.kind in setOf("method", "constructor") -> "variable"
                        else -> "field"
                    }
                    declare(i, kind, javaStart(i), i + 1)
                }
            }
        }
    }
    // Java translates Unicode escapes before tokenization, including inside comments.
    val editable = (kotlin || "\\u" !in text) && ('\r' !in text || text.indices.none { text[it] == '\r' && text.getOrNull(it + 1) != '\n' })
    return SourceStructure(tokens, declarations, bodies, complete, editable)
}

private val tightLeft = setOf("(", ")", ",", ".", ":", ";", "<", ">", "?", "[", "]")
private val tightRight = setOf("(", "[", ".", "<", "@")
internal fun SourceStructure.signature(decl: Declaration) = buildString {
    for (i in decl.start until decl.end) {
        if (length > 280) { append('…'); break }
        val value = word(i)
        if (i > decl.start && value !in tightLeft && word(i - 1) !in tightRight) append(' ')
        append(value.take(180))
    }
}.take(320)

internal fun scanSource(
    path: String, text: String, request: ProjectQuery, page: AnalysisPage, checkpoint: () -> Unit,
) {
    val source = parseSource(path, text, checkpoint)
    if (!source.complete) page.incomplete = true
    var importLine = -1
    source.visit(checkpoint) { i, t, decl, scopes ->
        if (t.text == "import" || t.text == "package") importLine = t.line
        if (request.symbol != null && t.name != request.symbol) return@visit
        if ((request.tool == ProjectTool.REFERENCES) == (decl != null)) return@visit
        if (request.tool == ProjectTool.OUTLINE && (decl?.kind == "parameter" || decl?.kind == "variable")) return@visit
        page.add {
            put("path", path)
            put("line", t.line)
            put("column", t.column)
            put("name", t.name.take(160))
            put("owner", (decl?.owner ?: scopes.owner())?.take(256))
            if (decl != null) {
                put("kind", decl.kind)
                put("startLine", source.tokens[decl.start].line)
                put("endLine", decl.endLine)
                put("signature", source.signature(decl))
            } else {
                put("kind", when {
                    t.line == importLine -> "import"
                    source.word(i + 1) == "(" -> "call"
                    source.word(i - 1) == "." -> "member"
                    else -> "usage"
                })
            }
        }
    }
}
