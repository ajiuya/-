package com.aicode.feature.settings.presentation

import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceType
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import org.junit.Assert.*
import org.junit.Test

class SessionManagementModelsTest {
    private val root = "/app/projects"
    private val local = Workspace("local", "$root/local")
    private fun session(id: String, path: String = local.path, parent: String? = null) =
        ChatSessionEntity(id, "title-$id", 1L, 10L, workspacePath = path, parentId = parent)

    @Test fun sameRemotePathNeverClaimsHistoricalAuthority() {
        val ssh = Workspace("server-project", "/srv/project", WorkspaceType.REMOTE)
        val buckets = buildWorkspaceBuckets(listOf(ssh), ssh, listOf(session("old", ssh.path)), root)
        assertTrue(buckets.single().isReadOnly)
        assertFalse(buckets.single().isAvailable)
        assertEquals(listOf("old"), buckets.single().sessions.map { it.id })
        assertTrue(filterWorkspaceBuckets(buckets, SessionScopeFilter.CURRENT, "").isEmpty())
        assertEquals(buckets, filterWorkspaceBuckets(buckets, SessionScopeFilter.OFFLINE, ""))
    }

    @Test fun unknownOfflinePathsStayReadOnlyAndPrivatePathRequiresSegmentBoundaries() {
        val buckets = buildWorkspaceBuckets(emptyList(), null, listOf(
            session("private", "$root/deleted"), session("unknown", "/srv/history"),
            session("sibling", "${root}2/project"), session("traversal", "$root/../private")
        ), root).associateBy { it.sessions.single().id }
        assertFalse(buckets.getValue("private").isReadOnly)
        assertTrue(buckets.getValue("unknown").isReadOnly)
        assertTrue(buckets.getValue("sibling").isReadOnly)
        assertTrue(buckets.getValue("traversal").isReadOnly)
        assertTrue(buckets.values.none { it.isAvailable })
    }

    @Test fun rootsSortStablyAndChildrenDoNotBecomeIndependentRoots() {
        val rows = listOf(session("b"), session("a"), session("pinned").copy(isPinned = true), session("child", parent = "a"))
        val bucket = buildWorkspaceBuckets(listOf(local), local, rows, root).single()
        assertEquals(listOf("pinned", "a", "b"), bucket.sessions.map { it.id })
        assertTrue(bucket.isCurrent)
        assertTrue(bucket.isAvailable)
    }

    @Test fun titleAndPathFiltersRespectScopeWithoutLosingWorkspaceMatches() {
        val offline = session("gone", "$root/missing")
        val buckets = buildWorkspaceBuckets(listOf(local), local, listOf(session("one"), session("two"), offline), root)
        assertEquals(listOf("one"), filterWorkspaceBuckets(buckets, SessionScopeFilter.ALL, "TITLE-one").single().sessions.map { it.id })
        assertEquals(2, filterWorkspaceBuckets(buckets, SessionScopeFilter.CURRENT, "local").single().sessions.size)
        assertEquals(listOf("gone"), filterWorkspaceBuckets(buckets, SessionScopeFilter.OFFLINE, "missing").single().sessions.map { it.id })
    }

    @Test fun busyDeepDescendantProtectsItsRootAndWholeTree() {
        val rows = listOf(session("root"), session("child", parent = "root"), session("deep", parent = "child"), session("other"))
        assertEquals(setOf("root", "child", "deep"), protectedSessionTreeIds(setOf("deep"), rows))
        assertEquals(setOf("root", "child", "deep"), sessionTreeIds(setOf("root"), rows))
    }

    @Test fun corruptParentCycleTerminatesWithoutLosingKnownIds() {
        val rows = listOf(session("a", parent = "b"), session("b", parent = "a"))
        assertEquals(setOf("a", "b"), protectedSessionTreeIds(setOf("a"), rows))
    }

    @Test fun wildcardEscapingPreservesLiteralSearch() {
        assertEquals("a!%b!_c!!", escapeSessionSearch("a%b_c!"))
    }

    @Test fun readonlyProjectionOnlyExposesThinkingTextAndNeverAttachmentPathsOrSignatures() {
        val entity = AgentMessageEntity(
            "m", "s", "ASSISTANT", "body", 1L,
            attachmentsJson = "[{\"path\":\"/private/old.png\"}]",
            signature = "secret-signature",
            thinkingBlocksJson = "[{\"type\":\"thinking\",\"thinking\":\"visible thinking\",\"signature\":\"hidden\"},{\"type\":\"redacted_thinking\",\"data\":\"encrypted\"}]",
            modelInputSnapshotJson = "private snapshot"
        )
        val message = entity.toManagedMessage()
        assertEquals("visible thinking", message.thinking)
        assertTrue(message.hasAttachments)
        assertFalse(message.toString().contains("/private/old.png"))
        assertFalse(message.toString().contains("secret-signature"))
        assertFalse(message.toString().contains("encrypted"))
        assertFalse(message.toString().contains("private snapshot"))
    }

    @Test fun localProfilesShareOneBucketButChildrenMustStillBelongToTheirStoredParentSource() {
        val first = WorkspaceRef.nativeLocal("proot", local.path)
        val second = WorkspaceRef.nativeLocal("chroot", local.path)
        val active = local.copy(ref = second)
        val parent = session("parent").copy(backendInstanceId = first.backendInstanceId, workspaceId = first.workspaceId)
        val other = session("other").copy(backendInstanceId = second.backendInstanceId, workspaceId = second.workspaceId, isPinned = true)
        val child = parent.copy(id = "child", parentId = parent.id)
        val foreign = child.copy(id = "foreign", backendInstanceId = second.backendInstanceId)
        val wrongPath = parent.copy(id = "wrong", workspacePath = "/other")
        val rows = listOf(parent, other, child, foreign, wrongPath)
        val buckets = buildWorkspaceBuckets(listOf(local.copy(ref = first), active), active, rows, root)
        val shared = buckets.single { it.isAvailable }
        assertEquals(active, shared.workspace)
        assertTrue(shared.isCurrent && shared.canOpen && sameManagedTarget(parent, active))
        assertEquals(listOf(other, parent), shared.sessions)
        assertEquals(setOf(parent.id, child.id), sessionTreeIds(setOf(parent.id), rows))
        assertEquals(setOf(foreign.id), protectedSessionTreeIds(setOf(foreign.id), rows))
        assertEquals(listOf(wrongPath), buckets.single { !it.isAvailable }.sessions)
        assertFalse(buckets.single { !it.isAvailable }.canOpen)
    }

    @Test fun samePathAndNameAcrossBackendReferencesCreateDistinctBuckets() {
        val firstRef = WorkspaceRef.plugin("test.first", "backend", "workspace")
        val secondRef = WorkspaceRef.plugin("test.second", "backend", "workspace")
        val first = Workspace("shared", "/work", WorkspaceType.PLUGIN, ref = firstRef)
        val second = first.copy(ref = secondRef)
        val rows = listOf(
            session("first", "/work").copy(backendInstanceId = firstRef.backendInstanceId, workspaceId = firstRef.workspaceId),
            session("second", "/work").copy(backendInstanceId = secondRef.backendInstanceId, workspaceId = secondRef.workspaceId)
        )
        val buckets = buildWorkspaceBuckets(listOf(first, second), first, rows, root)
        assertEquals(2, buckets.size)
        assertEquals(2, buckets.map { it.key }.distinct().size)
        assertEquals(listOf("first"), buckets.single { it.isCurrent }.sessions.map { it.id })
        assertEquals(listOf("second"), buckets.single { it.workspaceRef == secondRef }.sessions.map { it.id })
        assertTrue(buckets.all { it.isAvailable })
    }

    @Test fun boundReferencesNeverClaimLegacyOrMalformedIdentityAtTheSamePath() {
        val ref = WorkspaceRef.nativeLocal("profile", local.path)
        val native = local.copy(ref = ref)
        val bound = session("bound").copy(backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId)
        val legacy = session("legacy")
        val invalid = session("invalid").copy(backendInstanceId = ref.backendInstanceId)
        val buckets = buildWorkspaceBuckets(listOf(native), native, listOf(bound, legacy, invalid), root)
        assertEquals(3, buckets.size)
        assertEquals(listOf("bound"), buckets.single { it.workspaceRef == ref }.sessions.map { it.id })
        val old = buckets.single { it.sessions.any { row -> row.id == "legacy" } }
        assertTrue(old.isReadOnly)
        assertTrue(old.canOpen)
        assertFalse(old.isAvailable)
        val damaged = buckets.single { it.hasInvalidWorkspaceIdentity }
        assertTrue(damaged.isReadOnly)
        assertFalse(damaged.canOpen)
        assertFalse(damaged.matches(bound))
    }

    @Test fun unavailableBoundHistoryStaysReadOnlyEvenUnderThePrivateProjectsRoot() {
        val ref = WorkspaceRef.plugin("test.sample", "backend", "workspace")
        val bound = session("bound").copy(backendInstanceId = ref.backendInstanceId, workspaceId = ref.workspaceId)
        val bucket = buildWorkspaceBuckets(emptyList(), null, listOf(bound), root).single()
        assertTrue(bucket.isReadOnly)
        assertFalse(bucket.isAvailable)
        assertEquals(ref, bucket.workspaceRef)
    }

    @Test fun childrenAndProtectionNeverCrossBackendReferencesWithTheSamePath() {
        val first = WorkspaceRef.plugin("test.first", "backend", "workspace")
        val second = WorkspaceRef.plugin("test.second", "backend", "workspace")
        val parent = session("root", "/work").copy(backendInstanceId = first.backendInstanceId, workspaceId = first.workspaceId)
        val child = parent.copy(id = "child", parentId = parent.id)
        val foreign = child.copy(id = "foreign", backendInstanceId = second.backendInstanceId, workspaceId = second.workspaceId)
        val rows = listOf(parent, child, foreign)
        assertEquals(setOf("root", "child"), sessionTreeIds(setOf("root"), rows))
        assertEquals(1, sessionChildCounts(rows)["root"])
        assertEquals(setOf("foreign"), protectedSessionTreeIds(setOf("foreign"), rows))
    }

    @Test fun samePathAcrossReferencesIsAnAvailableMoveAndSameReferenceIsNot() {
        val first = WorkspaceRef.plugin("test.first", "backend", "workspace")
        val second = WorkspaceRef.plugin("test.second", "backend", "workspace")
        val row = session("root", "/work").copy(backendInstanceId = first.backendInstanceId, workspaceId = first.workspaceId)
        assertTrue(sameManagedTarget(row, Workspace("shared", "/work", WorkspaceType.PLUGIN, ref = first)))
        assertFalse(sameManagedTarget(row, Workspace("shared", "/work", WorkspaceType.PLUGIN, ref = second)))
    }

    @Test fun malformedThinkingDoesNotPreventDisplayingPublicContent() {
        val message = AgentMessageEntity("m", "s", "ASSISTANT", "public", 1L, thinkingBlocksJson = "bad-json").toManagedMessage()
        assertEquals("public", message.content)
        assertNull(message.thinking)
    }
}
