package io.github.beingnoability.aegisbox.ui.oci

import io.github.beingnoability.aegisbox.core.OciContainerConfig
import io.github.beingnoability.aegisbox.core.OciPortConfig
import io.github.beingnoability.aegisbox.core.OciVolumeMountConfig
import java.security.SecureRandom

data class OciContainerFormResult(
    val name: String,
    val networkMode: String,
    val ports: List<OciPortConfig>,
    val volumes: List<OciVolumeMountConfig>,
    val plainEnv: List<String>,
    val secretEnv: Map<String, String>,
    val workingDir: String,
    val user: String,
    val entrypointOverride: List<String>?,
    val cmdOverride: List<String>,
    val memoryLimitMb: Int,
    val powerProfile: String,
    val restartPolicy: String,
    val sizeGb: Int,
)

data class PortRowDraft(
    val hostPort: String,
    val containerPort: String,
    val protocol: String = "tcp",
    val bindLan: Boolean = false,
)

data class EnvRowDraft(
    val key: String,
    val value: String,
    val isSecret: Boolean,
)

fun generateStrongPresetPassword(length: Int = 20): String {
    val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#%^*_-"
    val rng = SecureRandom()
    return buildString(length) {
        repeat(length) { append(alphabet[rng.nextInt(alphabet.length)]) }
    }
}

fun formatPosixArgv(args: List<String>): String = args.joinToString(" ") { arg ->
    if (arg.isEmpty() || arg.any { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' }) {
        "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    } else {
        arg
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
        throw IllegalArgumentException("Unclosed quote or trailing escape in Entrypoint/Cmd")
    }
    if (hasToken) out.add(cur.toString())
    return out
}

fun validateOciContainerForm(
    existing: OciContainerConfig?,
    secretsLoadError: String?,
    initialName: String,
    name: String,
    networkMode: String,
    portRows: List<PortRowDraft>,
    volMounts: List<OciVolumeMountConfig>,
    envRows: List<EnvRowDraft>,
    newEnvKey: String,
    newEnvVal: String,
    newEnvSecret: Boolean,
    workingDir: String,
    userStr: String,
    entrypointStr: String,
    entrypointEdited: Boolean,
    cmdStr: String,
    cmdEdited: Boolean,
    memoryLimitMb: Int,
    powerProfile: String,
    restartPolicy: String,
    sizeGb: Int,
): Result<OciContainerFormResult> {
    if (secretsLoadError != null) {
        return Result.failure(IllegalStateException("Refusing to save: Keystore secrets failed to decrypt ($secretsLoadError)"))
    }
    val ports = mutableListOf<OciPortConfig>()
    if (networkMode == "isolated_net_ns") {
        val seen = HashSet<Pair<Int, String>>()
        for (r in portRows) {
            if (r.hostPort.isBlank() && r.containerPort.isBlank()) continue
            val hp = r.hostPort.trim().toIntOrNull()
            val cp = r.containerPort.trim().toIntOrNull()
            if (hp == null || cp == null || hp !in 1024..65535 || cp !in 1..65535) {
                return Result.failure(IllegalArgumentException("Invalid port '${r.hostPort}:${r.containerPort}' (host 1024..65535, container 1..65535)"))
            }
            if (!seen.add(hp to r.protocol)) {
                return Result.failure(IllegalArgumentException("Duplicate host port $hp/${r.protocol}"))
            }
            ports.add(OciPortConfig(hp, cp, r.protocol, r.bindLan))
        }
    }
    val cleanVols = mutableListOf<OciVolumeMountConfig>()
    val seenVolNames = HashSet<String>()
    val seenTargets = HashSet<String>()
    for (vm in volMounts) {
        val t = vm.targetPath.trim()
        if (vm.volumeName.isBlank()) continue
        if (!t.startsWith("/") || t == "/" || t.split('/').any { it == ".." }) {
            return Result.failure(IllegalArgumentException("Invalid volume mount target '$t' (must be absolute path like /data)"))
        }
        if (!seenVolNames.add(vm.volumeName)) {
            return Result.failure(IllegalArgumentException("Duplicate volume '${vm.volumeName}'"))
        }
        if (!seenTargets.add(t)) {
            return Result.failure(IllegalArgumentException("Duplicate mount target '$t'"))
        }
        cleanVols.add(vm.copy(targetPath = t))
    }
    val effectiveEnvRows = if (newEnvKey.isNotBlank()) {
        val pendingKey = newEnvKey.trim()
        envRows.filterNot { it.key == pendingKey } + EnvRowDraft(pendingKey, newEnvVal, newEnvSecret)
    } else {
        envRows
    }
    val keyRegex = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    val plainEnv = mutableListOf<String>()
    val secretEnv = LinkedHashMap<String, String>()
    for (er in effectiveEnvRows) {
        val k = er.key.trim()
        if (k.isEmpty()) continue
        if (!keyRegex.matches(k)) {
            return Result.failure(IllegalArgumentException("Invalid env key '$k' (must match [A-Za-z_][A-Za-z0-9_]*)"))
        }
        if (er.isSecret) secretEnv[k] = er.value else plainEnv.add("$k=${er.value}")
    }
    val parsedEp: List<String>? = try {
        if (existing != null) {
            if (!entrypointEdited) existing.entrypoint else parsePosixArgv(entrypointStr.trim())
        } else {
            if (!entrypointEdited || entrypointStr.isBlank()) null else parsePosixArgv(entrypointStr.trim())
        }
    } catch (e: IllegalArgumentException) {
        return Result.failure(e)
    }
    val parsedCmd: List<String> = try {
        if (existing != null) {
            if (!cmdEdited) existing.cmd else parsePosixArgv(cmdStr.trim())
        } else {
            if (!cmdEdited || cmdStr.isBlank()) emptyList() else listOf("/bin/sh", "-c", cmdStr.trim())
        }
    } catch (e: IllegalArgumentException) {
        return Result.failure(e)
    }
    return Result.success(
        OciContainerFormResult(
            name = name.trim().ifBlank { initialName },
            networkMode = networkMode,
            ports = ports,
            volumes = cleanVols,
            plainEnv = plainEnv,
            secretEnv = secretEnv,
            workingDir = workingDir.trim(),
            user = userStr.trim(),
            entrypointOverride = parsedEp,
            cmdOverride = parsedCmd,
            memoryLimitMb = memoryLimitMb,
            powerProfile = powerProfile,
            restartPolicy = restartPolicy,
            sizeGb = sizeGb,
        ),
    )
}
