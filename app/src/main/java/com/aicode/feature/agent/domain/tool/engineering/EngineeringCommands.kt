package com.aicode.feature.agent.domain.tool.engineering

import com.aicode.feature.agent.domain.analysis.AnalysisChanged
import com.aicode.feature.agent.domain.analysis.AnalysisLimit
import com.aicode.feature.agent.domain.analysis.MAX_LOG_BYTES
import com.aicode.feature.agent.domain.analysis.ProjectQuery
import com.aicode.feature.agent.domain.analysis.ProjectTool
import com.aicode.feature.agent.domain.analysis.analysisBytes
import com.aicode.feature.agent.domain.analysis.diagnose
import com.aicode.feature.agent.domain.analysis.sources
import com.aicode.feature.agent.domain.analysis.summary
import com.aicode.feature.agent.domain.analysis.workspaceFile
import com.aicode.feature.agent.domain.container.CommandEngine
import com.aicode.feature.agent.domain.container.CommandResult
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.workspace.domain.sha256Fingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val commandTools = setOf("gitStatus", "gitDiff", "androidEnv", "runTests")
private val testTask = Regex("""(?::[a-zA-Z0-9_][a-zA-Z0-9_.-]*)*:test(?:[A-Z][a-zA-Z0-9_]*UnitTest|UnitTest)?""")
private val selector = Regex("""[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+""")
private const val git = "git --no-optional-locks --literal-pathspecs -c core.fsmonitor=false -c core.quotepath=false -c color.ui=false"
private val environmentProbe = """
    if command -v java >/dev/null; then java -version 2>&1; fi
    if command -v javac >/dev/null; then javac -version 2>&1; fi
    if command -v gradle >/dev/null; then printf 'gradle-installed\n'; fi
    if [ -x ./gradlew ]; then printf 'wrapper-executable\n'; fi
    sdk="${'$'}{ANDROID_HOME:-${'$'}ANDROID_SDK_ROOT}"
    if [ -f local.properties ] && [ ! -L local.properties ]; then
        while IFS='=' read -r key val || [ -n "${'$'}key" ]; do
            if [ "${'$'}key" = sdk.dir ]; then sdk="${'$'}val"; fi
        done < local.properties
    fi
    if [ -n "${'$'}sdk" ] && [ -d "${'$'}sdk" ]; then
        printf 'sdk-directory\n'
        for p in "${'$'}sdk"/platforms/android-*; do if [ -f "${'$'}p/android.jar" ]; then printf 'platform=%s\n' "${'$'}{p##*/}"; fi; done
        for n in "${'$'}sdk"/ndk/*; do if [ -f "${'$'}n/source.properties" ]; then printf 'ndk=%s\n' "${'$'}{n##*/}"; fi; done
    fi
    if [ -n "${'$'}ANDROID_NDK_HOME" ] && [ -f "${'$'}ANDROID_NDK_HOME/source.properties" ]; then printf 'ndk-home\n'; fi
""".trimIndent()

internal fun engineeringCommand(name: String, args: Args): String = when (name) {
    "gitStatus" -> "$git status --porcelain=v1 --branch --untracked-files=all --ignore-submodules=all"
    "gitDiff" -> {
        val file = args.optional("path")?.let {
            require(workspaceFile(it))
            " '" + it.removePrefix("$HOME/").replace("'", "'\\''") + "'"
        }.orEmpty()
        val cached = if (args.flag("staged")) " --cached" else ""
        "$git diff$cached --no-ext-diff --no-textconv --no-renames --ignore-submodules=all --src-prefix=a/ --dst-prefix=b/ --no-color --unified=3 --$file"
    }
    "androidEnv" -> environmentProbe
    "runTests" -> {
        val task = args.string("task")
        require(task.length in 1..180 && testTask.matches(task))
        val tests = if ("tests" in args) args["tests"] as? JsonArray ?: throw IllegalArgumentException() else null
        require(tests == null || tests.size in 1..32)
        buildString {
            append("./gradlew ").append(task)
            for (test in tests.orEmpty()) {
                require(test is JsonPrimitive && test.isString && test.content.length <= 256 && selector.matches(test.content))
                append(" --tests ").append(test.content)
            }
            append(" --console=plain")
        }
    }
    else -> throw IllegalArgumentException()
}

internal fun pageRows(args: Args, sha256: String, rows: Sequence<JsonObject>, complete: Boolean, metadata: JsonObjectBuilder.() -> Unit = {}): JsonObject {
    val offset = args.number("offset", 0, 0..Int.MAX_VALUE)
    val limit = args.number("limit", 30, 1..100)
    val expected = args.optional("expectedSha256")
    require(offset == 0 || expected != null)
    if (expected != null && !expected.equals(sha256, true)) throw AnalysisChanged()
    var size = 0
    val result = mutableListOf<JsonObject>()
    var more = false
    for (row in rows.drop(offset)) {
        size += row.toString().toByteArray().size
        if (size > 48 * 1024 || result.size == limit) { more = true; break }
        result.add(row)
    }
    if (more && result.isEmpty()) throw AnalysisLimit()
    return buildJsonObject {
        put("sha256", sha256)
        put("offset", offset)
        put("complete", complete)
        put("nextOffset", if (more) JsonPrimitive(offset + result.size) else JsonNull)
        put("items", JsonArray(result))
        metadata()
    }.also { if (it.toString().toByteArray().size > 64 * 1024) throw AnalysisLimit() }
}

private val privateFile = Regex("""(?i)(?:^|/)(?:\.env(?:\..*)?|[^/]*(?:credential|secret|keystore)[^/]*|id_rsa|id_ed25519|local\.properties|[^/]*\.(?:pem|p12|pfx|key|jks))(?:/|$)""")
internal fun sensitivePath(path: String) = privateFile.containsMatchIn(path)
private val hunkHeader = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")
internal fun gitOutput(name: String, args: Args, result: CommandResult, checkpoint: () -> Unit): JsonObject {
    val status = name == "gitStatus"
    val wanted = args.number("hunk", 0, 1..Int.MAX_VALUE)
    val rows = sequence {
        var file = ""
        var hidden = false
        var block = 0
        var old = 0
        var new = 0
        var inHunk = false
        var privateBlock = false
        for ((i, line) in result.output.lineSequence().withIndex()) {
            if (i % 128 == 0) checkpoint()
            if (line.isEmpty()) continue
            if (status) {
                if (line.length < 4 || line[2] != ' ' || line[0] !in " MADRCUT?!" || line[1] !in " MADRCUT?!") continue
                val path = line.drop(3)
                yield(buildJsonObject {
                    put("path", if (privateFile.containsMatchIn(path)) "[redacted]" else path.take(1024))
                    put("index", line[0].toString()); put("worktree", line[1].toString()); put("untracked", line.startsWith("??"))
                })
                continue
            }
            when {
                line.startsWith("diff --git ") -> {
                    file = line.substringAfter(" b/", "").take(1024)
                    hidden = file.isEmpty() || privateFile.containsMatchIn(file)
                    inHunk = false
                    privateBlock = false
                }
                !inHunk && line.startsWith("+++ b/") -> {
                    file = line.drop(6).trimEnd('\t').take(1024)
                    hidden = privateFile.containsMatchIn(file)
                }
                line.startsWith("@@ ") -> {
                    val match = hunkHeader.find(line) ?: continue
                    old = match.groupValues[1].toIntOrNull() ?: continue
                    new = match.groupValues[2].toIntOrNull() ?: continue
                    block++; inHunk = true
                }
                !inHunk && !line.startsWith("Binary files ") && !line.startsWith("new mode ") -> continue
            }
            val marker = line.first()
            val before = if (inHunk && (marker == '-' || marker == ' ')) old++ else null
            val after = if (inHunk && (marker == '+' || marker == ' ')) new++ else null
            if ("-----BEGIN " in line && "PRIVATE KEY" in line) privateBlock = true
            val secret = privateBlock
            if ("-----END " in line && "PRIVATE KEY" in line) privateBlock = false
            if (wanted != 0 && (!inHunk || wanted != block)) continue
            if (hidden && inHunk && marker != '@') continue
            yield(buildJsonObject {
                put("path", if (hidden) "[redacted]" else file)
                if (inHunk) put("hunk", block)
                before?.let { put("oldLine", it) }; after?.let { put("newLine", it) }
                val content = line.drop(1)
                val safe = content.summary()
                put("text", when {
                    hidden || secret -> "[redacted]"
                    "[redacted]" in safe || content.any { it.isISOControl() && it != '\t' } -> marker + safe
                    else -> line.take(513)
                })
                if (line.length > 513) put("truncated", true)
            })
        }
    }
    return pageRows(args, sha256Fingerprint(result.output.toByteArray()).substringAfter(':'), rows, !result.outputTruncated) {
        if (status) put("branch", result.output.lineSequence().firstOrNull { it.startsWith("## ") }?.drop(3)?.summary())
        else put("staged", args.flag("staged"))
    }
}

private fun EngineeringSession.environment(args: Args, output: String): JsonObject {
    val lines = output.lineSequence().map { it.trim() }.toSet()
    val script = args.optional("path")?.also { require(workspaceFile(it) && it.substringAfterLast('/') in setOf("build.gradle", "build.gradle.kts")) }
        ?: listOf("app/build.gradle.kts", "app/build.gradle", "build.gradle.kts", "build.gradle").map { "$HOME/$it" }.firstOrNull(files::isFile)
    val text = script?.let { read(it) }.orEmpty()
    val setting = """(?m)^[ \t]*(?:android[ \t]*\{[ \t]*)?"""
    val sdk = Regex("""${setting}compileSdk(?:Version)?\s*[=(]?\s*(\d{1,3})\b""").find(text)?.groupValues?.get(1)
    val ndk = Regex("""${setting}ndkVersion\s*=?\s*["']([0-9.]+)["']""").find(text)?.groupValues?.get(1)
    val wrapper = "$HOME/gradle/wrapper/gradle-wrapper.properties"
    val gradle = if (files.isFile(wrapper)) Regex("""gradle-([0-9.]+)-(?:bin|all)\.zip""").find(read(wrapper))?.groupValues?.get(1) else null
    val javac = lines.firstNotNullOfOrNull { Regex("""^javac ([0-9._+\-]+)$""").matchEntire(it)?.groupValues?.get(1) }
    fun versions(prefix: String) = lines.mapNotNull { Regex("^$prefix=([0-9A-Za-z.-]{1,60})$").matchEntire(it)?.groupValues?.get(1) }.sorted().take(64)
    val platforms = versions("platform")
    val ndks = versions("ndk")
    return buildJsonObject {
        put("moduleScript", script); put("requiredSdk", sdk); put("requiredNdk", ndk); put("gradleWrapperVersion", gradle)
        put("javac", javac); put("java", lines.firstNotNullOfOrNull { Regex("""^(?:openjdk|java) version "([0-9._+\-]+)"""").find(it)?.groupValues?.get(1) })
        put("platforms", JsonArray(platforms.map(::JsonPrimitive))); put("ndks", JsonArray(ndks.map(::JsonPrimitive)))
        put("wrapperExecutable", "wrapper-executable" in lines); put("gradleOnPath", "gradle-installed" in lines)
        put("ndkHomeAvailable", "ndk-home" in lines)
        put("gaps", buildJsonArray {
            if (javac == null) add(JsonPrimitive("JDK"))
            if ("sdk-directory" !in lines) add(JsonPrimitive("SDK"))
            if (sdk != null && "android-$sdk" !in platforms) add(JsonPrimitive("android-$sdk"))
            if (ndk != null && ndk !in ndks) add(JsonPrimitive("ndk-$ndk"))
            if ("wrapper-executable" !in lines && "gradle-installed" !in lines) add(JsonPrimitive("Gradle"))
        })
        put("staticCheck", true)
    }
}

internal suspend fun EngineeringSession.command(name: String, args: Args, engine: CommandEngine, directory: String): ToolResult {
    val command = engineeringCommand(name, args)
    val gitQuery = name == "gitDiff" || name == "gitStatus"
    if (gitQuery) {
        checkPath("$HOME/.git")
        require(files.isDirectory("$HOME/.git"))
    }
    if (name == "runTests") {
        checkPath("$HOME/gradlew")
        require(files.isFile("$HOME/gradlew"))
        val module = args.string("task").substringBeforeLast(':').replace(':', '/')
        val script = listOf("build.gradle.kts", "build.gradle").map { "$HOME$module/$it" }.firstOrNull(files::isFile)
        checkPath(requireNotNull(script))
    }
    val timeout = args.number("timeout", if (name == "runTests") 600 else 60, 1..1800) * 1000L
    checkpoint()
    val result = try {
        if (gitQuery) engine.runCommandSyncUnbounded(command, directory, timeout)
        else engine.runCommandSyncWithExit(command, directory, timeout)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (name != "runTests" || failure is LocalRuntimeAuthorizationRequired) throw failure
        CommandResult("", null, outputTruncated = true)
    }
    checkpoint()
    if (result.exitCode != 0 && name != "runTests") return ToolResult.Error("Command exit: ${result.exitCode ?: "unknown"}", "ENGINEERING_COMMAND_FAILED")
    if (gitQuery) return ToolResult.Success(gitOutput(name, args, result, checkpoint))
    if (name == "androidEnv") {
        if (result.outputTruncated) throw AnalysisLimit()
        return ToolResult.Success(environment(args, result.output))
    }
    val report = buildJsonObject {
        put("task", args.string("task")); put("exitCode", result.exitCode); put("truncated", result.outputTruncated)
        put("outcome", when (result.exitCode) { null -> "unknown"; 0 -> "task_succeeded"; else -> "task_failed" })
        put("diagnostics", JsonArray(result.output.lineSequence().filter { line ->
            line.contains("FAILED") || line.contains("Exception") || line.contains("error", true) || line.contains("tests completed") ||
                line.startsWith("BUILD ") || line.startsWith("> Task ") || line.startsWith("e: ") || line.startsWith("> ")
        }.map { JsonPrimitive(it.summary()) }.toList().takeLast(20)))
    }
    return if (result.exitCode == 0) ToolResult.Success(report) else ToolResult.Partial(report, "Check the task exit and test reports before retrying.")
}

internal fun EngineeringSession.verify(args: Args): ToolResult {
    val changed = args.paths()
    val newest = changed.map { path -> checkPath(path); files.lastModified(path) }.let { times -> if (times.any { it <= 0L }) null else times.maxOrNull() }
    val evidence = buildJsonObject {
        for ((field, tool) in listOf("buildLog" to ProjectTool.BUILD, "testReport" to ProjectTool.TEST)) {
            val path = args.optional(field)
            if (path == null) { put(field, "missing"); continue }
            checkPath(path)
            if (!files.isFile(path)) { put(field, "missing"); continue }
            val time = files.lastModified(path)
            val query = ProjectQuery.parse(tool, mapOf("path" to JsonPrimitive(path), "limit" to JsonPrimitive(3))) ?: throw IllegalArgumentException()
            val data = try {
                if (tool == ProjectTool.TEST) query.sources(files, root, checkpoint)
                else query.diagnose(root.analysisBytes(path, MAX_LOG_BYTES, checkpoint), checkpoint = checkpoint)
            } catch (changedInput: AnalysisChanged) {
                throw changedInput
            } catch (failure: java.io.IOException) {
                if (failure is LocalRuntimeAuthorizationRequired) throw failure
                put(field, "unreadable_or_incomplete")
                continue
            }
            if (files.lastModified(path) != time) throw AnalysisChanged()
            val freshness = when {
                newest == null || time <= 0L || time == newest -> "unknown"
                time < newest -> "stale"
                else -> "newer"
            }
            put(field, buildJsonObject {
                put("freshness", freshness); put("summary", data)
                fun count(key: String) = (data[key] as? JsonPrimitive)?.intOrNull ?: 0
                put("assessment", when {
                    freshness != "newer" -> "not_current"
                    data["complete"] != JsonPrimitive(true) -> "incomplete"
                    count("errors") + count("failed") + count("error") > 0 -> "failures_recorded"
                    tool == ProjectTool.BUILD -> "exit_unknown"
                    count("passed") == 0 -> "no_passing_cases"
                    count("skipped") > 0 -> "some_skipped"
                    else -> "reported_cases_passed"
                })
                if (tool == ProjectTool.BUILD) put("exitCode", JsonNull)
            })
        }
    }
    return ToolResult.Success(buildJsonObject {
        put("changedFiles", JsonArray(changed.map(::JsonPrimitive))); put("evidence", evidence)
        put("executed", false); put("buildExitVerified", false)
    })
}
