package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DistroLocaleScriptsTest {

    @Test
    fun normalizesLocaleStringsFailClosedToCUtf8() {
        assertEquals(DistroLocaleScripts.LOCALE_ZH_CN, DistroLocaleScripts.normalizeLocale("zh_CN.UTF-8"))
        assertEquals(DistroLocaleScripts.LOCALE_ZH_CN, DistroLocaleScripts.normalizeLocale("  zh_CN.UTF-8 \n"))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.normalizeLocale(null))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.normalizeLocale(""))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.normalizeLocale("   "))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.normalizeLocale("C.UTF-8"))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.normalizeLocale("en_US.UTF-8"))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.normalizeLocale("zh_CN"))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.normalizeLocale("zh_TW.UTF-8"))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.normalizeLocale("zh_CN.UTF-8; rm -rf /"))
    }

    @Test
    fun derivesDefaultLocaleFromLanguageTag() {
        assertEquals(DistroLocaleScripts.LOCALE_ZH_CN, DistroLocaleScripts.defaultLocaleForLanguageTag("zh"))
        assertEquals(DistroLocaleScripts.LOCALE_ZH_CN, DistroLocaleScripts.defaultLocaleForLanguageTag("zh-Hans"))
        assertEquals(DistroLocaleScripts.LOCALE_ZH_CN, DistroLocaleScripts.defaultLocaleForLanguageTag("zh-CN"))
        assertEquals(DistroLocaleScripts.LOCALE_ZH_CN, DistroLocaleScripts.defaultLocaleForLanguageTag(" ZH-Hans-CN "))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.defaultLocaleForLanguageTag(null))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.defaultLocaleForLanguageTag(""))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.defaultLocaleForLanguageTag("en"))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.defaultLocaleForLanguageTag("en-US"))
        assertEquals(DistroLocaleScripts.LOCALE_EN, DistroLocaleScripts.defaultLocaleForLanguageTag("ja-JP"))
    }

    @Test
    fun recognizesAllOfficialFirstPartyDistrosAndRejectsCustom() {
        for (spec in DistroDownloader.DISTRO_CATALOG) {
            assertTrue("Expected official distro ${spec.id} supported", DistroLocaleScripts.isFirstPartyLocaleSupported(spec.id))
        }
        assertTrue(DistroLocaleScripts.isFirstPartyLocaleSupported(DistroMirrorCatalog.DISTRO_UBUNTU))
        assertTrue(DistroLocaleScripts.isFirstPartyLocaleSupported(DistroMirrorCatalog.DISTRO_DEBIAN_13))
        assertTrue(DistroLocaleScripts.isFirstPartyLocaleSupported(DistroMirrorCatalog.DISTRO_DEBIAN_12))
        assertTrue(DistroLocaleScripts.isFirstPartyLocaleSupported(DistroMirrorCatalog.DISTRO_ARCH))
        assertTrue(DistroLocaleScripts.isFirstPartyLocaleSupported(DistroMirrorCatalog.DISTRO_ALPINE))
        assertFalse(DistroLocaleScripts.isFirstPartyLocaleSupported(""))
        assertFalse(DistroLocaleScripts.isFirstPartyLocaleSupported("   "))
        assertFalse(DistroLocaleScripts.isFirstPartyLocaleSupported("custom_saf"))
        assertFalse(DistroLocaleScripts.isFirstPartyLocaleSupported("fedora_41"))
    }

    @Test
    fun applyLocaleScriptForCUtf8PerformsZeroNetworkWork() {
        for (raw in listOf(DistroLocaleScripts.LOCALE_EN, "en_US.UTF-8", "")) {
            val script = DistroLocaleScripts.applyLocaleScript(raw, includeDesktopLang = true, desktopProfileId = DesktopProfiles.ID_XFCE)
            assertTrue(script.contains("${DistroLocaleScripts.SENTINEL_OK_PREFIX}${DistroLocaleScripts.LOCALE_EN}"))
            assertFalse("C.UTF-8 must not invoke apk", script.contains("apk"))
            assertFalse("C.UTF-8 must not invoke apt-get", script.contains("apt-get"))
            assertFalse("C.UTF-8 must not invoke pacman", script.contains("pacman"))
            assertFalse("C.UTF-8 must not invoke locale-gen", script.contains("locale-gen"))
        }
    }

    @Test
    fun applyLocaleScriptForZhCnCoversUbuntuDebianArchAlpineAndUnknownSentinel() {
        val cliOnly = DistroLocaleScripts.applyLocaleScript(
            locale = DistroLocaleScripts.LOCALE_ZH_CN,
            includeDesktopLang = false,
            desktopProfileId = null,
        )
        // Ubuntu & Debian dpkg guard + locales + Ubuntu CLI langpack only (no gnome langpack when includeDesktopLang=false)
        assertTrue(cliOnly.contains("path-exclude=/usr/share/locale"))
        assertTrue(cliOnly.contains("/etc/dpkg/dpkg.cfg.d/99-aegis-locale-include"))
        assertTrue(cliOnly.contains("path-include=/usr/share/locale/zh_CN/*"))
        assertTrue(cliOnly.contains("path-include=/usr/share/locale/zh/*"))
        assertTrue(cliOnly.contains("path-include=/usr/share/locale-langpack/zh_CN/*"))
        assertTrue(cliOnly.contains("path-include=/usr/share/locale-langpack/zh/*"))
        assertTrue(cliOnly.contains("path-include=/usr/share/locale/locale.alias"))
        assertTrue(cliOnly.contains("install -y --no-install-recommends locales"))
        assertTrue(cliOnly.contains("grep -qi '^ID=ubuntu' /etc/os-release"))
        assertTrue(cliOnly.contains("language-pack-zh-hans"))
        assertFalse("CLI-only mode must omit language-pack-gnome-zh-hans", cliOnly.contains("language-pack-gnome-zh-hans"))
        assertTrue(cliOnly.contains("/etc/locale.gen"))
        assertTrue(cliOnly.contains("locale-gen zh_CN.UTF-8 || locale-gen"))

        // Arch uses locale-gen with zero pacman -S downloads
        assertTrue(cliOnly.contains("elif command -v pacman"))
        assertFalse("Arch locale apply must never run pacman -S", cliOnly.contains("pacman -S"))

        // Alpine installs musl-locales only in CLI mode, NEVER `apk add lang`
        assertTrue(cliOnly.contains("apk update"))
        assertTrue(cliOnly.contains("apk add --no-cache musl-locales"))
        assertFalse(cliOnly.contains("xfce4-panel-lang"))
        assertFalse(cliOnly.contains("lxqt-panel-lang"))
        assertFalse(cliOnly.contains("openbox-lang"))
        assertFalse("MUST NEVER run apk add lang", cliOnly.contains("apk add lang"))
        assertFalse("MUST NEVER run apk add --no-cache lang", cliOnly.contains("apk add --no-cache lang"))

        // Unknown distro sentinel & success sentinel
        assertTrue(cliOnly.contains(DistroLocaleScripts.SENTINEL_UNSUPPORTED))
        assertTrue(cliOnly.contains("exit 2"))
        assertTrue(cliOnly.endsWith("echo \"${DistroLocaleScripts.SENTINEL_OK_PREFIX}${DistroLocaleScripts.LOCALE_ZH_CN}\""))
    }

    @Test
    fun applyLocaleScriptWithDesktopLangTargetsExactDeSubpackagesAndNeverInstallsMetaLang() {
        val xfce = DistroLocaleScripts.applyLocaleScript(DistroLocaleScripts.LOCALE_ZH_CN, includeDesktopLang = true, desktopProfileId = DesktopProfiles.ID_XFCE)
        assertTrue(xfce.contains("language-pack-zh-hans language-pack-gnome-zh-hans"))
        for (pkg in listOf("xfce4-panel-lang", "xfce4-session-lang", "xfce4-settings-lang", "xfdesktop-lang", "xfwm4-lang", "xfce4-terminal-lang", "thunar-lang")) {
            assertTrue("XFCE Alpine lang missing $pkg", xfce.contains(pkg))
        }
        assertFalse(xfce.contains("lxqt-panel-lang"))
        assertFalse(xfce.contains("apk add lang"))
        assertFalse(xfce.contains("apk add --no-cache lang"))

        val lxqt = DistroLocaleScripts.applyLocaleScript(DistroLocaleScripts.LOCALE_ZH_CN, includeDesktopLang = true, desktopProfileId = DesktopProfiles.ID_LXQT)
        for (pkg in listOf("lxqt-panel-lang", "lxqt-session-lang", "lxqt-config-lang", "lxqt-runner-lang", "lxqt-notificationd-lang", "lxqt-globalkeys-lang", "pcmanfm-qt-lang", "qterminal-lang")) {
            assertTrue("LXQt Alpine lang missing $pkg", lxqt.contains(pkg))
        }
        assertFalse(lxqt.contains("xfce4-panel-lang"))
        assertFalse(lxqt.contains("apk add lang"))
        assertFalse(lxqt.contains("apk add --no-cache lang"))

        val openbox = DistroLocaleScripts.applyLocaleScript(DistroLocaleScripts.LOCALE_ZH_CN, includeDesktopLang = true, desktopProfileId = DesktopProfiles.ID_OPENBOX)
        assertTrue(openbox.contains("openbox-lang"))
        assertFalse(openbox.contains("xfce4-panel-lang"))
        assertFalse(openbox.contains("lxqt-panel-lang"))
        assertFalse(openbox.contains("apk add lang"))
        assertFalse(openbox.contains("apk add --no-cache lang"))
    }

    @Test
    fun desktopPreAndPostLocaleSnippetsAreEmptyForEnAndTargetedForZhCn() {
        assertEquals("", DistroLocaleScripts.desktopPreLocaleSnippet(DistroLocaleScripts.LOCALE_EN, DesktopProfiles.ID_XFCE))
        assertEquals("", DistroLocaleScripts.desktopPostLocaleSnippet(DistroLocaleScripts.LOCALE_EN, DesktopProfiles.ID_XFCE))

        val pre = DistroLocaleScripts.desktopPreLocaleSnippet(DistroLocaleScripts.LOCALE_ZH_CN, DesktopProfiles.ID_XFCE)
        assertTrue(pre.contains("/etc/dpkg/dpkg.cfg.d/99-aegis-locale-include"))
        assertTrue(pre.contains("locales"))
        assertTrue(pre.contains("language-pack-zh-hans language-pack-gnome-zh-hans"))
        assertTrue(pre.contains("locale-gen zh_CN.UTF-8 || locale-gen"))
        assertTrue(pre.contains("elif command -v pacman"))
        assertFalse("Pre-snippet must not run redundant apt-get update", pre.contains("apt-get") && pre.contains(" update"))
        assertFalse("Pre-snippet must not run pacman -S", pre.contains("pacman -S"))
        assertFalse("Pre-snippet must not handle apk", pre.contains("command -v apk"))

        val post = DistroLocaleScripts.desktopPostLocaleSnippet(DistroLocaleScripts.LOCALE_ZH_CN, DesktopProfiles.ID_LXQT)
        assertTrue(post.contains("command -v apk"))
        assertTrue(post.contains("musl-locales"))
        assertTrue(post.contains("lxqt-panel-lang"))
        assertFalse(post.contains("apk add lang"))
        assertFalse(post.contains("apk add --no-cache lang"))
    }
}
