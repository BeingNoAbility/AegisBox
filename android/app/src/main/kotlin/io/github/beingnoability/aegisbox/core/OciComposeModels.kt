package io.github.beingnoability.aegisbox.core

import java.math.BigInteger

data class ParsedComposeDependency(
    val serviceName: String,
    val requireHealthy: Boolean,
)

data class ParsedComposeService(
    val serviceName: String,
    val image: String,
    val ports: List<OciPortConfig>,
    val volumes: List<OciVolumeMountConfig>,
    val plainEnv: List<String>,
    val secretEnv: Map<String, String>,
    val entrypointOverride: List<String>?,
    val cmdOverride: List<String>,
    val workingDir: String?,
    val user: String?,
    val restartPolicy: String,
    val memoryLimitMb: Int,
    val healthcheck: OciHealthCheckConfig?,
    val dependsOn: List<ParsedComposeDependency>,
)

data class ParsedComposeStack(
    val stackName: String,
    val podId: String,
    val declaredVolumes: List<String>,
    val services: List<ParsedComposeService>, // Already topologically sorted by depends_on!
    val warnings: List<String>,
)

/**
 * Pure value-parsing helpers for `OciComposeParser` (POSIX argv splitting, bounded durations,
 * memory units, restart policies, and working directory sanitization).
 */
internal object OciComposeValueParsers {
    fun parseArgvOpt(raw: Any?): List<String>? {
        if (raw == null) return null
        return when (raw) {
            is String -> parsePosixArgv(raw)
            is List<*> -> raw.mapNotNull { it?.toString() }
            else -> throw IllegalArgumentException("command/entrypoint must be string or list")
        }
    }

    fun parsePosixArgv(input: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inSingle = false
        var inDouble = false
        var escaping = false
        var hasToken = false
        for (ch in input) {
            when {
                escaping -> {
                    cur.append(ch)
                    escaping = false
                    hasToken = true
                }
                inSingle -> {
                    if (ch == '\'') inSingle = false else cur.append(ch)
                    hasToken = true
                }
                inDouble -> {
                    when (ch) {
                        '"' -> inDouble = false
                        '\\' -> escaping = true
                        else -> cur.append(ch)
                    }
                    hasToken = true
                }
                else -> when {
                    ch.isWhitespace() -> {
                        if (hasToken) {
                            out.add(cur.toString())
                            cur.setLength(0)
                            hasToken = false
                        }
                    }
                    ch == '\'' -> {
                        inSingle = true
                        hasToken = true
                    }
                    ch == '"' -> {
                        inDouble = true
                        hasToken = true
                    }
                    ch == '\\' -> {
                        escaping = true
                        hasToken = true
                    }
                    else -> {
                        cur.append(ch)
                        hasToken = true
                    }
                }
            }
        }
        if (escaping || inSingle || inDouble) {
            throw IllegalArgumentException("Unclosed quote or trailing escape in command/entrypoint")
        }
        if (hasToken) out.add(cur.toString())
        return out
    }

    fun parseWorkingDir(svcName: String, raw: String?): String? {
        val w = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!w.startsWith("/") || w.any { it.code < 0x20 } || w.split('/').any { it == ".." }) {
            throw IllegalArgumentException("Invalid working_dir '$w' in '$svcName'")
        }
        return w
    }

    fun parseRestart(svcName: String, raw: String?): String =
        when (raw?.trim()?.lowercase().orEmpty()) {
            "", "no" -> "no"
            "on-failure", "on_failure" -> "on_failure"
            "unless-stopped", "unless_stopped", "always" -> "unless_stopped"
            else -> throw IllegalArgumentException("Unsupported restart policy '$raw' in '$svcName'")
        }

    fun parseMemoryMb(svcName: String, svcMap: Map<*, *>): Int {
        val rawMem = svcMap["mem_limit"]?.toString()
            ?: ((svcMap["deploy"] as? Map<*, *>)
                ?.get("resources") as? Map<*, *>)
                ?.get("limits")
                ?.let { (it as? Map<*, *>)?.get("memory")?.toString() }
        if (rawMem.isNullOrBlank()) return 512
        val s = rawMem.trim().lowercase()
        val m = Regex("^([0-9]+)\\s*(b|k|kb|m|mb|g|gb)?$").matchEntire(s)
            ?: throw IllegalArgumentException("Invalid memory limit '$rawMem' in '$svcName'")
        val n = try {
            BigInteger(m.groupValues[1])
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid numeric memory limit '$rawMem' in '$svcName'")
        }
        val mbBig = when (m.groupValues[2]) {
            "", "b" -> n.divide(BigInteger.valueOf(1024L * 1024L))
            "k", "kb" -> n.divide(BigInteger.valueOf(1024L))
            "m", "mb" -> n
            "g", "gb" -> n.multiply(BigInteger.valueOf(1024L))
            else -> BigInteger.valueOf(512L)
        }
        return mbBig.max(BigInteger.valueOf(32L)).min(BigInteger.valueOf(16384L)).toInt()
    }

    fun parseDurationSecs(raw: String?, defaultSecs: Int): Int {
        if (raw.isNullOrBlank()) return defaultSecs
        val s = raw.trim().lowercase()
        if (Regex("^[0-9]+$").matches(s)) {
            return BigInteger(s).min(BigInteger.valueOf(86_400L)).toInt()
        }
        var totalMs = BigInteger.ZERO
        val maxMs = BigInteger.valueOf(86_400_000L)
        val matcher = Regex("([0-9]+)(ms|s|m|h)").findAll(s).toList()
        if (matcher.isEmpty()) return defaultSecs
        for (m in matcher) {
            val v = BigInteger(m.groupValues[1])
            val mult = when (m.groupValues[2]) {
                "ms" -> 1L
                "s" -> 1000L
                "m" -> 60_000L
                "h" -> 3_600_000L
                else -> 0L
            }
            totalMs = totalMs.add(v.multiply(BigInteger.valueOf(mult))).min(maxMs)
        }
        if (totalMs <= BigInteger.ZERO) return 0
        return totalMs.add(BigInteger.valueOf(999L))
            .divide(BigInteger.valueOf(1000L))
            .max(BigInteger.ONE)
            .toInt()
    }
}
