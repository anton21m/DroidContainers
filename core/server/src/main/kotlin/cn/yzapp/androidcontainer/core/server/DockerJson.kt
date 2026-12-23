package cn.yzapp.androidcontainer.core.server

import android.os.Build
import cn.yzapp.androidcontainer.core.data.ContainerPayloads
import cn.yzapp.androidcontainer.core.data.ContainerRepository
import cn.yzapp.androidcontainer.core.data.DockerWriteState
import cn.yzapp.androidcontainer.core.data.db.ContainerEntity
import cn.yzapp.androidcontainer.core.data.db.ImageEntity
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * Docker Engine API 响应构造（m8_m9 §4.2）：
 * docker CLI / Portainer 对字段极敏感（缺字段直接崩），以下按官方 v1.43 规范逐字段填充；
 * proot 语义差异（无命名空间、端口共享宿主栈、退出码无区分）按"形似 + 如实"原则处理。
 */
internal object DockerJson {

    const val API_VERSION = "1.43"
    const val MIN_API_VERSION = "1.20"
    const val SERVER_VERSION = "24.0.0-proot"

    val JSON: ContentType = ContentType.Application.Json

    fun arch(): String = when (Build.SUPPORTED_ABIS.firstOrNull()) {
        "arm64-v8a" -> "arm64"
        "x86_64" -> "amd64"
        else -> "unknown"
    }

    fun rfc3339(ms: Long): String = java.time.Instant.ofEpochMilli(ms).toString()

    /** 镜像 Id：真 digest 未持久化时用引用派生的确定性 hex（形似，客户端只用它做去重/引用）。 */
    fun imageId(ref: String): String = "sha256:" + hex(MessageDigest.getInstance("SHA-256").digest(ref.toByteArray()))

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun runtimeState(e: ContainerEntity, isRunning: Boolean): String = when {
        isRunning -> "running"
        e.status == cn.yzapp.androidcontainer.core.model.ContainerStatus.CREATED -> "created"
        else -> "exited"
    }

    private fun statusText(e: ContainerEntity, isRunning: Boolean): String = when {
        isRunning -> "Up"
        e.status == cn.yzapp.androidcontainer.core.model.ContainerStatus.CREATED -> "Created"
        else -> "Exited (0)"
    }

    private fun commandText(e: ContainerEntity): String =
        ContainerPayloads.commandOf(e).ifEmpty { listOf("/bin/sh") }.joinToString(" ")

    /** /containers/json 条目（docker ps）。 */
    fun containerSummary(e: ContainerEntity, isRunning: Boolean): JsonObject = buildJsonObject {
        put("Id", e.dockerId ?: e.id)
        put("Names", buildJsonArray { add(JsonPrimitive("/" + e.name)) })
        put("Image", e.imageRef)
        put("ImageID", imageId(e.imageRef))
        put("Command", commandText(e))
        put("Created", e.createdAt / 1000)
        put("Ports", buildJsonArray { })
        put("Labels", buildJsonObject {
            e.projectId?.let { put("cn.yzapp.project", it) }
            e.serviceName?.let { put("cn.yzapp.service", it) }
            DockerWriteState.getLabels(e.id).forEach { (k, v) -> put(k, v) }
        })
        put("State", runtimeState(e, isRunning))
        put("Status", statusText(e, isRunning))
        put("HostConfig", buildJsonObject { put("NetworkMode", DockerWriteState.getNetworkMode(e.id) ?: "default") })
        put("NetworkSettings", buildJsonObject { put("Ports", buildJsonObject { }) })
        put("Mounts", buildJsonArray { })
    }

    /** /containers/{id}/json（docker inspect）。字段按 v1.43 规范填充，空值如实。 */
    fun containerInspect(e: ContainerEntity, isRunning: Boolean, pid: Int?): JsonObject {
        val command = ContainerPayloads.commandOf(e).ifEmpty { listOf("/bin/sh") }
        val customBindings = DockerWriteState.getPortBindings(e.id)
        val portList = ContainerPayloads.decodeIntList(e.portsJson)
        val portsObj = buildJsonObject {
            if (customBindings.isNotEmpty()) {
                customBindings.forEach { (portProto, bindings) ->
                    put(
                        portProto,
                        buildJsonArray {
                            bindings.forEach { b ->
                                add(
                                    buildJsonObject {
                                        put("HostIp", b.hostIp)
                                        put("HostPort", b.hostPort)
                                    },
                                )
                            }
                        },
                    )
                }
            } else {
                portList.forEach { port ->
                    put(
                        "$port/tcp",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("HostIp", "0.0.0.0")
                                    put("HostPort", "$port")
                                },
                            )
                        },
                    )
                }
            }
        }
        val mountsList = ContainerPayloads.decodeList(e.mountsJson)
        val mountsArray = buildJsonArray {
            mountsList.forEach { mountStr ->
                val parts = mountStr.split(':')
                if (parts.size >= 2) {
                    val hostP = parts[0]
                    val contP = parts[1]
                    val isVol = !hostP.startsWith("/")
                    add(
                        buildJsonObject {
                            put("Type", if (isVol) "volume" else "bind")
                            put("Name", if (isVol) hostP else "")
                            put("Source", hostP)
                            put("Destination", contP)
                            put("Driver", if (isVol) "local" else "")
                            put("Mode", "rw")
                            put("RW", true)
                            put("Propagation", "rprivate")
                        },
                    )
                }
            }
        }
        val labelsObj = buildJsonObject {
            e.projectId?.let { put("cn.yzapp.project", it) }
            e.serviceName?.let { put("cn.yzapp.service", it) }
            DockerWriteState.getLabels(e.id).forEach { (k, v) -> put(k, v) }
        }
        return buildJsonObject {
            put("Id", e.dockerId ?: e.id)
            put("Created", rfc3339(e.createdAt))
            put("Path", command.firstOrNull() ?: "/bin/sh")
            put("Args", buildJsonArray { command.drop(1).forEach { add(JsonPrimitive(it)) } })
            put("State", buildJsonObject {
                put("Status", runtimeState(e, isRunning))
                put("Running", isRunning)
                put("Paused", false)
                put("Restarting", false)
                put("OOMKilled", false)
                put("Dead", false)
                put("Pid", pid ?: 0)
                // proot 退出码无区分，统一 0（文档已标注）
                put("ExitCode", 0)
                put("Error", "")
                put("StartedAt", if (isRunning) rfc3339(e.createdAt) else "0001-01-01T00:00:00Z")
                put(
                    "FinishedAt",
                    when {
                        isRunning || e.status == cn.yzapp.androidcontainer.core.model.ContainerStatus.CREATED ->
                            "0001-01-01T00:00:00Z"
                        else -> rfc3339(System.currentTimeMillis())
                    },
                )
            })
            put("Image", imageId(e.imageRef))
            put("Name", "/" + e.name)
            put("RestartCount", 0)
            put("Driver", "proot")
            put("Platform", "linux")
            put("MountLabel", "")
            put("ProcessLabel", "")
            put("AppArmorProfile", "")
            put("ExecIDs", buildJsonArray { })
            put("HostConfig", buildJsonObject {
                put("Binds", buildJsonArray { mountsList.forEach { add(JsonPrimitive(it)) } })
                put("NetworkMode", DockerWriteState.getNetworkMode(e.id) ?: "default")
                put("PortBindings", portsObj)
                put("RestartPolicy", buildJsonObject { put("Name", "no"); put("MaximumRetryCount", 0) })
                put("AutoRemove", DockerWriteState.isAutoRemove(e.id))
                put("Privileged", true) // proot 无命名空间隔离，语义上接近 privileged
                put("PublishAllPorts", false)
            })
            put("GraphDriver", buildJsonObject { put("Name", "proot"); put("Data", buildJsonObject { }) })
            put("Mounts", mountsArray)
            put("Config", buildJsonObject {
                put("Hostname", e.dockerId?.take(12) ?: e.id.take(12))
                put("Domainname", "")
                put("User", "")
                put("AttachStdin", true)
                put("AttachStdout", true)
                put("AttachStderr", true)
                put("Tty", DockerWriteState.isTty(e.id))
                put("OpenStdin", true)
                put("StdinOnce", false)
                put("Env", buildJsonArray {
                    ContainerPayloads.environmentOf(e).forEach { (k, v) -> add(JsonPrimitive("$k=$v")) }
                })
                put("Cmd", buildJsonArray { command.forEach { add(JsonPrimitive(it)) } })
                put("Image", e.imageRef)
                put("Volumes", buildJsonObject { })
                put("WorkingDir", DockerWriteState.getWorkdir(e.id) ?: "/")
                put("Entrypoint", buildJsonArray {
                    DockerWriteState.getEntrypoint(e.id).forEach { add(JsonPrimitive(it)) }
                })
                put("Labels", labelsObj)
            })
            put("NetworkSettings", buildJsonObject {
                put("Bridge", "")
                put("Sandbox", "")
                put("HairpinMode", false)
                put("LinkLocalIPv6Address", "")
                put("LinkLocalIPv6PrefixLen", 0)
                put("Ports", portsObj)
                put("SandboxKey", "")
                put("SecondaryIPAddresses", buildJsonArray { })
                put("SecondaryIPv6Addresses", buildJsonArray { })
                put("Networks", buildJsonObject { })
            })
        }
    }

    /** Normalize image ref to always include a tag when no digest is present. */
    fun repoTag(ref: String): String {
        val trimmed = ref.trim()
        if (trimmed.contains('@')) return trimmed
        val lastSegment = trimmed.substringAfterLast('/')
        return if (lastSegment.contains(':')) trimmed else "$trimmed:latest"
    }

    /**
     * Resolve `fromImage` and `tag` query parameters from POST /images/create.
     * Handles registry ports (e.g. `localhost:5000/app`), already-tagged refs
     * (e.g. `alpine:3.20` with `tag=3.20`), and digest refs (`repo@sha256:...`).
     */
    fun resolvePullRef(fromImage: String, tag: String?): String {
        val cleanImage = fromImage.trim()
        val cleanTag = tag?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanImage.contains('@')) return cleanImage
        val lastSegment = cleanImage.substringAfterLast('/')
        if (lastSegment.contains(':')) return cleanImage
        return "$cleanImage:${cleanTag ?: "latest"}"
    }

    /**
     * Decode image path segments (supports multi-segment names like `ghcr.io/org/app:1.0`
     * and percent-encoded `%2F` / `%3A` without altering `+`).
     */
    fun decodeImagePath(segments: List<String>): String =
        segments.joinToString("/") { decodePercent(it) }.trim()

    private fun decodePercent(input: String): String {
        if (!input.contains('%')) return input
        val out = java.io.ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%' && i + 2 < input.length) {
                val hi = input[i + 1].digitToIntOrNull(16)
                val lo = input[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val bytes = ch.toString().toByteArray(Charsets.UTF_8)
            out.write(bytes, 0, bytes.size)
            i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /**
     * Canonicalize Docker image references so `nginx:alpine`, `library/nginx:alpine`,
     * `docker.io/library/nginx:alpine`, and `index.docker.io/library/nginx:alpine` compare equal.
     */
    fun canonicalImageRef(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val digestSplit = trimmed.indexOf('@')
        val basePart = if (digestSplit >= 0) trimmed.substring(0, digestSplit) else trimmed
        val digestPart = if (digestSplit >= 0) trimmed.substring(digestSplit) else ""

        var rest = basePart
        var host: String? = null
        val firstSlash = rest.indexOf('/')
        if (firstSlash > 0) {
            val candidate = rest.substring(0, firstSlash).lowercase()
            val looksLikeHost = candidate.contains('.') || candidate.contains(':') || candidate == "localhost"
            if (looksLikeHost) {
                host = candidate
                rest = rest.substring(firstSlash + 1)
            }
        }
        val isDockerHub = host == null || host in DOCKER_HUB_HOSTS
        val repoWithTag = if (isDockerHub && rest.startsWith("library/")) {
            rest.removePrefix("library/")
        } else {
            rest
        }
        val normalizedHost = if (isDockerHub) "" else "$host/"
        val normalizedName = "$normalizedHost$repoWithTag"
        if (digestPart.isNotEmpty()) return "$normalizedName$digestPart"
        val lastSegment = normalizedName.substringAfterLast('/')
        return if (lastSegment.contains(':')) normalizedName else "$normalizedName:latest"
    }

    private val DOCKER_HUB_HOSTS = setOf("docker.io", "index.docker.io", "registry-1.docker.io")

    /** Match an image in inventory by exact ref, canonical Docker Hub alias, `:latest` fallback, or sha256 Id/prefix. */
    fun findImageForDocker(images: List<ImageEntity>, rawRef: String): ImageEntity? {
        val ref = rawRef.trim()
        if (ref.isEmpty()) return null
        images.firstOrNull { it.ref == ref }?.let { return it }
        images.firstOrNull { repoTag(it.ref) == ref }?.let { return it }
        val canonical = canonicalImageRef(ref)
        if (canonical.isNotEmpty()) {
            images.firstOrNull { canonicalImageRef(it.ref) == canonical }?.let { return it }
        }
        if (!ref.contains('@') && !ref.substringAfterLast('/').contains(':')) {
            images.firstOrNull { it.ref == "$ref:latest" }?.let { return it }
        }
        val cleanId = ref.removePrefix("sha256:")
        images.firstOrNull { imageId(it.ref) == ref }?.let { return it }
        if (cleanId.length >= 12) {
            images.firstOrNull { imageId(it.ref).removePrefix("sha256:").startsWith(cleanId) }?.let { return it }
        }
        return null
    }

    /** POSIX single-quote join for docker exec command arrays containing spaces or shell metacharacters. */
    fun shellJoin(args: List<String>): String = args.joinToString(" ") { arg ->
        if (arg.isNotEmpty() && arg.all { it.isLetterOrDigit() || it in "_-./:=@+,%" }) {
            arg
        } else {
            "'" + arg.replace("'", "'\"'\"'") + "'"
        }
    }

    /** /images/json 条目（docker images）。Docker API 要求 Created 为 Unix 秒。 */
    fun imageSummary(e: ImageEntity): JsonObject = buildJsonObject {
        put("Id", imageId(e.ref))
        put("ParentId", "")
        put("RepoTags", buildJsonArray { add(JsonPrimitive(repoTag(e.ref))) })
        put("RepoDigests", buildJsonArray { })
        put("Created", e.createdAt / 1000)
        put("Size", e.sizeBytes)
        put("VirtualSize", e.sizeBytes)
        put("SharedSize", 0)
        put("Labels", buildJsonObject { })
        put("Containers", -1)
    }

    /** /images/{name}/json（docker image inspect）。 */
    fun imageInspect(e: ImageEntity): JsonObject = buildJsonObject {
        put("Id", imageId(e.ref))
        put("RepoTags", buildJsonArray { add(JsonPrimitive(repoTag(e.ref))) })
        put("RepoDigests", buildJsonArray { })
        put("Parent", "")
        put("Comment", "")
        put("Created", rfc3339(e.createdAt))
        put("Container", "")
        put("DockerVersion", SERVER_VERSION)
        put("Author", "")
        put("Config", buildJsonObject {
            put("Env", buildJsonArray { })
            put("Cmd", buildJsonArray { })
            put("WorkingDir", "/")
            put("Labels", buildJsonObject { })
        })
        put("Architecture", arch())
        put("Os", "linux")
        put("Size", e.sizeBytes)
        put("VirtualSize", e.sizeBytes)
        put("GraphDriver", buildJsonObject { put("Name", "proot"); put("Data", buildJsonObject { }) })
        put("RootFS", buildJsonObject { put("Type", "layers"); put("Layers", buildJsonArray { }) })
    }

    /** /system/df 的 Images 空间汇总（docker system df）。Docker API 要求 Created 为 Unix 秒。 */
    fun imageDf(e: ImageEntity, containersUsing: Int): JsonObject = buildJsonObject {
        put("Id", imageId(e.ref))
        put("ParentId", "")
        put("RepoTags", buildJsonArray { add(JsonPrimitive(repoTag(e.ref))) })
        put("RepoDigests", buildJsonArray { })
        put("Created", e.createdAt / 1000)
        put("Size", e.sizeBytes)
        put("SharedSize", 0)
        put("VirtualSize", e.sizeBytes)
        put("Labels", buildJsonObject { })
        put("Containers", containersUsing)
    }

    /** Docker Engine v1.43 StatsJSON payload (`GET /containers/{id}/stats`). */
    fun containerStats(
        e: ContainerEntity,
        isRunning: Boolean,
        memoryUsageBytes: Long,
        memoryLimitBytes: Long,
        onlineCpus: Int,
    ): JsonObject {
        val now = rfc3339(System.currentTimeMillis())
        val zeroCpuStats = buildJsonObject {
            put("cpu_usage", buildJsonObject {
                put("total_usage", 0)
                put("percpu_usage", buildJsonArray { })
                put("usage_in_kernelmode", 0)
                put("usage_in_usermode", 0)
            })
            put("system_cpu_usage", 0)
            put("online_cpus", onlineCpus)
            put("throttling_data", buildJsonObject {
                put("periods", 0)
                put("throttled_periods", 0)
                put("throttled_time", 0)
            })
        }
        val emptyArray = buildJsonArray { }
        return buildJsonObject {
            put("read", now)
            put("preread", "0001-01-01T00:00:00Z")
            put("pids_stats", buildJsonObject { put("current", if (isRunning) 1 else 0) })
            put("blkio_stats", buildJsonObject {
                put("io_service_bytes_recursive", emptyArray)
                put("io_serviced_recursive", emptyArray)
                put("io_queue_recursive", emptyArray)
                put("io_service_time_recursive", emptyArray)
                put("io_wait_time_recursive", emptyArray)
                put("io_merged_recursive", emptyArray)
                put("io_time_recursive", emptyArray)
                put("sectors_recursive", emptyArray)
            })
            put("num_procs", 0)
            put("storage_stats", buildJsonObject { })
            put("cpu_stats", zeroCpuStats)
            put("precpu_stats", zeroCpuStats)
            put("memory_stats", buildJsonObject {
                put("usage", if (isRunning) memoryUsageBytes else 0L)
                put("max_usage", if (isRunning) memoryUsageBytes else 0L)
                put("stats", buildJsonObject { })
                put("limit", memoryLimitBytes)
            })
            put("name", "/" + e.name)
            put("id", e.dockerId ?: e.id)
            put("networks", buildJsonObject { })
        }
    }

    /** Host network entry (`GET /networks`): proot containers share the Android host network stack. */
    fun hostNetwork(): JsonObject = buildJsonObject {
        put("Name", "host")
        put("Id", "host")
        put("Created", "2026-01-01T00:00:00Z")
        put("Scope", "local")
        put("Driver", "host")
        put("EnableIPv6", false)
        put("IPAM", buildJsonObject {
            put("Driver", "default")
            put("Options", buildJsonObject { })
            put("Config", buildJsonArray { })
        })
        put("Internal", false)
        put("Attachable", false)
        put("Ingress", false)
        put("ConfigFrom", buildJsonObject { put("Network", "") })
        put("ConfigOnly", false)
        put("Containers", buildJsonObject { })
        put("Options", buildJsonObject { })
        put("Labels", buildJsonObject { })
    }

    /** Volume summary entry (`GET /volumes`) backed by real named volume directories. */
    fun volumeSummary(name: String, createdAtMs: Long): JsonObject = buildJsonObject {
        put("CreatedAt", rfc3339(createdAtMs))
        put("Driver", "local")
        put("Labels", buildJsonObject { })
        put("Mountpoint", "/volumes/$name")
        put("Name", name)
        put("Options", buildJsonObject { })
        put("Scope", "local")
    }

    /** Docker 事件（/events 流，m8_m9 §4.2-6）。 */
    fun event(type: String, action: String, actorId: String, attributes: Map<String, String>, timeMs: Long): JsonObject =
        buildJsonObject {
            put("Type", type)
            put("Action", action)
            put("Actor", buildJsonObject {
                put("ID", actorId)
                put("Attributes", buildJsonObject { attributes.forEach { (k, v) -> put(k, v) } })
            })
            put("scope", "local")
            put("time", timeMs / 1000)
            put("timeNano", timeMs * 1_000_000)
        }
}

/** Docker 风格 404：{"message": "..."}（CLI 依赖该格式报错）。 */
internal suspend fun ApplicationCall.respondDockerError(status: HttpStatusCode, message: String) {
    respondText("""{"message":${kotlinx.serialization.json.JsonPrimitive(message)}}""", DockerJson.JSON, status)
}

/** 统一加 Api-Version / OSType 头（客户端版本协商探测用）。 */
internal fun io.ktor.server.response.ApplicationResponse.dockerHeaders() {
    header("Api-Version", DockerJson.API_VERSION)
    header("OSType", "linux")
    header("Docker-Experimental", "false")
}
