package cn.yzapp.androidcontainer.core.server

import cn.yzapp.androidcontainer.core.data.ContainerRepository
import cn.yzapp.androidcontainer.core.data.ImageRepository
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Docker Engine API 只读兼容层（M9 阶段一，m8_m9 §4.1）。
 * 无 header 鉴权（docker CLI 无法带 header），依赖独立端口 + 用户明示开启。
 * 写操作（run/stop/rm/pull/exec）见 DockerWriteRoutes。
 */
internal fun Route.dockerApi(images: ImageRepository, containers: ContainerRepository) {

    head("/_ping") {
        call.response.dockerHeaders()
        call.respondText("", ContentType.Text.Plain, HttpStatusCode.OK)
    }

    get("/_ping") {
        call.response.dockerHeaders()
        call.respondText("OK", ContentType.Text.Plain)
    }

    get("/version") {
        call.response.dockerHeaders()
        call.respondText(
            buildJsonObject {
                put("Platform", buildJsonObject { put("Name", "Droid Containers (proot)") })
                put("Components", buildJsonArray {
                    add(buildJsonObject {
                        put("Name", "Engine")
                        put("Version", DockerJson.SERVER_VERSION)
                        put("Details", buildJsonObject {
                            put("ApiVersion", DockerJson.API_VERSION)
                            put("MinAPIVersion", DockerJson.MIN_API_VERSION)
                            put("Os", "linux")
                            put("Arch", DockerJson.arch())
                            put("KernelVersion", "proot")
                            put("GoVersion", "none")
                            put("GitCommit", "none")
                            put("BuildTime", "2026-01-01T00:00:00Z")
                            put("Experimental", "false")
                        })
                    })
                })
                put("Version", DockerJson.SERVER_VERSION)
                put("ApiVersion", DockerJson.API_VERSION)
                put("MinAPIVersion", DockerJson.MIN_API_VERSION)
                put("GitCommit", "none")
                put("GoVersion", "none")
                put("Os", "linux")
                put("Arch", DockerJson.arch())
                put("KernelVersion", "proot")
                put("BuildTime", "2026-01-01T00:00:00Z")
            }.toString(),
            DockerJson.JSON,
        )
    }

    get("/info") {
        call.response.dockerHeaders()
        val all = containers.observeContainers()
        val snapshot = all.first()
        val running = snapshot.count { containers.isRunning(it.id) }
        val imagesList = images.inventory.first()
        call.respondText(
            buildJsonObject {
                put("ID", "ANDC:proot")
                put("Containers", snapshot.size)
                put("ContainersRunning", running)
                put("ContainersPaused", 0)
                put("ContainersStopped", snapshot.size - running)
                put("Images", imagesList.size)
                put("Driver", "proot")
                put("Name", android.os.Build.MODEL)
                put("ServerVersion", DockerJson.SERVER_VERSION)
                put("OperatingSystem", "Android (proot)")
                put("OSType", "linux")
                put("Architecture", DockerJson.arch())
                put("NCPU", Runtime.getRuntime().availableProcessors())
                put("MemTotal", Runtime.getRuntime().maxMemory())
                put("DockerRootDir", "")
                put("Proot", true) // 自定义字段：明示 proot 语义差异（m8_m9 §4.3）
            }.toString(),
            DockerJson.JSON,
        )
    }

    get("/containers/json") {
        call.response.dockerHeaders()
        val showAll = call.request.queryParameters["all"] == "1" ||
            call.request.queryParameters["all"] == "true"
        val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.takeIf { it > 0 }
        val filters = parseDockerFilters(call.request.queryParameters["filters"])
        val snapshot = containers.observeContainers().first()
        val filtered = snapshot
            .map { c -> containers.resolveForDocker(c.id) ?: c }
            .filter { c ->
                val running = containers.isRunning(c.id)
                val statusFilter = filters["status"]
                val matchesShowAll = showAll || running || !statusFilter.isNullOrEmpty()
                val summaryState = when {
                    running -> "running"
                    c.status == cn.yzapp.androidcontainer.core.model.ContainerStatus.CREATED -> "created"
                    else -> "exited"
                }
                val id = c.dockerId ?: c.id
                matchesShowAll &&
                    (statusFilter.isNullOrEmpty() || summaryState in statusFilter) &&
                    (filters["name"].isNullOrEmpty() || filters["name"]!!.any { c.name.contains(it.trimStart('/')) }) &&
                    (filters["id"].isNullOrEmpty() || filters["id"]!!.any { id.startsWith(it) || c.id.startsWith(it) }) &&
                    (filters["ancestor"].isNullOrEmpty() || filters["ancestor"]!!.any {
                        DockerJson.canonicalImageRef(c.imageRef) == DockerJson.canonicalImageRef(it)
                    })
            }
        val limited = if (limit != null) filtered.take(limit) else filtered
        val list = limited.map { c -> DockerJson.containerSummary(c, containers.isRunning(c.id)) }
        call.respondText(
            buildJsonArray { list.forEach { add(it) } }.toString(),
            DockerJson.JSON,
        )
    }

    get("/containers/{id}/json") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@get call.respondDockerError(
                HttpStatusCode.NotFound,
                "No such container: ${call.parameters["id"]}",
            )
        call.respondText(
            DockerJson.containerInspect(
                entity,
                containers.isRunning(entity.id),
                containers.pidOf(entity.id),
            ).toString(),
            DockerJson.JSON,
        )
    }

    get("/containers/{id}/top") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@get call.respondDockerError(
                HttpStatusCode.NotFound,
                "No such container: ${call.parameters["id"]}",
            )
        val pid = containers.pidOf(entity.id)
            ?: return@get call.respondDockerError(
                HttpStatusCode.Conflict,
                "Container ${entity.name} is not running",
            )
        val command = cn.yzapp.androidcontainer.core.data.ContainerPayloads.commandOf(entity)
            .ifEmpty { listOf("/bin/sh") }.joinToString(" ")
        call.respondText(
            buildJsonObject {
                put("Titles", buildJsonArray {
                    add(JsonPrimitive("PID"))
                    add(JsonPrimitive("USER"))
                    add(JsonPrimitive("TIME"))
                    add(JsonPrimitive("COMMAND"))
                })
                put("Processes", buildJsonArray {
                    add(buildJsonArray {
                        add(JsonPrimitive(pid.toString()))
                        add(JsonPrimitive("root"))
                        add(JsonPrimitive("00:00:00"))
                        add(JsonPrimitive(command))
                    })
                })
            }.toString(),
            DockerJson.JSON,
        )
    }

    get("/containers/{id}/logs") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@get call.respondDockerError(
                HttpStatusCode.NotFound,
                "No such container: ${call.parameters["id"]}",
            )
        val follow = call.request.queryParameters["follow"] == "1" ||
            call.request.queryParameters["follow"] == "true"
        val tail = call.request.queryParameters["tail"]?.toIntOrNull()?.takeIf { it >= 0 }
        val internalId = entity.id
        call.respondBytesWriter(contentType = ContentType.parse("application/vnd.docker.multiplexed-stream")) {
            if (follow) {
                followContainerLogs(internalId, containers)
            } else {
                // 非跟随：整读一次（每次启动重写语义），支持 tail 裁剪
                val allLines = containers.readLog(internalId)
                val lines = if (tail != null) allLines.takeLast(tail) else allLines
                if (lines.isNotEmpty()) {
                    writeDockerStreamFrame(lines.joinToString("\n", postfix = "\n").toByteArray())
                }
            }
        }
    }

    get("/containers/{id}/stats") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@get call.respondDockerError(
                HttpStatusCode.NotFound,
                "No such container: ${call.parameters["id"]}",
            )
        val stream = call.request.queryParameters["stream"]?.let { it != "0" && !it.equals("false", ignoreCase = true) } ?: true
        val oneShot = call.request.queryParameters["one-shot"] == "1" ||
            call.request.queryParameters["one-shot"].equals("true", ignoreCase = true)
        val limitBytes = Runtime.getRuntime().maxMemory()
        val cpus = Runtime.getRuntime().availableProcessors()
        if (!stream || oneShot) {
            val running = containers.isRunning(entity.id)
            val memBytes = if (running) containers.memoryBytesOf(entity.id) else 0L
            call.respondText(
                DockerJson.containerStats(entity, running, memBytes, limitBytes, cpus).toString(),
                DockerJson.JSON,
            )
            return@get
        }
        val containerId = entity.id
        call.respondBytesWriter(contentType = DockerJson.JSON) {
            while (true) {
                val running = containers.isRunning(containerId)
                val memBytes = if (running) containers.memoryBytesOf(containerId) else 0L
                val payload = DockerJson.containerStats(entity, running, memBytes, limitBytes, cpus).toString() + "\n"
                writeFully(payload.toByteArray())
                flush()
                if (!running) return@respondBytesWriter
                delay(1000)
            }
        }
    }

    // proot shares the image rootfs directory directly without overlayfs layer diffs
    get("/containers/{id}/changes") {
        call.response.dockerHeaders()
        containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@get call.respondDockerError(
                HttpStatusCode.NotFound,
                "No such container: ${call.parameters["id"]}",
            )
        call.respondText("[]", DockerJson.JSON)
    }

    get("/networks") {
        call.response.dockerHeaders()
        val filters = parseDockerFilters(call.request.queryParameters["filters"])
        val matchesHost = (filters["name"].isNullOrEmpty() || "host" in filters["name"]!!) &&
            (filters["driver"].isNullOrEmpty() || "host" in filters["driver"]!!) &&
            (filters["id"].isNullOrEmpty() || "host" in filters["id"]!!) &&
            (filters["type"].isNullOrEmpty() || "builtin" in filters["type"]!!)
        val userNets = DockerNetworkRegistry.allNetworks().filter { net ->
            (filters["name"].isNullOrEmpty() || filters["name"]!!.any { net.name.contains(it) }) &&
                (filters["driver"].isNullOrEmpty() || net.driver in filters["driver"]!!) &&
                (filters["id"].isNullOrEmpty() || filters["id"]!!.any { net.id.startsWith(it) })
        }
        call.respondText(
            buildJsonArray {
                if (matchesHost) add(DockerJson.hostNetwork())
                userNets.forEach { add(DockerNetworkRegistry.networkInspect(it)) }
            }.toString(),
            DockerJson.JSON,
        )
    }

    get("/networks/{id}") {
        call.response.dockerHeaders()
        val id = call.parameters["id"] ?: ""
        if (id == "host") {
            call.respondText(DockerJson.hostNetwork().toString(), DockerJson.JSON)
            return@get
        }
        val userNet = DockerNetworkRegistry.findNetwork(id)
        if (userNet != null) {
            call.respondText(DockerNetworkRegistry.networkInspect(userNet).toString(), DockerJson.JSON)
        } else {
            call.respondDockerError(HttpStatusCode.NotFound, "network $id not found")
        }
    }

    get("/volumes") {
        call.response.dockerHeaders()
        val filters = parseDockerFilters(call.request.queryParameters["filters"])
        val nameFilter = filters["name"]
        val volumes = containers.listVolumes().filter { dir ->
            nameFilter.isNullOrEmpty() || nameFilter.any { dir.name.contains(it) }
        }
        call.respondText(
            buildJsonObject {
                put("Volumes", buildJsonArray {
                    volumes.forEach { dir -> add(DockerJson.volumeSummary(dir.name, dir.lastModified())) }
                })
                put("Warnings", kotlinx.serialization.json.JsonNull)
            }.toString(),
            DockerJson.JSON,
        )
    }

    get("/volumes/{name}") {
        call.response.dockerHeaders()
        val name = call.parameters["name"] ?: ""
        val dir = containers.listVolumes().firstOrNull { it.name == name }
            ?: return@get call.respondDockerError(HttpStatusCode.NotFound, "get $name: no such volume")
        call.respondText(DockerJson.volumeSummary(dir.name, dir.lastModified()).toString(), DockerJson.JSON)
    }

    get("/images/json") {
        call.response.dockerHeaders()
        val filters = parseDockerFilters(call.request.queryParameters["filters"])
        val refFilter = filters["reference"]
        val snapshot = images.inventory.first().filter { img ->
            refFilter.isNullOrEmpty() || refFilter.any { pattern ->
                img.ref == pattern ||
                    DockerJson.canonicalImageRef(img.ref) == DockerJson.canonicalImageRef(pattern) ||
                    img.repo == pattern
            }
        }
        call.respondText(
            buildJsonArray { snapshot.forEach { add(DockerJson.imageSummary(it)) } }.toString(),
            DockerJson.JSON,
        )
    }

    // docker image inspect：支持含斜杠的镜像名（library/alpine:3.20、ghcr.io/org/app:1.0）
    get("/images/{name...}") {
        call.response.dockerHeaders()
        val segments = call.parameters.getAll("name").orEmpty()
        if (segments.size < 2 || segments.last() != "json") {
            return@get call.respondDockerError(
                HttpStatusCode.NotFound,
                "page not found",
            )
        }
        val ref = DockerJson.decodeImagePath(segments.dropLast(1))
        val entity = DockerJson.findImageForDocker(images.inventory.first(), ref)
            ?: return@get call.respondDockerError(
                HttpStatusCode.NotFound,
                "No such image: $ref",
            )
        call.respondText(DockerJson.imageInspect(entity).toString(), DockerJson.JSON)
    }

    get("/events") {
        call.response.dockerHeaders()
        // 容器/镜像事件流：JSON 行，客户端断开即取消
        val containerEvents = containers.events.map { event ->
            val id = event.containerId
            val dockerId = containers.resolveContainerRef(id)?.dockerId ?: id
            DockerJson.event(
                type = "container",
                action = event.type,
                actorId = dockerId,
                attributes = mapOf("name" to event.name, "image" to event.imageRef),
                timeMs = event.timestampMs,
            )
        }
        val imageEvents = images.events.map { event ->
            DockerJson.event(
                type = "image",
                action = event.type,
                actorId = DockerJson.imageId(event.ref),
                attributes = mapOf("name" to event.ref),
                timeMs = event.timestampMs,
            )
        }
        call.respondBytesWriter(contentType = DockerJson.JSON) {
            merge(containerEvents, imageEvents).collect { event ->
                writeFully((event.toString() + "\n").toByteArray())
                flush()
            }
        }
    }

    get("/system/df") {
        call.response.dockerHeaders()
        val imagesSnapshot = images.inventory.first()
        val containersSnapshot = containers.observeContainers().first()
            .map { containers.resolveForDocker(it.id) ?: it }
        call.respondText(
            buildJsonObject {
                put("LayersSize", imagesSnapshot.sumOf { it.sizeBytes })
                put("Images", buildJsonArray {
                    imagesSnapshot.forEach {
                        add(
                            DockerJson.imageDf(
                                it,
                                containersSnapshot.count { c -> c.imageRef == it.ref },
                            ),
                        )
                    }
                })
                put("Containers", buildJsonArray {
                    containersSnapshot.forEach {
                        add(DockerJson.containerSummary(it, containers.isRunning(it.id)))
                    }
                })
                put("Volumes", buildJsonArray { })
                put("BuildCache", buildJsonArray { })
            }.toString(),
            DockerJson.JSON,
        )
    }
}

/**
 * 解析 Docker API `filters` 查询参数（如 `{"status":["running"]}`）。
 */
private fun parseDockerFilters(raw: String?): Map<String, Set<String>> {
    if (raw.isNullOrBlank()) return emptyMap()
    val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyMap()
    val result = mutableMapOf<String, Set<String>>()
    obj.forEach { (key, value) ->
        when (value) {
            is JsonArray -> result[key] = value.mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
            is JsonObject -> result[key] = value.entries.filter { (it.value as? JsonPrimitive)?.content == "true" }.map { it.key }.toSet()
            else -> Unit
        }
    }
    return result
}

/**
 * 日志跟随：多路复用帧格式（8 字节头 + payload，stdout/stderr 合流走 1 号流），
 * 500ms 轮询日志文件增量；容器停止且无新增数据后收尾（与 docker logs -f 行为一致）。
 */
internal suspend fun ByteWriteChannel.followContainerLogs(
    containerId: String,
    containers: ContainerRepository,
) {
    var offset = 0L
    var idleAfterExit = 0
    while (true) {
        val chunk = containers.readLogFrom(containerId, offset)
        if (chunk.lines.isNotEmpty()) {
            writeDockerStreamFrame(chunk.lines.joinToString("\n", postfix = "\n").toByteArray())
            offset = chunk.nextOffset
            idleAfterExit = 0
        }
        if (!containers.isRunning(containerId)) {
            if (++idleAfterExit >= 2) return // 停止后连续两轮无数据 → 结束流
        }
        delay(500)
    }
}

/** 写一帧 Docker 多路复用流：[STREAM_TYPE, 0, 0, 0, SIZE...] + payload。 */
internal suspend fun ByteWriteChannel.writeDockerStreamFrame(payload: ByteArray) {
    val header = ByteArray(8)
    header[0] = 1 // stdout
    val len = payload.size
    header[4] = (len ushr 24).toByte()
    header[5] = (len ushr 16).toByte()
    header[6] = (len ushr 8).toByte()
    header[7] = len.toByte()
    writeFully(header, 0, 8)
    writeFully(payload, 0, len)
    flush()
}
