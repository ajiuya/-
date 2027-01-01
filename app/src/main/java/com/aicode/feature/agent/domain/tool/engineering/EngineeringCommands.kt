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
import com.aicode.feature.agent.domain.container.MAX_UNBOUNDED_CHARS
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.git.domain.unquoteGitPath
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

internal fun pageRows(
    session: EngineeringSession?, name: String, args: Args, source: String, filters: JsonObject,
    rows: Sequence<JsonObject>, complete: Boolean, metadata: JsonObjectBuilder.() -> Unit = {},
): JsonObject {
    val offset = args.number("offset", 0, 0..Int.MAX_VALUE)
    val limit = args.number("limit", 30, 1..100)
    val expected = args.optional("expectedSha256")
    require(offset == 0 || expected != null)
    val query = buildJsonObject {
        put("workspace", session?.ref?.stableKey); put("runtime", session?.identity)
        put("tool", name); put("source", source); put("complete", complete); put("filters", filters)
    }
    val sha256 = sha256Fingerprint(query.toString().toByteArray()).substringAfter(':')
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
private val combinedDiff = Regex("""^(?:diff --(?:cc|combined) |@@@)""", RegexOption.MULTILINE)
private val omittedTail = Regex("""\n\n…\[输出过长，已省略后续 [0-9]+ 个字符\]…\z""")

private fun CommandResult.gitLines(checkpoint: () -> Unit) = sequence {
    val end = if (outputTruncated) {
        val notice = omittedTail.find(output, maxOf(0, output.length - 80))
        val boundary = minOf(MAX_UNBOUNDED_CHARS, notice?.range?.first ?: output.length)
        output.lastIndexOf('\n', boundary - 1) + 1
    } else output.length
    var start = 0
    var count = 0
    while (start < end) {
        if (count++ % 128 == 0) checkpoint()
        val stop = output.indexOf('\n', start).takeIf { it >= 0 } ?: end
        yield(output.substring(start, stop).removeSuffix("\r"))
        start = stop + 1
    }
}

private fun renameSeparator(paths: String): Int {
    if (!paths.startsWith('"')) return paths.indexOf(" -> ")
    var i = 1
    while (i < paths.length) {
        when (paths[i++]) {
            '\\' -> i++
            '"' -> return if (paths.startsWith(" -> ", i)) i else -1
        }
    }
    return -1
}

private fun hideGitPath(path: String) = path.length !in 1..1024 || sensitivePath(path)

private fun statusRow(line: String): JsonObject? {
    if (line.length < 4 || line[2] != ' ' || line[0] !in " MADRCUT?!" || line[1] !in " MADRCUT?!") return null
    val paths = line.drop(3)
    val separator = if (line[0] in "RC" || line[1] in "RC") renameSeparator(paths).takeIf { it > 0 } ?: return null else null
    val old = separator?.let { unquoteGitPath(paths.substring(0, it)) }
    val path = unquoteGitPath(if (separator != null) paths.substring(separator + 4) else paths)
    return buildJsonObject {
        put("path", if (hideGitPath(path)) "[redacted]" else path)
        if (old != null) put("oldPath", if (hideGitPath(old)) "[redacted]" else old)
        put("index", line[0].toString()); put("worktree", line[1].toString()); put("untracked", line.startsWith("??"))
    }
}

private fun diffPath(line: String): String {
    val names = line.removePrefix("diff --git ")
    val split = names.length / 2
    if (names.getOrNull(split) != ' ') return ""
    val before = unquoteGitPath(names.substring(0, split))
    val after = unquoteGitPath(names.substring(split + 1))
    if (!before.startsWith("a/") || !after.startsWith("b/") || before.drop(2) != after.drop(2)) return ""
    return after.drop(2)
}

internal fun gitOutput(name: String, args: Args, result: CommandResult, checkpoint: () -> Unit): JsonObject =
    gitOutput(name, args, result, null, checkpoint)

private fun gitOutput(name: String, args: Args, result: CommandResult, session: EngineeringSession?, checkpoint: () -> Unit): JsonObject {
    val status = name == "gitStatus"
    val wanted = args.number("hunk", 0, 1..Int.MAX_VALUE)
    val staged = args.flag("staged")
    val lines = result.gitLines(checkpoint)
    val combined = !status && combinedDiff.containsMatchIn(result.output)
    val rows = sequence {
        var file = ""
        var hidden = false
        var block = 0
        var old = 0
        var new = 0
        var inHunk = false
        var privateBlock = false
        var skipCombined = false
        for (line in lines) {
            if (line.isEmpty()) continue
            if (status) {
                statusRow(line)?.let { yield(it) }
                continue
            }
            when {
                line.startsWith("diff --git ") -> {
                    file = diffPath(line)
                    hidden = hideGitPath(file)
                    inHunk = false
                    privateBlock = false
                    skipCombined = false
                }
                combined && combinedDiff.matchesAt(line, 0) -> {
                    skipCombined = true
                    inHunk = false
                    continue
                }
                skipCombined -> continue
                !inHunk && (line.startsWith("+++ b/") || line.startsWith("+++ \"b/")) -> {
                    val target = unquoteGitPath(line.drop(4).trimEnd('\t')).removePrefix("b/")
                    hidden = hidden || hideGitPath(target) || file.isNotEmpty() && file != target
                    file = target
                }
                line.startsWith("@@ ") -> {
                    val match = hunkHeader.find(line) ?: continue
                    old = match.groupValues[1].toIntOrNull() ?: continue
                    new = match.groupValues[2].toIntOrNull() ?: continue
                    block++; inHunk = true
                }
                !inHunk && !line.startsWith("Binary files ") && !line.startsWith("new mode ") -> continue
                inHunk && line.first() !in " +-\\" -> continue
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
    val filters = buildJsonObject {
        if (!status) {
            put("path", args.optional("path")); put("staged", staged); put("hunk", wanted)
        }
    }
    val source = sha256Fingerprint(result.output.toByteArray()).substringAfter(':')
    return pageRows(session, name, args, source, filters, rows, !result.outputTruncated && !combined) {
        if (status) put("branch", lines.firstOrNull { it.startsWith("## ") }?.drop(3)?.summary())
        else put("staged", staged)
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
    if (gitQuery) return ToolResult.Success(gitOutput(name, args, result, this, checkpoint))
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
    fun sourceTime(path: String): Long {
        checkPath(path)
        return if (files.isFile(path)) files.lastModified(path) else 0L
    }
    val sourceTimes = changed.associateWith(::sourceTime)
    val newest = sourceTimes.values.takeIf { times -> times.all { it > 0L } }?.maxOrNull()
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
    if (sourceTimes.any { (path, time) -> sourceTime(path) != time }) throw AnalysisChanged()
    return ToolResult.Success(buildJsonObject {
        put("changedFiles", JsonArray(changed.map(::JsonPrimitive))); put("evidence", evidence)
        put("executed", false); put("buildExitVerified", false)
    })
}
