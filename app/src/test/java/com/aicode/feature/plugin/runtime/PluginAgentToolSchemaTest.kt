package com.aicode.feature.plugin.runtime

import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginContribution
import com.aicode.feature.plugin.domain.PluginJson
import com.aicode.feature.plugin.domain.PluginRuntime
import com.aicode.feature.plugin.domain.PluginTool
import com.aicode.feature.plugin.domain.PluginToolSchema
import com.google.gson.Gson
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class PluginAgentToolSchemaTest {
    @Test fun nullAnnotationsSurviveBusinessAndModelSchemaJsonEncoding() {
        val schemas = listOf(
            """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema","type":"object","default":null}""",
            """{"type":"object","default":{"value":null,"list":[null,{"value":null},"null"]},"properties":{"op":{"type":"string","default":null}}}""",
            """{"type":"object","properties":{"choice":{"type":"null","enum":[null],"default":null}}}""",
            """{"type":"object","properties":{"values":{"type":"array","items":{"type":"string","default":null},"default":[null,"null",{"value":null}]}}}"""
        )
        for (text in schemas) {
            val schema = PluginJson.parse(text) as JsonObject
            assertTrue(PluginToolSchema.validate(schema))
            val capture = mockk<PluginCapture>()
            every { capture.id } returns "sample.plugin"
            val gateway = mockk<PluginHostGateway>()
            val runtime = mockk<PluginRuntimeManager>()
            val pluginRuntime = PluginRuntime("sample.plugin", "javascript", File("unused-plugin"), File("unused-plugin/main.js"), listOf("node", "main.js"))
            val definition = PluginTool("sample.plugin", "gateway", LocalizedText.single("Gateway"), LocalizedText.single("Static schema"),
                schema, "gateway", pluginRuntime)
            val tool = PluginAgentTool(mockk(), PluginContribution(capture, definition), gateway, runtime)
            for (exported in listOf(tool.toJsonSchema(), tool.toModelJsonSchema())) {
                val encoded = Gson().toJson(exported)
                assertEquals(schema, PluginJson.parse(encoded))
                assertEquals(schema, PluginJson.parse(text))
            }
            val args = JsonObject(emptyMap())
            assertTrue(PluginAgentTool.acceptsArguments(schema, args))
            assertTrue(args.isEmpty())
            verify { listOf(gateway, runtime) wasNot Called }
        }
    }

    @Test fun schemaNullEncodingDoesNotEnableNullSerializationForOtherRequestFields() {
        val schema = PluginJson.parse("""{"type":"object","default":null}""") as JsonObject
        val capture = mockk<PluginCapture>()
        every { capture.id } returns "sample.plugin"
        val definition = PluginTool("sample.plugin", "gateway", LocalizedText.single("Gateway"), LocalizedText.single("Static schema"),
            schema, "gateway", PluginRuntime("sample.plugin", "javascript", File("unused-plugin"), File("unused-plugin/main.js"), listOf("node", "main.js")))
        val tool = PluginAgentTool(mockk(), PluginContribution(capture, definition), mockk(), mockk())
        val request = linkedMapOf<String, Any?>("parameters" to tool.toModelJsonSchema(), "omit" to null, "keep" to "null")
        val encoded = PluginJson.parse(Gson().toJson(request)) as JsonObject
        assertEquals(schema, encoded["parameters"])
        assertFalse(encoded.containsKey("omit"))
        assertEquals(PluginJson.parse("\"null\""), encoded["keep"])
    }
}
