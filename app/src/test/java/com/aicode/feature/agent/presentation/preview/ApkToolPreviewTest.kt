package com.aicode.feature.agent.presentation.preview

import android.app.Application
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.toTransportString
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

private const val PIXEL = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

private fun apkTarget(name: String, data: JsonObject) = ToolPreviewTarget("call", name, "{}",
    ToolResult.Success(data).toTransportString(), ToolPreviewStage.COMPLETED)

internal fun asset(encoded: String = PIXEL, metadata: String? = null) = apkTarget("apkAssetPreview", buildJsonObject {
    put("entry", "res/drawable/icon.png")
    put("kind", "bitmap")
    put("section", "preview")
    put("thumbnailPng", encoded)
    if (metadata != null) put("metadata", metadata)
})

class ApkToolPreviewTest {
    private fun report(html: String) = apkTarget("apkReport", buildJsonObject {
        put("section", "html")
        put("summary", "metadata")
        put("html", html)
    })

    private fun ToolPreviewTarget.thumbnail() = apkThumbnailBytes(ToolPreviewSafety(name, arguments))

    @Test fun extractsOnlyInertHeadingsParagraphsAndLabeledCellsFromTheActualEnvelope() {
        val target = report("""<!doctype html><html lang="en"><head><meta charset="utf-8">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'"><title>Ignored</title></head>
            <body><h1>App &amp; resources</h1><p style="background:url(file:///private)">Size: <strong>42</strong></p>
            <h2>Libraries</h2><table><thead><tr><th>Name</th><th>Version</th></tr></thead>
            <tbody><tr><td>Test &lt;text&gt;</td><td>2.1</td></tr></tbody></table></body></html>""")
        val display = buildToolPreviewDisplay(target)
        assertEquals(listOf(
            ApkReportBlock("App & resources", heading = true),
            ApkReportBlock("Size: 42"),
            ApkReportBlock("Libraries", heading = true),
            ApkReportBlock(fields = listOf("Name" to "Test <text>", "Version" to "2.1")),
        ), display.apkReport)
        assertTrue(display.copyText.contains("metadata"))
        assertTrue(display.terminalBody.any { it.text.text.contains("metadata") })
    }

    @Test fun untrustedMarkupAndNonStaticResourcesFallBackToResultText() {
        for (tag in listOf("<script>alert(1)</script>", "<img src='file:///file'>", "<link rel='stylesheet' href='https://invalid.test/'>",
            "<style>@import 'external'</style>", "<a href='javascript:bad()'>go</a>", "<svg onload='bad()'></svg>", "<iframe></iframe>")) {
            val display = buildToolPreviewDisplay(report("$tag<p>visible</p>"))
            assertTrue(tag, display.apkReport.isEmpty())
            assertTrue(display.body.contains("metadata"))
        }
        assertTrue(buildToolPreviewDisplay(report(" ")).apkReport.isEmpty())
        assertTrue(buildToolPreviewDisplay(report("<p>" + "字".repeat(22_000) + "</p>")).apkReport.isEmpty())
        val full = "<p>end</p>".padStart(64 * 1024)
        assertEquals("end", buildToolPreviewDisplay(report(full)).apkReport.single().text)
        assertTrue(buildToolPreviewDisplay(report(" $full")).apkReport.isEmpty())
    }

    @Test fun decodingEntitiesCannotBypassTextRedactionOrPreviewSafety() {
        val target = report("<p>token&#61;hidden-value &#x202e;ok</p><table><tr><th>password</th></tr><tr><td>hidden-cell</td></tr></table>")
        val blocks = buildToolPreviewDisplay(target).apkReport
        assertTrue(blocks.isNotEmpty())
        assertTrue(blocks.first().text.contains("ok"))
        for (value in listOf("hidden-cell", "hidden-value", "\u202e")) assertFalse(blocks.toString().contains(value))
        for (name in listOf("apkReport", "apkAssetPreview")) {
            val hidden = target.copy(name = name, arguments = """{"path":"~/workspace/secret/app.apk"}""")
            assertTrue(buildToolPreviewDisplay(hidden).bodyHidden)
            assertTrue(buildToolPreviewDisplay(hidden).apkReport.isEmpty())
        }
    }

    @Test fun onlyExactCompletedToolsAcceptSuccessfulDirectObjects() {
        val data = buildJsonObject { put("html", "<h1>Title</h1>"); put("thumbnailPng", PIXEL) }
        for (name in listOf("apkReport", "apkAssetPreview")) {
            val target = apkTarget(name, data)
            val invalid = listOf(
                target.copy(name = "mcp__$name"), target.copy(name = name.uppercase()), target.copy(name = "readFile"),
                target.copy(arguments = "{\"entry\":\"assets/credentials.png\"}"), target.copy(arguments = "{"),
                target.copy(stage = ToolPreviewStage.PREPARING), target.copy(stage = ToolPreviewStage.RUNNING),
                target.copy(stage = ToolPreviewStage.FAILED), target.copy(content = data.toString()),
                target.copy(content = "[running]" + target.content), target.copy(content = target.content.dropLast(1)),
                target.copy(content = ToolResult.Partial(data, "partial").toTransportString()),
                target.copy(content = ToolResult.Success(JsonPrimitive(data.toString())).toTransportString()),
                target.copy(content = """{"status":"error","data":$data}"""),
                apkTarget(name, buildJsonObject { put("data", data) }),
                apkTarget(name, JsonObject(data + ("status" to JsonPrimitive("error")))),
                apkTarget(name, JsonObject(data + ("entry" to JsonPrimitive("assets/secret.png")))),
                apkTarget(name, JsonObject(data + ("section" to JsonPrimitive("structure")))),
            )
            for (input in invalid) {
                assertTrue(buildToolPreviewDisplay(input).apkReport.isEmpty())
                assertNull(input.thumbnail())
            }
        }
    }

    @Test fun imagePayloadDoesNotReplaceMetadataOrBecomeTextForCopy() {
        val target = asset()
        assertArrayEquals(Base64.getDecoder().decode(PIXEL), target.thumbnail())
        val display = buildToolPreviewDisplay(target)
        assertTrue(display.body.contains("res/drawable/icon.png"))
        assertFalse(display.copyText.contains(PIXEL))
        assertTrue(target.content.contains(PIXEL))
        assertNull(target.copy(arguments = """{"entry":"res/drawable/other.png"}""").thumbnail())
        assertNull(target.copy(arguments = """{"section":"structure"}""").thumbnail())
        assertNull(apkTarget("apkAssetPreview", buildJsonObject { put("thumbnailPng", PIXEL); put("thumbnailWidth", 10) }).thumbnail())
        assertNull(apkTarget("apkAssetPreview", buildJsonObject { put("thumbnailPng", PIXEL); put("kind", "vector") }).thumbnail())
    }

    @Test fun rejectsNonCanonicalBase64CorruptionAnimationAndExcessiveBytesOrEdges() {
        val png = Base64.getDecoder().decode(PIXEL)
        fun chunk(type: String, bytes: ByteArray): ByteArray {
            val data = type.toByteArray() + bytes
            return ByteBuffer.allocate(8 + data.size).putInt(bytes.size).put(data)
                .putInt(CRC32().apply { update(data) }.value.toInt()).array()
        }
        fun encode(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
        fun beforePixels(type: String, size: Int) = png.copyOf(33) + chunk(type, ByteArray(size)) + png.copyOfRange(33, png.size)
        for (type in listOf("acTL", "fcTL", "fdAT")) assertNull(asset(encode(beforePixels(type, 8))).thumbnail())
        for (width in listOf(0, 513, Int.MAX_VALUE)) {
            val header = png.copyOfRange(16, 29).apply { ByteBuffer.wrap(this).putInt(0, width) }
            val oversized = png.copyOf(8) + chunk("IHDR", header) + png.copyOfRange(33, png.size)
            assertNull(asset(encode(oversized)).thumbnail())
        }
        val exact = beforePixels("tEXt", 24 * 1024 - png.size - 12)
        assertArrayEquals(exact, asset(encode(exact)).thumbnail())
        for (value in listOf("", "data:image/png;base64,$PIXEL", PIXEL + "\n", PIXEL.dropLast(1), "!!!!", encode(png + 0.toByte()),
            encode(png.copyOf(png.size - 1)), encode(png.copyOf().apply { this[0] = 0 }), encode(png.copyOf().apply { this[40] = 0 }),
            encode(beforePixels("tEXt", 24 * 1024 - png.size - 11)))) assertNull(asset(value).thumbnail())
    }

    @Test fun studyInputsAreNeverEchoedAndSensitiveInputsAlsoHideResults() {
        val cases = listOf(
            "apkAnrTrace" to "logPath", "apkThreadGraph" to "logPath", "apkMemoryProfile" to "logPath",
            "apkPerformanceTrace" to "logPath", "apkNativeCrash" to "symbolsPath", "apkApiCompat" to "apiPath",
            "apkSourceLink" to "mappingPath", "apkSourceLink" to "sourcePaths", "apkSplitView" to "splitPaths",
            "apkKotlin" to "mappingPath", "apkComposeTree" to "mappingPath", "apkAsyncTrace" to "mappingPath",
            "apkRegressionTrace" to "basePath",
        )
        for ((name, key) in cases) {
            for (sensitive in listOf(true, false)) {
                val file = if (sensitive) "~/workspace/secret/operand.txt" else "~/workspace/operand.txt"
                val value = if (key.endsWith("Paths")) JsonArray(listOf(JsonPrimitive("~/workspace/first"), JsonPrimitive(file))) else JsonPrimitive(file)
                val data = buildJsonObject {
                    put("kind", "visible-metadata")
                    put("nested", buildJsonObject { put(key, value); put("stack_trace", "private-frame") })
                }
                val args = buildJsonObject { put("path", "~/workspace/demo.apk"); put(key, value); put("tool_title", "Read operand.txt") }
                val target = apkTarget(name, data).copy(arguments = args.toString())
                assertNull(name, safePreviewActionTitle(target))
                assertEquals("Inspect package", safePreviewActionTitle(target.copy(actionTitle = "Inspect package")))
                for (stage in ToolPreviewStage.entries) {
                    val display = buildToolPreviewDisplay(target.copy(stage = stage))
                    assertEquals("$name: $key", sensitive, display.bodyHidden)
                    assertEquals(!sensitive && stage != ToolPreviewStage.PREPARING, display.result.contains("visible-metadata"))
                    for (text in listOf(display.parameterText, display.taskArgs, display.taskResult, display.body, display.copyText)) {
                        assertFalse("$name: $key", text.contains("operand.txt") || text.contains("private-frame") || text.contains("~/workspace/first"))
                    }
                }
            }
        }
    }

    @Test fun linkedSourceAndSplitRowsAndTruncatedGapsDoNotEchoWorkspacePaths() {
        for ((name, field) in listOf("apkSourceLink" to "sourcePath", "apkSplitView" to "apk")) {
            val file = "~/workspace/private-operand/" + "dir/".repeat(20) + "file"
            val target = apkTarget(name, buildJsonObject {
                put("items", JsonArray(listOf(buildJsonObject { put(field, file); put("className", "demo.App") })))
                put("gaps", JsonArray(listOf(JsonPrimitive("${file.take(100)}: source_limit"), JsonPrimitive("sources: missing"))))
            })
            val display = buildToolPreviewDisplay(target)
            for (text in listOf(display.taskResult, display.body, display.copyText)) {
                assertFalse(text.contains("private-operand"))
                for (expected in listOf("demo.App", "source_limit", "sources: missing")) assertTrue(text.contains(expected))
            }
            assertTrue(target.content.contains("private-operand"))
        }
    }

    @Test fun incompleteOrMalformedApkPathsNeverUnlockOutput() {
        val target = apkTarget("apkSourceLink", buildJsonObject { put("kind", "unlabelled-body") })
        for (args in listOf(
            """{"sourcePaths":["~/workspace/secret/operand.kt""",
            """{"sourcePaths":[null]}""", """{"sourcePaths":"~/workspace/operand.kt"}""",
            """{"mappingPath":["~/workspace/operand.map"]}""",
            """{"source_paths":["~/workspace/credentials/operand.kt"]}""",
            """{"sourcePaths":${JsonArray(List(33) { JsonPrimitive("~/workspace/operand.kt") })}}""",
        )) {
            val display = buildToolPreviewDisplay(target.copy(arguments = args))
            assertTrue(display.bodyHidden)
            assertFalse(display.copyText.contains("unlabelled-body"))
            assertFalse(display.copyText.contains("operand"))
        }
        val split = target.copy(name = "apkSplit", arguments = """{"splitPaths":["~/workspace/secret/part.apk"]}""")
        assertTrue(hidesPreviewBody(split))
        assertFalse(buildToolPreviewDisplay(split).copyText.contains("part.apk"))
        val publicSplit = split.copy(arguments = """{"splitPaths":["~/workspace/part.apk"]}""")
        assertFalse(hidesPreviewBody(publicSplit))
        assertTrue(buildToolPreviewDisplay(publicSplit).parameterText.contains("part.apk"))
    }

    @Test fun stackFramesAreNotReusedAsActionTitles() {
        val target = apkTarget("apkRegressionTrace", buildJsonObject { put("kind", "app") }).copy(
            arguments = """{"stackTrace":"at demo.Frame.run(App.kt:1)\n  at demo.Other.run(App.kt:2)","tool_title":"at demo.Other.run(App.kt:2)"}""",
        )
        assertNull(safePreviewActionTitle(target))
        assertFalse(buildToolPreviewDisplay(target).taskArgs.contains("demo.Other"))
    }

    @Test fun mappingPathAndStackTraceFollowExistingPreviewRedaction() {
        val target = apkTarget("apkCrashTrace", buildJsonObject {
            put("kind", "visible"); put("stackTrace", "private-frame"); put("stack_trace", "private-frame")
        })
        val display = buildToolPreviewDisplay(target)
        assertTrue(display.copyText.contains("visible"))
        assertFalse(display.copyText.contains("private-frame"))
        val args = """{"path":"~/workspace/demo.apk","mappingPath":"~/workspace/secret/maps.txt"}"""
        val hidden = buildToolPreviewDisplay(target.copy(arguments = args))
        assertTrue(hidden.bodyHidden)
        assertFalse(hidden.copyText.contains("maps.txt"))
        assertFalse(hidden.copyText.contains("visible"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ApkToolThumbnailDecodeTest {
    @Test fun decodesAPngAsABitmapWithoutReadingAnAttachment() {
        val target = asset().copy(imagePath = "/not/a/thumbnail")
        val bitmap = requireNotNull(target.decodeApkThumbnail(ToolPreviewSafety(target.name, target.arguments)))
        try {
            assertEquals(1, bitmap.width)
            assertEquals(1, bitmap.height)
        } finally { bitmap.recycle() }
    }
}
