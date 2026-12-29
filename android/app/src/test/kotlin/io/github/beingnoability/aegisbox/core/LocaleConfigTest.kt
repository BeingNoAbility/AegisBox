package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LocaleConfigTest {

    private fun locateMainDir(): File {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main"),
            File("android/app/src/main"),
        )
        return candidates.firstOrNull { File(it, "AndroidManifest.xml").isFile }
            ?: error("Could not locate android/app/src/main from ${File(".").absolutePath}")
    }

    @Test
    fun localesConfigXmlAndManifestAndBcp47ChineseResourcesAreProperlyWired() {
        val mainDir = locateMainDir()
        val localesFile = File(mainDir, "res/xml/locales_config.xml")
        assertTrue("Missing ${localesFile.absolutePath}", localesFile.isFile)

        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(localesFile)
        doc.documentElement.normalize()
        val nodes = doc.getElementsByTagName("locale")
        val declared = mutableSetOf<String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("android:name").ifBlank { el.getAttribute("name") }
            if (name.isNotBlank()) declared.add(name)
        }
        assertTrue("locales_config.xml must declare en: $declared", "en" in declared)
        assertTrue("locales_config.xml must declare zh-Hans: $declared", "zh-Hans" in declared)
        assertTrue("locales_config.xml must declare zh-CN: $declared", "zh-CN" in declared)

        val manifestText = File(mainDir, "AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(
            "AndroidManifest.xml must attach android:localeConfig=\"@xml/locales_config\"",
            manifestText.contains("android:localeConfig=\"@xml/locales_config\""),
        )

        val bcp47Zh = File(mainDir, "res/values-b+zh+Hans/strings.xml")
        val legacyZh = File(mainDir, "res/values-zh-rCN")
        assertTrue("Missing BCP-47 values-b+zh+Hans/strings.xml", bcp47Zh.isFile)
        assertFalse("Legacy values-zh-rCN directory must not remain", legacyZh.exists())
    }

    @Test
    fun appLanguageModeTagMappingRoundTripsCleanly() {
        for (mode in AppLanguageMode.entries) {
            assertEquals(mode, AppLanguageMode.fromTag(mode.languageTag))
        }
        assertEquals(AppLanguageMode.SYSTEM, AppLanguageMode.fromTag(null))
        assertEquals(AppLanguageMode.SYSTEM, AppLanguageMode.fromTag("   "))
        assertEquals(AppLanguageMode.ENGLISH, AppLanguageMode.fromTag("en-US"))
        assertEquals(AppLanguageMode.SIMPLIFIED_CHINESE, AppLanguageMode.fromTag("zh-CN"))
        assertEquals(AppLanguageMode.SIMPLIFIED_CHINESE, AppLanguageMode.fromTag("zh-Hans-CN"))
        assertEquals(AppLanguageMode.SYSTEM, AppLanguageMode.fromTag("fr-FR"))
    }
}
