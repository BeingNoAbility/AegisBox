package com.aegisbox.app.core

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.events.AliasEvent
import org.snakeyaml.engine.v2.events.MappingEndEvent
import org.snakeyaml.engine.v2.events.MappingStartEvent
import org.snakeyaml.engine.v2.events.SequenceEndEvent
import org.snakeyaml.engine.v2.events.SequenceStartEvent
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
 * M5a (v1.2a): Hardened Fail-Closed `compose.yaml` Subset Parser backed by `snakeyaml-engine`.
 *
 * Security Invariants:
 * 1. Bounded YAML parsing (256 KiB cap, no duplicate keys, no recursive keys, max 10 aliases).
 * 2. Hard-rejects `network_mode: host`, host bind mounts (`/sdcard`, `/data`, `./...`, `type: bind`),
 *    `privileged`, `cap_add`, `devices`, `pid`, `ipc`, `build`, `security_opt`, `sysctls`, `cgroup_parent`.
 * 3. Hard-rejects privileged host ports `< 1024`, defaults port bind to `127.0.0.1`, warns on `0.0.0.0`.
 * 4. Hard-rejects multi-container sharing of the same Named Volume (`flock(LOCK_EX)` single-writer wall).
 * 5. Automatically routes secret-looking env keys into `secretEnv` (Hardware Keystore `OciSecretStore`).
 * 6. Topologically sorts `services` by `depends_on` and hard-rejects dependency cycles.
 */
object OciComposeParser {
    const val MAX_YAML_BYTES = 256 * 1024
    private const val MAX_YAML_DEPTH = 32
    private const val MAX_YAML_ALIASES = 10
    private const val MAX_YAML_EVENTS = 10_000
    private const val MAX_SERVICES = 16
    private const val MAX_ENV_VARS_PER_SERVICE = 128
    private const val MAX_ENV_BYTES_PER_SERVICE = 65_536
    private val SAFE_NAME_RE = Regex("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$")
    private val SAFE_SVC_RE = Regex("^[a-zA-Z0-9][a-zA-Z0-9_-]{0,62}$")
    private val SAFE_ENV_KEY_RE = Regex("^[A-Za-z_][A-Za-z0-9_]{0,127}$")
    private val RESERVED_ENV_KEYS = setOf("AEGIS_OCI", "AEGIS_PAGE_SIZE")
    private val PROTECTED_VOLUME_TARGETS = setOf(
        "/",
        "/etc",
        "/proc",
        "/sys",
        "/dev",
        "/run",
        "/run/aegis",
        "/bin",
        "/sbin",
        "/usr",
        "/lib",
        "/lib64",
        "/var/run",
    )
    private val FORBIDDEN_TOP_LEVEL_KEYS = setOf(
        "secrets",
        "configs",
    )
    private val FORBIDDEN_SERVICE_KEYS = setOf(
        "privileged",
        "cap_add",
        "devices",
        "device_cgroup_rules",
        "pid",
        "ipc",
        "build",
        "security_opt",
        "sysctls",
        "cgroup_parent",
        "userns_mode",
        "uts",
        "volumes_from",
        "env_file",
        "secrets",
        "configs",
    )

    fun parse(yamlText: String, fallbackStackName: String = "compose-stack"): ParsedComposeStack {
        if (yamlText.isBlank()) {
            throw IllegalArgumentException("Compose YAML is empty")
        }
        val utf8Bytes = yamlText.toByteArray(Charsets.UTF_8)
        if (utf8Bytes.size > MAX_YAML_BYTES) {
            throw IllegalArgumentException("Compose YAML exceeds 256 KiB safety cap (${utf8Bytes.size} bytes)")
        }

        val settings = LoadSettings.builder()
            .setAllowDuplicateKeys(false)
            .setAllowRecursiveKeys(false)
            .setMaxAliasesForCollections(MAX_YAML_ALIASES)
            .setCodePointLimit(MAX_YAML_BYTES)
            .build()

        // Pre-scan event stream iteratively using Parse(settings) BEFORE recursive Load(settings)
        // to eliminate snakeyaml-engine StackOverflowError nesting bombs & event floods!
        var depth = 0
        var aliasCount = 0
        var eventCount = 0
        for (ev in Parse(settings).parseString(yamlText)) {
            eventCount++
            if (eventCount > MAX_YAML_EVENTS) {
                throw SecurityException("Compose YAML exceeds maximum event limit ($MAX_YAML_EVENTS)")
            }
            when (ev) {
                is MappingStartEvent, is SequenceStartEvent -> {
                    depth++
                    if (depth > MAX_YAML_DEPTH) {
                        throw SecurityException("Compose YAML exceeds maximum nesting depth ($MAX_YAML_DEPTH)")
                    }
                }
                is MappingEndEvent, is SequenceEndEvent -> {
                    depth = (depth - 1).coerceAtLeast(0)
                }
                is AliasEvent -> {
                    aliasCount++
                    if (aliasCount > MAX_YAML_ALIASES) {
                        throw SecurityException("Compose YAML exceeds maximum alias limit ($MAX_YAML_ALIASES)")
                    }
                }
            }
        }

        val loaded = try {
            Load(settings).loadFromString(yamlText)
        } catch (_: StackOverflowError) {
            throw SecurityException("Compose YAML nesting depth overflow rejected")
        }
        val root = loaded as? Map<*, *>
            ?: throw IllegalArgumentException("Compose root must be a YAML mapping")

        // Fail-Closed reject unsupported top-level secrets/configs (never silently ignore!)
        for (badTop in FORBIDDEN_TOP_LEVEL_KEYS) {
            val v = root[badTop]
            if (v != null && !(v is Map<*, *> && v.isEmpty()) && !(v is List<*> && v.isEmpty())) {
                throw SecurityException(
                    "Top-level '$badTop:' is unsupported (put secrets in service 'environment:' so AegisBox routes them to Hardware Keystore)"
                )
            }
        }

        val rawStackName = root["name"]?.toString()?.trim()?.ifBlank { null } ?: fallbackStackName
        val safeStack = rawStackName.lowercase()
            .replace(Regex("[^a-z0-9_.-]"), "-")
            .trim('-', '.', '_')
            .ifBlank { "stack" }
            .take(40)
        val podId = "pod_$safeStack"

        val declaredVolumes = mutableSetOf<String>()
        val topVols = root["volumes"]
        if (topVols != null) {
            val volMap = topVols as? Map<*, *>
                ?: throw IllegalArgumentException("Top-level 'volumes' must be a YAML mapping")
            for ((k, v) in volMap) {
                val vname = k?.toString()?.trim().orEmpty()
                if (!SAFE_NAME_RE.matches(vname)) {
                    throw IllegalArgumentException("Invalid named volume '$vname'")
                }
                if (v is Map<*, *> && (v["driver_opts"] != null || v["external"] == true)) {
                    throw IllegalArgumentException("Unsupported driver_opts/external on volume '$vname'")
                }
                declaredVolumes.add(vname)
            }
        }

        val servicesRaw = root["services"] as? Map<*, *>
            ?: throw IllegalArgumentException("Compose YAML requires a top-level 'services:' mapping")
        if (servicesRaw.isEmpty()) {
            throw IllegalArgumentException("'services:' must define at least one service")
        }
        if (servicesRaw.size > MAX_SERVICES) {
            throw IllegalArgumentException("Too many services in one Compose stack (max $MAX_SERVICES)")
        }

        val warnings = mutableListOf<String>()
        val parsedByName = LinkedHashMap<String, ParsedComposeService>()
        val usedVolumes = HashMap<String, String>() // volumeName -> ownerService
        val usedHostPorts = HashSet<Pair<Int, String>>() // (hostPort, protocol)
        val usedContainerPorts = HashMap<Pair<Int, String>, String>() // (containerPort, proto) -> ownerService

        for ((rawKey, rawVal) in servicesRaw) {
            val svcName = rawKey?.toString()?.trim()?.lowercase().orEmpty()
            if (!SAFE_SVC_RE.matches(svcName)) {
                throw IllegalArgumentException("Invalid service name '$svcName' (allowed: [a-z0-9_-])")
            }
            val svcMap = rawVal as? Map<*, *>
                ?: throw IllegalArgumentException("Service '$svcName' must be a YAML mapping")

            // 1. Fail-Closed hard-reject of dangerous host-escape directives
            for (badKey in FORBIDDEN_SERVICE_KEYS) {
                if (svcMap.containsKey(badKey)) {
                    val v = svcMap[badKey]
                    val isBenignFalse = (badKey == "privileged" && v == false)
                    val isEmptyList = (v is List<*> && v.isEmpty())
                    if (!isBenignFalse && !isEmptyList) {
                        throw SecurityException(
                            "Forbidden directive '$badKey' in service '$svcName' (blocked by AegisBox isolation red lines)"
                        )
                    }
                }
            }
            val netMode = svcMap["network_mode"]?.toString()?.trim()?.lowercase()
            if (!netMode.isNullOrEmpty()) {
                throw SecurityException(
                    "Directive 'network_mode: $netMode' in service '$svcName' is forbidden (Compose stacks run inside an isolated shared Pod NetNS)"
                )
            }

            // 2. Image
            val image = svcMap["image"]?.toString()?.trim().orEmpty()
            if (image.isEmpty()) {
                throw IllegalArgumentException("Service '$svcName' requires an 'image:' reference")
            }

            // 3. Ports (default 127.0.0.1, privileged < 1024 rejected, shared-Pod container port collision rejected, 0.0.0.0 warns!)
            val ports = parsePorts(svcName, svcMap["ports"], usedHostPorts, usedContainerPorts, warnings)

            // 4. Volumes (STRICTLY Named Volumes only; host bind-mounts & protected targets hard-rejected!)
            val vols = parseVolumes(svcName, svcMap["volumes"], declaredVolumes, usedVolumes)

            // 5. Environment (secret-looking keys split into Keystore secretEnv; bounded & reserved-key protected!)
            val (plainEnv, secretEnv) = parseEnvironment(svcName, svcMap["environment"])

            // 6. Entrypoint & Command
            val entrypointOverride = parseArgvOpt(svcMap["entrypoint"])
            val cmdOverride = parseArgvOpt(svcMap["command"]) ?: emptyList()

            // 7. WorkingDir, User, Restart, Memory
            val workingDir = parseWorkingDir(svcName, svcMap["working_dir"]?.toString())
            val user = svcMap["user"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val restartPolicy = parseRestart(svcName, svcMap["restart"]?.toString())
            val memoryLimitMb = parseMemoryMb(svcName, svcMap)

            // 8. Healthcheck
            val healthcheck = parseHealthcheck(svcName, svcMap["healthcheck"])

            // 9. depends_on
            val dependsOn = parseDependsOn(svcName, svcMap["depends_on"])

            parsedByName[svcName] = ParsedComposeService(
                serviceName = svcName,
                image = image,
                ports = ports,
                volumes = vols,
                plainEnv = plainEnv,
                secretEnv = secretEnv,
                entrypointOverride = entrypointOverride,
                cmdOverride = cmdOverride,
                workingDir = workingDir,
                user = user,
                restartPolicy = restartPolicy,
                memoryLimitMb = memoryLimitMb,
                healthcheck = healthcheck,
                dependsOn = dependsOn,
            )
        }

        // Validate all depends_on targets exist & topological sort with cycle detection
        for (svc in parsedByName.values) {
            for (dep in svc.dependsOn) {
                if (!parsedByName.containsKey(dep.serviceName)) {
                    throw IllegalArgumentException(
                        "Service '${svc.serviceName}' depends_on unknown service '${dep.serviceName}'"
                    )
                }
            }
        }
        val sorted = topologicalSort(parsedByName)

        return ParsedComposeStack(
            stackName = safeStack,
            podId = podId,
            declaredVolumes = declaredVolumes.sorted(),
            services = sorted,
            warnings = warnings,
        )
    }

    private fun parsePorts(
        svcName: String,
        raw: Any?,
        usedHostPorts: MutableSet<Pair<Int, String>>,
        usedContainerPorts: MutableMap<Pair<Int, String>, String>,
        warnings: MutableList<String>,
    ): List<OciPortConfig> {
        if (raw == null) return emptyList()
        val list = raw as? List<*>
            ?: throw IllegalArgumentException("'ports' in service '$svcName' must be a list")
        val out = mutableListOf<OciPortConfig>()
        for (item in list) {
            val pc = when (item) {
                is String -> parseShortPort(svcName, item)
                is Number -> throw IllegalArgumentException(
                    "Port '$item' in '$svcName' must specify explicit host:container mapping (host >= 1024)"
                )
                is Map<*, *> -> {
                    val cPort = item["target"]?.toString()?.toIntOrNull()
                        ?: throw IllegalArgumentException("Long-form port in '$svcName' missing numeric 'target'")
                    val hPort = item["published"]?.toString()?.toIntOrNull()
                        ?: throw IllegalArgumentException("Long-form port in '$svcName' missing numeric 'published'")
                    val proto = item["protocol"]?.toString()?.trim()?.lowercase().orEmpty().ifEmpty { "tcp" }
                    val hostIp = item["host_ip"]?.toString()?.trim().orEmpty()
                    buildValidatedPort(svcName, hostIp, hPort, cPort, proto)
                }
                else -> throw IllegalArgumentException("Unsupported port entry '$item' in '$svcName'")
            }
            if (!usedHostPorts.add(pc.hostPort to pc.protocol)) {
                throw IllegalArgumentException(
                    "Duplicate host port ${pc.hostPort}/${pc.protocol} in Compose stack (service '$svcName')"
                )
            }
            val prevSvc = usedContainerPorts.putIfAbsent(pc.containerPort to pc.protocol, svcName)
            if (prevSvc != null) {
                throw IllegalArgumentException(
                    "Container port ${pc.containerPort}/${pc.protocol} collision between '$prevSvc' and '$svcName' inside shared Pod NetNS (use distinct service listening ports)"
                )
            }
            if (pc.bindLan) {
                warnings.add("Service '$svcName' binds 0.0.0.0:${pc.hostPort}/${pc.protocol} (LAN exposed)")
            }
            out.add(pc)
        }
        return out
    }

    private fun parseShortPort(svcName: String, spec: String): OciPortConfig {
        val trimmed = spec.trim()
        val (addrPart, proto) = if (trimmed.contains('/')) {
            trimmed.substringBeforeLast('/') to trimmed.substringAfterLast('/').lowercase()
        } else {
            trimmed to "tcp"
        }
        val parts = addrPart.split(':')
        val (hostIp, hPortStr, cPortStr) = when (parts.size) {
            2 -> Triple("", parts[0], parts[1])
            3 -> Triple(parts[0], parts[1], parts[2])
            else -> throw IllegalArgumentException(
                "Port '$spec' in '$svcName' must use '[ip:]hostPort:containerPort[/tcp|udp]'"
            )
        }
        val hPort = hPortStr.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid host port '$hPortStr' in '$svcName'")
        val cPort = cPortStr.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid container port '$cPortStr' in '$svcName'")
        return buildValidatedPort(svcName, hostIp, hPort, cPort, proto)
    }

    private fun buildValidatedPort(
        svcName: String,
        hostIp: String,
        hostPort: Int,
        containerPort: Int,
        proto: String,
    ): OciPortConfig {
        if (proto != "tcp" && proto != "udp") {
            throw IllegalArgumentException("Unsupported port protocol '$proto' in '$svcName' (only tcp/udp)")
        }
        if (hostPort !in 1024..65535) {
            throw SecurityException("Host port $hostPort in '$svcName' refused (must be 1024..65535)")
        }
        if (containerPort !in 1..65535) {
            throw IllegalArgumentException("Container port $containerPort in '$svcName' must be 1..65535")
        }
        val bindLan = when (hostIp) {
            "", "127.0.0.1", "localhost" -> false
            "0.0.0.0" -> true
            else -> throw SecurityException(
                "Unsupported host_ip '$hostIp' in '$svcName' (allowed: 127.0.0.1 or explicit 0.0.0.0)"
            )
        }
        return OciPortConfig(
            hostPort = hostPort,
            containerPort = containerPort,
            protocol = proto,
            bindLan = bindLan,
        )
    }

    private fun parseVolumes(
        svcName: String,
        raw: Any?,
        declaredVolumes: MutableSet<String>,
        usedVolumes: MutableMap<String, String>,
    ): List<OciVolumeMountConfig> {
        if (raw == null) return emptyList()
        val list = raw as? List<*>
            ?: throw IllegalArgumentException("'volumes' in service '$svcName' must be a list")
        val out = mutableListOf<OciVolumeMountConfig>()
        val seenTargets = mutableSetOf<String>()
        for (item in list) {
            val (src, target, ro) = when (item) {
                is String -> {
                    val parts = item.split(':')
                    if (parts.size < 2 || parts.size > 3) {
                        throw SecurityException(
                            "Volume '$item' in '$svcName' must be 'named_volume:/target[:ro|:rw]' (host/anonymous mounts blocked)"
                        )
                    }
                    val mode = parts.getOrNull(2)?.trim()?.lowercase().orEmpty()
                    val isRo = when (mode) {
                        "", "rw" -> false
                        "ro" -> true
                        else -> throw IllegalArgumentException("Unsupported volume mode '$mode' in '$svcName'")
                    }
                    Triple(parts[0].trim(), parts[1].trim(), isRo)
                }
                is Map<*, *> -> {
                    val type = item["type"]?.toString()?.trim()?.lowercase().orEmpty().ifEmpty { "volume" }
                    if (type != "volume") {
                        throw SecurityException(
                            "Host bind/tmpfs volume type '$type' in '$svcName' is forbidden (strictly Named Volumes only)"
                        )
                    }
                    val s = item["source"]?.toString()?.trim().orEmpty()
                    val t = item["target"]?.toString()?.trim().orEmpty()
                    val r = item["read_only"] == true
                    Triple(s, t, r)
                }
                else -> throw IllegalArgumentException("Unsupported volume entry in '$svcName'")
            }

            // Hard-reject ANY host path bind mount (`/sdcard`, `/data`, `./`, `../`, `~`, `$`)
            if (src.isEmpty() ||
                src.startsWith("/") ||
                src.startsWith(".") ||
                src.startsWith("~") ||
                src.startsWith("$") ||
                src.contains('/') ||
                src.contains('\\') ||
                !SAFE_NAME_RE.matches(src)
            ) {
                throw SecurityException(
                    "Host bind mount '$src' in '$svcName' is FORBIDDEN (only Named Volumes inside AegisBox vault are allowed)"
                )
            }
            val normTarget = normalizeVolumeTarget(svcName, target)
            if (!seenTargets.add(normTarget)) {
                throw IllegalArgumentException("Duplicate volume target '$normTarget' in '$svcName'")
            }
            val prevOwner = usedVolumes.putIfAbsent(src, svcName)
            if (prevOwner != null) {
                throw IllegalArgumentException(
                    "Named Volume '$src' cannot be mounted by both '$prevOwner' and '$svcName' (single-writer ext4 lock)"
                )
            }
            declaredVolumes.add(src)
            out.add(OciVolumeMountConfig(volumeName = src, targetPath = normTarget, readOnly = ro))
        }
        return out
    }

    private fun normalizeVolumeTarget(svcName: String, rawTarget: String): String {
        if (rawTarget.isEmpty() || !rawTarget.startsWith("/") || rawTarget.any { it.code < 0x20 }) {
            throw IllegalArgumentException("Invalid volume target '$rawTarget' in '$svcName'")
        }
        val collapsed = rawTarget.replace(Regex("/+"), "/")
        val norm = if (collapsed.length > 1) collapsed.trimEnd('/') else collapsed
        val segs = norm.split('/')
        if (segs.any { it == ".." || it == "." }) {
            throw IllegalArgumentException("Invalid volume target '$rawTarget' in '$svcName' (relative segments forbidden)")
        }
        if (norm in PROTECTED_VOLUME_TARGETS ||
            norm.startsWith("/proc/") ||
            norm.startsWith("/sys/") ||
            norm.startsWith("/dev/") ||
            norm.startsWith("/run/aegis/")
        ) {
            throw SecurityException("Volume target '$norm' in '$svcName' is a protected system directory")
        }
        return norm
    }

    private fun parseWorkingDir(svcName: String, raw: String?): String? {
        val w = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!w.startsWith("/") || w.any { it.code < 0x20 } || w.split('/').any { it == ".." }) {
            throw IllegalArgumentException("Invalid working_dir '$w' in '$svcName'")
        }
        return w
    }

    private fun parseEnvironment(svcName: String, raw: Any?): Pair<List<String>, Map<String, String>> {
        if (raw == null) return emptyList<String>() to emptyMap()
        val pairs = LinkedHashMap<String, String>()
        when (raw) {
            is Map<*, *> -> {
                for ((k, v) in raw) {
                    val key = k?.toString()?.trim().orEmpty()
                    if (!SAFE_ENV_KEY_RE.matches(key)) {
                        throw IllegalArgumentException("Invalid environment key '$key' in '$svcName'")
                    }
                    pairs[key] = v?.toString().orEmpty()
                }
            }
            is List<*> -> {
                for (item in raw) {
                    val s = item?.toString().orEmpty()
                    val eq = s.indexOf('=')
                    if (eq <= 0) {
                        throw IllegalArgumentException("Environment entry '$s' in '$svcName' must be KEY=VALUE")
                    }
                    val key = s.substring(0, eq).trim()
                    if (!SAFE_ENV_KEY_RE.matches(key)) {
                        throw IllegalArgumentException("Invalid environment key '$key' in '$svcName'")
                    }
                    pairs[key] = s.substring(eq + 1)
                }
            }
            else -> throw IllegalArgumentException("'environment' in '$svcName' must be a list or mapping")
        }
        if (pairs.size > MAX_ENV_VARS_PER_SERVICE) {
            throw IllegalArgumentException("Service '$svcName' exceeds max $MAX_ENV_VARS_PER_SERVICE environment variables")
        }
        var totalEnvBytes = 0
        val plain = mutableListOf<String>()
        val secrets = LinkedHashMap<String, String>()
        for ((k, v) in pairs) {
            if (k in RESERVED_ENV_KEYS) {
                throw SecurityException("Reserved environment key '$k' in '$svcName' cannot be overridden")
            }
            if (v.any { it == '\u0000' }) {
                throw IllegalArgumentException("NUL character in environment variable '$k' in '$svcName'")
            }
            totalEnvBytes += k.toByteArray(Charsets.UTF_8).size + v.toByteArray(Charsets.UTF_8).size + 1
            if (totalEnvBytes > MAX_ENV_BYTES_PER_SERVICE) {
                throw IllegalArgumentException("Service '$svcName' exceeds 64 KiB total environment limit")
            }
            if (OciSecretStore.isLikelySecretEnvKey(k)) {
                secrets[k] = v
            } else {
                plain.add("$k=$v")
            }
        }
        return plain to secrets
    }

    private fun parseArgvOpt(raw: Any?): List<String>? {
        if (raw == null) return null
        return when (raw) {
            is String -> parsePosixArgv(raw)
            is List<*> -> raw.mapNotNull { it?.toString() }
            else -> throw IllegalArgumentException("command/entrypoint must be string or list")
        }
    }

    internal fun parsePosixArgv(input: String): List<String> {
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

    private fun parseRestart(svcName: String, raw: String?): String {
        return when (raw?.trim()?.lowercase().orEmpty()) {
            "", "no" -> "no"
            "on-failure", "on_failure" -> "on_failure"
            "unless-stopped", "unless_stopped", "always" -> "unless_stopped"
            else -> throw IllegalArgumentException("Unsupported restart policy '$raw' in '$svcName'")
        }
    }

    private fun parseMemoryMb(svcName: String, svcMap: Map<*, *>): Int {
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
        val clamped = mbBig.max(BigInteger.valueOf(32L)).min(BigInteger.valueOf(16384L))
        return clamped.toInt()
    }

    internal fun parseDurationSecs(raw: String?, defaultSecs: Int): Int {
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

    private fun parseHealthcheck(svcName: String, raw: Any?): OciHealthCheckConfig? {
        if (raw == null) return null
        val map = raw as? Map<*, *>
            ?: throw IllegalArgumentException("'healthcheck' in '$svcName' must be a mapping")
        if (map["disable"] == true) return null

        val rawTcpPort = map["tcp_port"]
        val tcpPort = if (rawTcpPort != null) {
            rawTcpPort.toString().trim().toIntOrNull()
                ?: throw IllegalArgumentException("Invalid healthcheck.tcp_port '$rawTcpPort' in '$svcName'")
        } else {
            null
        }
        val testCmd: List<String> = when (val t = map["test"]) {
            null -> emptyList()
            is String -> {
                val trimmed = t.trim()
                if (trimmed.isEmpty()) {
                    throw IllegalArgumentException("Empty 'healthcheck.test' string in '$svcName'")
                }
                if (trimmed.equals("NONE", ignoreCase = true)) return null
                listOf("/bin/sh", "-c", trimmed)
            }
            is List<*> -> {
                val items = t.map { it?.toString().orEmpty() }.filter { it.isNotEmpty() }
                if (items.isEmpty()) {
                    throw IllegalArgumentException("Empty 'healthcheck.test' list in '$svcName'")
                }
                when (items.first().uppercase()) {
                    "NONE" -> return null
                    "CMD" -> {
                        val args = items.drop(1)
                        if (args.isEmpty() || args.first().isBlank()) {
                            throw IllegalArgumentException("Empty 'healthcheck.test' CMD args in '$svcName'")
                        }
                        args
                    }
                    "CMD-SHELL" -> {
                        val shellCmd = items.drop(1).joinToString(" ").trim()
                        if (shellCmd.isEmpty()) {
                            throw IllegalArgumentException("Empty 'healthcheck.test' CMD-SHELL command in '$svcName'")
                        }
                        listOf("/bin/sh", "-c", shellCmd)
                    }
                    else -> {
                        if (items.first().isBlank()) {
                            throw IllegalArgumentException("Blank 'healthcheck.test' executable in '$svcName'")
                        }
                        items
                    }
                }
            }
            else -> throw IllegalArgumentException("Invalid 'healthcheck.test' in '$svcName'")
        }
        if (testCmd.isEmpty() && tcpPort == null) return null
        if (tcpPort != null && tcpPort !in 1..65535) {
            throw IllegalArgumentException("Invalid healthcheck.tcp_port $tcpPort in '$svcName'")
        }
        return OciHealthCheckConfig(
            testCmd = testCmd,
            tcpPort = tcpPort,
            intervalSecs = parseDurationSecs(map["interval"]?.toString(), 30).coerceIn(5, 300),
            timeoutSecs = parseDurationSecs(map["timeout"]?.toString(), 10).coerceIn(1, 60),
            startPeriodSecs = parseDurationSecs(map["start_period"]?.toString(), 0).coerceIn(0, 600),
            retries = (map["retries"]?.toString()?.toIntOrNull() ?: 3).coerceIn(1, 20),
        )
    }

    private fun parseDependsOn(svcName: String, raw: Any?): List<ParsedComposeDependency> {
        if (raw == null) return emptyList()
        return when (raw) {
            is List<*> -> raw.mapNotNull { it?.toString()?.trim()?.lowercase()?.takeIf { s -> s.isNotEmpty() } }
                .distinct()
                .map { ParsedComposeDependency(it, requireHealthy = false) }
            is Map<*, *> -> raw.entries.map { (k, v) ->
                val depName = k?.toString()?.trim()?.lowercase().orEmpty()
                if (depName.isEmpty()) {
                    throw IllegalArgumentException("Empty depends_on entry in '$svcName'")
                }
                val cond = (v as? Map<*, *>)?.get("condition")?.toString()?.trim()?.lowercase()
                    ?: "service_started"
                val requireHealthy = when (cond) {
                    "service_started" -> false
                    "service_healthy" -> true
                    else -> throw IllegalArgumentException(
                        "Unsupported depends_on condition '$cond' in '$svcName' (supported: service_started, service_healthy)"
                    )
                }
                ParsedComposeDependency(depName, requireHealthy)
            }
            else -> throw IllegalArgumentException("'depends_on' in '$svcName' must be a list or mapping")
        }
    }

    private fun topologicalSort(services: Map<String, ParsedComposeService>): List<ParsedComposeService> {
        val state = HashMap<String, Int>() // 0=unvisited, 1=visiting, 2=visited
        val out = mutableListOf<ParsedComposeService>()

        fun dfs(name: String) {
            when (state[name] ?: 0) {
                1 -> throw IllegalArgumentException("Circular depends_on cycle involving service '$name'")
                2 -> return
            }
            state[name] = 1
            val svc = services.getValue(name)
            for (dep in svc.dependsOn) {
                dfs(dep.serviceName)
            }
            state[name] = 2
            out.add(svc)
        }

        for (name in services.keys) {
            dfs(name)
        }
        return out
    }
}
