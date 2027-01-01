package com.aicode.core.util

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.core.content.FileProvider
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ApkInstallerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val app = mockk<Context>()
    private val pm = mockk<PackageManager>()
    private val uri = Uri.parse("content://com.ajiu.fileprovider/cache/artifact.apk")
    private val queryFlags = PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY

    @Before
    fun setUp() {
        every { app.packageName } returns "com.ajiu"
        every { app.packageManager } returns pm
        every { app.startActivity(any<Intent>()) } just Runs
        every { pm.canRequestPackageInstalls() } returns true
        every { pm.queryIntentActivities(any<Intent>(), any<Int>()) } returns emptyList()
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun installIntentUsesPackageArchiveMimeAndReadGrant() {
        val intent = ApkInstaller.installIntent(uri)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(uri, intent.data)
        assertEquals(ApkInstaller.APK_MIME_TYPE, intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertNull(intent.component)
    }

    @Test
    fun systemInstallIntentSkipsThirdPartyDefaultAndTargetsVerifiedSystemComponent() {
        val malicious = handler("com.example.fakeinstaller", flags = 0)
        val system = handler()
        every { pm.queryIntentActivities(any<Intent>(), queryFlags) } answers {
            assertNull(firstArg<Intent>().component)
            listOf(malicious, system)
        }

        val intent = requireNotNull(ApkInstaller.systemInstallIntent(pm, uri))

        assertEquals(ComponentName(system.activityInfo.packageName, system.activityInfo.name), intent.component)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(uri, intent.data)
        assertEquals(ApkInstaller.APK_MIME_TYPE, intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        verify { pm.queryIntentActivities(any<Intent>(), queryFlags) }
        verify { pm.checkPermission(Manifest.permission.INSTALL_PACKAGES, system.activityInfo.packageName) }
    }

    @Test
    fun updatedSystemInstallerIsAcceptedWithoutPlainSystemFlag() {
        val system = handler(flags = ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)
        candidates(system)

        val intent = requireNotNull(ApkInstaller.systemInstallIntent(pm, uri))

        assertEquals(ComponentName(system.activityInfo.packageName, system.activityInfo.name), intent.component)
    }

    @Test
    fun nonSystemHandlerIsRejectedEvenIfItHasInstallPermission() {
        candidates(handler(flags = 0))

        assertNull(ApkInstaller.systemInstallIntent(pm, uri))
        verify(exactly = 0) { pm.resolveActivity(any<Intent>(), any<Int>()) }
    }

    @Test
    fun systemHandlerWithoutPrivilegedInstallPermissionIsRejected() {
        candidates(handler(permission = PackageManager.PERMISSION_DENIED))

        assertNull(ApkInstaller.systemInstallIntent(pm, uri))
    }

    @Test
    fun disabledApplicationActivityAndNonExportedHandlerAreRejected() {
        val handlers = listOf(
            handler("com.android.disabledapp").apply { activityInfo.applicationInfo.enabled = false },
            handler("com.android.disabledactivity").apply { activityInfo.enabled = false },
            handler("com.android.privateinstaller").apply { activityInfo.exported = false },
        )
        candidates(*handlers.toTypedArray())

        assertNull(ApkInstaller.systemInstallIntent(pm, uri))
    }

    @Test
    fun staleQueryMetadataCannotAuthorizeAnUntrustedComponent() {
        val system = handler()
        candidates(system)
        val changed = ActivityInfo(system.activityInfo).apply {
            applicationInfo = ApplicationInfo(system.activityInfo.applicationInfo).apply { flags = 0 }
        }
        every { pm.getActivityInfo(any<ComponentName>(), 0) } returns changed

        assertNull(ApkInstaller.systemInstallIntent(pm, uri))
    }

    @Test
    fun missingMalformedOrUnavailableCandidatesFailClosed() {
        assertNull(ApkInstaller.systemInstallIntent(pm, uri))
        candidates(ResolveInfo(), handler().apply { activityInfo.applicationInfo = null })
        assertNull(ApkInstaller.systemInstallIntent(pm, uri))
        every { pm.queryIntentActivities(any<Intent>(), queryFlags) } throws SecurityException("query denied")
        assertNull(ApkInstaller.systemInstallIntent(pm, uri))
    }

    @Test
    fun systemInstallDispatchesOnlyExplicitIntentAfterFinalCheck() {
        val apk = providedApk()
        val system = handler()
        candidates(system)
        var checked = false
        every { app.startActivity(any<Intent>()) } answers {
            assertTrue(checked)
            val intent = firstArg<Intent>()
            assertEquals(ComponentName(system.activityInfo.packageName, system.activityInfo.name), intent.component)
            assertEquals(uri, intent.data)
        }

        val result = ApkInstaller.install(app, apk, systemInstallerOnly = true, beforeDispatch = { checked = true })

        assertEquals(ApkInstaller.Result.STARTED, result)
        verify(exactly = 1) { app.startActivity(any<Intent>()) }
    }

    @Test
    fun unverifiedSystemInstallNeverFallsBackOrInvokesDispatchCheck() {
        val apk = providedApk()
        candidates(handler(flags = 0))
        var checked = false

        val result = ApkInstaller.install(app, apk, systemInstallerOnly = true, beforeDispatch = { checked = true })

        assertEquals(ApkInstaller.Result.NO_HANDLER, result)
        assertFalse(checked)
        verify(exactly = 0) { app.startActivity(any<Intent>()) }
    }

    @Test
    fun finalCheckFailurePropagatesWithoutDispatching() {
        val apk = providedApk()
        candidates(handler())
        val failure = IllegalStateException("source changed")

        val thrown = assertThrows(IllegalStateException::class.java) {
            ApkInstaller.install(app, apk, systemInstallerOnly = true, beforeDispatch = { throw failure })
        }

        assertSame(failure, thrown)
        verify(exactly = 0) { app.startActivity(any<Intent>()) }
    }

    @Test
    fun startActivityExceptionStillRecordsThatDispatchWasAttempted() {
        val apk = providedApk()
        candidates(handler())
        var attempted = false
        every { app.startActivity(any<Intent>()) } throws IllegalStateException("dispatch outcome unavailable")

        val result = ApkInstaller.install(app, apk, systemInstallerOnly = true, beforeDispatch = { attempted = true })

        assertEquals(ApkInstaller.Result.NO_HANDLER, result)
        assertTrue(attempted)
        verify(exactly = 1) { app.startActivity(any<Intent>()) }
    }

    @Test
    fun manualInstallKeepsImplicitRoutingWithoutSystemCandidateQuery() {
        val apk = providedApk()
        val dispatched = slot<Intent>()
        every { app.startActivity(capture(dispatched)) } just Runs

        assertEquals(ApkInstaller.Result.STARTED, ApkInstaller.install(app, apk))

        assertNull(dispatched.captured.component)
        assertEquals(Intent.ACTION_VIEW, dispatched.captured.action)
        verify(exactly = 0) { pm.queryIntentActivities(any<Intent>(), any<Int>()) }
    }

    @Test
    fun missingFileOrPermissionNeverDispatches() {
        val apk = providedApk()
        val missing = File(temporaryFolder.root, "missing.apk")

        assertEquals(ApkInstaller.Result.NO_HANDLER, ApkInstaller.install(app, missing, systemInstallerOnly = true))
        every { pm.canRequestPackageInstalls() } returns false
        assertEquals(ApkInstaller.Result.NEED_PERMISSION, ApkInstaller.install(app, apk, systemInstallerOnly = true))
        verify(exactly = 0) { app.startActivity(any<Intent>()) }
        verify(exactly = 0) { pm.queryIntentActivities(any<Intent>(), any<Int>()) }
    }

    private fun providedApk(): File {
        val apk = temporaryFolder.newFile("artifact.apk")
        mockkStatic(FileProvider::class)
        every { FileProvider.getUriForFile(app, "com.ajiu.fileprovider", apk) } returns uri
        return apk
    }

    private fun candidates(vararg handlers: ResolveInfo) {
        every { pm.queryIntentActivities(any<Intent>(), queryFlags) } returns handlers.toList()
    }

    private fun handler(
        packageName: String = "com.android.packageinstaller",
        flags: Int = ApplicationInfo.FLAG_SYSTEM,
        permission: Int = PackageManager.PERMISSION_GRANTED,
    ): ResolveInfo {
        val activity = ActivityInfo().apply {
            this.packageName = packageName
            name = "$packageName.InstallActivity"
            enabled = true
            exported = true
            applicationInfo = ApplicationInfo().apply {
                this.packageName = packageName
                this.flags = flags
                enabled = true
            }
        }
        every { pm.getActivityInfo(ComponentName(packageName, activity.name), 0) } returns activity
        every { pm.checkPermission(Manifest.permission.INSTALL_PACKAGES, packageName) } returns permission
        return ResolveInfo().apply { activityInfo = activity }
    }
}
