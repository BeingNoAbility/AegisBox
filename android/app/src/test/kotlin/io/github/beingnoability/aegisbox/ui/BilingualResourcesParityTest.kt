package io.github.beingnoability.aegisbox.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Automated Bilingual Parity Gate (L0 JVM):
 * - Verifies `values/strings.xml` and `values-b+zh+Hans/strings.xml` have 100% identical `<string name>` sets.
 * - Verifies legacy `values-zh-rCN` directory has been migrated cleanly to BCP-47 `values-b+zh+Hans`.
 * - Verifies zero duplicate keys and zero empty values in either locale file.
 * - Verifies 100% identical format-specifier signatures (`%1$s`, `%2$d`, `%3$.1f`, etc.) per key
 *   so runtime `getString(id, *args)` can never throw `IllegalFormatException` in either locale.
 */
class BilingualResourcesParityTest {

    companion object {
        // Matches positional and non-positional printf specifiers while ignoring escaped `%%`
        private val FORMAT_SPEC_REGEX = Regex("""(?<!%)%(?:([0-9]+)\$)?[0-9.]*([sdflxX])""")
    }

    private fun locateResDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
            File("android/app/src/main/res"),
        )
        return candidates.firstOrNull { File(it, "values/strings.xml").isFile }
            ?: error("Could not locate android/app/src/main/res from working dir ${File(".").absolutePath}")
    }

    private fun parseStringsXml(file: File): Pair<LinkedHashMap<String, String>, List<String>> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        doc.documentElement.normalize()
        val nodes = doc.getElementsByTagName("string")
        val map = LinkedHashMap<String, String>()
        val duplicates = mutableListOf<String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val name = el.getAttribute("name")
            if (name.isBlank()) continue
            if (map.containsKey(name)) {
                duplicates.add(name)
            }
            map[name] = el.textContent
        }
        return map to duplicates
    }

    private fun extractFormatSignature(raw: String): Map<Int, String> {
        val unescaped = raw.replace("%%", "")
        val sig = sortedMapOf<Int, String>()
        var implicitPos = 1
        for (m in FORMAT_SPEC_REGEX.findAll(unescaped)) {
            val pos = m.groupValues[1].toIntOrNull() ?: implicitPos++
            val conv = m.groupValues[2]
            sig[pos] = conv
        }
        return sig
    }

    @Test
    fun englishAndSimplifiedChineseStringResourcesHaveIdenticalKeysAndFormatSignatures() {
        val resDir = locateResDir()
        val enFile = File(resDir, "values/strings.xml")
        val zhFile = File(resDir, "values-b+zh+Hans/strings.xml")
        val legacyZhDir = File(resDir, "values-zh-rCN")
        assertTrue("Missing ${enFile.absolutePath}", enFile.isFile)
        assertTrue("Missing ${zhFile.absolutePath}", zhFile.isFile)
        assertTrue("Legacy values-zh-rCN directory must not exist", !legacyZhDir.exists())

        val (enStrings, enDups) = parseStringsXml(enFile)
        val (zhStrings, zhDups) = parseStringsXml(zhFile)

        assertTrue("Duplicate keys in values/strings.xml: $enDups", enDups.isEmpty())
        assertTrue("Duplicate keys in values-b+zh+Hans/strings.xml: $zhDups", zhDups.isEmpty())
        assertTrue("Expected >= 250 localized string keys (got ${enStrings.size})", enStrings.size >= 250)

        val missingInZh = (enStrings.keys - zhStrings.keys).sorted()
        val extraInZh = (zhStrings.keys - enStrings.keys).sorted()
        assertTrue(
            "String key mismatch! Missing in values-b+zh+Hans/strings.xml: $missingInZh; Extra in values-b+zh+Hans/strings.xml: $extraInZh",
            missingInZh.isEmpty() && extraInZh.isEmpty(),
        )

        val emptyKeys = mutableListOf<String>()
        val formatMismatches = mutableListOf<String>()
        for (key in enStrings.keys) {
            val enVal = enStrings.getValue(key)
            val zhVal = zhStrings.getValue(key)
            if (enVal.isBlank()) emptyKeys.add("en:$key")
            if (zhVal.isBlank()) emptyKeys.add("zh:$key")

            val enSig = extractFormatSignature(enVal)
            val zhSig = extractFormatSignature(zhVal)
            if (enSig != zhSig) {
                formatMismatches.add("$key -> en=$enSig vs zh=$zhSig")
            }
        }

        assertTrue("Empty string resource values detected: $emptyKeys", emptyKeys.isEmpty())
        assertEquals("Format specifier signature mismatches between EN and ZH", emptyList<String>(), formatMismatches)
    }
}
