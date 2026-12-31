package com.aicode.feature.agent.domain.analysis

import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class SourceSymbolsTest {
    private fun source(code: String, tool: ProjectTool = ProjectTool.OUTLINE, symbol: String? = null,
        suffix: String = "kt", limit: Int = 20, previous: JsonObject? = null): JsonObject {
        val path = "~/workspace/Main.$suffix"
        val request = ProjectQuery.parse(tool, buildJsonObject {
            put("path", path)
            put("limit", limit)
            if (symbol != null) put("symbol", symbol)
            if (previous != null) {
                put("offset", previous.getValue("nextOffset"))
                put("expectedSha256", previous.getValue("sha256"))
            }
        })!!
        val page = AnalysisPage(request)
        scanSource(path, code, request, page) {}
        return page.result(MessageDigest.getInstance("SHA-256").apply { update(code.toByteArray()) }) {}
    }
    private fun JsonObject.rows() = getValue("items").jsonArray.map { it.jsonObject }
    private fun JsonObject.names() = rows().map { it.getValue("name").jsonPrimitive.content }

    @Test fun kotlinRawStringsCanEndInQuotes() {
        val result = source("val expr = Regex(\"\"\"version \"x\"\"\"\")\nfun next() = 1")
        assertEquals(JsonPrimitive(true), result["complete"])
        assertTrue("next" in result.names())
    }

    @Test fun kotlinOutlinePreservesOwnersOverloadsAndMultilineSignatures() {
        val code = """
            class Box<T>(val item: T) {
                class Nested {
                    fun <R> List<R>.merge(
                        count: Int, flag: Boolean
                    ): Int { val temp = count; return temp }
                    fun merge() = Unit
                }
                val ready = true
            }
        """.trimIndent()
        val result = source(code)
        assertEquals(listOf("Box", "item", "Nested", "merge", "merge", "ready"), result.names())
        val first = result.rows()[3]
        assertEquals(JsonPrimitive("Box.Nested"), first["owner"])
        assertEquals(JsonPrimitive(3), first["line"])
        assertEquals(JsonPrimitive(3), first["startLine"])
        assertEquals(JsonPrimitive(5), first["endLine"])
        assertEquals(JsonPrimitive(7), result.rows()[2]["endLine"])
        assertTrue(first["signature"].toString().contains("flag: Boolean"))
        assertEquals(listOf("temp"), source(code, ProjectTool.DEFINITION, "temp").names())
    }

    @Test fun commentsLiteralsAndDeclarationsAreNotReferences() {
        val code = """
            val target = 1
            // target
            /* target /* target */ target */
            val s = "target"
            val t = "${'$'}target ${'$'}{target + 1}"
            fun f(target: Int) = target + targetSuffix
        """.trimIndent()
        assertEquals(listOf(5, 5, 6), source(code, ProjectTool.REFERENCES, "target", "kts").rows().map { it["line"].toString().toInt() })
        assertEquals(2, source(code, ProjectTool.DEFINITION, "target").rows().size)
    }

    @Test fun dataModifierIsNotAReferenceButDataNamesArePreserved() {
        val code = "data class Box(val data: Int)\nfun read(obj: Box) = obj.data + data"
        assertEquals(listOf("data"), source(code, ProjectTool.DEFINITION, "data").names())
        val refs = source(code, ProjectTool.REFERENCES, "data").rows()
        assertEquals(listOf("member", "usage"), refs.map { it.getValue("kind").jsonPrimitive.content })
    }

    @Test fun numericLiteralsDoNotExposeRenameableSuffixesOrHideMembers() {
        val kotlin = parseSource("Main.kt", "val f = 1f + 1L + 1e3 + 0xFF + 0b11uL + 1_000.5E-2F\nf + 1.toString()") {}
        assertEquals(listOf("val", "f", "f", "toString"), kotlin.tokens.filter { it.identifier }.map { it.name })
        assertEquals(JsonPrimitive("call"), source("1.toString()", ProjectTool.REFERENCES, "toString").rows().single()["kind"])
        val java = parseSource("Main.java", "double f = 1f + 1L + 1e3 + 0xFF + 0x1.fp3D + f;") {}
        assertEquals(listOf("double", "f", "f"), java.tokens.filter { it.identifier }.map { it.name })
    }

    @Test fun javaDistinguishesConstructorsFieldsParametersCallsAndReturns() {
        val code = """
            class Main {
                private int amount;
                Main(int amount) { this.amount = amount; }
                public int value() { return amount; }
                public void print() { System.out.println("value"); value(); }
            }
        """.trimIndent()
        val result = source(code, suffix = "java")
        assertEquals(listOf("Main", "amount", "Main", "value", "print"), result.names())
        assertEquals(1, source(code, ProjectTool.REFERENCES, "value", "java").rows().size)
        assertEquals(3, source(code, ProjectTool.REFERENCES, "amount", "java").rows().size)
    }

    @Test fun annotatedKotlinConstructorAndExpressionBodyRetainTheirOwners() {
        val code = """
            class Screen<T> @Inject internal constructor(val values: Map<String, List<T>>) {
                fun `lookup value`(key: String) =
                    values[key]
                val loaded = true
            }
        """.trimIndent()
        val result = source(code)
        assertEquals(listOf("Screen", "values", "lookup value", "loaded"), result.names())
        assertEquals(JsonPrimitive("Screen"), result.rows()[1]["owner"])
        assertTrue(result.rows()[1]["signature"].toString().contains("Map<String, List<T>>"))
        assertEquals(JsonPrimitive(3), result.rows()[2]["endLine"])
        assertEquals(JsonPrimitive("Screen.lookup value"), source(code, ProjectTool.REFERENCES, "values").rows().single()["owner"])
    }

    @Test fun javaComparisonsDoNotDeclareIdentifiersAndNestedGenericFieldsRemainVisible() {
        val code = "class Box { Map<String, List<Integer>> values; boolean fits(int size) { return size > limit; } }"
        assertEquals(listOf("Box", "values", "fits"), source(code, suffix = "java").names())
        assertTrue(source(code, ProjectTool.DEFINITION, "limit", "java").rows().isEmpty())
        assertEquals(listOf("limit"), source(code, ProjectTool.REFERENCES, "limit", "java").names())
    }

    @Test fun javaCompoundComparisonsAreNotGenericDeclarations() {
        val code = "class Box { boolean outside(int n) { return n < min || n > max; } }"
        assertTrue(source(code, ProjectTool.DEFINITION, "max", "java").rows().isEmpty())
        val ref = source(code, ProjectTool.REFERENCES, "max", "java").rows().single()
        assertEquals(JsonPrimitive("Box.outside"), ref["owner"])
    }

    @Test fun recursiveJavaCallsAreNotConstructors() {
        val code = "class Main { Main() {} void render() { render(); } }"
        val definitions = source(code, ProjectTool.DEFINITION, "render", "java").rows()
        val calls = source(code, ProjectTool.REFERENCES, "render", "java").rows()
        assertEquals(JsonPrimitive("method"), definitions.single()["kind"])
        assertEquals(JsonPrimitive("Main.render"), calls.single()["owner"])
        assertEquals(JsonPrimitive("call"), calls.single()["kind"])
        assertEquals(JsonPrimitive("constructor"), source(code, suffix = "java").rows()[1]["kind"])
    }

    @Test fun pagesPinSourceAndRejectChanges() {
        val code = "class One\nclass Two"
        val first = source(code, limit = 1)
        assertEquals(listOf("Two"), source(code, previous = first).names())
        assertThrows(AnalysisChanged::class.java) { source(code + " ", previous = first) }
        assertEquals(JsonPrimitive(false), source("class Partial { /*")["complete"])
    }

    @Test fun excludesOtherWorkspacesInvalidOptionsAndUnsupportedFiles() {
        val tool = ProjectTool.OUTLINE
        for (path in listOf("/tmp/a.kt", "~/workspace/../a.kt", "~/workspace2/A.kt", "~/workspace/A.txt", "~/workspace/sub\\A.kt")) {
            assertNull(ProjectQuery.parse(tool, mapOf("path" to JsonPrimitive(path))))
        }
        val path = mapOf("path" to JsonPrimitive("~/workspace/A.kt"))
        assertNull(ProjectQuery.parse(tool, path + ("offset" to JsonPrimitive(1))))
        assertNull(ProjectQuery.parse(tool, path + ("limit" to JsonPrimitive(21))))
        assertNull(ProjectQuery.parse(ProjectTool.REFERENCES, path))
        assertNull(ProjectQuery.parse(ProjectTool.BUILD, path + ("history_id" to JsonPrimitive("test"))))
        assertNull(ProjectQuery.parse(ProjectTool.CRASH, mapOf("history_id" to JsonPrimitive("test"))))
        assertThrows(CancellationException::class.java) {
            val q = ProjectQuery.parse(tool, path)!!
            scanSource(q.path!!, "class Name", q, AnalysisPage(q)) { throw CancellationException() }
        }
    }
}
