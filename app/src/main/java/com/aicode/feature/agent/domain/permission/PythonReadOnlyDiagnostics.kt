package com.aicode.feature.agent.domain.permission

internal object PythonReadOnlyDiagnostics {
    fun readPaths(source: String): Set<String>? = try {
        val normalized = source.replace("\r\n", "\n").replace('\r', '\n')
        require(normalized.length <= 32_768)
        require(normalized.lineSequence().take(2).none { Regex("^[ \\t\\u000c]*#.*coding\\s*[:=]").containsMatchIn(it) })
        val reads = linkedSetOf<String>()
        Parser(tokenize(normalized), reads).program()
        reads.toSet()
    } catch (_: UnsupportedSyntax) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private class UnsupportedSyntax : RuntimeException(null, null, false, false)
    private fun reject(): Nothing = throw UnsupportedSyntax()
    private fun check(value: Boolean) { if (!value) reject() }

    private class Budget {
        private var remaining = 16_384
        fun step() { check(remaining-- > 0) }
    }

    private enum class Kind { STRING, BYTES, NUMBER, BOOLEAN, NONE, PATH, STAT, EXCEPTION, SEQUENCE, TUPLE, LOCAL_LIST, MODULE, FUNCTION, METHOD }

    // Only the built-in [] literal creates this identity. Aliases share its element shape;
    // iterators, paths and arbitrary objects never acquire list methods by name.
    private class LocalList(var element: Value? = null)
    private data class Value(
        val kind: Kind,
        val text: String? = null,
        val element: Value? = null,
        val items: List<Value> = emptyList(),
        val receiver: Value? = null,
        val localList: LocalList? = null
    ) {
        val data: Boolean get() = kind !in setOf(Kind.MODULE, Kind.FUNCTION, Kind.METHOD)
        fun item(budget: Budget): Value = when (kind) {
            Kind.STRING -> string
            Kind.BYTES -> number
            Kind.SEQUENCE -> element ?: reject()
            Kind.LOCAL_LIST -> localList?.element ?: none
            Kind.TUPLE -> items.reduceOrNull { first, second -> merge(first, second, budget) } ?: reject()
            else -> reject()
        }
    }

    private val string = Value(Kind.STRING)
    private val bytes = Value(Kind.BYTES)
    private val number = Value(Kind.NUMBER)
    private val boolean = Value(Kind.BOOLEAN)
    private val none = Value(Kind.NONE)
    // Only names in an except clause; none become callable and the whole handler is checked.
    private val exceptions = setOf("Exception", "OSError", "FileNotFoundError", "PermissionError", "ProcessLookupError", "ValueError", "UnicodeDecodeError", "IndexError")
    private val functions = setOf("print", "str", "int", "float", "bool", "len", "round", "any", "all", "sum", "min", "max", "sorted", "list", "tuple", "enumerate", "range", "zip")
    private val reserved = functions + exceptions + setOf("Path", "pathlib", "os", "True", "False", "None")
    private val statFields = setOf("st_mode", "st_ino", "st_dev", "st_nlink", "st_uid", "st_gid", "st_size", "st_atime", "st_mtime", "st_ctime", "st_atime_ns", "st_mtime_ns", "st_ctime_ns", "st_blocks", "st_blksize")
    private fun sequence(element: Value) = Value(Kind.SEQUENCE, element = element)

    // Keep types, never literal paths, codec names or mutable sublists. A loop can append a
    // different value on another iteration; retaining the first literal would be unsound.
    private fun storedShape(value: Value, budget: Budget, depth: Int = 0): Value {
        budget.step()
        check(depth <= 32 && value.data)
        return when (value.kind) {
            Kind.LOCAL_LIST -> reject() // No recursive or mutually dependent accumulator graphs.
            Kind.SEQUENCE -> sequence(storedShape(value.element ?: reject(), budget, depth + 1))
            Kind.TUPLE -> Value(Kind.TUPLE, items = value.items.map { storedShape(it, budget, depth + 1) })
            else -> value.copy(text = null)
        }
    }

    private fun merge(first: Value, second: Value, budget: Budget, depth: Int = 0): Value {
        budget.step()
        check(depth <= 32 && first.kind == second.kind && first.data && second.data)
        if (first === second) return first
        return when (first.kind) {
            Kind.LOCAL_LIST -> { check(first.localList === second.localList); first }
            Kind.SEQUENCE -> sequence(merge(first.element ?: reject(), second.element ?: reject(), budget, depth + 1))
            Kind.TUPLE -> {
                check(first.items.size == second.items.size)
                Value(Kind.TUPLE, items = first.items.zip(second.items) { a, b -> merge(a, b, budget, depth + 1) })
            }
            else -> first.copy(text = first.text.takeIf { it == second.text })
        }
    }

    private data class Token(val text: String, val value: Value? = null)
    private const val NEWLINE = "<newline>"
    private const val INDENT = "<indent>"
    private const val DEDENT = "<dedent>"
    private const val END = "<end>"

    private fun tokenize(source: String): List<Token> {
        val tokens = mutableListOf<Token>()
        val indentation = mutableListOf(0)
        val brackets = ArrayDeque<Char>()
        var index = 0
        var lineStart = true
        fun add(token: Token) { check(tokens.size < 8_192); tokens.add(token) }
        while (index < source.length) {
            if (lineStart && brackets.isEmpty()) {
                var spaces = 0
                while (source.getOrNull(index) == ' ') { spaces++; index++ }
                val next = source.getOrNull(index)
                if (next == '#' || next == '\n' || next == null) {
                    while (index < source.length && source[index] != '\n') index++
                    if (index < source.length) index++
                    continue
                }
                check(next != '\t')
                when {
                    spaces > indentation.last() -> { check(indentation.size < 32); indentation.add(spaces); add(Token(INDENT)) }
                    spaces < indentation.last() -> {
                        while (spaces < indentation.last()) { indentation.removeAt(indentation.lastIndex); add(Token(DEDENT)) }
                        check(spaces == indentation.last())
                    }
                }
            }
            lineStart = false
            val char = source[index]
            when {
                char == ' ' -> index++
                char == '\n' -> {
                    if (brackets.isEmpty()) add(Token(NEWLINE))
                    index++; lineStart = true
                }
                char == '#' -> { while (index < source.length && source[index] != '\n') index++ }
                char == '\'' || char == '"' ||
                    (char in "bBrR" && source.getOrNull(index + 1) in listOf('\'', '"')) -> {
                    val byteString = char in "bB"
                    val raw = char in "rR"
                    if (char != '\'' && char != '"') index++
                    val quote = source[index++]
                    check(source.getOrNull(index) != quote || source.getOrNull(index + 1) != quote)
                    val start = index
                    var escaped = false
                    while (index < source.length && source[index] != quote) {
                        check(source[index] != '\n' && source[index] != '\u0000')
                        if (source[index] == '\\') {
                            escaped = true
                            index++
                            check(index < source.length && source[index] != '\n')
                        }
                        index++
                    }
                    check(index < source.length)
                    val text = source.substring(start, index++)
                    add(Token("<literal>", Value(if (byteString) Kind.BYTES else Kind.STRING, text.takeIf { !escaped || raw })))
                }
                char.isDigit() -> {
                    val start = index++
                    while (source.getOrNull(index)?.isDigit() == true) index++
                    if (source.getOrNull(index) == '.' && source.getOrNull(index + 1)?.isDigit() == true) {
                        index++
                        while (source.getOrNull(index)?.isDigit() == true) index++
                    }
                    add(Token("<literal>", Value(Kind.NUMBER, source.substring(start, index))))
                }
                char in 'a'..'z' || char in 'A'..'Z' || char == '_' -> {
                    val start = index++
                    while (source.getOrNull(index)?.let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' } == true) index++
                    val name = source.substring(start, index)
                    check(!name.startsWith('_'))
                    add(Token(name))
                }
                char in "([" -> { check(brackets.size < 32); brackets.addLast(char); add(Token(char.toString())); index++ }
                char in ")]" -> {
                    check(brackets.isNotEmpty() && brackets.removeLast() == if (char == ')') '(' else '[')
                    add(Token(char.toString())); index++
                }
                char in ":,;.+-*/%<>=!" -> {
                    val pair = source.substring(index, minOf(index + 2, source.length))
                    val operator = if (pair in setOf("==", "!=", "<=", ">=", "//")) pair else char.toString()
                    check(operator != "!")
                    add(Token(operator)); index += operator.length
                }
                else -> reject()
            }
        }
        check(brackets.isEmpty())
        if (tokens.lastOrNull()?.text != NEWLINE) add(Token(NEWLINE))
        while (indentation.size > 1) { indentation.removeAt(indentation.lastIndex); add(Token(DEDENT)) }
        add(Token(END))
        return tokens
    }

    private class Parser(
        private val tokens: List<Token>,
        private val reads: MutableSet<String>,
        private val names: MutableMap<String, Value> = functions.associateWith { Value(Kind.FUNCTION, it) }.toMutableMap(),
        private val budget: Budget = Budget()
    ) {
        private var index = 0
        private var depth = 0
        private fun merge(first: Value, second: Value) = PythonReadOnlyDiagnostics.merge(first, second, budget)
        private fun at(text: String) = tokens.getOrNull(index)?.text == text
        private fun take(text: String): Boolean = at(text).also { if (it) index++ }
        private fun expect(text: String) { check(take(text)) }
        private fun identifier(): String {
            val name = tokens.getOrNull(index++)?.text ?: reject()
            check(name.matches(Regex("[A-Za-z][A-Za-z0-9_]*")))
            return name
        }
        private fun bind(name: String, value: Value) {
            check(name !in reserved && value.data)
            names[name] = names[name]?.let { merge(it, value) } ?: value.copy(text = null)
        }
        private inline fun <T> nested(block: () -> T): T {
            check(++depth <= 32)
            try { return block() } finally { depth-- }
        }

        fun program() {
            while (!at(END)) {
                if (take(NEWLINE)) continue
                statement()
            }
        }

        private fun statement(): Unit = nested {
            when {
                take("for") -> {
                    val targets = bindingTargets()
                    expect("in")
                    assign(targets, expression(conditional = false).item(budget))
                    suite()
                    if (take("else")) suite()
                }
                take("if") -> {
                    check(expression().data)
                    suite()
                    while (take("elif")) { check(expression().data); suite() }
                    if (take("else")) suite()
                }
                take("try") -> {
                    suite()
                    var handlers = 0
                    while (take("except")) {
                        handlers++
                        if (!at(":")) {
                            val parenthesized = take("(")
                            check(identifier() in exceptions)
                            while (take(",") && !at(")")) check(identifier() in exceptions)
                            if (parenthesized) expect(")")
                            if (take("as")) bind(identifier(), Value(Kind.EXCEPTION))
                        }
                        suite()
                    }
                    if (take("else")) { check(handlers > 0); suite() }
                    val finalizer = take("finally")
                    if (finalizer) suite()
                    check(handlers > 0 || finalizer)
                }
                else -> simpleLine()
            }
        }

        private fun suite() {
            expect(":")
            if (take(NEWLINE)) {
                expect(INDENT)
                var count = 0
                while (!at(DEDENT) && !at(END)) {
                    if (take(NEWLINE)) continue
                    statement(); count++
                }
                check(count > 0)
                expect(DEDENT)
            } else simpleLine()
        }

        private fun simpleLine() {
            do { simple() } while (take(";") && !at(NEWLINE))
            expect(NEWLINE)
        }

        private fun simple() {
            when {
                take("from") -> {
                    expect("pathlib"); expect("import"); expect("Path")
                    check("Path" !in names)
                    names["Path"] = Value(Kind.FUNCTION, "Path")
                }
                take("import") -> {
                    do {
                        val name = identifier()
                        check(name in setOf("os", "pathlib") && name !in names)
                        names[name] = Value(Kind.MODULE, name)
                    } while (take(","))
                }
                take("pass") || take("continue") || take("break") -> Unit
                else -> {
                    val saved = index
                    val assignment = assignmentTargets()
                    if (assignment != null) assign(assignment, expression())
                    else {
                        index = saved
                        check(expression().let { it.data })
                    }
                }
            }
        }

        private fun assignmentTargets(): List<String>? {
            val start = index
            val result = mutableListOf<String>()
            while (tokens.getOrNull(index)?.text?.matches(Regex("[A-Za-z][A-Za-z0-9_]*")) == true) {
                result.add(identifier())
                if (!take(",")) break
            }
            if (result.isEmpty() || !take("=")) { index = start; return null }
            return result
        }

        private fun bindingTargets(): List<String> {
            val parens = take("(")
            val result = mutableListOf(identifier())
            while (take(",") && !(parens && at(")"))) result.add(identifier())
            if (parens) expect(")")
            return result
        }

        private fun assign(targets: List<String>, value: Value) {
            if (targets.size == 1) bind(targets.single(), value)
            else {
                check(value.kind == Kind.TUPLE && value.items.size == targets.size)
                targets.zip(value.items).forEach { (name, item) -> bind(name, item) }
            }
        }

        private fun expression(conditional: Boolean = true): Value = nested {
            var value = disjunction()
            if (conditional && take("if")) {
                check(disjunction().data)
                expect("else")
                value = merge(value, expression())
            }
            value
        }

        private fun disjunction(): Value {
            var value = conjunction()
            while (take("or")) value = merge(value, conjunction())
            return value
        }

        private fun conjunction(): Value {
            var value = comparison()
            while (take("and")) value = merge(value, comparison())
            return value
        }

        private fun comparison(): Value {
            var negations = 0
            while (take("not")) check(++negations <= 32)
            var value = arithmetic()
            while (tokens.getOrNull(index)?.text in setOf("==", "!=", "<", ">", "<=", ">=", "in", "is") ||
                (at("not") && tokens.getOrNull(index + 1)?.text == "in")) {
                val operation = tokens[index++].text
                if (operation == "not") expect("in") else if (operation == "is") take("not")
                check(value.data && arithmetic().data)
                value = boolean
            }
            if (negations > 0) { check(value.data); return boolean }
            return value
        }

        private fun arithmetic(): Value {
            var value = product()
            while (at("+") || at("-")) {
                val operator = tokens[index++].text
                val other = product()
                value = when {
                    value.kind == Kind.NUMBER && other.kind == Kind.NUMBER -> number
                    operator == "+" && value.kind in setOf(Kind.STRING, Kind.BYTES) && value.kind == other.kind -> value.copy(text = null)
                    else -> reject()
                }
            }
            return value
        }

        private fun product(): Value {
            var value = unary()
            while (tokens.getOrNull(index)?.text in setOf("*", "/", "//", "%")) {
                val operator = tokens[index++].text
                val other = unary()
                value = when {
                    operator == "/" && value.kind == Kind.PATH && other.kind in setOf(Kind.STRING, Kind.PATH) -> Value(Kind.PATH)
                    value.kind == Kind.NUMBER && other.kind == Kind.NUMBER -> number
                    else -> reject()
                }
            }
            return value
        }

        private fun unary(): Value = nested {
            if (take("+") || take("-")) {
                check(unary().kind == Kind.NUMBER)
                number
            } else postfix()
        }

        private fun postfix(): Value {
            var value = atom()
            while (true) {
                value = when {
                    take(".") -> attribute(value, identifier())
                    take("(") -> {
                        val arguments = mutableListOf<Value>()
                        val keywords = linkedMapOf<String, Value>()
                        if (comprehensionAhead(")")) arguments.add(comprehension(")"))
                        else {
                            if (!at(")")) do {
                                if (tokens.getOrNull(index + 1)?.text == "=") {
                                    val key = identifier(); expect("=")
                                    check(key !in keywords)
                                    keywords[key] = expression()
                                } else {
                                    check(keywords.isEmpty())
                                    arguments.add(expression())
                                }
                            } while (take(",") && !at(")"))
                            expect(")")
                        }
                        call(value, arguments, keywords)
                    }
                    take("[") -> {
                        var offset: Value? = null
                        if (!at(":")) offset = expression()
                        if (take(":")) {
                            if (!at("]") && !at(":")) check(expression().kind == Kind.NUMBER)
                            if (take(":") && !at("]")) check(expression().kind == Kind.NUMBER)
                            check(offset == null || offset.kind == Kind.NUMBER)
                            value = when (value.kind) {
                                Kind.LOCAL_LIST -> sequence(value.item(budget)) // Slice is a copy.
                                Kind.STRING, Kind.BYTES -> value.copy(text = null)
                                Kind.SEQUENCE -> value
                                // A tuple slice can change arity and the receiver at each position.
                                // Until we model its bounds, never reuse its original item types.
                                else -> reject()
                            }
                        } else {
                            check(offset?.kind == Kind.NUMBER)
                            value = if (value.kind == Kind.TUPLE) {
                                offset?.text?.toIntOrNull()?.let { value.items.getOrNull(it) } ?: value.item(budget)
                            } else value.item(budget)
                        }
                        expect("]")
                        value
                    }
                    else -> return value
                }
            }
        }

        private fun atom(): Value {
            val token = tokens.getOrNull(index++) ?: reject()
            token.value?.let { return it }
            return when (token.text) {
                "True", "False" -> boolean
                "None" -> none
                "(", "[" -> {
                    val closing = if (token.text == "(") ")" else "]"
                    if (comprehensionAhead(closing)) comprehension(closing)
                    else {
                        val values = mutableListOf<Value>()
                        if (!at(closing)) {
                            values.add(expression())
                            var comma = false
                            while (take(",")) {
                                comma = true
                                if (at(closing)) break
                                values.add(expression())
                            }
                            if (token.text == "(" && !comma) { expect(closing); return values.single() }
                        }
                        expect(closing)
                        check(values.all { it.data })
                        if (token.text == "(") Value(Kind.TUPLE, items = values)
                        else if (values.isEmpty()) Value(Kind.LOCAL_LIST, localList = LocalList())
                        else sequence(values.reduce(::merge))
                    }
                }
                else -> names[token.text] ?: reject()
            }
        }

        private fun comprehensionAhead(closing: String): Boolean {
            var nesting = 0
            for (position in index until tokens.size) {
                when (tokens[position].text) {
                    "(", "[" -> nesting++
                    ")", "]" -> if (nesting-- == 0) { check(tokens[position].text == closing); return false }
                    "for" -> if (nesting == 0) return true
                    NEWLINE, END -> return false
                }
            }
            return false
        }

        private fun comprehension(closing: String): Value = nested {
            val start = index
            var nesting = 0
            while (!(at("for") && nesting == 0)) {
                when (tokens.getOrNull(index)?.text) {
                    "(", "[" -> nesting++
                    ")", "]" -> { check(nesting > 0); nesting-- }
                    END, NEWLINE, null -> reject()
                }
                index++
            }
            val output = tokens.subList(start, index).toList() + Token(END)
            val local = names.toMutableMap()
            try {
                do {
                    expect("for")
                    val targets = bindingTargets()
                    expect("in")
                    assign(targets, expression(conditional = false).item(budget))
                    while (take("if")) check(expression(conditional = false).data)
                } while (at("for"))
                expect(closing)
                val parser = Parser(output, reads, names.toMutableMap(), budget)
                val result = parser.expression()
                check(parser.at(END) && result.data)
                sequence(result)
            } finally {
                names.clear(); names.putAll(local)
            }
        }

        private fun attribute(value: Value, name: String): Value = when (value.kind) {
            Kind.MODULE -> when {
                value.text == "pathlib" && name == "Path" -> Value(Kind.FUNCTION, "Path")
                value.text == "os" && name == "sysconf" -> Value(Kind.FUNCTION, "os.sysconf")
                else -> reject()
            }
            Kind.PATH -> when (name) {
                "name", "suffix", "stem" -> string
                "parent" -> Value(Kind.PATH)
                "parts", "suffixes" -> sequence(string)
                "read_text", "read_bytes", "iterdir", "glob", "rglob", "stat", "lstat", "exists", "is_file", "is_dir", "is_symlink", "readlink", "resolve", "absolute" -> Value(Kind.METHOD, name, receiver = value)
                else -> reject()
            }
            Kind.LOCAL_LIST -> if (name == "append") Value(Kind.METHOD, name, receiver = value) else reject()
            Kind.STAT -> if (name in statFields) number else reject()
            Kind.EXCEPTION -> when (name) { "errno" -> number; "strerror" -> string; else -> reject() }
            Kind.STRING, Kind.BYTES -> if (name in setOf("split", "rsplit", "splitlines", "strip", "lstrip", "rstrip", "lower", "upper", "replace", "startswith", "endswith", "isdigit", "isdecimal", "isnumeric", "find", "rfind", "count", "decode", "encode", "join")) Value(Kind.METHOD, name, receiver = value) else reject()
            else -> reject()
        }

        private fun call(callable: Value, args: List<Value>, keywords: Map<String, Value>): Value {
            check(args.all { it.data } && keywords.values.all { it.data })
            if (callable.kind == Kind.METHOD) return method(callable, args, keywords)
            check(callable.kind == Kind.FUNCTION)
            val name = callable.text
            if (name == "print") {
                check(keywords.keys.all { it in setOf("sep", "end", "flush") })
                check(keywords.all { (key, value) -> value.kind == if (key == "flush") Kind.BOOLEAN else Kind.STRING })
                return none
            }
            check(keywords.isEmpty())
            return when (name) {
                "Path" -> { check(args.size == 1 && args[0].kind in setOf(Kind.STRING, Kind.PATH)); Value(Kind.PATH, args[0].text) }
                "os.sysconf" -> { check(args.size == 1 && args[0].kind == Kind.STRING && args[0].text in setOf("SC_CLK_TCK", "SC_PAGE_SIZE", "SC_PAGESIZE", "SC_NPROCESSORS_ONLN")); number }
                "str" -> { check(args.size == 1); string }
                "int", "float" -> { check(args.size == 1 && args[0].kind in setOf(Kind.STRING, Kind.BYTES, Kind.NUMBER, Kind.BOOLEAN)); number }
                "bool" -> { check(args.size == 1); boolean }
                "len" -> { check(args.size == 1 && args[0].kind in setOf(Kind.STRING, Kind.BYTES, Kind.SEQUENCE, Kind.TUPLE, Kind.LOCAL_LIST)); number }
                "round" -> { check(args.size in 1..2 && args.all { it.kind == Kind.NUMBER }); number }
                "any", "all" -> { check(args.size == 1); args[0].item(budget); boolean }
                "sum" -> { check(args.size == 1 && args[0].item(budget).kind in setOf(Kind.NUMBER, Kind.BOOLEAN)); number }
                "min", "max" -> {
                    check(args.isNotEmpty())
                    val value = if (args.size == 1) args[0].item(budget) else args.reduce(::merge)
                    check(value.kind in setOf(Kind.STRING, Kind.BYTES, Kind.NUMBER))
                    value.copy(text = null)
                }
                "sorted", "list", "tuple" -> { check(args.size == 1); sequence(args[0].item(budget)) }
                "enumerate" -> { check(args.size in 1..2 && (args.size == 1 || args[1].kind == Kind.NUMBER)); sequence(Value(Kind.TUPLE, items = listOf(number, args[0].item(budget)))) }
                "range" -> { check(args.size in 1..3 && args.all { it.kind == Kind.NUMBER }); sequence(number) }
                "zip" -> { check(args.isNotEmpty()); sequence(Value(Kind.TUPLE, items = args.map { it.item(budget) })) }
                else -> reject()
            }
        }

        private fun textOptions(args: List<Value>, keywords: Map<String, Value>) {
            check(args.size <= 2 && keywords.keys.all { it in setOf("encoding", "errors") })
            val encoding = args.getOrNull(0) ?: keywords["encoding"]
            val errors = args.getOrNull(1) ?: keywords["errors"]
            check(encoding == null || encoding.kind == Kind.STRING && encoding.text in setOf("utf-8", "utf8", "ascii", "latin-1", "latin1"))
            check(errors == null || errors.kind == Kind.STRING && errors.text in setOf("strict", "ignore", "replace", "surrogateescape", "backslashreplace"))
            check(args.isEmpty() || "encoding" !in keywords)
            check(args.size < 2 || "errors" !in keywords)
        }

        private fun method(callable: Value, args: List<Value>, keywords: Map<String, Value>): Value {
            val value = callable.receiver ?: reject()
            val name = callable.text
            if (value.kind == Kind.LOCAL_LIST) {
                check(name == "append" && args.size == 1 && keywords.isEmpty())
                val list = value.localList ?: reject()
                val shape = storedShape(args.single(), budget)
                list.element = list.element?.let { merge(it, shape) } ?: shape
                return none
            }
            if (value.kind == Kind.PATH) {
                when (name) {
                    "read_text" -> textOptions(args, keywords)
                    "glob", "rglob" -> { check(args.size == 1 && args[0].kind == Kind.STRING && keywords.isEmpty()) }
                    "resolve" -> { check(args.isEmpty() && keywords.keys.all { it == "strict" } && keywords.values.all { it.kind == Kind.BOOLEAN }) }
                    else -> check(args.isEmpty() && keywords.isEmpty())
                }
                if (name != "absolute") value.text?.takeIf { it.startsWith('/') }?.let(reads::add)
                return when (name) {
                    "read_text" -> string
                    "read_bytes" -> bytes
                    "iterdir", "glob", "rglob" -> sequence(Value(Kind.PATH))
                    "stat", "lstat" -> Value(Kind.STAT)
                    "exists", "is_file", "is_dir", "is_symlink" -> boolean
                    else -> Value(Kind.PATH)
                }
            }
            val kind = value.kind
            check(kind in setOf(Kind.STRING, Kind.BYTES))
            return when (name) {
                "split", "rsplit" -> {
                    check(args.size <= 2 && args.firstOrNull()?.kind.let { it == null || it == kind || it == Kind.NONE } && (args.size < 2 || args[1].kind == Kind.NUMBER) && keywords.isEmpty())
                    sequence(value.copy(text = null))
                }
                "splitlines" -> { check(args.size <= 1 && args.all { it.kind == Kind.BOOLEAN } && keywords.isEmpty()); sequence(value.copy(text = null)) }
                "strip", "lstrip", "rstrip" -> { check(args.size <= 1 && args.all { it.kind == kind } && keywords.isEmpty()); value.copy(text = null) }
                "lower", "upper" -> { check(args.isEmpty() && keywords.isEmpty()); value.copy(text = null) }
                "replace" -> { check(args.size in 2..3 && args.take(2).all { it.kind == kind } && (args.size < 3 || args[2].kind == Kind.NUMBER) && keywords.isEmpty()); value.copy(text = null) }
                "startswith", "endswith", "find", "rfind", "count" -> {
                    check(args.size in 1..3 && args[0].kind == kind && args.drop(1).all { it.kind == Kind.NUMBER } && keywords.isEmpty())
                    if (name in setOf("startswith", "endswith")) boolean else number
                }
                "isdigit", "isdecimal", "isnumeric" -> { check(args.isEmpty() && keywords.isEmpty()); boolean }
                "decode", "encode" -> {
                    check(kind == if (name == "decode") Kind.BYTES else Kind.STRING)
                    textOptions(args, keywords)
                    if (name == "decode") string else bytes
                }
                "join" -> { check(args.size == 1 && args[0].item(budget).kind == kind && keywords.isEmpty()); value.copy(text = null) }
                else -> reject()
            }
        }
    }
}
