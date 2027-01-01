package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.io.InputStreamReader
import java.io.Reader
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory
import kotlinx.serialization.json.put
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

private const val API_VERSIONS = "api-versions.xml"
private const val MAX_API_SIGNATURES = 32_768
private const val MAX_API_CALLS = 2_000_000
private data class ApiLevel(val since: Int, val removed: Int? = null, val extensions: Boolean = false)
private typealias ApiMethods = MutableMap<String, ApiLevel?>
private typealias ApiTable = MutableMap<String, ApiMethods>

private val commonApiLevels: ApiTable = linkedMapOf<String, ApiMethods>().apply {
    fun added(since: Int, owner: String, vararg signatures: String) {
        val methods = getOrPut("android.$owner") { hashMapOf() }
        for (signature in signatures) methods[signature] = ApiLevel(since)
    }
    added(17, "app.Activity", "isDestroyed()Z")
    added(18, "os.Trace", "beginSection(Ljava/lang/String;)V", "endSection()V")
    added(19, "webkit.WebView", "evaluateJavascript(Ljava/lang/String;Landroid/webkit/ValueCallback;)V")
    added(21, "content.Context", "getDrawable(I)Landroid/graphics/drawable/Drawable;")
    added(21, "view.View", "setElevation(F)V", "getElevation()F")
    added(21, "view.Window", "setStatusBarColor(I)V", "setNavigationBarColor(I)V")
    added(23, "app.Activity", "requestPermissions([Ljava/lang/String;I)V", "shouldShowRequestPermissionRationale(Ljava/lang/String;)Z")
    added(23, "content.Context", "checkSelfPermission(Ljava/lang/String;)I", "getSystemService(Ljava/lang/Class;)Ljava/lang/Object;", "getColor(I)I")
    added(23, "provider.Settings", "canDrawOverlays(Landroid/content/Context;)Z")
    added(23, "os.PowerManager", "isIgnoringBatteryOptimizations(Ljava/lang/String;)Z")
    added(23, "net.ConnectivityManager", "getActiveNetwork()Landroid/net/Network;")
    added(24, "app.NotificationManager", "areNotificationsEnabled()Z")
    added(24, "app.Activity", "isInMultiWindowMode()Z", "isInPictureInPictureMode()Z", "enterPictureInPictureMode()V")
    added(24, "content.Context", "getDataDir()Ljava/io/File;", "createDeviceProtectedStorageContext()Landroid/content/Context;")
    added(24, "content.res.Configuration", "getLocales()Landroid/os/LocaleList;")
    added(26, "app.NotificationChannel", "<init>(Ljava/lang/String;Ljava/lang/CharSequence;I)V")
    added(26, "app.NotificationManager", "createNotificationChannel(Landroid/app/NotificationChannel;)V",
        "createNotificationChannels(Ljava/util/List;)V", "getNotificationChannel(Ljava/lang/String;)Landroid/app/NotificationChannel;",
        "deleteNotificationChannel(Ljava/lang/String;)V", "getNotificationChannels()Ljava/util/List;")
    added(26, "app.Notification\$Builder", "<init>(Landroid/content/Context;Ljava/lang/String;)V")
    added(26, "app.Activity", "enterPictureInPictureMode(Landroid/app/PictureInPictureParams;)Z")
    added(26, "content.Context", "startForegroundService(Landroid/content/Intent;)Landroid/content/ComponentName;",
        "registerReceiver(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;I)Landroid/content/Intent;")
    added(26, "os.VibrationEffect", "createOneShot(JI)Landroid/os/VibrationEffect;")
    added(26, "os.Vibrator", "vibrate(Landroid/os/VibrationEffect;)V")
    added(26, "os.Build", "getSerial()Ljava/lang/String;")
    added(28, "content.Context", "getMainExecutor()Ljava/util/concurrent/Executor;")
    added(28, "content.pm.PackageInfo", "getLongVersionCode()J")
    added(28, "app.Application", "getProcessName()Ljava/lang/String;")
    added(29, "app.Service", "startForeground(ILandroid/app/Notification;I)V")
    added(29, "os.Environment", "isExternalStorageLegacy()Z")
    added(30, "os.Environment", "isExternalStorageManager()Z")
    added(30, "view.Window", "getInsetsController()Landroid/view/WindowInsetsController;", "setDecorFitsSystemWindows(Z)V")
    added(30, "view.WindowManager", "getCurrentWindowMetrics()Landroid/view/WindowMetrics;")
    added(31, "app.AlarmManager", "canScheduleExactAlarms()Z")
    added(31, "view.View", "setRenderEffect(Landroid/graphics/RenderEffect;)V")
    added(33, "app.Activity", "getOnBackInvokedDispatcher()Landroid/window/OnBackInvokedDispatcher;")
    added(33, "content.Intent", "getParcelableExtra(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;",
        "getSerializableExtra(Ljava/lang/String;Ljava/lang/Class;)Ljava/io/Serializable;")
    added(33, "os.Bundle", "getParcelable(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;")
    added(33, "content.pm.PackageManager", "getPackageInfo(Ljava/lang/String;Landroid/content/pm/PackageManager\$PackageInfoFlags;)Landroid/content/pm/PackageInfo;")
    added(34, "app.NotificationManager", "canUseFullScreenIntent()Z")
}

private class ApiXmlLimit : SAXException()

private class ApiReader(file: File, private val check: () -> Unit) : Reader() {
    private val input = InputStreamReader(file.inputStream(), Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT))
    private var previous = ' '
    private var before = ' '
    private var first = true
    private var span = 0

    override fun read(buffer: CharArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        check()
        val n = input.read(buffer, off, minOf(8192, len))
        if (n <= 0) return n
        for (i in off until off + n) {
            val c = buffer[i]
            if (before == '<' && previous == '!' && c != '-') throw SAXException()
            if (c == '<') span = 0 else if (++span > 16_384) throw ApiXmlLimit()
            before = previous
            previous = c
        }
        if (first) {
            first = false
            if (buffer[off] == '\uFEFF') {
                if (n == 1) return read(buffer, off, len)
                buffer.copyInto(buffer, off, off + 1, off + n)
                return n - 1
            }
        }
        return n
    }

    override fun close() = input.close()
}

private class ApiXmlHandler(private val table: ApiTable, private val check: () -> Unit) : DefaultHandler() {
    private var depth = 0
    private var nodes = 0
    private var methods: ApiMethods? = null
    private var base = ApiLevel(1)
    private var classes = 0
    var partial = false
        private set

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException()

    private fun Attributes.level(inherited: ApiLevel): ApiLevel? {
        fun level(raw: String) = raw.toIntOrNull()?.takeIf { it in 1..1000 }
        val api = getValue("since")?.let { level(it) ?: return null } ?: inherited.since
        val removed = getValue("removed")?.let { level(it) ?: return null } ?: inherited.removed
        val sdks = getValue("sdks")
        val platform = sdks?.split(',')?.firstOrNull { it.startsWith("0:") }?.substringAfter(':')
        if (sdks != null && platform == null) return null
        val since = maxOf(inherited.since, api, platform?.let { level(it) ?: return null } ?: 1)
        val until = listOfNotNull(inherited.removed, removed).minOrNull()
        if (until != null && since >= until) return null
        return ApiLevel(since, until, inherited.extensions || sdks != null)
    }

    override fun startElement(uri: String?, localName: String?, qName: String, attrs: Attributes) {
        if (nodes++ % 256 == 0) check()
        if (++depth > 8 || nodes > 320_000 || attrs.length > 32 || qName.length > 64) throw ApiXmlLimit()
        when {
            depth == 1 -> if (qName != "api") throw SAXException()
            depth == 2 && qName == "class" -> {
                classes++
                val name = attrs.getValue("name")?.takeIf { it.length in 1..512 } ?: throw SAXException()
                methods = table[name.replace('/', '.')]
                if (methods == null) return
                val level = attrs.level(ApiLevel(1))
                if (level == null) {
                    methods = null
                    partial = true
                } else base = level
            }
            depth == 3 && qName == "method" -> {
                val pending = methods ?: return
                val name = attrs.getValue("name") ?: throw SAXException()
                if (name !in pending) return
                val level = attrs.level(base)
                if (level == null) partial = true
                else if (pending[name] != null && pending[name] != level) throw SAXException()
                else pending[name] = level
            }
        }
    }

    override fun endElement(uri: String?, localName: String?, qName: String) {
        if (depth == 2) methods = null
        depth--
    }

    override fun endDocument() {
        if (classes == 0 || depth != 0) throw SAXException()
    }
}

private fun ApkStudy.sdkTable(file: File): ApiTable? {
    val table: ApiTable = hashMapOf()
    var signatures = 0
    var text = 3_000_000
    for (part in parts) {
        val seen = BooleanArray(part.count)
        part.sites(strings = false) { _, _, _, target, _ ->
            if (seen[target] || text < 0) return@sites
            seen[target] = true
            val method = part.method(target)
            if (!method.platformOwner()) return@sites
            val name = method.name + method.descriptor
            val methods = table.getOrPut(method.owner) { hashMapOf() }
            if (name in methods) return@sites
            text -= method.owner.length + name.length
            if (text < 0 || ++signatures > MAX_API_SIGNATURES) {
                page.skip(part.dex, "api_signature_limit")
                text = -1
            } else methods[name] = null
        }
    }
    val handler = ApiXmlHandler(table, checkpoint)
    try {
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = false; isValidating = false }.newSAXParser()
        val xml = parser.xmlReader
        for ((feature, value) in mapOf(
            "http://apache.org/xml/features/disallow-doctype-decl" to true,
            "http://apache.org/xml/features/nonvalidating/load-external-dtd" to false,
            "http://xml.org/sax/features/external-general-entities" to false,
            "http://xml.org/sax/features/external-parameter-entities" to false,
        )) {
            try { xml.setFeature(feature, value) } catch (_: SAXException) { }
        }
        xml.entityResolver = handler
        xml.contentHandler = handler
        xml.errorHandler = handler
        ApiReader(file, checkpoint).use { xml.parse(InputSource(it)) }
    } catch (_: ApiXmlLimit) {
        page.skip(API_VERSIONS, "api_xml_limit")
        return null
    } catch (_: SAXException) {
        page.skip(API_VERSIONS, "invalid_or_forbidden_xml")
        return null
    } catch (_: CharacterCodingException) {
        page.skip(API_VERSIONS, "invalid_utf8")
        return null
    } catch (_: ParserConfigurationException) {
        page.skip(API_VERSIONS, "xml_parser_unavailable")
        return null
    }
    if (handler.partial) page.skip(API_VERSIONS, "unsupported_version_or_extension")
    return table
}

private val platformPrefixes = listOf("android.", "java.", "javax.", "dalvik.", "org.json.", "org.xml.", "org.w3c.", "org.xmlpull.", "org.apache.", "junit.")
private fun MethodKey.platformOwner() = platformPrefixes.any { owner.startsWith(it) }
private class ApiCall(val key: MethodKey, val level: ApiLevel, val status: String, val matches: Boolean)

internal fun ApkStudy.apiCompat() {
    checkpoint()
    val manifest = archive.binaryManifest
    val sdkTag = manifest?.elements?.firstOrNull { it.depth == 1 && it.name == "uses-sdk" && it.namespace == null }
    val declared = manifest?.declarations()
    val defaultMin = manifest != null && sdkTag?.attributes?.none { it.namespace == ANDROID_NAMESPACE && it.name == "minSdkVersion" } != false
    val minimum = declared?.minSdk?.takeIf { it > 0 } ?: if (defaultMin) 1 else null
    val sdk = request.sdk ?: minimum
    if (sdk == null) page.skip("AndroidManifest.xml", "unresolved_min_sdk")
    val source = if (request.apiPath == null) "builtin_sdk_subset" else API_VERSIONS
    val table = request.apiPath?.let { sdkTable(extras.getValue(it)) ?: return } ?: commonApiLevels.also {
        page.skip("Android SDK", "builtin_rules_incomplete")
    }
    val query = request.query
    fun MethodKey.matches() = owner.contains(query, true) || name.contains(query, true) || descriptor.contains(query, true)
    var remaining = MAX_API_CALLS
    for (part in parts) {
        if (!part.callsComplete) page.skip(part.dex, "partial_calls")
        page.dynamicCalls += part.dynamicCalls
        val seen = BooleanArray(part.count)
        val calls = arrayOfNulls<ApiCall>(part.count)
        var previous = -1
        var matchesCaller = false
        var missing = false
        part.sites(strings = false) { caller, address, opcode, target, _ ->
            if (--remaining < 0) return@sites
            if (!seen[target]) {
                seen[target] = true
                val key = part.method(target)
                val level = table[key.owner]?.get(key.name + key.descriptor)
                if (level == null) {
                    if (request.apiPath != null && key.platformOwner()) missing = true
                    return@sites
                }
                val status = when {
                    sdk == null -> "sdk_unknown"
                    sdk < level.since -> "requires_newer_api"
                    level.removed != null && sdk >= level.removed -> "removed_api"
                    else -> "available_by_level"
                }
                calls[target] = ApiCall(key, level, status, query.isEmpty() || key.matches() || status.contains(query, true) || level.since.toString() == query)
            }
            val call = calls[target] ?: return@sites
            if (!call.matches) {
                if (previous != caller) {
                    previous = caller
                    matchesCaller = part.method(caller).matches()
                }
                if (!matchesCaller) return@sites
            }
            page.add {
                put("kind", "api_call")
                put("source", source)
                put("evidence", "exact_declared_signature")
                put("dex", part.dex)
                put("methodIndex", caller)
                methodFields(part.method(caller))
                put("address", address)
                put("opcode", dexOpcode(opcode, "040")?.mnemonic)
                put("calleeClass", call.key.owner)
                put("calleeName", call.key.name)
                put("calleeDescriptor", call.key.descriptor)
                put("requiredApi", call.level.since)
                call.level.removed?.let { put("removedApi", it) }
                if (call.level.extensions) put("extensionsEvaluated", false)
                put("sdk", sdk)
                put("sdkSource", when {
                    request.sdk != null -> "request"
                    defaultMin -> "android_default_min_sdk"
                    sdk != null -> "manifest_min_sdk"
                    else -> "unknown"
                })
                put("minSdk", minimum)
                put("targetSdk", declared?.targetSdk)
                put("compatibleByLevel", sdk?.let { call.status == "available_by_level" })
                put("status", call.status)
            }
        }
        if (missing) page.skip(API_VERSIONS, "unmatched_platform_signatures")
        if (remaining < 0) {
            page.skip(part.dex, "api_call_limit")
            return
        }
    }
}
