package com.aicode.feature.agent.domain.container

import com.aicode.feature.agent.domain.container.chroot.ChrootFileIdentity
import com.aicode.feature.agent.domain.container.chroot.ChrootGradleAccessRequired
import com.aicode.feature.agent.domain.container.chroot.ChrootMobileBuildHomes
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.MobileBuildSettingsRepository
import com.aicode.feature.settings.domain.model.MobileBuildSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.inject.Inject
import javax.inject.Singleton

internal class MobileBuildInitScriptConflict : IOException("Mobile build init script conflicts with an existing file")

@Singleton
class MobileBuildConfigurator @Inject internal constructor(
    private val settingsRepository: MobileBuildSettingsRepository,
    private val containerSettingsRepository: ContainerSettingsRepository,
    private val containerInstaller: ContainerInstaller,
    private val chrootHomes: ChrootMobileBuildHomes
) {
    private val lock = Any()
    private val launchMutex = Mutex()
    @Volatile internal var repairRunningHome: suspend (ChrootInstance) -> Boolean = { false }

    internal suspend fun <T> withChrootLaunch(action: suspend () -> T): T = launchMutex.withLock { action() }

    enum class UpdateResult { SAVED, CHROOT_PENDING }

    suspend fun update(transform: (MobileBuildSettings) -> MobileBuildSettings) = withContext(Dispatchers.IO) {
        launchMutex.withLock { updateProfiles(transform) }
    }

    private suspend fun updateProfiles(transform: (MobileBuildSettings) -> MobileBuildSettings): UpdateResult {
        val attempted = mutableSetOf<ChrootInstance>()
        val inactive = mutableSetOf<ChrootInstance>()
        while (true) {
            var result: UpdateResult? = null
            try {
                containerSettingsRepository.withMobileBuildProfiles { profiles ->
                    synchronized(lock) {
                        val next = transform(settingsRepository.settings.value)
                        require(next.gradleHeapMb in MobileBuildSettings.GRADLE_HEAP_OPTIONS)
                        require(next.maxWorkers in MobileBuildSettings.WORKER_OPTIONS)
                        require(next.testHeapMb in MobileBuildSettings.TEST_HEAP_OPTIONS)
                        require(next.testMaxParallelForks in MobileBuildSettings.TEST_FORK_OPTIONS)
                        val changes = (profiles + ContainerProfile.BUILTIN_ALPINE).distinctBy { it.id }
                            .flatMap { changesFor(it, next, deferPrivateHome = it.chrootInstance in inactive) }
                        applyChanges(changes) { settingsRepository.save(next) }
                        result = if (inactive.isEmpty()) UpdateResult.SAVED else UpdateResult.CHROOT_PENDING
                    }
                }
                return checkNotNull(result)
            } catch (required: ChrootGradleAccessRequired) {
                if (!attempted.add(required.instance)) throw required
                if (!repairRunningHome(required.instance)) inactive.add(required.instance)
            }
        }
    }

    fun prepare(profile: ContainerProfile) {
        synchronized(lock) {
            applyChanges(changesFor(profile, settingsRepository.settings.value))
        }
    }

    internal fun prepareMountedHome(profile: ContainerProfile, identity: ChrootFileIdentity) {
        synchronized(lock) {
            applyChanges(changesFor(profile, settingsRepository.settings.value, identity))
        }
    }

    private fun changesFor(
        profile: ContainerProfile,
        settings: MobileBuildSettings,
        mountedHome: ChrootFileIdentity? = null,
        deferPrivateHome: Boolean = false
    ): List<MobileBuildFileChange> {
        if (profile.mode != ExecutionMode.LOCAL_PROOT || profile.rootfsSource is RootfsSource.RemoteSsh) return emptyList()
        val home = profile.env["HOME"]
        val gradleHome = profile.env["GRADLE_USER_HOME"]
        if (settings.enabled && (home != null && home != "/root" || gradleHome != null && gradleHome != "/root/.gradle")) return emptyList()
        if (profile.isChroot) {
            val instance = profile.chrootInstance ?: return emptyList()
            if (profile.extraBindings.isNotEmpty() || profile.extraArgs.isNotEmpty()) {
                throw IOException("CHROOT requires a dedicated profile without PRoot arguments or bindings")
            }
            return chrootHomes.changes(instance, mountedHome, settings, deferPrivateHome)
        }
        if (!containerInstaller.isInstalledFor(profile)) return emptyList()
        if (settings.enabled) {
            if (profile.extraArgs.any {
                    it == "-b" || it.startsWith("-b") || it.startsWith("--bind") ||
                        it == "-r" || it.startsWith("-r") || it.startsWith("--rootfs") ||
                        it == "-R" || it.startsWith("-R") || it.startsWith("-S")
                } || profile.extraBindings.withIndex().any { (index, binding) ->
                    val destination = binding.substringAfter(':', binding).trimEnd('!')
                    if (!destination.startsWith('/')) throw IOException("Container binding target must be absolute")
                    val target = File(destination).toPath().normalize().toString().trimEnd('/')
                    val mountedParents = listOf("/dev", "/proc", "/sys", "/system", "/root/workspace", "/root/.aicode") +
                        profile.extraBindings.filterIndexed { other, _ -> other != index }.map {
                            File(it.substringAfter(':', it).trimEnd('!')).toPath().normalize().toString().trimEnd('/')
                        }
                    if (mountedParents.any { it.isEmpty() || target == it || target.startsWith("$it/") }) {
                        throw IOException("Container binding target crosses another mounted directory")
                    }
                    val rootfs = containerInstaller.rootfsDirFor(profile)
                    val segments = mutableListOf<String>()
                    destination.split('/').forEach { part ->
                        when (part) {
                            "", "." -> Unit
                            ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
                            else -> segments += part
                        }
                        if (Files.isSymbolicLink(File(rootfs, segments.joinToString("/")).toPath())) {
                            throw IOException("Container binding target contains a symbolic link")
                        }
                    }
                    target.isEmpty() || target == "/root" || target.startsWith("/root/.gradle/") || target == "/root/.gradle"
                }) {
                throw IOException("Default Gradle user directory is redirected by a container binding")
            }
        }
        return MobileBuildGradleFiles.changes(containerInstaller.rootfsDirFor(profile), settings)
    }

    private fun applyChanges(changes: List<MobileBuildFileChange>, persist: () -> Unit = {}) {
        val applied = mutableListOf<MobileBuildFileChange>()
        try {
            changes.forEach { change ->
                change.write(change.after)
                applied += change
            }
            applied.forEach { it.verifyApplied() }
            persist()
        } catch (failure: Exception) {
            applied.asReversed().forEach { change ->
                try {
                    change.rollback()
                } catch (rollbackFailure: Exception) {
                    failure.addSuppressed(rollbackFailure)
                }
            }
            throw failure
        }
    }
}

internal interface MobileBuildTarget {
    val file: File
    fun read(): String?
    fun replace(expected: String?, content: String?)
}

internal class MobileBuildFileChange(private val target: MobileBuildTarget, val before: String?, val after: String?) {
    val file: File get() = target.file
    fun write(content: String?) = target.replace(before, content)
    fun rollback() = target.replace(after, before)
    fun verifyApplied() {
        if (target.read() != after) throw IOException("Gradle configuration changed before publication")
    }
}

private class ProotGradleTarget(private val rootfs: File, override val file: File) : MobileBuildTarget {
    override fun read(): String? {
        checkPath()
        return if (file.exists()) file.readText(Charsets.ISO_8859_1) else null
    }

    override fun replace(expected: String?, content: String?) {
        if (read() != expected) throw IOException("Gradle configuration changed during update")
        if (content == null) {
            Files.deleteIfExists(file.toPath())
            return
        }
        file.parentFile!!.mkdirs()
        checkPath()
        val temporary = Files.createTempFile(file.parentFile!!.toPath(), ".ajiu-mobile-", ".tmp")
        try {
            Files.write(temporary, content.toByteArray(Charsets.ISO_8859_1))
            checkPath()
            Files.move(temporary, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun checkPath() {
        MobileBuildGradleFiles.checkedFile(rootfs, file.relativeTo(rootfs).path)
    }
}

internal object MobileBuildGradleFiles {
    const val BEGIN = "# >>> Ajiu Workbench mobile build >>>"
    const val END = "# <<< Ajiu Workbench mobile build <<<"
    const val INIT_SCRIPT_NAME = "ajiu-mobile-build.gradle"
    private const val PANEL_ENABLED = "root.findProperty('aicodeMobileBuild')?.toString() == 'true'"
    internal val LEGACY_INIT_SCRIPTS = setOf(
        """
            // Ajiu Workbench mobile build
            import org.gradle.api.tasks.testing.Test

            gradle.projectsEvaluated {
                def root = gradle.rootProject
                if (root.findProperty('aicodeMobileBuild')?.toString() == 'true') {
                    def heap = root.findProperty('aicodeMobileTestHeap')?.toString()
                    if (heap == null || !(heap ==~ /[1-9][0-9]*[mMgG]/)) {
                        throw new GradleException('Invalid mobile test heap')
                    }
                    root.allprojects { project ->
                        project.tasks.withType(Test).configureEach {
                            maxHeapSize = heap
                            maxParallelForks = 1
                        }
                    }
                }
            }
        """.trimIndent() + "\n",
        testInitScript(PANEL_ENABLED),
        testInitScript("$PANEL_ENABLED && root.providers.gradleProperty('mobileBuild').orNull != 'true'")
    )
    val INIT_SCRIPT = testInitScript(
        "$PANEL_ENABLED && (org.gradle.util.GradleVersion.current() >= org.gradle.util.GradleVersion.version('6.2') " +
            "? root.providers.gradleProperty('mobileBuild').orNull != 'true' " +
            ": root.findProperty('mobileBuild')?.toString() != 'true')"
    )

    private fun testInitScript(condition: String) = """
        // Ajiu Workbench mobile build
        import org.gradle.api.tasks.testing.Test

        gradle.projectsEvaluated {
            def root = gradle.rootProject
            if ($condition) {
                def heap = root.findProperty('aicodeMobileTestHeap')?.toString()
                if (heap == null || !(heap ==~ /[1-9][0-9]*[mMgG]/)) {
                    throw new GradleException('Invalid mobile test heap')
                }
                def forks = root.findProperty('aicodeMobileTestForks')?.toString()
                if (forks == null || !(forks ==~ /[1-2]/)) {
                    throw new GradleException('Invalid mobile test forks')
                }
                root.allprojects { project ->
                    project.tasks.withType(Test).configureEach {
                        maxHeapSize = heap
                        maxParallelForks = forks.toInteger()
                    }
                }
            }
        }
    """.trimIndent() + "\n"

    fun changes(rootfs: File, settings: MobileBuildSettings): List<MobileBuildFileChange> = changes(
        settings, ProotGradleTarget(rootfs, File(rootfs, "root/.gradle/gradle.properties")),
        ProotGradleTarget(rootfs, File(rootfs, "root/.gradle/init.d/$INIT_SCRIPT_NAME"))
    )

    fun changes(settings: MobileBuildSettings, properties: MobileBuildTarget, init: MobileBuildTarget): List<MobileBuildFileChange> {
        val previous = properties.read()
        val updated = properties(previous.orEmpty(), settings)
        if (!settings.enabled) {
            val oldInit = init.read()
            return buildList {
                if (oldInit == INIT_SCRIPT || oldInit in LEGACY_INIT_SCRIPTS) {
                    add(MobileBuildFileChange(init, oldInit, null))
                }
                if (previous != null && updated != previous) add(MobileBuildFileChange(properties, previous, updated))
            }
        }
        val oldInit = init.read()
        if (oldInit != null && oldInit != INIT_SCRIPT && oldInit !in LEGACY_INIT_SCRIPTS) {
            throw MobileBuildInitScriptConflict()
        }
        return buildList {
            if (oldInit != INIT_SCRIPT) add(MobileBuildFileChange(init, oldInit, INIT_SCRIPT))
            if (previous != updated) add(MobileBuildFileChange(properties, previous, updated))
        }
    }

    fun properties(original: String, settings: MobileBuildSettings): String {
        val starts = Regex("(?:\\A|(?<=\\n))${Regex.escape(BEGIN)}\\r?(?=\\n|\\z)").findAll(original).toList()
        val ends = Regex("(?:\\A|(?<=\\n))${Regex.escape(END)}\\r?(?=\\n|\\z)").findAll(original).toList()
        val base = if (starts.isEmpty() && ends.isEmpty()) {
            original
        } else {
            if (starts.size != 1 || ends.size != 1) throw IOException("Invalid mobile build property markers")
            val start = starts.single().range.first
            val end = ends.single().range.last + 1
            if (start < 2 || original.substring(start - 2, start) != "\n\n" || end <= start) {
                throw IOException("Invalid mobile build property block")
            }
            val removalEnd = when {
                original.getOrNull(end) == '\n' -> end + 1
                end == original.length && original.endsWith(END) -> end
                else -> throw IOException("Invalid mobile build property block")
            }
            // Later user properties still need the separator when the original prefix had no final newline.
            val removalStart = if (removalEnd == original.length) start - 2 else start
            original.removeRange(removalStart, removalEnd)
        }
        if (!settings.enabled) return base
        // Two blank lines also terminate a trailing properties continuation without changing the original bytes.
        return base + "\n\n" + """
            $BEGIN
            org.gradle.jvmargs=-Xmx${settings.gradleHeapMb}m -XX:MaxMetaspaceSize=512m -XX:+UseParallelGC
            org.gradle.daemon=${settings.daemonEnabled}
            org.gradle.parallel=${settings.parallelEnabled}
            org.gradle.workers.max=${settings.maxWorkers}
            org.gradle.configuration-cache=${settings.configurationCacheEnabled}
            org.gradle.configuration-cache.problems=warn
            kotlin.compiler.runViaBuildToolsApi=${settings.kotlinIncrementalEnabled}
            kotlin.compiler.execution.strategy=in-process
            aicodeMobileBuild=true
            aicodeMobileTestHeap=${settings.testHeapMb}m
            aicodeMobileTestForks=${settings.testMaxParallelForks}
            $END
        """.trimIndent() + "\n"
    }

    fun checkedFile(rootfs: File, relative: String): File {
        if (Files.isSymbolicLink(rootfs.toPath())) throw IOException("Container root contains a symbolic link")
        var current = rootfs
        relative.split('/').forEach { part ->
            current = File(current, part)
            if (Files.isSymbolicLink(current.toPath())) throw IOException("Gradle configuration path contains a symbolic link")
        }
        if (current.exists() && !current.isFile) throw IOException("Gradle configuration path is not a file")
        return current
    }
}
