package com.aegisbox.app.core

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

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
    private const val MAX_YAML_BYTES = 256 * 1024
    private const val MAX_SERVICES = 16
    private val SAFE_NAME_RE = Regex("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$")
    private val SAFE_SVC_RE = Regex("^[a-zA-Z0-9][a-zA-Z0-9_-]{0,62}$")
    private val SAFE_ENV_KEY_RE = Regex("^[A-Za-z_][A-Za-z0-9_]{0,127}$")
    private val FORBIDDEN_SERVICE_KEYS = setOf(
        "privileged",
        "cap_add",
        "devices",
        "pid",
        "ipc",
        "build",
        "security_opt",
        "sysctls",
        "cgroup_parent",
        "userns_mode",
        "uts",
        "volumes_from",
    )

    fun parse(yamlText: String, fallbackStackName: String = "compose-stack"): ParsedComposeStack {
        if (yamlText.isBlank()) {
            throw IllegalArgumentException("Compose YAML is empty")
        }
        if (yamlText.length > MAX_YAML_BYTES) {
            throw IllegalArgumentException("Compose YAML exceeds 256 KiB safety cap")
        }

        val settings = LoadSettings.builder()
            .setAllowDuplicateKeys(false)
            .setAllowRecursiveKeys(false)
            .setMaxAliasesForCollections(10)
            .setCodePointLimit(MAX_YAML_BYTES)
            .build()
        val loaded = Load(settings).loadFromString(yamlText)
        val root = loaded as? Map<*, *>
            ?: throw IllegalArgumentException("Compose root must be a YAML mapping")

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

            // 3. Ports (default 127.0.0.1, privileged < 1024 rejected, 0.0.0.0 warns!)
            val ports = parsePorts(svcName, svcMap["ports"], usedHostPorts, warnings)

            // 4. Volumes (STRICTLY Named Volumes only; host bind-mounts hard-rejected!)
            val vols = parseVolumes(svcName, svcMap["volumes"], declaredVolumes, usedVolumes)

            // 5. Environment (secret-looking keys split into Keystore secretEnv!)
            val (plainEnv, secretEnv) = parseEnvironment(svcName, svcMap["environment"])

            // 6. Entrypoint & Command
            val entrypointOverride = parseArgvOpt(svcMap["entrypoint"])
            val cmdOverride = parseArgvOpt(svcMap["command"]) ?: emptyList()

            // 7. WorkingDir, User, Restart, Memory
            val workingDir = svcMap["working_dir"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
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
            if (!target.startsWith("/") || target == "/" || target.contains("..")) {
                throw IllegalArgumentException("Invalid volume target '$target' in '$svcName'")
            }
            if (!seenTargets.add(target)) {
                throw IllegalArgumentException("Duplicate volume target '$target' in '$svcName'")
            }
            val prevOwner = usedVolumes.putIfAbsent(src, svcName)
            if (prevOwner != null) {
                throw IllegalArgumentException(
                    "Named Volume '$src' cannot be mounted by both '$prevOwner' and '$svcName' (single-writer ext4 lock)"
                )
            }
            declaredVolumes.add(src)
            out.add(OciVolumeMountConfig(volumeName = src, targetPath = target, readOnly = ro))
        }
        return out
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
        val plain = mutableListOf<String>()
        val secrets = LinkedHashMap<String, String>()
        for ((k, v) in pairs) {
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
        val n = m.groupValues[1].toLong()
        val mb = when (m.groupValues[2]) {
            "", "b" -> (n / (1024L * 1024L)).coerceAtLeast(32L)
            "k", "kb" -> (n / 1024L).coerceAtLeast(32L)
            "m", "mb" -> n
            "g", "gb" -> n * 1024L
            else -> 512L
        }
        return mb.coerceIn(32L, 16384L).toInt()
    }

    internal fun parseDurationSecs(raw: String?, defaultSecs: Int): Int {
        if (raw.isNullOrBlank()) return defaultSecs
        val s = raw.trim().lowercase()
        s.toIntOrNull()?.let { return it }
        var totalMs = 0L
        val matcher = Regex("([0-9]+)(ms|s|m|h)").findAll(s).toList()
        if (matcher.isEmpty()) return defaultSecs
        for (m in matcher) {
            val v = m.groupValues[1].toLong()
            totalMs += when (m.groupValues[2]) {
                "ms" -> v
                "s" -> v * 1000L
                "m" -> v * 60_000L
                "h" -> v * 3_600_000L
                else -> 0L
            }
        }
        return ((totalMs + 999L) / 1000L).toInt().coerceAtLeast(1)
    }

    private fun parseHealthcheck(svcName: String, raw: Any?): OciHealthCheckConfig? {
        if (raw == null) return null
        val map = raw as? Map<*, *>
            ?: throw IllegalArgumentException("'healthcheck' in '$svcName' must be a mapping")
        if (map["disable"] == true) return null

        val tcpPort = map["tcp_port"]?.toString()?.toIntOrNull()
        val testCmd: List<String> = when (val t = map["test"]) {
            null -> emptyList()
            is String -> listOf("/bin/sh", "-c", t)
            is List<*> -> {
                val items = t.map { it?.toString().orEmpty() }.filter { it.isNotEmpty() }
                when (items.firstOrNull()?.uppercase()) {
                    null, "NONE" -> return null
                    "CMD" -> items.drop(1)
                    "CMD-SHELL" -> listOf("/bin/sh", "-c", items.drop(1).joinToString(" "))
                    else -> items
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
