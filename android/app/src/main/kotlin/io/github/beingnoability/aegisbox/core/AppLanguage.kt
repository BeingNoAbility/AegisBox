package io.github.beingnoability.aegisbox.core

import android.app.LocaleManager
import android.content.Context
import android.os.LocaleList
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * Per-app language preference backed natively by Android 13+ (API 33) [LocaleManager].
 * Zero AppCompat dependency required because `minSdk = 33`.
 */
enum class AppLanguageMode(val languageTag: String) {
    SYSTEM(""),
    ENGLISH("en"),
    SIMPLIFIED_CHINESE("zh-Hans");

    companion object {
        fun fromTag(tag: String?): AppLanguageMode {
            val norm = tag?.trim().orEmpty().lowercase(Locale.US)
            return when {
                norm.isEmpty() -> SYSTEM
                norm.startsWith("zh") -> SIMPLIFIED_CHINESE
                norm.startsWith("en") -> ENGLISH
                else -> SYSTEM
            }
        }

        fun fromLocaleList(locales: LocaleList?): AppLanguageMode {
            if (locales == null || locales.isEmpty) return SYSTEM
            val first = locales[0] ?: return SYSTEM
            return fromTag(first.toLanguageTag())
        }
    }
}

object AppLocaleHelper {
    fun getCurrentLanguageMode(context: Context): AppLanguageMode {
        val locales = runCatching {
            context.getSystemService(LocaleManager::class.java)?.applicationLocales
        }.getOrNull()
        return AppLanguageMode.fromLocaleList(locales)
    }

    fun setApplicationLanguage(context: Context, mode: AppLanguageMode) {
        val lm = runCatching { context.getSystemService(LocaleManager::class.java) }.getOrNull() ?: return
        val locales = if (mode.languageTag.isEmpty()) {
            LocaleList.getEmptyLocaleList()
        } else {
            LocaleList.forLanguageTags(mode.languageTag)
        }
        lm.applicationLocales = locales
    }
}

/**
 * Computes host IANA timezone ID and inverted-sign POSIX `TZ` string so every Linux distro
 * (including `tzdata`-less Alpine musl) matches the phone's local clock seamlessly.
 */
object HostTimezoneHelper {
    fun currentTimezonePair(
        tz: TimeZone = TimeZone.getDefault(),
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<String, String> = tz.id to computePosixTz(tz, nowMs)

    /**
     * POSIX.1-2008 quoted-abbreviation `TZ` string (note inverted sign relative to ISO-8601):
     * - UTC+8 (`Asia/Shanghai`) -> `"<+08>-8"`
     * - UTC-5 (`America/New_York` EST) -> `"<-05>5"`
     * - UTC+5:30 (`Asia/Kolkata`) -> `"<+0530>-5:30"`
     * - UTC-3:30 (`America/St_Johns`) -> `"<-0330>3:30"`
     * - UTC+0 (`UTC`) -> `"UTC0"`
     */
    fun computePosixTz(
        tz: TimeZone = TimeZone.getDefault(),
        nowMs: Long = System.currentTimeMillis(),
    ): String = formatPosixTzOffsetMs(tz.getOffset(nowMs))

    fun formatPosixTzOffsetMs(offsetMs: Int): String {
        val totalSec = offsetMs / 1000
        if (totalSec == 0) return "UTC0"
        val isoSign = if (totalSec > 0) "+" else "-"
        val posixSign = if (totalSec > 0) "-" else ""
        val absSec = abs(totalSec)
        val hours = absSec / 3600
        val mins = (absSec % 3600) / 60
        val secs = absSec % 60
        val abbr = if (mins == 0 && secs == 0) {
            String.format(Locale.US, "<%s%02d>", isoSign, hours)
        } else {
            String.format(Locale.US, "<%s%02d%02d>", isoSign, hours, mins)
        }
        return when {
            secs != 0 -> String.format(Locale.US, "%s%s%d:%02d:%02d", abbr, posixSign, hours, mins, secs)
            mins != 0 -> String.format(Locale.US, "%s%s%d:%02d", abbr, posixSign, hours, mins)
            else -> "$abbr$posixSign$hours"
        }
    }
}
