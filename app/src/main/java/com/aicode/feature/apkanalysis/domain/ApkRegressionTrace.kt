package com.aicode.feature.apkanalysis.domain

import kotlinx.serialization.json.put

internal fun ApkStudy.regressionTrace() {
    val frames = requireNotNull(request.stackTrace).lineSequence().mapNotNull { stackFrame(it, strict = true) }
        .take(129).toList()
    if (frames.isEmpty()) throw InvalidDexPosition()
    if (frames.size > 128) return page.skip("stack", "frame_limit")
    val wanted = frames.groupBy { it.owner }.mapValues { (_, group) -> group.mapNotNull { it.member }.toSet() }
    val base = extras.getValue(requireNotNull(request.basePath))
    val before = inspectApkArchive(base, indexClasses = false, checkpoint = checkpoint)
        .indexMethods(base, request, checkpoint, wanted)
    val after = archive.indexMethods(file, request, checkpoint, wanted)
    val candidates = mutableMapOf<Pair<String, String>, MutableSet<MethodKey>>()
    for ((side, index) in listOf("base" to before, "current" to after)) {
        if (index.skippedDex > 0) page.skip(side, "partial_methods")
        if (index.budgetReached) page.skip(side, "method_index_limit")
        if (index.ambiguous > 0) page.skip(side, "duplicate_definitions")
        for (key in index.methods.keys) {
            checkpoint()
            val methods = candidates.getOrPut(key.owner to key.name) { linkedSetOf() }
            if (methods.size < 256) methods.add(key)
            else if (key !in methods) page.skip(side, "method_candidates_limit")
        }
    }
    val partial = before.skippedDex > 0 || after.skippedDex > 0 || before.budgetReached || after.budgetReached
    for ((frameIndex, frame) in frames.withIndex()) {
        val methods = candidates[frame.owner to requireNotNull(frame.member)].orEmpty()
        if (methods.isEmpty()) page.skip("frame[$frameIndex]", "unresolved_method")
        if (methods.size > 1) page.ambiguous = true
        for (key in methods.sortedBy { it.descriptor }.ifEmpty { listOf(null) }) {
            checkpoint()
            val left = key?.let { before.methods[it] }
            val right = key?.let { after.methods[it] }
            val duplicate = key != null && (left == null && key in before.methods || right == null && key in after.methods)
            val change = when {
                partial || duplicate -> "uncertain"
                key == null -> "unresolved"
                left == null -> "added"
                right == null -> "removed"
                left.digest.contentEquals(right.digest) -> "unchanged"
                else -> "modified"
            }
            page.add {
                put("frame", frameIndex)
                put("className", frame.owner)
                put("memberName", frame.member)
                put("line", frame.line)
                put("descriptor", key?.descriptor)
                put("methodCandidates", methods.size)
                put("overloaded", methods.size > 1)
                put("ambiguousDefinitions", duplicate)
                put("change", change)
                put("candidate", change == "modified" || change == "added")
                put("baseDex", left?.dex)
                put("baseMethodIndex", left?.index)
                put("baseMethodSha256", left?.digest?.digestHex())
                put("dex", right?.dex)
                put("methodIndex", right?.index)
                put("methodSha256", right?.digest?.digestHex())
                put("evidence", "stack_name_and_method_fingerprint_only")
            }
        }
    }
}
