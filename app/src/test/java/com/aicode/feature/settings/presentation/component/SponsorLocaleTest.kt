package com.aicode.feature.settings.presentation.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SponsorLocaleTest {
    @Test
    fun regionalTagsUseExactMatchBeforePrimaryLanguageAndIgnoreBlankTranslations() {
        val names = linkedMapOf("pt-BR" to "Brazil", "pt" to "Portuguese", "zh" to "Chinese", "en" to "English")
        assertEquals("Brazil", resolveLocalizedMap(names, "PT-br"))
        assertEquals("Portuguese", resolveLocalizedMap(names, "pt-PT"))
        assertEquals("Chinese", resolveLocalizedMap(names + ("fr" to " "), "fr-FR"))
    }

    @Test
    fun missingLanguageFallsBackToChineseThenEnglishThenAvailableTranslation() {
        assertEquals("Chinese", resolveLocalizedMap(mapOf("en" to "English", "zh" to "Chinese"), "de-DE"))
        assertEquals("English", resolveLocalizedMap(mapOf("en" to "English"), "de-DE"))
        assertEquals("Other", resolveLocalizedMap(mapOf("ja" to "Other"), "de-DE"))
        assertNull(resolveLocalizedMap(mapOf("en" to " "), "en-US"))
    }
}
