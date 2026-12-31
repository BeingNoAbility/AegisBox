package io.github.beingnoability.aegisbox.core

import java.security.MessageDigest

/**
 * Metadata extracted from Android `ClipDescription` BEFORE touching `primaryClip` item text.
 * Reading `ClipDescription` alone does not trigger Android 12+ clipboard-access Toast alerts.
 */
data class AndroidClipMeta(
    val timestampMs: Long,
    val isSensitive: Boolean,
    val isText: Boolean,
    val isAegisOrigin: Boolean,
)

sealed interface AndroidToLinuxAction {
    data object Skip : AndroidToLinuxAction
    data class PushToLinux(val text: String) : AndroidToLinuxAction
}

sealed interface LinuxToAndroidAction {
    data object Skip : LinuxToAndroidAction
    data class WriteToAndroid(val text: String) : LinuxToAndroidAction
}

/**
 * Pure-JVM, thread-safe bidirectional desktop clipboard sync state machine.
 *
 * Security & UX invariants:
 * - Zero plaintext retention: stores only a 32-byte SHA-256 digest (`lastSyncedSha256`).
 * - Strict 4-step Zero-Toast gate: rejects inactive sessions, self-written echoes, repeated
 *   focus events with an unchanged timestamp, sensitive clips (`EXTRA_IS_SENSITIVE`), and
 *   non-text clips strictly BEFORE invoking `readText()`.
 * - Sensitive or non-text Android clips invalidate `lastSyncedSha256` so subsequent Linux
 *   re-copies of previously synced text are not mistakenly dropped as duplicates.
 * - 3-layer echo suppression: origin extra -> recorded Android write timestamp fallback
 *   (handles OEMs that strip custom `ClipDescription` extras) -> SHA-256 digest dedupe
 *   (also updated on manual toolbar paste to block `xfce4-clipman` bounce-back).
 * - Independent per-direction rate limiting (`minIntervalMs`) and UTF-8 size cap (`maxBytes`).
 */
class DesktopClipboardSyncEngine(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val minIntervalMs: Long = 250L,
    private val maxBytes: Int = NativeDisplayBridge.MAX_CLIPBOARD_BYTES,
) {
    private companion object {
        const val UNSET_TIME_MS: Long = -1L
    }

    private var syncEnabled: Boolean = false
    private var desktopFocused: Boolean = false
    private var lastSyncedSha256: ByteArray? = null
    private var lastSeenAndroidTimestamp: Long = UNSET_TIME_MS
    private var lastWrittenToAndroidTimestamp: Long = UNSET_TIME_MS
    private var lastAndroidPushMs: Long = UNSET_TIME_MS
    private var lastLinuxWriteMs: Long = UNSET_TIME_MS
    private var lastSyncDirectionWasAndroid: Boolean = false

    @Synchronized
    fun isActive(): Boolean = syncEnabled && desktopFocused

    @Synchronized
    fun isSyncEnabled(): Boolean = syncEnabled

    @Synchronized
    fun isDesktopFocused(): Boolean = desktopFocused

    /**
     * Enables or disables bidirectional clipboard sync.
     * Disabling clears the dedupe digest, last-seen Android timestamp, and rate-limit windows
     * so explicitly re-enabling later starts from a clean state.
     *
     * @return the updated [isActive] state (`syncEnabled && desktopFocused`).
     */
    @Synchronized
    fun setSyncEnabled(enabled: Boolean): Boolean {
        syncEnabled = enabled
        if (!enabled) {
            lastSyncedSha256 = null
            lastSeenAndroidTimestamp = UNSET_TIME_MS
            lastAndroidPushMs = UNSET_TIME_MS
            lastLinuxWriteMs = UNSET_TIME_MS
            lastSyncDirectionWasAndroid = false
        }
        return isActive()
    }

    /**
     * Updates whether the desktop workspace window currently holds foreground focus.
     * Preserves timestamp and hash memory across unfocus/refocus so returning to the desktop
     * with an unchanged Android clipboard triggers zero `readText()` calls (zero Toast).
     *
     * @return the updated [isActive] state (`syncEnabled && desktopFocused`).
     */
    @Synchronized
    fun setDesktopFocused(focused: Boolean): Boolean {
        desktopFocused = focused
        return isActive()
    }

    /**
     * Clears transient session tracking (focus, dedupe digest, timestamps, and rate-limit clocks).
     * By default also disables sync unless [keepEnabled] is `true`.
     */
    @Synchronized
    fun resetSession(keepEnabled: Boolean = false) {
        if (!keepEnabled) {
            syncEnabled = false
        }
        desktopFocused = false
        lastSyncedSha256 = null
        lastSeenAndroidTimestamp = UNSET_TIME_MS
        lastWrittenToAndroidTimestamp = UNSET_TIME_MS
        lastAndroidPushMs = UNSET_TIME_MS
        lastLinuxWriteMs = UNSET_TIME_MS
        lastSyncDirectionWasAndroid = false
    }

    /**
     * Called when `aegis-presenter` reconnects (auto-fullscreen, rotation, RandR resize, or
     * reconnect). Because the previous presenter's X11 `owner_window_` exited with it, if the
     * last synced clip originated from Android, clear dedupe/timestamp gates so the active
     * workspace re-claims X11 `CLIPBOARD`/`PRIMARY` ownership once. When Linux owned the
     * clipboard (or sync is disabled), returns `false` with zero extra Android clipboard reads.
     */
    @Synchronized
    fun onPresenterReconnected(): Boolean {
        if (!syncEnabled || !lastSyncDirectionWasAndroid) return false
        lastSyncedSha256 = null
        lastSeenAndroidTimestamp = UNSET_TIME_MS
        lastAndroidPushMs = UNSET_TIME_MS
        return true
    }

    /**
     * Evaluates an Android clipboard notification or window-refocus probe.
     * [readText] is ONLY invoked if every Zero-Toast metadata gate and the outbound rate limit pass.
     */
    @Synchronized
    fun onAndroidClipboardEvent(
        meta: AndroidClipMeta,
        readText: () -> String?,
    ): AndroidToLinuxAction {
        // Gate 0: both opt-in sync and foreground desktop focus are required.
        if (!isActive()) return AndroidToLinuxAction.Skip

        // Gate 1: self-write echo (custom origin extra OR recorded timestamp fallback).
        if (meta.isAegisOrigin ||
            (meta.timestampMs > 0L && meta.timestampMs == lastWrittenToAndroidTimestamp)
        ) {
            if (meta.timestampMs > 0L) lastSeenAndroidTimestamp = meta.timestampMs
            return AndroidToLinuxAction.Skip
        }

        // Gate 2: repeated focus on unchanged Android clipboard -> zero readText(), zero Toast.
        if (meta.timestampMs > 0L && meta.timestampMs == lastSeenAndroidTimestamp) {
            return AndroidToLinuxAction.Skip
        }

        // Gate 3: sensitive clip (passwords / OTP / keys) -> never read, invalidate stale hash.
        if (meta.isSensitive) {
            if (meta.timestampMs > 0L) lastSeenAndroidTimestamp = meta.timestampMs
            lastSyncedSha256 = null
            lastSyncDirectionWasAndroid = false
            return AndroidToLinuxAction.Skip
        }

        // Gate 4: non-text clip (images / URIs / binary) -> never read, invalidate stale hash.
        if (!meta.isText) {
            if (meta.timestampMs > 0L) lastSeenAndroidTimestamp = meta.timestampMs
            lastSyncedSha256 = null
            lastSyncDirectionWasAndroid = false
            return AndroidToLinuxAction.Skip
        }

        // Outbound rate-limit check BEFORE readText() avoids wasted Android clipboard-access Toasts.
        val now = nowMs()
        if (isRateLimited(now, lastAndroidPushMs)) {
            return AndroidToLinuxAction.Skip
        }

        if (meta.timestampMs > 0L) {
            lastSeenAndroidTimestamp = meta.timestampMs
        }

        val text = readText()
        if (text.isNullOrEmpty()) {
            lastSyncedSha256 = null
            return AndroidToLinuxAction.Skip
        }

        val utf8Bytes = text.toByteArray(Charsets.UTF_8)
        if (utf8Bytes.isEmpty() || utf8Bytes.size > maxBytes) {
            lastSyncedSha256 = null
            return AndroidToLinuxAction.Skip
        }

        val hash = sha256(utf8Bytes)
        if (lastSyncedSha256 != null && MessageDigest.isEqual(lastSyncedSha256, hash)) {
            return AndroidToLinuxAction.Skip
        }

        lastSyncedSha256 = hash
        lastAndroidPushMs = now
        lastSyncDirectionWasAndroid = true
        return AndroidToLinuxAction.PushToLinux(text)
    }

    /**
     * Evaluates incoming UTF-8 plain text from the X11 desktop (`CLIPBOARD` selection).
     * Invoked on the JNI display I/O thread; callers dispatch [LinuxToAndroidAction.WriteToAndroid]
     * to Android's main thread and follow up with [recordAndroidClipWritten].
     */
    @Synchronized
    fun onRemoteLinuxClipboard(utf8Bytes: ByteArray): LinuxToAndroidAction {
        if (!isActive()) return LinuxToAndroidAction.Skip
        if (utf8Bytes.isEmpty() || utf8Bytes.size > maxBytes) return LinuxToAndroidAction.Skip

        val now = nowMs()
        if (isRateLimited(now, lastLinuxWriteMs)) {
            return LinuxToAndroidAction.Skip
        }

        val text = String(utf8Bytes, Charsets.UTF_8)
        if (text.isEmpty()) return LinuxToAndroidAction.Skip
        val normalizedBytes = text.toByteArray(Charsets.UTF_8)
        if (normalizedBytes.isEmpty() || normalizedBytes.size > maxBytes) {
            return LinuxToAndroidAction.Skip
        }

        val hash = sha256(normalizedBytes)
        if (lastSyncedSha256 != null && MessageDigest.isEqual(lastSyncedSha256, hash)) {
            return LinuxToAndroidAction.Skip
        }

        lastSyncedSha256 = hash
        lastLinuxWriteMs = now
        lastSyncDirectionWasAndroid = false
        return LinuxToAndroidAction.WriteToAndroid(text)
    }

    /**
     * Records the `ClipDescription.timestamp` assigned by Android after AegisBox writes a
     * Linux-origin clip to `ClipboardManager`, providing echo suppression even on OEM ROMs
     * that strip custom `ClipDescription` extras.
     */
    @Synchronized
    fun recordAndroidClipWritten(timestampMs: Long) {
        if (timestampMs > 0L) {
            lastWrittenToAndroidTimestamp = timestampMs
            lastSeenAndroidTimestamp = timestampMs
        }
    }

    /**
     * Records the SHA-256 digest of text pushed via manual one-shot Paste so desktop clipboard
     * managers (e.g. `xfce4-clipman`) taking `CLIPBOARD` ownership immediately afterward cannot
     * bounce sensitive or manually pasted text back into Android.
     */
    @Synchronized
    fun onManualPasteToLinux(text: String) {
        if (text.isEmpty()) return
        val utf8Bytes = text.toByteArray(Charsets.UTF_8)
        if (utf8Bytes.isEmpty() || utf8Bytes.size > maxBytes) return
        lastSyncedSha256 = sha256(utf8Bytes)
    }

    private fun isRateLimited(now: Long, lastMs: Long): Boolean {
        if (lastMs == UNSET_TIME_MS || minIntervalMs <= 0L) return false
        val elapsed = now - lastMs
        return elapsed >= 0L && elapsed < minIntervalMs
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)
}
