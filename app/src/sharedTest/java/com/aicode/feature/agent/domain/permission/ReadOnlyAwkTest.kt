package com.aicode.feature.agent.domain.permission

import com.aicode.feature.agent.domain.permission.HostSystemFileAccessClassifier.Namespace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadOnlyAwkTest {
    @Test fun conditionalPrintUsesTheSamePatternOnAndroidAndJvm() {
        for (name in listOf("awk", "gawk", "mawk")) {
            val assessment = HostSystemFileAccessClassifier.assessCommand(
                "$name '\$5 == \"/root\" { print }' /proc/self/mountinfo", Namespace.CHROOT_GUEST
            )
            assertEquals(setOf("READ:/proc/self/mountinfo"), assessment.targets)
            assertTrue(assessment.hostLinkedUncertainties.isEmpty())
            val other = HostSystemFileAccessClassifier.assessCommand(
                "$name '\$5 == \"/root\" { print } END { print }' /proc/self/mountinfo", Namespace.CHROOT_GUEST
            )
            assertTrue(other.hostLinkedUncertainties.isNotEmpty())
        }
    }
}
