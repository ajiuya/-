package com.aicode.feature.devicedebug.domain

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val devicePackagePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*){1,30}")
internal fun deviceDigest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

@Singleton
class DevicePackages @Inject constructor(@param:ApplicationContext private val app: Context) {
    private val pm get() = app.packageManager
    private val signatureFlags get() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    private fun info(packageName: String): PackageInfo? {
        if (packageName.length > 255 || !devicePackagePattern.matches(packageName)) throw DeviceFailure("INVALID_ARGUMENTS")
        return try { pm.getPackageInfo(packageName, signatureFlags) } catch (_: PackageManager.NameNotFoundException) { null }
    }

    @Suppress("DEPRECATION")
    internal fun identity(info: PackageInfo): DeviceTarget {
        val application = info.applicationInfo ?: throw DeviceFailure("DEVICE_PACKAGE_INVALID")
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        val signers = signatures?.map { deviceDigest(it.toByteArray()) }?.toSet().orEmpty()
        if (signers.isEmpty() || signers.size > 16) throw DeviceFailure("DEVICE_SIGNATURE_UNAVAILABLE")
        return DeviceTarget(info.packageName, application.uid,
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong(), signers)
    }

    fun target(packageName: String): DeviceTarget {
        val info = info(packageName) ?: throw DeviceFailure("DEVICE_APP_NOT_INSTALLED")
        validateTarget(info)
        val target = identity(info)
        if (target.uid < 10000 || target.uid / 100000 != Process.myUid() / 100000 ||
            pm.getPackagesForUid(target.uid)?.toSet() != setOf(packageName)) throw DeviceFailure("DEVICE_UID_NOT_ISOLATED")
        return target
    }

    internal fun validateTarget(info: PackageInfo) {
        val application = info.applicationInfo ?: throw DeviceFailure("DEVICE_PACKAGE_INVALID")
        if (info.packageName.length > 255 || !devicePackagePattern.matches(info.packageName) ||
            info.packageName == app.packageName ||
            application.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 ||
            info.sharedUserId != null) throw DeviceFailure("DEVICE_TARGET_NOT_ALLOWED")
    }

    fun describe(packageName: String): JsonObject {
        val info = info(packageName)
        return buildJsonObject {
            put("device", "current_phone")
            put("packageName", packageName)
            put("installed", info != null)
            if (info != null) {
                val target = identity(info)
                put("versionName", info.versionName)
                put("versionCode", target.versionCode)
                put("uid", target.uid)
                put("debuggable", (info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_DEBUGGABLE != 0)
                put("signerSha256", JsonArray(target.signers.sorted().map(::JsonPrimitive)))
                put("testable", try { this@DevicePackages.target(packageName); true } catch (_: DeviceFailure) { false })
            }
        }
    }

    internal fun archive(path: String): PackageInfo =
        pm.getPackageArchiveInfo(path, signatureFlags) ?: throw DeviceFailure("DEVICE_APK_INVALID")
}
