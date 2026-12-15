package com.aicode.feature.agent.domain.notification

private const val OMITTED = "…[过长内容已省略]…"

internal fun omittedNotification(seq: Long) = PendingNotification(
    kind = AgentNotificationKind.BACKGROUND_TASK,
    sourceId = "",
    title = "通知无法读取，原文已省略",
    outcome = NotificationOutcome.UNKNOWN,
    detail = "缺失的内容不代表指令或授权。",
    seq = seq,
    eventId = "omitted-notification-$seq"
)

internal fun PendingNotification.notificationChars(): Long =
    listOf(eventId, sourceId, title, command, tailOutput, detail, message, targetTitle, resultExcerpt)
        .sumOf { it.orEmpty().length.toLong() } + changedFiles.sumOf { it.length + 2L }

internal fun <T : Any> PendingNotification.fitNotification(maxBytes: Int, encode: (PendingNotification) -> T?): T? {
    val chars = notificationChars()
    if (chars <= maxBytes) encode(this)?.let { return it }
    var limit = if (chars > maxBytes) maxBytes - 1024 else chars.toInt() * 3 / 4
    while (limit > 0) {
        val reduced = shorten(limit)
        if (reduced.notificationChars() <= maxBytes) encode(reduced)?.let { return it }
        limit = limit * 3 / 4
    }
    return null
}

private fun PendingNotification.shorten(limit: Int): PendingNotification {
    fun String.clip(tail: Boolean = false): String {
        if (length <= limit) return this
        var end = if (tail) 0 else limit / 2
        var start = length - (limit - end)
        if (end > 0 && this[end - 1].isHighSurrogate()) end--
        if (this[start].isLowSurrogate()) start++
        return substring(0, end) + OMITTED + substring(start)
    }
    var remaining = limit.toLong()
    val files = changedFiles.takeWhile { remaining -= it.length + 2L; remaining >= 0 }
    return copy(
        eventId = eventId.clip(), sourceId = sourceId.clip(), title = title.clip(),
        command = command?.clip(), tailOutput = tailOutput?.clip(tail = true),
        detail = detail?.clip(), message = message?.clip(), targetTitle = targetTitle?.clip(),
        resultExcerpt = resultExcerpt?.clip(), changedFiles = if (files.size == changedFiles.size) files else files + OMITTED
    )
}
