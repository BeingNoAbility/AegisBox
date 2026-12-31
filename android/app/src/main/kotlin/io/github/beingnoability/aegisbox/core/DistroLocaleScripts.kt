package io.github.beingnoability.aegisbox.core

import java.util.Locale

/**
 * Pure Kotlin generator for idempotent multi-distro guest locale setup (`C.UTF-8` vs `zh_CN.UTF-8`).
 *
 * Design & Reliability Invariants:
 * - Zero Android imports (100% pure-JVM testable).
 * - Debian/Ubuntu: defensively writes `/etc/dpkg/dpkg.cfg.d/99-aegis-locale-include` whenever any
 *   dpkg config excludes `/usr/share/locale` (last rule wins, non-destructive), installs `locales`
 *   (+ Ubuntu `language-pack-zh-hans` / `language-pack-gnome-zh-hans`), and compiles `zh_CN.UTF-8`
 *   via `locale-gen`.
 * - Arch Linux: uncomments `zh_CN.UTF-8 UTF-8` in `/etc/locale.gen` and runs `locale-gen` with
 *   zero `pacman` downloads.
 * - Alpine Linux: installs `musl-locales` + targeted per-DE `-lang` subpackages ONLY — NEVER
 *   runs `apk add lang` (which pulls ~100 languages across every installed package).
 * - Unknown / custom rootfs: emits [SENTINEL_UNSUPPORTED] and exits 2 without mutating rootfs.
 */
object DistroLocaleScripts {
    const val LOCALE_EN: String = "C.UTF-8"
    const val LOCALE_ZH_CN: String = "zh_CN.UTF-8"
    const val SENTINEL_OK_PREFIX: String = "AEGIS_LOCALE_APPLY_OK:"
    const val SENTINEL_UNSUPPORTED: String = "AEGIS_LOCALE_UNSUPPORTED_DISTRO"

    private const val SAFE_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    private const val APT_FLAGS = "-o Acquire::http::Pipeline-Depth=0 -o Acquire::Retries=3"

    private val FIRST_PARTY_DISTRO_IDS: Set<String> = setOf(
        DistroMirrorCatalog.DISTRO_ALPINE,
        DistroMirrorCatalog.DISTRO_UBUNTU,
        DistroMirrorCatalog.DISTRO_DEBIAN_13,
        DistroMirrorCatalog.DISTRO_DEBIAN_12,
        DistroMirrorCatalog.DISTRO_ARCH,
    )

    private const val ALPINE_XFCE_LANG_PKGS =
        "xfce4-panel-lang xfce4-session-lang xfce4-settings-lang xfdesktop-lang xfwm4-lang xfce4-terminal-lang thunar-lang"
    private const val ALPINE_LXQT_LANG_PKGS =
        "lxqt-panel-lang lxqt-session-lang lxqt-config-lang lxqt-runner-lang lxqt-notificationd-lang lxqt-globalkeys-lang pcmanfm-qt-lang qterminal-lang"
    private const val ALPINE_OPENBOX_LANG_PKGS = "openbox-lang"

    fun normalizeLocale(raw: String?): String =
        if (raw?.trim() == LOCALE_ZH_CN) LOCALE_ZH_CN else LOCALE_EN

    fun defaultLocaleForLanguageTag(languageTag: String?): String =
        if (languageTag?.trim()?.lowercase(Locale.US)?.startsWith("zh") == true) {
            LOCALE_ZH_CN
        } else {
            LOCALE_EN
        }

    fun isFirstPartyLocaleSupported(distroId: String): Boolean {
        val clean = distroId.trim()
        return clean.isNotEmpty() && clean in FIRST_PARTY_DISTRO_IDS
    }

    private fun alpineLangPkgsForProfile(profileId: String): String = when (DesktopProfiles.normalizeId(profileId)) {
        DesktopProfiles.ID_XFCE -> ALPINE_XFCE_LANG_PKGS
        DesktopProfiles.ID_LXQT -> ALPINE_LXQT_LANG_PKGS
        else -> ALPINE_OPENBOX_LANG_PKGS
    }

    private fun StringBuilder.appendDpkgLocaleIncludeGuard(indent: String) {
        appendLine("${indent}if [ -d /etc/dpkg/dpkg.cfg.d ] && grep -rq 'path-exclude=/usr/share/locale' /etc/dpkg/dpkg.cfg.d/ 2>/dev/null; then")
        appendLine(
            "${indent}  printf 'path-include=/usr/share/locale/zh_CN/*\\npath-include=/usr/share/locale/zh/*\\n" +
                "path-include=/usr/share/locale-langpack/zh_CN/*\\npath-include=/usr/share/locale-langpack/zh/*\\n" +
                "path-include=/usr/share/locale/locale.alias\\n' > /etc/dpkg/dpkg.cfg.d/99-aegis-locale-include"
        )
        appendLine("${indent}fi")
    }

    private fun StringBuilder.appendUncommentZhCnLocaleGen(indent: String) {
        appendLine("${indent}if [ -f /etc/locale.gen ]; then")
        appendLine("${indent}  sed -i 's/^[#[:space:]]*zh_CN\\.UTF-8[[:space:]][[:space:]]*UTF-8/zh_CN.UTF-8 UTF-8/' /etc/locale.gen")
        appendLine("${indent}  grep -q '^zh_CN\\.UTF-8[[:space:]][[:space:]]*UTF-8' /etc/locale.gen || echo 'zh_CN.UTF-8 UTF-8' >> /etc/locale.gen")
        appendLine("${indent}else")
        appendLine("${indent}  echo 'zh_CN.UTF-8 UTF-8' > /etc/locale.gen")
        appendLine("${indent}fi")
    }

    private fun StringBuilder.appendAlpineLangLoop(pkgs: String, indent: String) {
        appendLine("${indent}for p in $pkgs; do")
        appendLine("${indent}  apk add --no-cache \"\$p\" 2>/dev/null || true")
        appendLine("${indent}done")
    }

    internal fun aptDesktopPreLocaleLines(
        locale: String,
        @Suppress("UNUSED_PARAMETER") profileId: String,
        indent: String = "  ",
        quietInstall: Boolean = false,
    ): String {
        if (normalizeLocale(locale) != LOCALE_ZH_CN) return ""
        val outRedir = if (quietInstall) " >/dev/null" else ""
        return buildString {
            appendDpkgLocaleIncludeGuard(indent)
            appendLine("${indent}apt-get $APT_FLAGS install -y --no-install-recommends locales$outRedir")
            appendLine("${indent}if [ -f /etc/os-release ] && grep -qi '^ID=ubuntu' /etc/os-release; then")
            appendLine("${indent}  apt-get $APT_FLAGS install -y --no-install-recommends language-pack-zh-hans language-pack-gnome-zh-hans$outRedir || true")
            appendLine("${indent}fi")
            appendUncommentZhCnLocaleGen(indent)
            appendLine("${indent}locale-gen zh_CN.UTF-8 || locale-gen")
        }.trimEnd()
    }

    internal fun archDesktopPreLocaleLines(locale: String, indent: String = "  "): String {
        if (normalizeLocale(locale) != LOCALE_ZH_CN) return ""
        return buildString {
            appendUncommentZhCnLocaleGen(indent)
            appendLine("${indent}if command -v locale-gen >/dev/null 2>&1; then locale-gen; fi")
        }.trimEnd()
    }

    internal fun alpineDesktopPostLocaleLines(
        locale: String,
        profileId: String,
        indent: String = "  ",
    ): String {
        if (normalizeLocale(locale) != LOCALE_ZH_CN) return ""
        val langPkgs = alpineLangPkgsForProfile(profileId)
        return buildString {
            appendLine("${indent}apk add --no-cache musl-locales 2>/dev/null || true")
            appendAlpineLangLoop(langPkgs, indent)
        }.trimEnd()
    }

    /**
     * POSIX `/bin/sh` snippet to run inside [DesktopProfiles.installProfileScript] BEFORE
     * installing desktop packages (`apt-get` after `apt-get update`, and `pacman`; Alpine is
     * handled post-DE in [desktopPostLocaleSnippet]).
     */
    fun desktopPreLocaleSnippet(locale: String, profileId: String): String {
        if (normalizeLocale(locale) != LOCALE_ZH_CN) return ""
        return buildString {
            appendLine("if command -v apt-get >/dev/null 2>&1; then")
            appendLine(aptDesktopPreLocaleLines(locale, profileId, indent = "  "))
            appendLine("elif command -v pacman >/dev/null 2>&1; then")
            appendLine(archDesktopPreLocaleLines(locale, indent = "  "))
            appendLine("fi")
        }.trimEnd()
    }

    /**
     * POSIX `/bin/sh` snippet to run inside [DesktopProfiles.installProfileScript] AFTER
     * installing Alpine DE packages (`musl-locales` + targeted DE `-lang` subpackages only;
     * NEVER `apk add lang`).
     */
    fun desktopPostLocaleSnippet(locale: String, profileId: String): String {
        if (normalizeLocale(locale) != LOCALE_ZH_CN) return ""
        return buildString {
            appendLine("if command -v apk >/dev/null 2>&1; then")
            appendLine(alpineDesktopPostLocaleLines(locale, profileId, indent = "  "))
            appendLine("fi")
        }.trimEnd()
    }

    /**
     * Standalone idempotent Lane B `/bin/sh` script for explicit "Install / Refresh Chinese Locale"
     * from Instance Detail (or instant zero-network switch back to `C.UTF-8`).
     */
    fun applyLocaleScript(
        locale: String,
        includeDesktopLang: Boolean,
        desktopProfileId: String? = null,
    ): String {
        val norm = normalizeLocale(locale)
        if (norm == LOCALE_EN) {
            return buildString {
                appendLine("set -e")
                appendLine("echo \"${SENTINEL_OK_PREFIX}$LOCALE_EN\"")
            }.trimEnd()
        }
        val ubuntuLangPkgs = if (includeDesktopLang) {
            "language-pack-zh-hans language-pack-gnome-zh-hans"
        } else {
            "language-pack-zh-hans"
        }
        return buildString {
            appendLine("set -e")
            appendLine("export PATH=$SAFE_PATH")
            appendLine("if command -v apk >/dev/null 2>&1; then")
            appendLine("  if [ -f /etc/apk/repositories ] && ! grep -qE '^[^#].*/community$' /etc/apk/repositories; then")
            appendLine("    if grep -qE '^#.*(/community)$' /etc/apk/repositories; then")
            appendLine("      sed -i 's|^#[[:space:]]*\\(.*community\\)$|\\1|' /etc/apk/repositories")
            appendLine("    else")
            appendLine("      main_line=\$(grep -m1 -E '^[^#].*/main$' /etc/apk/repositories || true)")
            appendLine("      [ -n \"\$main_line\" ] && echo \"\${main_line%/main}/community\" >> /etc/apk/repositories")
            appendLine("    fi")
            appendLine("  fi")
            appendLine("  apk update")
            appendLine("  apk add --no-cache musl-locales 2>/dev/null || true")
            if (includeDesktopLang) {
                if (!desktopProfileId.isNullOrBlank()) {
                    appendAlpineLangLoop(alpineLangPkgsForProfile(desktopProfileId), indent = "  ")
                } else {
                    appendLine("  if command -v startxfce4 >/dev/null 2>&1; then")
                    appendAlpineLangLoop(ALPINE_XFCE_LANG_PKGS, indent = "    ")
                    appendLine("  fi")
                    appendLine("  if command -v startlxqt >/dev/null 2>&1; then")
                    appendAlpineLangLoop(ALPINE_LXQT_LANG_PKGS, indent = "    ")
                    appendLine("  fi")
                    appendLine("  if command -v openbox >/dev/null 2>&1; then")
                    appendAlpineLangLoop(ALPINE_OPENBOX_LANG_PKGS, indent = "    ")
                    appendLine("  fi")
                }
            }
            appendLine("elif command -v apt-get >/dev/null 2>&1; then")
            appendLine("  export DEBIAN_FRONTEND=noninteractive")
            appendLine("  if [ ! -x /usr/sbin/policy-rc.d ]; then")
            appendLine("    mkdir -p /usr/sbin && printf '#!/bin/sh\\nexit 101\\n' > /usr/sbin/policy-rc.d && chmod 755 /usr/sbin/policy-rc.d")
            appendLine("  fi")
            appendDpkgLocaleIncludeGuard(indent = "  ")
            appendLine("  apt-get $APT_FLAGS update")
            appendLine("  apt-get $APT_FLAGS install -y --no-install-recommends locales")
            appendLine("  if [ -f /etc/os-release ] && grep -qi '^ID=ubuntu' /etc/os-release; then")
            appendLine("    apt-get $APT_FLAGS install -y --no-install-recommends $ubuntuLangPkgs || true")
            appendLine("  fi")
            appendUncommentZhCnLocaleGen(indent = "  ")
            appendLine("  locale-gen zh_CN.UTF-8 || locale-gen")
            appendLine("  apt-get clean && rm -rf /var/lib/apt/lists/*")
            appendLine("elif command -v pacman >/dev/null 2>&1; then")
            appendUncommentZhCnLocaleGen(indent = "  ")
            appendLine("  if command -v locale-gen >/dev/null 2>&1; then locale-gen; fi")
            appendLine("else")
            appendLine("  echo \"$SENTINEL_UNSUPPORTED\"")
            appendLine("  exit 2")
            appendLine("fi")
            appendLine("echo \"${SENTINEL_OK_PREFIX}$LOCALE_ZH_CN\"")
        }.trimEnd()
    }
}
