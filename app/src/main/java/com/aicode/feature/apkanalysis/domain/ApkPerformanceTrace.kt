package com.aicode.feature.apkanalysis.domain

import kotlin.math.roundToLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private class TraceEvent(
    val track: Int, val clock: Int?, val time: Long, val kind: String, val name: ApkTraceName?, var duration: Long?,
)

private class EventTrack(val number: Int) {
    val stack = ArrayDeque<TraceEvent>()
    var epoch = 0
}

private class EventLog(val study: ApkStudy, val format: String) {
    private val tracks = mutableMapOf<Pair<Long, Long>, EventTrack>()
    private val events = mutableListOf<TraceEvent>()
    private val methods = hashSetOf<ApkTraceName>()
    private var nameBudget = 1_000_000
    private var epoch = 0
    val page get() = study.page
    val checkpoint get() = study.checkpoint

    fun label(text: String): ApkTraceName? {
        val name = ApkTraceName.parse(text) ?: return null
        nameBudget -= name.owner.length + name.member.length
        if (nameBudget < 0) throw ApkLimitExceeded()
        return name
    }

    fun record(
        lane: Pair<Long, Long>, clock: Int?, time: Long?, phase: String, name: ApkTraceName?, duration: Long? = null,
    ) {
        val track = tracks.getOrPut(lane) {
            if (tracks.size >= 8192) throw ApkLimitExceeded()
            EventTrack(tracks.size)
        }
        if (track.epoch != epoch) {
            track.stack.clear()
            track.epoch = epoch
        }
        if (time == null || time < 0 || phase == "X" && (duration == null || duration < 0 || duration > Long.MAX_VALUE - time)) {
            page.skip(format, "invalid_or_unsupported_time")
            if (phase == "E" || phase == "B") track.stack.clear()
            return
        }
        if (phase == "E") {
            val start = track.stack.removeLastOrNull()
            if (start == null || time < start.time || start.clock != clock) {
                page.skip(format, "unmatched_slice_end")
                track.stack.clear()
            } else start.duration = time - start.time
            return
        }
        val kind = when (phase) {
            "B", "X" -> "slice"
            "i", "I" -> "instant"
            "C" -> "counter"
            else -> {
                page.skip(format, "unsupported_event_type")
                return
            }
        }
        if (events.size >= 50_000 || track.stack.size >= 256) throw ApkLimitExceeded()
        val event = TraceEvent(track.number, clock, time, kind, name, duration)
        if (phase == "B") track.stack.addLast(event)
        if (name != null) methods.add(name)
        events.add(event)
    }

    fun discontinuity(reason: String) {
        page.skip(format, reason)
        epoch++
    }

    fun emit() {
        if (events.isEmpty()) page.skip(format, "no_supported_events")
        val definitions = study.traceMethods(methods)
        for ((index, event) in events.withIndex()) {
            if (index % 128 == 0) checkpoint()
            val match = event.name?.let { definitions[it] }
            val open = event.kind == "slice" && event.duration == null
            if (open) page.skip(format, "unmatched_slice_begin")
            if (event.name != null && match == null) page.skip(format, "no_apk_name_match")
            page.add {
                put("format", format)
                put("event", index)
                put("kind", if (open) "slice_begin" else event.kind)
                put("track", event.track)
                if (event.clock != null) put("clockId", event.clock)
                put("timestampNs", event.time)
                put("durationNs", event.duration)
                traceMethod(match)
            }
        }
    }
}

private class PacketClock(val base: Long, val scale: Long, val incremental: Boolean, var boot: Long) {
    fun nanos(value: Long): Long? {
        if (value < 0 || !incremental && value < base) return null
        val delta = if (incremental) value else value - base
        if (delta > (Long.MAX_VALUE - boot) / scale) return null
        val result = boot + delta * scale
        if (incremental) boot = result
        return result
    }
}

private class SequenceState {
    val names = mutableMapOf<Long, ApkTraceName?>()
    val clocks = mutableMapOf<Long, PacketClock>()
    var track = 0L
    var clock = 6L
    var valid = false
}

private class PerfettoPackets(private val log: EventLog) {
    private val sequences = mutableMapOf<Long, SequenceState>()
    private var internCount = 0
    private fun fields(data: ByteArray, visit: (Int, Int, Long, ByteArray?) -> Unit) = ApkProto(data, log.checkpoint).fields(visit)

    fun read(data: ByteArray) {
        fields(data) { field, _, _, bytes ->
            if (field != 1 || bytes == null) log.page.skip("perfetto", "unsupported_trace_field")
            else if (bytes.size > 2 * 1024 * 1024) throw ApkLimitExceeded()
            else packet(bytes)
        }
    }

    private fun packet(data: ByteArray) {
        var sequence = 0L
        var flags = 0L
        var reset = false
        var lost = false
        var time: Long? = null
        var clock: Long? = null
        var snapshot: ByteArray? = null
        var event: ByteArray? = null
        var names: ByteArray? = null
        var defaults: ByteArray? = null
        fields(data) { number, wire, value, bytes ->
            when (number) {
                6 -> snapshot = bytes
                8 -> if (wire == 0) time = value
                10 -> if (wire == 0) sequence = value
                11 -> if (bytes != null && event == null) event = bytes else throw ApkDecodeFailed()
                12 -> names = bytes
                13 -> if (wire == 0) flags = value
                41 -> if (wire == 0) reset = value != 0L
                42 -> if (wire == 0) lost = value != 0L
                50 -> {
                    log.discontinuity("compressed_packets_unsupported")
                    sequences.clear()
                }
                58 -> if (wire == 0) clock = value
                59 -> defaults = bytes
                60 -> Unit
                else -> if (bytes != null) log.page.skip("perfetto", "non_track_event_payload")
            }
        }
        if (lost) {
            sequences.remove(sequence)
            log.discontinuity("packet_loss")
        }
        if (reset || flags and 1L != 0L) sequences.remove(sequence)
        if (sequences.size >= 2048 && sequence !in sequences) throw ApkLimitExceeded()
        val state = sequences.getOrPut(sequence) { SequenceState() }
        if (reset || flags and 1L != 0L) state.valid = true
        if (flags and 2L != 0L && !state.valid) {
            log.discontinuity("missing_incremental_state")
            return
        }
        snapshot?.let { clockSnapshot(it, state) }
        defaults?.let { values ->
            fields(values) { number, wire, value, bytes ->
                if (number == 58 && wire == 0) state.clock = value
                if (number == 11 && bytes != null) fields(bytes) { field, type, id, _ ->
                    if (field == 11 && type == 0) state.track = id
                }
            }
        }
        names?.let { table ->
            fields(table) { number, _, _, bytes ->
                if (number == 2 && bytes != null) intern(bytes, state)
            }
        }
        val clockId = clock ?: state.clock
        if (clockId in 1L..6L) {
            trackEvent(event ?: return, state, sequence, time, clockId.toInt())
        } else if (time != null || event != null) {
            val converted = time?.let { state.clocks[clockId]?.nanos(it) }
            if (converted == null) {
                state.clocks.remove(clockId)
                log.discontinuity("unsupported_clock")
            } else trackEvent(event ?: return, state, sequence, converted, 6)
        }
    }

    private fun clockSnapshot(data: ByteArray, state: SequenceState) {
        val clocks = mutableMapOf<Long, PacketClock>()
        var boot: Long? = null
        fields(data) { field, _, _, bytes ->
            if (field == 1 && bytes != null) {
                var id = 0L
                var stamp = -1L
                var scale = 1L
                var incremental = false
                fields(bytes) { number, wire, value, _ ->
                    if (wire == 0) when (number) {
                        1 -> id = value
                        2 -> stamp = value
                        3 -> incremental = value != 0L
                        4 -> scale = value
                    }
                }
                if (stamp >= 0 && scale > 0) {
                    if (id == 6L && scale == 1L && !incremental) boot = stamp
                    if (id in 64L..127L) clocks[id] = PacketClock(stamp, scale, incremental, 0)
                }
            }
        }
        for ((id, clock) in clocks) {
            val anchor = boot
            if (anchor == null) state.clocks.remove(id) else {
                clock.boot = anchor
                state.clocks[id] = clock
            }
        }
    }

    private fun name(bytes: ByteArray): ApkTraceName? {
        if (bytes.size > 2048) {
            log.page.skip("perfetto", "name_size_limit")
            return null
        }
        return log.label(bytes.toString(Charsets.UTF_8))
    }

    private fun intern(data: ByteArray, state: SequenceState) {
        if (++internCount > 32_768) throw ApkLimitExceeded()
        var iid = 0L
        var text: ByteArray? = null
        fields(data) { number, wire, value, bytes ->
            if (number == 1 && wire == 0) iid = value
            if (number == 2) text = bytes
        }
        if (iid == 0L || text == null || iid in state.names) {
            log.page.skip("perfetto", "invalid_interned_name")
            state.names[iid] = null
        } else state.names[iid] = name(requireNotNull(text))
    }

    private fun trackEvent(data: ByteArray, state: SequenceState, sequence: Long, time: Long?, clock: Int) {
        var type = 0L
        var track = state.track
        var label: ApkTraceName? = null
        fields(data) { number, wire, value, bytes ->
            when (number) {
                9 -> if (wire == 0) type = value
                10 -> if (wire == 0) {
                    if (value !in state.names) log.page.skip("perfetto", "unresolved_name_iid")
                    label = state.names[value]
                }
                11 -> if (wire == 0) track = value
                23 -> if (bytes != null) label = name(bytes)
            }
        }
        val phase = when (type) {
            1L -> "B"
            2L -> "E"
            3L -> "I"
            4L -> "C"
            else -> ""
        }
        val lane = (if (track == 0L) sequence else 0L) to track
        log.record(lane, clock, time, phase, label)
    }
}

private fun JsonObject.number(name: String) = (get(name) as? JsonPrimitive)?.takeUnless { it.isString || it.content.length > 32 }

private fun JsonObject.nanos(name: String): Long? {
    val micros = number(name)?.doubleOrNull ?: return null
    if (!micros.isFinite() || micros < 0 || micros >= Long.MAX_VALUE / 1000.0) return null
    return (micros * 1000).roundToLong()
}

private fun EventLog.chrome(text: String) {
    var depth = 0
    var separators = 0
    var quoted = false
    var escape = false
    for ((index, c) in text.withIndex()) {
        if (index % 16_384 == 0) checkpoint()
        if (escape) escape = false
        else if (quoted && c == '\\') escape = true
        else if (c == '"') quoted = !quoted
        else if (!quoted) when (c) {
            '[', '{' -> if (++depth > 32) throw ApkLimitExceeded()
            ']', '}' -> if (--depth < 0) throw ApkDecodeFailed()
            ',', ':' -> if (++separators > 200_000) throw ApkLimitExceeded()
        }
    }
    if (depth != 0 || quoted) throw ApkDecodeFailed()
    val root = try {
        Json.parseToJsonElement(text)
    } catch (_: IllegalArgumentException) {
        throw ApkDecodeFailed()
    }
    val events = (if (root is JsonObject) root["traceEvents"] else root) as? JsonArray ?: throw ApkDecodeFailed()
    for ((index, item) in events.withIndex()) {
        if (index % 128 == 0) checkpoint()
        val event = item as? JsonObject ?: throw ApkDecodeFailed()
        val phase = (event["ph"] as? JsonPrimitive)?.content
        if (phase == "M") continue
        if (phase == null) {
            page.skip(format, "missing_phase")
            continue
        }
        val pid = event.number("pid")?.longOrNull
        val tid = event.number("tid")?.longOrNull
        if ((phase == "B" || phase == "E") && tid == null) {
            page.skip(format, "missing_thread")
            continue
        }
        val name = (event["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { label(it) }
        record((pid ?: -1L) to (tid ?: -1L), null, event.nanos("ts"), phase, name, if (phase == "X") event.nanos("dur") else null)
    }
}

internal fun ApkStudy.performanceTrace() {
    val path = requireNotNull(request.logPath)
    val log = extras.getValue(path)
    val chrome = path.endsWith(".json", true)
    val events = EventLog(this, if (chrome) "chrome_trace" else "perfetto")
    checkpoint()
    try {
        if (chrome) events.chrome(log.readText().removePrefix("\uFEFF")) else PerfettoPackets(events).read(log.readBytes())
    } catch (_: ApkDecodeFailed) {
        page.skip(events.format, "malformed_trace")
    } catch (_: ApkLimitExceeded) {
        page.skip(events.format, "trace_parse_limit")
    }
    checkpoint()
    events.emit()
}
