package com.aicode.feature.devicedebug

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Build
import android.os.Process
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DevicePackages
import com.aicode.feature.devicedebug.domain.deviceDigest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DevicePackagesTest {
    private val app = mockk<Context>()
    private val pm = mockk<PackageManager>()
    private val packageName = "com.example.debug"
    private val ownPackage = "com.ajiu.debug"
    private val uid = Process.myUid() / 100000 * 100000 + 12001
    private lateinit var packages: DevicePackages

    @Before
    fun setUp() {
        every { app.packageManager } returns pm
        every { app.packageName } returns ownPackage
        every { pm.getPackagesForUid(uid) } returns arrayOf(packageName)
        packages = DevicePackages(app)
    }

    @Test
    fun isolatedDebuggableNonSystemPackageIsTestable() {
        installed(info())
        val target = packages.target(packageName)
        assertEquals(packageName, target.packageName)
        assertEquals(uid, target.uid)
        assertEquals(42L, target.versionCode)
        assertEquals(setOf(deviceDigest("signer-a".toByteArray())), target.signers)
        verify { pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES) }
        verify { pm.getPackagesForUid(uid) }
    }

    @Test
    fun isolatedReleaseNonSystemPackageIsTestable() {
        installed(info(flags = 0))
        val target = packages.target(packageName)
        assertEquals(packageName, target.packageName)
        assertEquals(uid, target.uid)
        assertEquals(42L, target.versionCode)
        assertEquals(setOf(deviceDigest("signer-a".toByteArray())), target.signers)
        verify { pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES) }
        verify { pm.getPackagesForUid(uid) }
    }

    @Test
    fun systemUpdatedSystemAndOwnPackagesAreRejectedWithOrWithoutDebuggableFlag() {
        val forbidden = listOf(0, ApplicationInfo.FLAG_DEBUGGABLE).flatMap { flags ->
            listOf(
                info(flags = flags or ApplicationInfo.FLAG_SYSTEM),
                info(flags = flags or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP),
                info(name = ownPackage, flags = flags),
            )
        }
        forbidden.forEach { candidate ->
            installed(candidate)
            failure("DEVICE_TARGET_NOT_ALLOWED") { packages.target(candidate.packageName) }
        }
        verify(exactly = 0) { pm.getPackagesForUid(any()) }
    }

    @Test
    fun manifestSharedUidIsRejectedEvenWhenOnlyOnePackageIsReported() {
        listOf(0, ApplicationInfo.FLAG_DEBUGGABLE).forEach { flags ->
            installed(info(flags = flags).apply { sharedUserId = "com.example.shared" })
            failure("DEVICE_TARGET_NOT_ALLOWED") { packages.target(packageName) }
        }
        verify(exactly = 0) { pm.getPackagesForUid(any()) }
    }

    @Test
    fun uidMustBelongOnlyToTheExactTargetPackage() {
        installed(info())
        listOf<Array<String>?>(null, emptyArray(), arrayOf("com.other.debug"), arrayOf(packageName, "com.other.debug")).forEach { names ->
            every { pm.getPackagesForUid(uid) } returns names
            failure("DEVICE_UID_NOT_ISOLATED") { packages.target(packageName) }
        }
    }

    @Test
    fun lowSystemUidsAndOtherAndroidUsersAreRejected() {
        listOf(9999, uid + 100000).forEach { candidateUid ->
            installed(info(appUid = candidateUid))
            failure("DEVICE_UID_NOT_ISOLATED") { packages.target(packageName) }
        }
        verify(exactly = 0) { pm.getPackagesForUid(any()) }
    }

    @Test
    fun missingPackageIsNotInstalledAndDescribeDoesNotInventAnIdentity() {
        every { pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES) } throws PackageManager.NameNotFoundException()
        failure("DEVICE_APP_NOT_INSTALLED") { packages.target(packageName) }
        val description = packages.describe(packageName)
        assertEquals(JsonPrimitive(false), description["installed"])
        assertEquals(JsonPrimitive(packageName), description["packageName"])
        assertFalse(description.containsKey("uid"))
        assertFalse(description.containsKey("signerSha256"))
    }

    @Test
    fun malformedPackageNamesNeverReachThePackageManager() {
        listOf(
            "", "android", "com..example", "1com.example", "com.example;id", "com.example/debug",
            "com.example\n.debug", " com.example.debug", "com." + "a".repeat(252),
        ).forEach { name ->
            failure("INVALID_ARGUMENTS") { packages.target(name) }
            failure("INVALID_ARGUMENTS") { packages.describe(name) }
        }
        verify(exactly = 0) { pm.getPackageInfo(any<String>(), any<Int>()) }
        verify(exactly = 0) { pm.getInstalledPackages(any<Int>()) }
        verify(exactly = 0) { pm.getInstalledApplications(any<Int>()) }
    }

    @Test
    fun missingApplicationInfoAndAbsentOrExcessiveCurrentSignersAreRejected() {
        failure("DEVICE_PACKAGE_INVALID") { packages.identity(info().apply { applicationInfo = null }) }
        failure("DEVICE_PACKAGE_INVALID") { packages.validateTarget(info().apply { applicationInfo = null }) }
        failure("DEVICE_SIGNATURE_UNAVAILABLE") { packages.identity(info().apply { signingInfo = null }) }
        failure("DEVICE_SIGNATURE_UNAVAILABLE") { packages.identity(info(signers = emptyList())) }
        failure("DEVICE_SIGNATURE_UNAVAILABLE") { packages.identity(info(signers = List(17) { "signer-$it" })) }
        assertEquals(16, packages.identity(info(signers = List(16) { "signer-$it" })).signers.size)
    }

    @Test
    fun identityIncludesExactVersionUidAndCurrentSignerRatherThanCertificateHistory() {
        val first = packages.identity(info(version = 42, signers = listOf("signer-a")))
        val newer = packages.identity(info(version = 43, signers = listOf("signer-a")))
        val resigned = packages.identity(info(version = 42, signers = listOf("signer-b"), history = listOf("signer-a")))
        val moved = packages.identity(info(appUid = uid + 1))
        assertNotEquals(first, newer)
        assertNotEquals(first, resigned)
        assertNotEquals(first, moved)
        assertEquals(setOf(deviceDigest("signer-b".toByteArray())), resigned.signers)
        assertFalse(resigned.signers.contains(deviceDigest("signer-a".toByteArray())))
        assertEquals(Int.MAX_VALUE.toLong() + 5, packages.identity(info(version = Int.MAX_VALUE.toLong() + 5)).versionCode)
    }

    @Test
    fun signingHistoryCannotReplaceMissingCurrentSigners() {
        failure("DEVICE_SIGNATURE_UNAVAILABLE") {
            packages.identity(info(signers = emptyList(), history = listOf("previous-signer")))
        }
    }

    @Test
    fun describeReportsReleasePackageAsTestableWithoutClaimingItIsDebuggable() {
        installed(info(flags = 0, version = 77))
        val description = packages.describe(packageName)
        assertEquals(JsonPrimitive(true), description["installed"])
        assertEquals(JsonPrimitive(false), description["debuggable"])
        assertEquals(JsonPrimitive(true), description["testable"])
        assertEquals(JsonPrimitive(77L), description["versionCode"])
        assertEquals(JsonArray(listOf(JsonPrimitive(deviceDigest("signer-a".toByteArray())))), description["signerSha256"])
        assertEquals(uid, packages.target(packageName).uid)
        verify(exactly = 0) { pm.getInstalledPackages(any<Int>()) }
    }

    @Test
    fun describeReportsIneligibleSystemPackageWithoutAuthorizingIt() {
        installed(info(flags = ApplicationInfo.FLAG_SYSTEM, version = 77))
        val description = packages.describe(packageName)
        assertEquals(JsonPrimitive(true), description["installed"])
        assertEquals(JsonPrimitive(false), description["debuggable"])
        assertEquals(JsonPrimitive(false), description["testable"])
        assertEquals(JsonPrimitive(77L), description["versionCode"])
        assertEquals(JsonArray(listOf(JsonPrimitive(deviceDigest("signer-a".toByteArray())))), description["signerSha256"])
        failure("DEVICE_TARGET_NOT_ALLOWED") { packages.target(packageName) }
        verify(exactly = 0) { pm.getInstalledPackages(any<Int>()) }
    }

    @Test
    fun archiveParsingRequiresPackageMetadataAndTheSigningFlags() {
        val path = "/cache/fixed.apk"
        val archive = info(flags = 0)
        every { pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES) } returns archive
        val parsed = packages.archive(path)
        assertEquals(archive, parsed)
        assertEquals(0, requireNotNull(parsed.applicationInfo).flags)
        packages.validateTarget(parsed)
        verify(exactly = 0) { pm.getPackagesForUid(any()) }
        every { pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES) } returns null
        failure("DEVICE_APK_INVALID") { packages.archive(path) }
    }

    @Test
    @Config(sdk = [26])
    @Suppress("DEPRECATION")
    fun pre28IdentityUsesLegacySignaturesAndVersionWithoutSigningInfo() {
        val archive = info(version = 17, signers = listOf("legacy"))
        every { pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES) } returns archive
        val target = packages.target(packageName)
        assertEquals(17L, target.versionCode)
        assertEquals(setOf(deviceDigest("legacy".toByteArray())), target.signers)
        verify { pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES) }
    }

    private fun installed(candidate: PackageInfo) {
        every { pm.getPackageInfo(candidate.packageName, PackageManager.GET_SIGNING_CERTIFICATES) } returns candidate
    }

    @Suppress("DEPRECATION")
    private fun info(
        name: String = packageName,
        appUid: Int = uid,
        flags: Int = ApplicationInfo.FLAG_DEBUGGABLE,
        version: Long = 42,
        signers: List<String> = listOf("signer-a"),
        history: List<String> = signers,
    ): PackageInfo = PackageInfo().apply {
        packageName = name
        versionName = "fixture-$version"
        if (Build.VERSION.SDK_INT >= 28) setLongVersionCode(version) else versionCode = version.toInt()
        applicationInfo = ApplicationInfo().apply {
            packageName = name
            this.uid = appUid
            this.flags = flags
        }
        if (Build.VERSION.SDK_INT >= 28) {
            signingInfo = mockk<SigningInfo>().also { signing ->
                every { signing.apkContentsSigners } returns signers.map { Signature(it.toByteArray()) }.toTypedArray()
                every { signing.signingCertificateHistory } returns history.map { Signature(it.toByteArray()) }.toTypedArray()
            }
        } else {
            signatures = signers.map { Signature(it.toByteArray()) }.toTypedArray()
        }
    }

    private fun failure(code: String, block: () -> Unit) {
        assertEquals(code, assertThrows(DeviceFailure::class.java, block).code)
    }
}
