package com.aicode.feature.plugin.presentation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginRepositoryConfirmationTest {
    @Test fun equivalentGitHubRepositoryFormsConfirmInEitherPosition() {
        val equivalent = listOf(
            "test/plugin" to "https://github.com/test/plugin",
            "HTTPS://GITHUB.COM/TeSt/PlUgIn" to "test/plugin",
            "test/plugin.git" to "https://github.com/test/plugin/",
            "https://github.com/test/plugin.git/" to "test/plugin",
            "HTTPS://GITHUB.COM/TEST/PLUGIN.GIT/" to "test/plugin",
            "  test/plugin  " to "https://github.com/test/plugin",
            "https://github.com/test/plugin" to "https://github.com/test/plugin",
            "team-name/repo.name_v2" to "https://github.com/TEAM-NAME/REPO.NAME_V2.git/"
        )
        for ((input, expected) in equivalent) {
            assertTrue("equivalent confirmation: $input for $expected", isPluginRepositoryConfirmed(input, expected))
            assertTrue("equivalent expected repository: $expected for $input", isPluginRepositoryConfirmed(expected, input))
        }
    }

    @Test fun invalidAmbiguousOrDifferentRepositoriesNeverConfirm() {
        val repository = "https://github.com/test/plugin"
        val invalid = listOf(
            "", " ", "test", "test/", "/test/plugin", "test//plugin", "test/plugin/tree/main",
            "test/./plugin", "test/../plugin", "test/plugin/extra", "./plugin", "../plugin", "test/..", "test/.git",
            "http://github.com/test/plugin", "ssh://github.com/test/plugin", "git@github.com:test/plugin",
            "https://gitlab.com/test/plugin", "https://github.com.evil.invalid/test/plugin",
            "https://github.com@evil.invalid/test/plugin", "https://github.com:444/test/plugin",
            "https://someone@github.com/test/plugin", "https://someone:password@github.com/test/plugin",
            "https://github.com/test/plugin?ref=main", "https://github.com/test/plugin?",
            "https://github.com/test/plugin#readme", "https://github.com/test/plugin#",
            "test/pl%75gin", "test%2Fother/plugin", "test/plugin%2Fextra", "test/plugin%5Cextra",
            "https://github.com/test/pl%75gin", "https://github.com/test/plugin%00", "test/plugin%",
            "test\\plugin", "https://github.com\\test\\plugin", "https://github.com/test\\plugin",
            "te st/plugin", "test/plu\tgin", "test/plugin\n", "\ttest/plugin", "test/plug\rin",
            "test/plugin\u0000", "test/plugin\u007f", "test/plugin\u0085"
        )
        for ((index, value) in invalid.withIndex()) {
            assertFalse("invalid confirmation row $index", isPluginRepositoryConfirmed(value, repository))
            assertFalse("invalid expected repository row $index", isPluginRepositoryConfirmed(repository, value))
            assertFalse("two invalid repositories row $index", isPluginRepositoryConfirmed(value, value))
        }
        for ((input, expected) in listOf(
            "other/plugin" to repository,
            "test/other" to repository,
            "test/plugin-other" to repository,
            "test/plugin" to "https://github.com/other/plugin",
            "test/plugin" to "https://github.com/test/other"
        )) {
            assertFalse("different repository: $input for $expected", isPluginRepositoryConfirmed(input, expected))
        }
    }
}
