package com.aicode.feature.plugin.runtime

import com.aicode.feature.plugin.data.PluginFiles
import com.aicode.feature.plugin.data.PluginRegistryStore
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginJson
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal class PluginDependencyStore(private val root: File) {
    @Serializable
    private data class Complete(
        val schema: Int = 2,
        val key: String,
        val generation: String,
        val inputs: String,
        val target: String,
        val tool: String,
        val shared: Boolean,
        val directoryIdentity: String,
        val outputIdentity: String
    )

    @Serializable
    private data class Binding(
        val schema: Int = 2,
        val key: String,
        val generation: String,
        val completeHash: String,
        val inputs: String,
        val target: String,
        val content: String,
        val image: String
    )

    internal class Generation(
        val directory: File,
        val key: String,
        val id: String,
        val shared: Boolean,
        val owned: Boolean,
        val identity: String,
        var complete: Boolean
    ) {
        fun output(tool: String): File = if (tool == "npm") File(directory, if (shared) "node_modules" else "image/node_modules")
            else File(directory, "python")
        fun image(capture: PluginCapture): File = File(directory, if (shared) "images/${capture.contentHash}" else "image")
    }

    data class Selection(val bindingHash: String, val directory: File, val image: File, val python: File, val target: String)

    fun key(capture: PluginCapture, inputs: PluginDependencyImage.Inputs, target: PluginDependencyTarget): String {
        val source = capture.record.source
        val sourceHash = PluginFiles.sha256(buildString {
            listOf(capture.id, capture.manifest.publisher, capture.manifest.repository,
                Json.encodeToString(com.aicode.feature.plugin.domain.PluginInstallOrigin.serializer(), source)).forEach {
                append(it.length).append(':').append(it).append('\n')
            }
        }.toByteArray(Charsets.UTF_8))
        return PluginFiles.sha256(listOf("plugin-dependencies-v2", sourceHash, inputs.digest,
            requireNotNull(capture.content.runtime).type, target.fingerprint).joinToString("\n").toByteArray(Charsets.UTF_8))
    }

    fun find(key: String, inputs: PluginDependencyImage.Inputs, target: PluginDependencyTarget): Generation? = checked {
        val parent = File(root, "cache-v2/$key")
        if (!Files.exists(parent.toPath(), NOFOLLOW_LINKS)) return@checked null
        PluginFiles.checkDirectoryChain(parent.absoluteFile.toPath().normalize())
        Files.newDirectoryStream(parent.toPath()).use { stream ->
            var count = 0
            for (path in stream) {
                if (++count > 256) changed("Dependency cache generation limit reached")
                val id = path.fileName.toString()
                if (!PluginRegistryStore.isRevision(id) || !Files.isDirectory(path, NOFOLLOW_LINKS)) changed("Dependency cache directory changed")
                val directory = path.toFile()
                if (!Files.exists(File(directory, COMPLETE).toPath(), NOFOLLOW_LINKS)) continue
                val bytes = PluginFiles.readRegular(directory, COMPLETE, MAX_DESCRIPTOR)
                val descriptor = decodeComplete(bytes)
                val generation = Generation(directory, key, id, descriptor.shared, false,
                    descriptor.directoryIdentity, true)
                verifyComplete(generation, descriptor, inputs, target.fingerprint)
                return@checked generation
            }
        }
        null
    }

    fun create(key: String, inputs: PluginDependencyImage.Inputs): Generation = checked {
        val parent = File(root, "cache-v2/$key")
        PluginFiles.ensureDirectory(parent)
        val id = UUID.randomUUID().toString()
        val directory = File(parent, id)
        Files.createDirectory(directory.toPath())
        Generation(directory, key, id, inputs.shared, true, PluginDependencyTarget.directoryIdentity(directory), false)
    }

    fun prepareImage(capture: PluginCapture, generation: Generation): File = checked {
        requireIdentity(generation.directory, generation.identity)
        val image = generation.image(capture)
        if (Files.exists(image.toPath(), NOFOLLOW_LINKS)) {
            PluginDependencyImage.checkFiles(capture, image, allowNpmOutput = !generation.shared)
        } else {
            PluginFiles.ensureDirectory(image.parentFile)
            val temporary = File(image.parentFile, ".image-${UUID.randomUUID()}")
            Files.createDirectory(temporary.toPath())
            val temporaryIdentity = PluginDependencyTarget.directoryIdentity(temporary)
            try {
                PluginDependencyImage.copyFiles(capture, temporary)
                capture.checkCurrent()
                requireIdentity(generation.directory, generation.identity)
                requireIdentity(temporary, temporaryIdentity)
                if (Files.exists(image.toPath(), NOFOLLOW_LINKS)) changed("Dependency image destination already exists")
                Files.move(temporary.toPath(), image.toPath(), ATOMIC_MOVE)
            } finally {
                if (Files.exists(temporary.toPath(), NOFOLLOW_LINKS)) {
                    requireIdentity(temporary, temporaryIdentity)
                    PluginFiles.deleteOwned(temporary)
                }
            }
        }
        image
    }

    fun prepareInstallInputs(capture: PluginCapture, generation: Generation, inputs: PluginDependencyImage.Inputs) = checked {
        if (!generation.owned || generation.complete) changed("Dependency generation is immutable")
        prepareImage(capture, generation)
        if (generation.shared) {
            for (relative in listOfNotNull(inputs.relativeFile, "package-lock.json".takeIf { inputs.hasLock })) {
                val bytes = PluginFiles.readRegular(capture.installDir, relative, 4 * 1024 * 1024)
                val destination = File(generation.directory, relative)
                PluginFiles.ensureDirectory(destination.parentFile)
                Files.newOutputStream(destination.toPath(), CREATE_NEW, WRITE).use { it.write(bytes) }
            }
        }
    }

    fun complete(capture: PluginCapture, generation: Generation, inputs: PluginDependencyImage.Inputs, target: PluginDependencyTarget) = checked {
        requireIdentity(generation.directory, generation.identity)
        if (!generation.owned || generation.complete) changed("Dependency generation is already complete")
        PluginDependencyImage.checkFiles(capture, generation.image(capture), allowNpmOutput = !generation.shared)
        val output = generation.output(inputs.tool)
        PluginFiles.ensureDirectory(output)
        val descriptor = Complete(key = generation.key, generation = generation.id, inputs = inputs.digest,
            target = target.fingerprint, tool = inputs.tool, shared = generation.shared,
            directoryIdentity = generation.identity, outputIdentity = PluginDependencyTarget.directoryIdentity(output))
        val bytes = JSON.encodeToString(Complete.serializer(), descriptor).toByteArray(Charsets.UTF_8)
        capture.checkCurrent()
        target.checkCurrent()
        atomicCreate(generation.directory, COMPLETE, bytes)
        generation.complete = true
        verifyComplete(generation, descriptor, inputs, target.fingerprint)
    }

    fun bind(capture: PluginCapture, generation: Generation, inputs: PluginDependencyImage.Inputs, target: PluginDependencyTarget): Selection = checked {
        val completeBytes = PluginFiles.readRegular(generation.directory, COMPLETE, MAX_DESCRIPTOR)
        verifyComplete(generation, decodeComplete(completeBytes), inputs, target.fingerprint)
        val image = prepareImage(capture, generation)
        val relativeImage = generation.directory.toPath().relativize(image.toPath()).joinToString("/")
        val descriptor = Binding(key = generation.key, generation = generation.id,
            completeHash = PluginFiles.sha256(completeBytes), inputs = inputs.digest, target = target.fingerprint,
            content = capture.contentHash, image = relativeImage)
        val bytes = JSON.encodeToString(Binding.serializer(), descriptor).toByteArray(Charsets.UTF_8)
        val hash = PluginFiles.sha256(bytes)
        val directory = File(root, "bindings/$hash")
        capture.checkCurrent()
        target.checkCurrent()
        PluginFiles.ensureDirectory(directory)
        if (!Files.exists(File(directory, BINDING).toPath(), NOFOLLOW_LINKS)) {
            val marker = File(directory, "prepared-input.sha256")
            if (Files.exists(marker.toPath(), NOFOLLOW_LINKS)) {
                if (PluginFiles.readRegularText(directory, marker.name, 64) != inputs.digest) changed("Dependency input descriptor changed")
            } else atomicCreate(directory, marker.name, inputs.digest.toByteArray(Charsets.US_ASCII))
            capture.checkCurrent()
            target.checkCurrent()
            atomicCreate(directory, BINDING, bytes)
        }
        verify(capture, directory, target.fingerprint)
    }

    fun verify(capture: PluginCapture, directory: File, target: String? = null): Selection = checked {
        PluginFiles.checkDirectoryChain(root.absoluteFile.toPath().normalize())
        val hash = directory.name
        if (!PluginRegistryStore.isHash(hash) || directory.absoluteFile != File(root, "bindings/$hash").absoluteFile) changed("Dependency binding is unavailable")
        val bytes = PluginFiles.readRegular(directory, BINDING, MAX_DESCRIPTOR)
        if (PluginFiles.sha256(bytes) != hash) changed("Dependency binding descriptor changed")
        val descriptor = JSON.decodeFromJsonElement(Binding.serializer(), PluginJson.parse(PluginFiles.utf8(bytes)))
        val inputs = PluginDependencyImage.inputs(capture)
        if (descriptor.schema != 2 || !PluginRegistryStore.isHash(descriptor.key) || !PluginRegistryStore.isRevision(descriptor.generation) ||
            !PluginRegistryStore.isHash(descriptor.completeHash) || descriptor.inputs != inputs.digest ||
            descriptor.content != capture.contentHash || target != null && target != descriptor.target) changed("Dependency binding no longer matches the execution target")
        if (PluginFiles.readRegularText(directory, "prepared-input.sha256", 64) != inputs.digest) changed("Dependency input descriptor changed")
        val generationDirectory = File(root, "cache-v2/${descriptor.key}/${descriptor.generation}")
        val completeBytes = PluginFiles.readRegular(generationDirectory, COMPLETE, MAX_DESCRIPTOR)
        if (PluginFiles.sha256(completeBytes) != descriptor.completeHash) changed("Dependency completion descriptor changed")
        val complete = decodeComplete(completeBytes)
        val generation = Generation(generationDirectory, descriptor.key, descriptor.generation, complete.shared, false,
            complete.directoryIdentity, true)
        verifyComplete(generation, complete, inputs, descriptor.target)
        val image = generation.image(capture)
        if (descriptor.image != generation.directory.toPath().relativize(image.toPath()).joinToString("/")) changed("Dependency image path changed")
        PluginDependencyImage.checkFiles(capture, image, allowNpmOutput = !generation.shared)
        capture.checkCurrent()
        Selection(hash, directory, image, File(generation.directory, "python"), descriptor.target)
    }

    fun discardIncomplete(generation: Generation) {
        if (!generation.owned || generation.complete || Files.exists(File(generation.directory, COMPLETE).toPath(), NOFOLLOW_LINKS)) return
        checked {
            requireIdentity(generation.directory, generation.identity)
            PluginFiles.deleteOwned(generation.directory)
        }
    }

    private fun verifyComplete(generation: Generation, descriptor: Complete, inputs: PluginDependencyImage.Inputs, target: String) {
        if (descriptor.schema != 2 || descriptor.key != generation.key || descriptor.generation != generation.id ||
            descriptor.inputs != inputs.digest || descriptor.target != target || descriptor.tool != inputs.tool ||
            descriptor.shared != inputs.shared) changed("Dependency completion descriptor changed")
        requireIdentity(generation.directory, descriptor.directoryIdentity)
        requireIdentity(generation.output(inputs.tool), descriptor.outputIdentity)
    }

    private fun decodeComplete(bytes: ByteArray) = JSON.decodeFromJsonElement(Complete.serializer(), PluginJson.parse(PluginFiles.utf8(bytes)))
    private fun requireIdentity(directory: File, expected: String) {
        if (PluginDependencyTarget.directoryIdentity(directory) != expected) changed("Prepared dependency directory was replaced")
    }
    private fun atomicCreate(directory: File, name: String, bytes: ByteArray) {
        PluginFiles.checkDirectoryChain(directory.absoluteFile.toPath().normalize())
        val target = File(directory, name)
        if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) changed("Dependency descriptor already exists")
        val temporary = File(directory, ".${UUID.randomUUID()}.tmp")
        try {
            Files.newOutputStream(temporary.toPath(), CREATE_NEW, WRITE).use { it.write(bytes) }
            java.io.RandomAccessFile(temporary, "rw").use { it.fd.sync() }
            if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) changed("Dependency descriptor already exists")
            Files.move(temporary.toPath(), target.toPath(), ATOMIC_MOVE)
        } finally { Files.deleteIfExists(temporary.toPath()) }
    }

    private inline fun <T> checked(block: () -> T): T = try { block() }
        catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (error: PluginProcessException) { throw error }
        catch (_: Exception) { changed("Dependency cache or execution image changed; confirm a fresh installation") }

    companion object {
        private const val COMPLETE = "generation-complete.json"
        private const val BINDING = "dependency-binding.json"
        private const val MAX_DESCRIPTOR = 16 * 1024
        private val JSON = Json { encodeDefaults = true; ignoreUnknownKeys = false }
        private fun changed(message: String): Nothing = throw PluginProcessException("PLUGIN_IMAGE_CHANGED", message)
    }
}
