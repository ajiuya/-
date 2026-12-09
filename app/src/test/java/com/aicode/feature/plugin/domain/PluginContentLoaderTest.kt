package com.aicode.feature.plugin.domain

import com.aicode.feature.plugin.data.PluginFiles
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginContentLoaderTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun content(text: String = PluginCoreFixtures.manifest(), files: Map<String, String> = emptyMap()): ContentLoadResult {
        val root = temporary.newFolder()
        PluginCoreFixtures.tree(root, text, files)
        return PluginContentLoader.load(root, PluginCoreFixtures.manifestValue(text))
    }
    @Test fun skillsUseRealParserButCannotOverrideNamesOrExposeEditableSource() {
        val text = "---\nname: builtin\ndescription: |\n  first\n  second\nrequired_tools: [Bash]\n---\nInstructions."
        val result = content(files = mapOf("skills/hello.md" to text)) as ContentLoadResult.Ok
        val skill = result.content.skills.single().skill
        assertEquals("sample.plugin:hello", skill.name)
        assertEquals("first second", skill.description)
        assertEquals(listOf("Bash"), skill.requiredTools)
        assertNull(skill.dirPath)
    }
    @Test fun agentsUseRealParserAndHostNamespaceAndNoEditableFile() {
        val manifest = PluginCoreFixtures.manifest(""""agents":[{"id":"worker","file":"agents/worker.md"}]""")
        val result = content(manifest, mapOf("agents/worker.md" to "---\nname: Explore\ntools: [readFile]\n---\nInspect code.")) as ContentLoadResult.Ok
        val definition = result.content.agents.single().definition
        assertEquals("sample.plugin:worker", definition.name)
        assertEquals(listOf("readFile"), definition.allowedTools)
        assertNull(definition.filePath)
        assertNull(definition.providerId)
        assertNull(definition.model)
    }
    @Test fun boundProviderModelAndDeprecatedModeAreRejected() {
        val manifest = PluginCoreFixtures.manifest(""""agents":[{"id":"worker","file":"a.md"}]""")
        for (frontmatter in listOf("provider: paid", "model: paid", "mode: auto")) {
            assertTrue(frontmatter, content(manifest, mapOf("a.md" to "---\n$frontmatter\n---\nRun.")) is ContentLoadResult.Failed)
        }
    }
    @Test fun malformedAndDuplicateYamlCannotBypassParserFallback() {
        for (text in listOf("---\n[a,b]\n---\nbody", "---\nname: a\nname: b\n---\nbody", "---\nname: [\n---\nbody")) {
            assertTrue(content(files = mapOf("skills/hello.md" to text)) is ContentLoadResult.Failed)
        }
    }
    @Test fun emptyContributionBodyIsRejected() {
        assertTrue(content(files = mapOf("skills/hello.md" to "---\nname: a\n---\n")) is ContentLoadResult.Failed)
    }
    @Test fun runtimeAndDependenciesAreStaticAndHashedWithoutExecuting() {
        val manifest = PluginCoreFixtures.manifest(runtime = """{"type":"javascript","entry":"main.js","dependencies":{"tool":"npm","file":"package.json"}}""")
        val files = mapOf("main.js" to "throw new Error('must not execute')", "package.json" to """{"scripts":{"install":"touch should-not-exist"}}""")
        val result = content(manifest, files) as ContentLoadResult.Ok
        assertEquals(listOf("node", "main.js"), result.content.runtime?.command)
        assertEquals(PluginFiles.sha256(files.getValue("package.json").toByteArray()), result.content.runtime?.dependencies?.sha256)
        assertFalse(File(result.content.runtime?.installDir, "should-not-exist").exists())
    }
    @Test fun missingRuntimeAndSchemaFilesAreRejected() {
        val manifest = PluginCoreFixtures.manifest(""""tools":[{"id":"task","title":"Task","inputSchema":"schema.json","handler":"task"}]""",
            runtime = """{"type":"python","entry":"main.py"}""")
        assertTrue(content(manifest) is ContentLoadResult.Failed)
        assertTrue(content(manifest, mapOf("main.py" to "print('never executed')")) is ContentLoadResult.Failed)
    }
    @Test fun schemasRejectUnknownRefsDeepRecursionAndInvalidRequired() {
        fun valid(text: String) = PluginToolSchema.validate(PluginJson.parse(text) as JsonObject)
        assertFalse(valid("""{"type":"object","${'$'}ref":"#/loop"}"""))
        assertFalse(valid("""{"type":"object","properties":{"x":{"type":"string"}},"required":["y"]}"""))
        assertFalse(valid("""{"type":"object","properties":{"x":{"type":"unsupported"}}}"""))
        val deep = (1..10).fold("""{"type":"string"}""") { inner, _ -> """{"type":"array","items":$inner}""" }
        assertFalse(valid("""{"type":"object","properties":{"x":$deep}}"""))
    }
    @Test fun schemasSupportFiniteBasicObjectsArraysEnumsAndBounds() {
        val schema = PluginJson.parse("""{"type":"object","properties":{
            "title":{"type":"string","minLength":1,"maxLength":40},
            "count":{"type":"integer","minimum":0,"maximum":10},
            "mode":{"type":"string","enum":["safe","fast"]},
            "items":{"type":"array","items":{"type":"boolean"},"maxItems":8}
        },"required":["title"],"additionalProperties":false}""") as JsonObject
        assertTrue(PluginToolSchema.validate(schema))
    }
    @Test fun schemaLimitsRejectLargePropertiesAndWrongTypedEnums() {
        val properties = (1..129).joinToString(",") { "\"p$it\":{\"type\":\"string\"}" }
        assertFalse(PluginToolSchema.validate(PluginJson.parse("""{"type":"object","properties":{$properties}}""") as JsonObject))
        assertFalse(PluginToolSchema.validate(PluginJson.parse("""{"type":"object","properties":{"x":{"type":"boolean","enum":["true"]}}}""") as JsonObject))
    }
    @Test fun schemaAnnotationsAreAcceptedSeparatelyAndTogetherWithoutChangingValues() {
        val schemas = listOf(
            """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema","type":"object"}""",
            """{"type":"object","default":{"type":"not-a-schema","${'$'}ref":"data-only","nested":[null,true,42,1.5,"status"]}}""",
            """{"${'$'}schema":"https://example.invalid/static-annotation","type":"object","properties":{"op":{"type":"string","enum":["status","start"],"default":"status"}}}"""
        )
        for (text in schemas) {
            val schema = PluginJson.parse(text) as JsonObject
            assertTrue(PluginToolSchema.validate(schema))
            assertEquals(PluginJson.parse(text), schema)
        }
        for (literal in listOf("null", "true", "42", "1.5", "\"status\"", "[]", "{}")) {
            val schema = PluginJson.parse("""{"type":"object","properties":{"op":{"type":"string","default":$literal}}}""") as JsonObject
            assertTrue(literal, PluginToolSchema.validate(schema))
        }
    }
    @Test fun schemaUriAnnotationRequiresBoundedRootText() {
        for (literal in listOf("null", "42", "{}", "\"\"", JsonPrimitive("x".repeat(2049)).toString(), JsonPrimitive("line\nbreak").toString())) {
            val schema = PluginJson.parse("""{"${'$'}schema":$literal,"type":"object"}""") as JsonObject
            assertFalse(PluginToolSchema.validate(schema))
        }
        val nested = PluginJson.parse("""{"type":"object","properties":{"op":{"${'$'}schema":"https://example.invalid/nested","type":"string"}}}""") as JsonObject
        assertFalse(PluginToolSchema.validate(nested))
    }
    @Test fun annotationsCannotBypassUnsupportedKeywordsOrExistingSchemaValidation() {
        val invalid = listOf(
            """{"type":"object","${'$'}ref":"#/loop"}""",
            """{"type":"object","oneOf":[{"type":"object"}]}""",
            """{"type":"object","properties":{"op":{"type":"string","format":"uri"}}}""",
            """{"type":"object","unknown":true}""",
            """{"type":"object","properties":{"op":{"type":"string"}},"required":["missing"]}""",
            """{"type":"object","properties":{"op":{"type":"string","enum":[1]}}}""",
            """{"type":"object","properties":{"op":{"type":"string","enum":["status","status"]}}}""",
            """{"type":"object","properties":{"op":{"type":"unsupported"}}}"""
        )
        for (text in invalid) {
            val schema = PluginJson.parse(text) as JsonObject
            val annotated = JsonObject(schema + mapOf("\$schema" to JsonPrimitive("https://json-schema.org/draft/2020-12/schema"), "default" to JsonObject(emptyMap())))
            assertFalse(PluginToolSchema.validate(annotated))
        }
    }
    @Test fun defaultAnnotationsShareSchemaDepthAndNodeBudgets() {
        fun schema(value: JsonElement) = JsonObject(mapOf("type" to JsonPrimitive("object"), "default" to value))
        assertTrue(PluginToolSchema.validate(schema(JsonArray(List(254) { JsonPrimitive(it) }))))
        assertFalse(PluginToolSchema.validate(schema(JsonArray(List(255) { JsonPrimitive(it) }))))
        var nested: JsonElement = JsonPrimitive("leaf")
        repeat(7) { nested = JsonObject(mapOf("nested" to nested)) }
        assertTrue(PluginToolSchema.validate(schema(nested)))
        nested = JsonObject(mapOf("nested" to nested))
        assertFalse(PluginToolSchema.validate(schema(nested)))
        repeat(10_000) { nested = JsonObject(mapOf("nested" to nested)) }
        assertFalse(PluginToolSchema.validate(schema(nested)))
        val child = JsonObject(mapOf("type" to JsonPrimitive("string"), "default" to JsonArray(List(127) { JsonPrimitive(it) })))
        assertFalse(PluginToolSchema.validate(JsonObject(mapOf("type" to JsonPrimitive("object"),
            "properties" to JsonObject(mapOf("first" to child, "second" to child))))))
    }
    @Test fun workBuddyGatewayMinimalSchemaLoadsAsStaticContent() {
        val manifest = PluginCoreFixtures.manifest(""""tools":[{"id":"gateway","title":"Gateway","inputSchema":"schemas/gateway.input.json","handler":"gateway"}]""",
            runtime = """{"type":"javascript","entry":"main.js"}""", id = "lcs.workbuddy")
        val schema = """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema","type":"object","properties":{"op":{"type":"string","enum":["status","start"],"default":"status"}},"additionalProperties":false}"""
        val script = "require('fs').writeFileSync('should-not-exist', 'executed'); throw new Error('must not execute')"
        val result = content(manifest, mapOf("main.js" to script, "schemas/gateway.input.json" to schema)) as ContentLoadResult.Ok
        val tool = result.content.tools.single()
        assertEquals("lcs.workbuddy:gateway", tool.key)
        assertEquals(PluginJson.parse(schema), tool.inputSchema)
        assertFalse(tool.inputSchema.containsKey("required"))
        assertEquals(listOf("node", "main.js"), tool.runtime.command)
        assertEquals(script, tool.runtime.entryFile.readText())
        assertFalse(File(tool.runtime.installDir, "should-not-exist").exists())
    }
    @Test fun schemaFailuresIdentifyToolAndPathWithoutExposingAnnotationValues() {
        val manifest = PluginCoreFixtures.manifest(""""tools":[{"id":"gateway","title":"Gateway","inputSchema":"schemas/gateway.input.json","handler":"gateway"}]""",
            runtime = """{"type":"javascript","entry":"main.js"}""")
        val secrets = listOf("synthetic-default-secret", "synthetic-description-secret")
        val schemas = listOf(
            """{"type":"object","description":"${secrets[1]}","default":"${secrets[0]}","oneOf":[]}""" to "unsupported_schema",
            """{"type":"object","default":"${secrets[0]}","description":"${secrets[1]}""" to "invalid_json",
            "[]" to "schema_object_required"
        )
        for ((schema, reason) in schemas) {
            val result = content(manifest, mapOf("main.js" to "throw new Error('must not execute')", "schemas/gateway.input.json" to schema)) as ContentLoadResult.Failed
            val error = result.errors.single()
            assertEquals(PluginErrorCode.CONTENT_INVALID, error.code)
            assertEquals("tools.gateway.inputSchema:schemas/gateway.input.json $reason", error.detail)
            secrets.forEach { assertFalse(error.toString().contains(it)) }
        }
    }
    @Test fun contentReadAndFrontmatterFailuresHaveStableFieldsPathsAndReasons() {
        val manifest = PluginCoreFixtures.manifest(""""tools":[{"id":"gateway","title":"Gateway","inputSchema":"schemas/gateway.input.json","handler":"gateway"}]""",
            runtime = """{"type":"javascript","entry":"main.js"}""")
        val runtime = content(manifest) as ContentLoadResult.Failed
        assertEquals("runtime.entry:main.js unreadable_file", runtime.errors.single().detail)
        val schema = content(manifest, mapOf("main.js" to "throw new Error('must not execute')")) as ContentLoadResult.Failed
        assertEquals("tools.gateway.inputSchema:schemas/gateway.input.json unreadable_file", schema.errors.single().detail)
        val frontmatter = content(files = mapOf("skills/hello.md" to "---\nname: [synthetic-frontmatter-secret\n---\nbody")) as ContentLoadResult.Failed
        assertEquals("skills.hello.file:skills/hello.md invalid_frontmatter", frontmatter.errors.single().detail)
        assertFalse(frontmatter.errors.single().toString().contains("synthetic-frontmatter-secret"))
        val root = temporary.newFolder()
        PluginCoreFixtures.tree(root, manifest, mapOf("main.js" to "throw new Error('must not execute')"))
        File(root, "schemas/gateway.input.json").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(0xc3.toByte(), 0x28)) }
        val utf8 = PluginContentLoader.load(root, PluginCoreFixtures.manifestValue(manifest)) as ContentLoadResult.Failed
        assertEquals("tools.gateway.inputSchema:schemas/gateway.input.json invalid_utf8", utf8.errors.single().detail)
        listOf(runtime, schema, frontmatter, utf8).forEach { assertEquals(PluginErrorCode.CONTENT_INVALID, it.errors.single().code) }
    }
    @Test fun oversizedSchemaAnnotationsStayWithinTheExistingFileBudget() {
        val manifest = PluginCoreFixtures.manifest(""""tools":[{"id":"gateway","title":"Gateway","inputSchema":"schemas/gateway.input.json","handler":"gateway"}]""",
            runtime = """{"type":"javascript","entry":"main.js"}""")
        val schema = """{"type":"object","default":"${"x".repeat(PluginContentLoader.MAX_SCHEMA_BYTES)}"}"""
        val result = content(manifest, mapOf("main.js" to "throw new Error('must not execute')", "schemas/gateway.input.json" to schema)) as ContentLoadResult.Failed
        assertEquals(PluginErrorCode.CONTENT_INVALID, result.errors.single().code)
        assertEquals("tools.gateway.inputSchema:schemas/gateway.input.json unreadable_file", result.errors.single().detail)
    }
    @Test fun mcpFailuresDoNotExposeHeaderOrEnvironmentValues() {
        val manifest = PluginCoreFixtures.manifest(""""mcp":[{"id":"remote","file":"mcp/servers.json"}]""")
        for (server in listOf(
            """{"url":"https://example.invalid/mcp","headers":{"Authorization":{"value":"synthetic-header-secret"}}}""",
            """{"command":"never-execute","env":{"TOKEN":{"value":"synthetic-env-secret"}}}"""
        )) {
            val result = content(manifest, mapOf("mcp/servers.json" to """{"mcpServers":{"server":$server}}""")) as ContentLoadResult.Failed
            val error = result.errors.single()
            assertEquals(PluginErrorCode.CONTENT_INVALID, error.code)
            assertEquals("mcp.remote.file:mcp/servers.json invalid_mcp", error.detail)
            assertFalse(error.toString().contains("synthetic-header-secret"))
            assertFalse(error.toString().contains("synthetic-env-secret"))
        }
    }
    @Test fun contentLoadingPropagatesCancellationInsteadOfReportingInvalidContent() {
        val cancelled = CancellationException("synthetic-cancellation-secret")
        val directory = object : File(temporary.root, "cancelled-content") {
            override fun getAbsoluteFile(): File = throw cancelled
        }
        val manifest = PluginCoreFixtures.manifestValue(PluginCoreFixtures.manifest())
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            PluginContentLoader.load(directory, manifest)
        })
    }
    @Test fun allHtmlContributionsHaveAnIndependentExact2MiBBudget() {
        assertEquals(2 * 1024 * 1024, PluginContentLoader.MAX_PAGE_BYTES)
        val cases = listOf(
            """"configPage":"page.html"""" to "configPage",
            """"workspaceTools":[{"id":"work","title":"Work","pageFile":"page.html"}]""" to "workspaceTools.work.pageFile",
            """"uiEntries":[{"id":"settings","slot":"settings.general","title":"Settings","page":"page.html"}]""" to "uiEntries.settings.page",
            """"overlay":{"purpose":"Fixture overlay","surfaces":[{"id":"panel","page":"page.html"}]}""" to "overlay.surfaces.panel.page"
        )
        val html = "<html>" + "x".repeat(2 * 1024 * 1024 - 13) + "</html>"
        assertEquals(2 * 1024 * 1024, html.toByteArray(Charsets.UTF_8).size)
        cases.forEach { (contributions, field) ->
            val manifest = PluginCoreFixtures.manifest(contributions)
            assertTrue(field, content(manifest, mapOf("page.html" to html)) is ContentLoadResult.Ok)
            val failure = content(manifest, mapOf("page.html" to html + "x")) as ContentLoadResult.Failed
            assertEquals(PluginErrorCode.CONTENT_INVALID, failure.errors.single().code)
            assertEquals("$field:page.html unreadable_file", failure.errors.single().detail)
        }
    }
    @Test fun skillsAndAgentsRetainTheExact512KiBBudget() {
        assertEquals(512 * 1024, PluginContentLoader.MAX_CONTENT_BYTES)
        val skill = "x".repeat(512 * 1024)
        assertTrue(content(files = mapOf("skills/hello.md" to skill)) is ContentLoadResult.Ok)
        val skillFailure = content(files = mapOf("skills/hello.md" to skill + "x")) as ContentLoadResult.Failed
        assertEquals("skills.hello.file:skills/hello.md unreadable_file", skillFailure.errors.single().detail)
        val manifest = PluginCoreFixtures.manifest(""""agents":[{"id":"worker","file":"agent.md"}]""")
        val header = "---\nname: worker\n---\n"
        val agent = header + "x".repeat(512 * 1024 - header.length)
        assertTrue(content(manifest, mapOf("agent.md" to agent)) is ContentLoadResult.Ok)
        val agentFailure = content(manifest, mapOf("agent.md" to agent + "x")) as ContentLoadResult.Failed
        assertEquals("agents.worker.file:agent.md unreadable_file", agentFailure.errors.single().detail)
    }
    @Test fun dependencyDeclarationsKeepTheirIndependent4MiBBudget() {
        for ((tool, type, path) in listOf(Triple("npm", "javascript", "package.json"), Triple("pip", "python", "requirements.txt"))) {
            val entry = if (tool == "npm") "main.js" else "main.py"
            val manifest = PluginCoreFixtures.manifest(runtime = """{"type":"$type","entry":"$entry","dependencies":{"tool":"$tool","file":"$path"}}""")
            val text = if (tool == "npm") "{}" + " ".repeat(4 * 1024 * 1024 - 2) else "x".repeat(4 * 1024 * 1024)
            val accepted = content(manifest, mapOf(entry to "never execute", path to text)) as ContentLoadResult.Ok
            assertEquals(4L * 1024 * 1024, accepted.content.runtime!!.dependencies!!.file.length())
            val rejected = content(manifest, mapOf(entry to "never execute", path to text + "x")) as ContentLoadResult.Failed
            assertEquals("runtime.dependencies.file:$path unreadable_file", rejected.errors.single().detail)
        }
    }
    @Test fun runtimeEntryKeepsItsExact4MiBBudgetInsteadOfUsingThePageBudget() {
        val manifest = PluginCoreFixtures.manifest(runtime = """{"type":"javascript","entry":"main.js"}""")
        val script = " ".repeat(4 * 1024 * 1024)
        val accepted = content(manifest, mapOf("main.js" to script)) as ContentLoadResult.Ok
        assertEquals(4L * 1024 * 1024, accepted.content.runtime!!.entryFile.length())
        val rejected = content(manifest, mapOf("main.js" to script + "x")) as ContentLoadResult.Failed
        assertEquals("runtime.entry:main.js unreadable_file", rejected.errors.single().detail)
    }
    @Test fun configWorkspaceAndSlotPagesAreAllStaticHtmlContributions() {
        val manifest = PluginCoreFixtures.manifest(""""configPage":"config.html","workspaceTools":[{"id":"work","title":"Work","pageFile":"work.html"}],"uiEntries":[{"id":"settings","slot":"settings.general","title":"Settings","page":"settings.html"}]""")
        val result = content(manifest, mapOf("config.html" to "<html>config</html>", "work.html" to "<html>work</html>", "settings.html" to "<html>settings</html>")) as ContentLoadResult.Ok
        assertEquals(setOf("config", "work", "settings"), result.content.pages.map { it.localId }.toSet())
    }
    @Test fun symlinkResourceIsNeverFollowed() {
        val root = temporary.newFolder()
        PluginCoreFixtures.tree(root)
        val skill = File(root, "skills/hello.md")
        assertTrue(skill.delete())
        val outside = temporary.newFile("outside.md").apply { writeText("Outside") }
        Files.createSymbolicLink(skill.toPath(), outside.toPath())
        assertTrue(PluginContentLoader.load(root, PluginCoreFixtures.manifestValue(PluginCoreFixtures.manifest())) is ContentLoadResult.Failed)
        assertEquals("Outside", outside.readText())
    }
}
