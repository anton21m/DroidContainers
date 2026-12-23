package cn.yzapp.androidcontainer.core.server

import cn.yzapp.androidcontainer.core.data.AppLogger
import cn.yzapp.androidcontainer.core.data.ContainerRepository
import cn.yzapp.androidcontainer.core.data.DockerWriteState
import cn.yzapp.androidcontainer.core.data.ImageRepository
import cn.yzapp.androidcontainer.core.data.RemoteAuditLog
import cn.yzapp.androidcontainer.core.model.ContainerStatus
import cn.yzapp.androidcontainer.core.model.EngineErrorCode
import cn.yzapp.androidcontainer.core.model.EngineException
import cn.yzapp.androidcontainer.core.engine.tar.LayerFormat
import cn.yzapp.androidcontainer.core.engine.tar.TarExtractor
import cn.yzapp.androidcontainer.core.model.PullProgress
import cn.yzapp.androidcontainer.core.model.PullStage
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

/**
 * exec 会话注册表（内存态）：POST /containers/{id}/exec 生成 execId，
 * POST /exec/{id}/start 按 execId 找回容器与命令（Docker exec 协议两段式，m8_m9 §4.4-4）。
 */
internal object ExecRegistry {
    data class ExecConfig(
        val containerId: String,
        val command: String,
        val tty: Boolean,
        val attachStdin: Boolean = false,
    )

    /** 票据有效期（审查 P1-9）：无 TTL 的注册表可被反复 create 无限累积。 */
    private const val TTL_MS = 60_000L

    private data class Entry(val config: ExecConfig, val expiresAt: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    fun create(config: ExecConfig): String {
        val id = java.security.SecureRandom().let { rng ->
            ByteArray(16).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        }
        entries[id] = Entry(config, System.currentTimeMillis() + TTL_MS)
        val now = System.currentTimeMillis()
        entries.entries.removeIf { it.value.expiresAt < now }
        return id
    }

    /** 单次消费语义之外的普通查找：命中且未过期返回；过期即失效并清除。 */
    fun get(id: String): ExecConfig? {
        val entry = entries[id] ?: return null
        if (entry.expiresAt < System.currentTimeMillis()) {
            entries.remove(id)
            return null
        }
        return entry.config
    }
}

/**
 * Docker Engine API 写操作（M9 阶段二，m8_m9 §4.4）：
 * containers create/start/stop/restart/kill/wait/attach/rm、images create(pull)/delete、exec、rename。
 * proot 语义差异：kill 等价 stop（SIGTERM 先子后父）；exec/attach 经运行日志 + stdin 管道转发。
 */
internal fun Route.dockerWriteRoutes(
    images: ImageRepository,
    containers: ContainerRepository,
    scope: CoroutineScope,
) {

    post("/containers/create") {
        call.response.dockerHeaders()
        val body = parseJsonObject(call.receiveTextLimited())
        val rawImageRef = body?.string("Image")?.takeIf { it.isNotBlank() }
            ?: return@post call.respondDockerError(HttpStatusCode.BadRequest, "field 'Image' required")
        // Check if image exists locally (standard Docker API behavior: 404 prompts Docker CLI to pull)
        val existingImage = DockerJson.findImageForDocker(images.inventory.first(), rawImageRef)
        if (existingImage == null) {
            return@post call.respondDockerError(
                HttpStatusCode.NotFound,
                "No such image: $rawImageRef",
            )
        }
        val imageRef = existingImage.ref
        // Docker CLI passes container name via query parameter `?name=<name>`
        val name = call.request.queryParameters["name"]?.trim()?.trimStart('/')?.takeIf { it.isNotBlank() }
            ?: body.string("Name")?.trim()?.trimStart('/')?.takeIf { it.isNotBlank() }
            ?: ("andc-" + java.util.UUID.randomUUID().toString().substring(0, 8))

        val entrypoint = when (val ep = body["Entrypoint"]) {
            is JsonArray -> ep.mapNotNull { (it as? JsonPrimitive)?.content }
            is JsonPrimitive -> if (ep.content.isNotBlank()) listOf(ep.content) else emptyList()
            else -> emptyList()
        }
        val cmd = (body["Cmd"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
            ?: emptyList()
        val fullCommand = if (entrypoint.isNotEmpty()) entrypoint + cmd else cmd

        val envList = (body["Env"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
            ?: emptyList()
        val envMap = envList.mapNotNull {
            val idx = it.indexOf('=')
            if (idx > 0) it.substring(0, idx) to it.substring(idx + 1) else null
        }.toMap()

        val labelsObj = body["Labels"] as? JsonObject
        val labelsMap = labelsObj?.entries?.mapNotNull { (k, v) ->
            (v as? JsonPrimitive)?.content?.let { k to it }
        }?.toMap().orEmpty()

        val workingDir = body.string("WorkingDir")?.takeIf { it.isNotBlank() }

        val hostConfig = body["HostConfig"] as? JsonObject
        val autoRemove = hostConfig?.boolean("AutoRemove") == true
        val tty = body.boolean("Tty") == true

        val bindsList = (hostConfig?.get("Binds") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
            ?: emptyList()
        val bindMounts = bindsList.mapNotNull { bind ->
            val parts = bind.split(':')
            if (parts.size >= 2) {
                val hostPart = parts[0]
                val containerPart = parts[1]
                val resolvedHostDir = if (hostPart.startsWith("/")) {
                    java.io.File(hostPart).apply { mkdirs() }
                } else {
                    containers.getVolumeDir(hostPart)
                }
                "${resolvedHostDir.path}:$containerPart"
            } else null
        }

        val mountObjects = (hostConfig?.get("Mounts") as? JsonArray)
            ?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val target = obj.string("Target")?.takeIf { it.startsWith("/") } ?: return@mapNotNull null
                val source = obj.string("Source")?.takeIf { it.isNotBlank() }
                val type = obj.string("Type")?.lowercase() ?: "volume"
                val resolvedHostDir = if (type == "bind" && source != null && source.startsWith("/")) {
                    java.io.File(source).apply { mkdirs() }
                } else if (source != null) {
                    containers.getVolumeDir(source)
                } else {
                    null
                }
                resolvedHostDir?.let { "${it.path}:$target" }
            }
            ?: emptyList()
        val volumeMounts = (bindMounts + mountObjects).distinct()

        val portBindingsJson = hostConfig?.get("PortBindings") as? JsonObject
        val parsedPortBindings = mutableMapOf<String, List<DockerWriteState.HostPortBinding>>()
        portBindingsJson?.entries?.forEach { (portProto, value) ->
            val arr = value as? JsonArray ?: return@forEach
            val hostBindings = arr.mapNotNull { item ->
                val itemObj = item as? JsonObject ?: return@mapNotNull null
                val hostPort = itemObj.string("HostPort")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val hostIp = itemObj.string("HostIp")?.takeIf { it.isNotBlank() } ?: "0.0.0.0"
                DockerWriteState.HostPortBinding(hostIp = hostIp, hostPort = hostPort)
            }
            if (hostBindings.isNotEmpty()) {
                parsedPortBindings[portProto] = hostBindings
            }
        }
        val ports = portBindingsJson?.keys?.mapNotNull { it.substringBefore('/').toIntOrNull() } ?: emptyList()

        val networkMode = hostConfig?.string("NetworkMode")?.takeIf { it.isNotBlank() }
        val endpointsConfig = (body["NetworkingConfig"] as? JsonObject)?.get("EndpointsConfig") as? JsonObject

        val entity = try {
            containers.create(
                name = name,
                imageRef = imageRef,
                entryCommand = fullCommand,
                autoStart = false,
                environment = envMap,
                mounts = volumeMounts,
                ports = ports,
                autoPull = false,
            )
        } catch (e: EngineException) {
            val status = if (e.code == EngineErrorCode.IMAGE_MISSING) {
                HttpStatusCode.NotFound
            } else {
                HttpStatusCode.BadRequest
            }
            return@post call.respondDockerError(status, scrubHostPaths(e.message ?: "create failed"))
        }
        DockerWriteState.setAutoRemove(entity.id, autoRemove)
        DockerWriteState.setTty(entity.id, tty)
        DockerWriteState.setLabels(entity.id, labelsMap)
        DockerWriteState.setPortBindings(entity.id, parsedPortBindings)
        DockerWriteState.setNetworkMode(entity.id, networkMode)
        DockerWriteState.setWorkdir(entity.id, workingDir)
        DockerWriteState.setEntrypoint(entity.id, entrypoint)
        DockerWriteState.markCreated(entity.id)

        // Connect to any user-defined bridge networks referenced at creation time
        val resolvedDockerId = entity.dockerId ?: entity.id
        if (networkMode != null && networkMode !in setOf("default", "bridge", "host", "none")) {
            DockerNetworkRegistry.connectContainer(networkMode, resolvedDockerId)
        }
        endpointsConfig?.keys?.forEach { netKey ->
            if (netKey !in setOf("default", "bridge", "host", "none")) {
                DockerNetworkRegistry.connectContainer(netKey, resolvedDockerId)
            }
        }

        RemoteAuditLog.record("docker", "create", "${entity.name} (${entity.imageRef})")
        call.respondText(
            buildJsonObject {
                put("Id", resolvedDockerId)
                put("Warnings", buildJsonArray { })
            }.toString(),
            DockerJson.JSON,
            HttpStatusCode.Created,
        )
    }

    post("/containers/{id}/start") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        DockerWriteState.markStarting(entity.id)
        try {
            containers.start(entity.id)
            DockerWriteState.markStarted(entity.id)
        } catch (e: EngineException) {
            DockerWriteState.markStartFailed(entity.id)
            val status = if (e.code == EngineErrorCode.IMAGE_MISSING) {
                HttpStatusCode.NotFound
            } else {
                HttpStatusCode.InternalServerError
            }
            return@post call.respondDockerError(status, scrubHostPaths(e.message ?: "start failed"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            DockerWriteState.markStartFailed(entity.id)
            AppLogger.e("DockerAPI", "start failed for container=${entity.id} name=${entity.name}", e)
            return@post call.respondDockerError(
                HttpStatusCode.InternalServerError,
                "${e.javaClass.simpleName}: ${scrubHostPaths(e.message ?: "")}".trimEnd(':', ' '),
            )
        }
        RemoteAuditLog.record("docker", "start", entity.name)
        call.respond(HttpStatusCode.NoContent)
    }

    post("/containers/{id}/stop") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        try {
            containers.stop(entity.id)
        } catch (e: EngineException) {
            return@post call.respondDockerError(HttpStatusCode.InternalServerError, scrubHostPaths(e.message ?: "stop failed"))
        }
        RemoteAuditLog.record("docker", "stop", entity.name)
        call.respond(HttpStatusCode.NoContent)
    }

    // proot 语义差异（m8_m9 §4.3）：无独立 kill 信号链，kill 走先子后父 stop
    post("/containers/{id}/kill") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        try {
            containers.stop(entity.id)
        } catch (e: EngineException) {
            return@post call.respondDockerError(HttpStatusCode.InternalServerError, scrubHostPaths(e.message ?: "kill failed"))
        }
        RemoteAuditLog.record("docker", "kill", entity.name)
        call.respond(HttpStatusCode.NoContent)
    }

    post("/containers/{id}/restart") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        runCatching { containers.stop(entity.id) }
        DockerWriteState.markStarting(entity.id)
        try {
            containers.start(entity.id)
            DockerWriteState.markStarted(entity.id)
        } catch (e: EngineException) {
            DockerWriteState.markStartFailed(entity.id)
            return@post call.respondDockerError(HttpStatusCode.InternalServerError, scrubHostPaths(e.message ?: "restart failed"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            DockerWriteState.markStartFailed(entity.id)
            AppLogger.e("DockerAPI", "restart failed for container=${entity.id} name=${entity.name}", e)
            return@post call.respondDockerError(
                HttpStatusCode.InternalServerError,
                "${e.javaClass.simpleName}: ${scrubHostPaths(e.message ?: "")}".trimEnd(':', ' '),
            )
        }
        RemoteAuditLog.record("docker", "restart", entity.name)
        call.respond(HttpStatusCode.NoContent)
    }

    // docker run (foreground / --rm) calls /wait before /start; handle both next-exit and removed
    post("/containers/{id}/wait") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        val condition = call.request.queryParameters["condition"] ?: "not-running"
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        if (DockerWriteState.shouldWaitForStart(condition, entity.status, containers.isRunning(entity.id), entity.id)) {
            val startDeadline = System.currentTimeMillis() + ATTACH_START_WAIT_MS
            while (
                !containers.isRunning(entity.id) &&
                !DockerWriteState.hasStarted(entity.id) &&
                !DockerWriteState.didStartFail(entity.id) &&
                System.currentTimeMillis() < startDeadline
            ) {
                delay(100)
            }
        }
        val failedToStart = DockerWriteState.didStartFail(entity.id)
        if (!failedToStart) {
            while (containers.isRunning(entity.id) && System.currentTimeMillis() < deadline) {
                delay(250)
            }
        }
        if (!failedToStart && DockerWriteState.hasStarted(entity.id) && DockerWriteState.consumeAutoRemove(entity.id)) {
            DockerWriteState.clear(entity.id)
            delay(200)
            runCatching { containers.remove(entity.id) }
        }
        call.respondText(
            buildJsonObject { put("StatusCode", if (failedToStart) 1 else 0) }.toString(),
            DockerJson.JSON,
        )
    }

    // docker run / docker attach：支持 Docker CLI 必需的 HTTP 101 `Upgrade: tcp`
    post("/containers/{id}/attach") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        val attachStdin = call.request.queryParameters["stdin"] == "1" ||
            call.request.queryParameters["stdin"] == "true"
        val containerId = entity.id
        if (isTcpUpgradeRequest(call)) {
            call.respond(
                DockerTcpUpgrade(
                    contentType = DOCKER_MULTIPLEXED_STREAM,
                ) { input, output, engineContext ->
                    val connScope = CoroutineScope(engineContext + SupervisorJob())
                    connScope.launch {
                        var stdinJob: Job? = null
                        try {
                            // Docker CLI calls /attach before /start; break as soon as start succeeds or fails
                            val startDeadline = System.currentTimeMillis() + ATTACH_START_WAIT_MS
                            while (
                                !containers.isRunning(containerId) &&
                                !DockerWriteState.hasStarted(containerId) &&
                                !DockerWriteState.didStartFail(containerId) &&
                                System.currentTimeMillis() < startDeadline
                            ) {
                                delay(100)
                            }
                            if (attachStdin) {
                                stdinJob = launch {
                                    forwardStdinLines(input, containerId, containers)
                                }
                            }
                            var offset = 0L
                            var idleAfterExit = 0
                            val streamDeadline = System.currentTimeMillis() + EXEC_STREAM_TIMEOUT_MS
                            while (System.currentTimeMillis() < streamDeadline) {
                                val chunk = containers.readLogFrom(containerId, offset)
                                if (chunk.lines.isNotEmpty()) {
                                    output.writeDockerStreamFrame(
                                        chunk.lines.joinToString("\n", postfix = "\n").toByteArray(),
                                    )
                                    offset = chunk.nextOffset
                                    idleAfterExit = 0
                                }
                                if (!containers.isRunning(containerId)) {
                                    if (++idleAfterExit >= 2) break
                                }
                                delay(250)
                            }
                        } catch (e: Throwable) {
                            output.cancel(e)
                            input.cancel(e)
                        } finally {
                            stdinJob?.cancel()
                            runCatching { output.flushAndClose() }
                        }
                    }
                },
            )
            return@post
        }
        call.respondBytesWriter(contentType = DOCKER_MULTIPLEXED_STREAM) {
            val startDeadline = System.currentTimeMillis() + ATTACH_START_WAIT_MS
            while (
                !containers.isRunning(containerId) &&
                !DockerWriteState.hasStarted(containerId) &&
                !DockerWriteState.didStartFail(containerId) &&
                System.currentTimeMillis() < startDeadline
            ) {
                delay(100)
            }
            followContainerLogs(containerId, containers)
        }
    }

    delete("/containers/{id}") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@delete call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        DockerWriteState.clear(entity.id)
        try {
            containers.remove(entity.id)
        } catch (e: EngineException) {
            return@delete call.respondDockerError(HttpStatusCode.InternalServerError, scrubHostPaths(e.message ?: "remove failed"))
        }
        RemoteAuditLog.record("docker", "rm", entity.name)
        call.respond(HttpStatusCode.NoContent)
    }

    post("/containers/{id}/rename") {
        call.response.dockerHeaders()
        val newName = call.request.queryParameters["name"]
            ?: return@post call.respondDockerError(HttpStatusCode.BadRequest, "query 'name' required")
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        try {
            containers.rename(entity.id, newName)
        } catch (e: EngineException) {
            return@post call.respondDockerError(HttpStatusCode.Conflict, scrubHostPaths(e.message ?: "rename failed"))
        }
        RemoteAuditLog.record("docker", "rename", "${entity.name} -> $newName")
        call.respond(HttpStatusCode.NoContent)
    }

    // Dockerfile build using proot user-space container execution (M9 / docker build)
    post("/build") {
        call.response.dockerHeaders()
        val tags = call.request.queryParameters.getAll("t") ?: emptyList()
        val dockerfilePath = call.request.queryParameters["dockerfile"] ?: "Dockerfile"
        RemoteAuditLog.record("docker", "build", "tags=$tags dockerfile=$dockerfilePath")
        call.respondBytesWriter(contentType = DockerJson.JSON) {
            val buildEngine = DockerBuildEngine(
                images = images,
                containers = containers,
                engineDir = images.engineDirectory,
                nativeLibraryDir = containers.nativeLibraryDir,
            )
            buildEngine.executeBuild(
                inputChannel = call.receiveChannel(),
                outputChannel = this,
                tags = tags,
                dockerfilePath = dockerfilePath,
            )
        }
    }

    // docker pull：application/json 行流进度（m8_m9 §4.4-2）
    post("/images/create") {
        call.response.dockerHeaders()
        val fromImage = call.request.queryParameters["fromImage"]?.takeIf { it.isNotBlank() }
            ?: return@post call.respondDockerError(HttpStatusCode.BadRequest, "query 'fromImage' required")
        val tag = call.request.queryParameters["tag"]
        val ref = DockerJson.resolvePullRef(fromImage, tag)
        RemoteAuditLog.record("docker", "pull", ref)
        call.respondBytesWriter(contentType = DockerJson.JSON) {
            val parsedRef = runCatching { cn.yzapp.androidcontainer.core.engine.oci.ImageRef.parse(ref) }.getOrNull()
            val repoName = parsedRef?.apiRepo ?: ref.substringBeforeLast(':')
            val tagStr = parsedRef?.tag ?: (tag ?: "latest")
            val layerId = java.security.MessageDigest.getInstance("SHA-256")
                .digest(ref.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(12)

            // Initial line expected by Docker CLI
            val initLine = buildJsonObject {
                put("status", "Pulling from $repoName")
                put("id", tagStr)
            }.toString()
            writeFully((initLine + "\n").toByteArray())
            flush()

            val pullError = AtomicReference<Throwable?>(null)
            val pullJob = scope.launch {
                try {
                    images.pull(ref)
                } catch (e: Throwable) {
                    pullError.set(e)
                }
            }
            var lastSnapshotKey: String? = null
            var emittedLayer = false
            // 总时长上限（审查 P1-8）：拉取悬挂时不得永久占用连接与协程
            val deadline = System.currentTimeMillis() + PULL_STREAM_TIMEOUT_MS
            while (pullJob.isActive && System.currentTimeMillis() < deadline) {
                val progress = images.pullStates.value[ref]
                val downloaded = progress?.downloadedBytes ?: 0L
                val total = progress?.totalBytes ?: 0L
                val message = formatPullStatus(ref, progress)
                val snapshotKey = "$message|$downloaded|$total"
                if (snapshotKey != lastSnapshotKey) {
                    lastSnapshotKey = snapshotKey
                    if (!emittedLayer) {
                        emittedLayer = true
                        val layerInit = buildJsonObject {
                            put("status", "Pulling fs layer")
                            put("id", layerId)
                        }.toString()
                        writeFully((layerInit + "\n").toByteArray())
                        flush()
                    }
                    val line = buildJsonObject {
                        put("status", message)
                        put("id", layerId)
                        if (progress?.stage == PullStage.DOWNLOADING && progress.totalBytes > 0L) {
                            put("progressDetail", buildJsonObject {
                                put("current", progress.downloadedBytes)
                                put("total", progress.totalBytes)
                            })
                        } else if (progress?.stage == PullStage.EXTRACTING && progress.totalBytes > 0L) {
                            put("progressDetail", buildJsonObject {
                                put("current", progress.downloadedBytes)
                                put("total", progress.totalBytes)
                            })
                        }
                    }.toString()
                    writeFully((line + "\n").toByteArray())
                    flush()
                }
                delay(300)
            }
            val timedOut = pullJob.isActive
            if (timedOut) pullJob.cancel()
            val error = pullError.get()
            if (timedOut) {
                val msg = "pull timed out: $ref"
                val errLine = buildJsonObject {
                    put("error", msg)
                    put("errorDetail", buildJsonObject { put("message", msg) })
                }.toString()
                writeFully((errLine + "\n").toByteArray())
                flush()
            } else if (error != null) {
                val msg = scrubHostPaths(error.message ?: error.javaClass.simpleName)
                val errLine = buildJsonObject {
                    put("error", msg)
                    put("errorDetail", buildJsonObject { put("message", msg) })
                }.toString()
                writeFully((errLine + "\n").toByteArray())
                flush()
            } else {
                // Layer complete
                val completeLine = buildJsonObject {
                    put("status", "Pull complete")
                    put("id", layerId)
                }.toString()
                writeFully((completeLine + "\n").toByteArray())

                // Digest line
                val pulledImg = DockerJson.findImageForDocker(images.inventory.first(), ref)
                val digestStr = pulledImg?.manifestDigest?.takeIf { it.isNotBlank() } ?: DockerJson.imageId(ref)
                val digestLine = buildJsonObject {
                    put("status", "Digest: $digestStr")
                }.toString()
                writeFully((digestLine + "\n").toByteArray())

                // Status line
                val finalLine = buildJsonObject {
                    put("status", "Status: Downloaded newer image for $ref")
                }.toString()
                writeFully((finalLine + "\n").toByteArray())
                flush()
            }
        }
    }

    // 支持含斜杠的镜像名（如 linuxserver/nginx:latest、ghcr.io/org/app:1.0）
    delete("/images/{name...}") {
        call.response.dockerHeaders()
        val segments = call.parameters.getAll("name").orEmpty()
        val ref = DockerJson.decodeImagePath(segments)
        val matched = DockerJson.findImageForDocker(images.inventory.first(), ref)
            ?: return@delete call.respondDockerError(HttpStatusCode.NotFound, "No such image: $ref")
        try {
            images.remove(matched.ref)
        } catch (e: EngineException) {
            val status = if (e.code == EngineErrorCode.IMAGE_IN_USE) {
                HttpStatusCode.Conflict
            } else {
                HttpStatusCode.InternalServerError
            }
            return@delete call.respondDockerError(status, scrubHostPaths(e.message ?: "remove failed"))
        }
        RemoteAuditLog.record("docker", "rmi", matched.ref)
        call.respondText(
            buildJsonArray {
                add(buildJsonObject { put("Untagged", DockerJson.repoTag(matched.ref)); put("Deleted", DockerJson.imageId(matched.ref)) })
            }.toString(),
            DockerJson.JSON,
        )
    }

    // ---- exec（非 tty，m8_m9 §4.4-4）----

    post("/containers/{id}/exec") {
        call.response.dockerHeaders()
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        if (!containers.isRunning(entity.id)) {
            return@post call.respondDockerError(HttpStatusCode.Conflict, "Container ${entity.name} is not running")
        }
        val body = parseJsonObject(call.receiveTextLimited())
        val cmd = (body?.get("Cmd") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
            ?: emptyList()
        if (cmd.isEmpty()) {
            return@post call.respondDockerError(HttpStatusCode.BadRequest, "field 'Cmd' required")
        }
        val tty = body?.boolean("Tty") == true
        val attachStdin = body?.boolean("AttachStdin") == true
        val execId = ExecRegistry.create(
            ExecRegistry.ExecConfig(entity.id, DockerJson.shellJoin(cmd), tty, attachStdin),
        )
        call.respondText(
            buildJsonObject { put("Id", execId) }.toString(),
            DockerJson.JSON,
            HttpStatusCode.Created,
        )
    }

    post("/exec/{id}/start") {
        call.response.dockerHeaders()
        val execId = call.parameters["id"] ?: ""
        val config = ExecRegistry.get(execId)
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "No such exec instance: $execId")
        if (config.tty) {
            return@post call.respondDockerError(
                HttpStatusCode.BadRequest,
                "tty mode not supported on proot; run docker exec without -t",
            )
        }
        val body = parseJsonObject(call.receiveTextLimited())
        val detach = body?.boolean("Detach") == true
        if (detach) {
            try {
                containers.exec(config.containerId, config.command)
            } catch (e: EngineException) {
                return@post call.respondDockerError(HttpStatusCode.Conflict, scrubHostPaths(e.message ?: "exec failed"))
            }
            RemoteAuditLog.record("docker", "exec", "${config.containerId}: ${config.command} (detach)")
            call.respondText("", ContentType.Text.Plain)
            return@post
        }
        val startOffset = containers.readLogFrom(config.containerId, Long.MAX_VALUE).nextOffset
        try {
            containers.exec(config.containerId, config.command)
        } catch (e: EngineException) {
            return@post call.respondDockerError(HttpStatusCode.Conflict, scrubHostPaths(e.message ?: "exec failed"))
        }
        RemoteAuditLog.record("docker", "exec", "${config.containerId}: ${config.command}")

        if (isTcpUpgradeRequest(call)) {
            call.respond(
                DockerTcpUpgrade(
                    contentType = DOCKER_RAW_STREAM,
                ) { input, output, engineContext ->
                    val connScope = CoroutineScope(engineContext + SupervisorJob())
                    connScope.launch {
                        val stdinClosed = AtomicBoolean(!config.attachStdin)
                        var stdinJob: Job? = null
                        try {
                            if (config.attachStdin) {
                                stdinJob = launch {
                                    try {
                                        forwardStdinLines(input, config.containerId, containers)
                                    } finally {
                                        stdinClosed.set(true)
                                    }
                                }
                            }
                            var offset = startOffset
                            var idleRounds = 0
                            val deadline = System.currentTimeMillis() + EXEC_STREAM_TIMEOUT_MS
                            while (System.currentTimeMillis() < deadline) {
                                val chunk = containers.readLogFrom(config.containerId, offset)
                                if (chunk.lines.isNotEmpty()) {
                                    output.writeDockerStreamFrame(
                                        chunk.lines.joinToString("\n", postfix = "\n").toByteArray(),
                                    )
                                    offset = chunk.nextOffset
                                    idleRounds = 0
                                } else {
                                    idleRounds++
                                    val stopped = !containers.isRunning(config.containerId)
                                    if (stopped && idleRounds >= 2) break
                                    if (stdinClosed.get() && idleRounds >= 3) break
                                }
                                delay(250)
                            }
                        } catch (e: Throwable) {
                            output.cancel(e)
                            input.cancel(e)
                        } finally {
                            stdinJob?.cancel()
                            runCatching { output.flushAndClose() }
                        }
                    }
                },
            )
            return@post
        }

        // 非升级 raw-stream：空闲 1.5s（或容器停止后两轮无新增）视为命令结束
        call.respondBytesWriter(contentType = DOCKER_RAW_STREAM) {
            var offset = startOffset
            var idleRounds = 0
            val deadline = System.currentTimeMillis() + EXEC_STREAM_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val chunk = containers.readLogFrom(config.containerId, offset)
                if (chunk.lines.isNotEmpty()) {
                    writeDockerStreamFrame(chunk.lines.joinToString("\n", postfix = "\n").toByteArray())
                    offset = chunk.nextOffset
                    idleRounds = 0
                } else {
                    idleRounds++
                    val stopped = !containers.isRunning(config.containerId)
                    if ((idleRounds >= 3 && !stopped) || (stopped && idleRounds >= 2)) return@respondBytesWriter
                }
                delay(500)
            }
        }
    }

    post("/exec/{id}/resize") {
        call.response.dockerHeaders()
        // proot 无 pty，resize 无意义；200 空响应保持 CLI 兼容
        call.respondText("", ContentType.Text.Plain)
    }

    get("/exec/{id}/json") {
        call.response.dockerHeaders()
        val execId = call.parameters["id"] ?: ""
        val config = ExecRegistry.get(execId)
            ?: return@get call.respondDockerError(HttpStatusCode.NotFound, "No such exec instance: $execId")
        val dockerId = containers.resolveContainerRef(config.containerId)?.dockerId ?: config.containerId
        call.respondText(
            buildJsonObject {
                put("ID", execId)
                put("Running", false)
                put("ExitCode", 0)
                put("ContainerID", dockerId)
                put("ProcessConfig", buildJsonObject {
                    put("tty", config.tty)
                    put("entrypoint", "/bin/sh")
                    put("arguments", buildJsonArray { add(JsonPrimitive("-c")); add(JsonPrimitive(config.command)) })
                })
            }.toString(),
            DockerJson.JSON,
        )
    }

    post("/containers/{id}/resize") {
        call.response.dockerHeaders()
        // proot container resize endpoint: respond 200 OK to keep Docker CLI happy
        call.respondText("", ContentType.Text.Plain)
    }

    // ---- networks ----

    post("/networks/create") {
        call.response.dockerHeaders()
        val body = parseJsonObject(call.receiveTextLimited())
        val name = body?.string("Name")?.takeIf { it.isNotBlank() }
            ?: return@post call.respondDockerError(HttpStatusCode.BadRequest, "field 'Name' required")
        val driver = body?.string("Driver") ?: "bridge"
        val record = DockerNetworkRegistry.createNetwork(name, driver)
        call.respondText(
            buildJsonObject {
                put("Id", record.id)
                put("Warning", "")
            }.toString(),
            DockerJson.JSON,
            HttpStatusCode.Created,
        )
    }

    post("/networks/{id}/connect") {
        call.response.dockerHeaders()
        val netRef = call.parameters["id"] ?: ""
        val body = parseJsonObject(call.receiveTextLimited())
        val containerRef = body?.string("Container") ?: ""
        val entity = containers.resolveForDocker(containerRef)
        val resolvedContainerId = entity?.dockerId ?: entity?.id ?: containerRef
        val success = DockerNetworkRegistry.connectContainer(netRef, resolvedContainerId)
        if (!success) {
            return@post call.respondDockerError(HttpStatusCode.NotFound, "network $netRef not found")
        }
        call.respondText("", ContentType.Text.Plain)
    }

    post("/networks/{id}/disconnect") {
        call.response.dockerHeaders()
        val netRef = call.parameters["id"] ?: ""
        val body = parseJsonObject(call.receiveTextLimited())
        val containerRef = body?.string("Container") ?: ""
        val entity = containers.resolveForDocker(containerRef)
        val resolvedContainerId = entity?.dockerId ?: entity?.id ?: containerRef
        val success = DockerNetworkRegistry.disconnectContainer(netRef, resolvedContainerId)
        if (!success) {
            return@post call.respondDockerError(HttpStatusCode.NotFound, "network $netRef not found")
        }
        call.respondText("", ContentType.Text.Plain)
    }

    delete("/networks/{id}") {
        call.response.dockerHeaders()
        val netRef = call.parameters["id"] ?: ""
        if (netRef.equals("host", ignoreCase = true) || netRef.equals("bridge", ignoreCase = true)) {
            return@delete call.respondDockerError(HttpStatusCode.Forbidden, "network $netRef is a predefined network and cannot be removed")
        }
        val success = DockerNetworkRegistry.removeNetwork(netRef)
        if (!success) {
            return@delete call.respondDockerError(HttpStatusCode.NotFound, "network $netRef not found")
        }
        call.respondText("", ContentType.Text.Plain, HttpStatusCode.NoContent)
    }

    // ---- volumes ----

    post("/volumes/create") {
        call.response.dockerHeaders()
        val body = parseJsonObject(call.receiveTextLimited())
        val name = body?.string("Name")?.takeIf { it.isNotBlank() }
            ?: ("vol-" + java.util.UUID.randomUUID().toString().substring(0, 8))
        val dir = containers.getVolumeDir(name, createIfMissing = true)
        call.respondText(
            DockerJson.volumeSummary(dir.name, dir.lastModified()).toString(),
            DockerJson.JSON,
            HttpStatusCode.Created,
        )
    }

    delete("/volumes/{name}") {
        call.response.dockerHeaders()
        val name = call.parameters["name"] ?: ""
        val success = containers.removeVolume(name)
        if (!success) {
            return@delete call.respondDockerError(HttpStatusCode.NotFound, "get $name: no such volume")
        }
        call.respondText("", ContentType.Text.Plain, HttpStatusCode.NoContent)
    }

    // ---- commit ----

    post("/commit") {
        call.response.dockerHeaders()
        val containerRef = call.request.queryParameters["container"]?.trim() ?: ""
        val repo = call.request.queryParameters["repo"]?.trim() ?: ""
        val tag = call.request.queryParameters["tag"]?.trim()?.ifBlank { "latest" } ?: "latest"
        val entity = containers.resolveForDocker(containerRef)
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "No such container: $containerRef")
        val baseImage = images.inventory.first().firstOrNull { it.ref == entity.imageRef }
            ?: return@post call.respondDockerError(HttpStatusCode.NotFound, "Image ${entity.imageRef} not found")
        val baseRootfs = File(baseImage.rootfsPath)
        if (!baseRootfs.isDirectory) {
            return@post call.respondDockerError(HttpStatusCode.NotFound, "Rootfs not found: ${baseRootfs.path}")
        }
        val commitId = java.security.SecureRandom().let { rng ->
            ByteArray(32).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        }
        val newRootfs = File(images.engineDirectory, "layers/committed_$commitId/rootfs").apply { mkdirs() }
        baseRootfs.copyRecursively(newRootfs, overwrite = true)
        val fullRepo = repo.ifBlank { "committed-${entity.name}" }
        val fullRef = "$fullRepo:$tag"
        images.registerImage(
            ref = fullRef,
            repo = fullRepo,
            tag = tag,
            rootfs = newRootfs,
            manifestDigest = "sha256:$commitId",
        )
        call.respondText(
            buildJsonObject { put("Id", "sha256:$commitId") }.toString(),
            DockerJson.JSON,
            HttpStatusCode.Created,
        )
    }

    // ---- container archive (docker cp) ----

    head("/containers/{id}/archive") {
        call.response.dockerHeaders()
        val path = call.request.queryParameters["path"]?.trim()
            ?: return@head call.respondDockerError(HttpStatusCode.BadRequest, "query parameter 'path' required")
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@head call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        val image = images.inventory.first().firstOrNull { it.ref == entity.imageRef }
            ?: return@head call.respondDockerError(HttpStatusCode.NotFound, "Image ${entity.imageRef} not found")
        val targetFile = File(image.rootfsPath, path.trimStart('/'))
        if (!targetFile.exists()) {
            return@head call.respondDockerError(HttpStatusCode.NotFound, "Path $path not found in container")
        }
        val statJson = buildJsonObject {
            put("name", targetFile.name)
            put("size", targetFile.length())
            put("mode", if (targetFile.isDirectory) (0x80000000L or 0b111_101_101L) else 0b110_100_100L)
            put("mtime", DockerJson.rfc3339(targetFile.lastModified()))
            put("linkTarget", "")
        }
        val statBase64 = java.util.Base64.getEncoder().encodeToString(statJson.toString().toByteArray())
        call.response.header("X-Docker-Container-Path-Stat", statBase64)
        call.respondText("", ContentType.Text.Plain)
    }

    get("/containers/{id}/archive") {
        call.response.dockerHeaders()
        val path = call.request.queryParameters["path"]?.trim()
            ?: return@get call.respondDockerError(HttpStatusCode.BadRequest, "query parameter 'path' required")
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@get call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        val image = images.inventory.first().firstOrNull { it.ref == entity.imageRef }
            ?: return@get call.respondDockerError(HttpStatusCode.NotFound, "Image ${entity.imageRef} not found")
        val targetFile = File(image.rootfsPath, path.trimStart('/'))
        if (!targetFile.exists()) {
            return@get call.respondDockerError(HttpStatusCode.NotFound, "Path $path not found in container")
        }
        val statJson = buildJsonObject {
            put("name", targetFile.name)
            put("size", targetFile.length())
            put("mode", if (targetFile.isDirectory) (0x80000000L or 0b111_101_101L) else 0b110_100_100L)
            put("mtime", DockerJson.rfc3339(targetFile.lastModified()))
            put("linkTarget", "")
        }
        val statBase64 = java.util.Base64.getEncoder().encodeToString(statJson.toString().toByteArray())
        call.response.header("X-Docker-Container-Path-Stat", statBase64)
        call.respondBytesWriter(contentType = ContentType.parse("application/x-tar")) {
            val pipeOut = java.io.PipedOutputStream()
            val pipeIn = java.io.PipedInputStream(pipeOut, 64 * 1024)
            val writeJob = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                pipeOut.use { out ->
                    DockerTarWriter.writeArchive(targetFile, targetFile.name, out)
                }
            }
            val buf = ByteArray(32 * 1024)
            try {
                while (true) {
                    val n = pipeIn.read(buf, 0, buf.size)
                    if (n < 0) break
                    writeFully(buf, 0, n)
                    flush()
                }
            } finally {
                pipeIn.close()
                writeJob.join()
            }
        }
    }

    put("/containers/{id}/archive") {
        call.response.dockerHeaders()
        val path = call.request.queryParameters["path"]?.trim()
            ?: return@put call.respondDockerError(HttpStatusCode.BadRequest, "query parameter 'path' required")
        val entity = containers.resolveForDocker(call.parameters["id"] ?: "")
            ?: return@put call.respondDockerError(HttpStatusCode.NotFound, "No such container: ${call.parameters["id"]}")
        val image = images.inventory.first().firstOrNull { it.ref == entity.imageRef }
            ?: return@put call.respondDockerError(HttpStatusCode.NotFound, "Image ${entity.imageRef} not found")
        val destDir = File(image.rootfsPath, path.trimStart('/')).apply { mkdirs() }
        val channel = call.receiveChannel()
        val tempTar = File.createTempFile("docker_cp_", ".tar")
        try {
            tempTar.outputStream().use { fileOut ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = channel.readAvailable(buf, 0, buf.size)
                    if (n < 0) break
                    fileOut.write(buf, 0, n)
                }
            }
            tempTar.inputStream().use { stream ->
                TarExtractor().extract(stream, LayerFormat.TAR, destDir)
            }
            call.respondText("", ContentType.Text.Plain)
        } finally {
            tempTar.delete()
        }
    }
}

/**
 * Docker HTTP 101 `Upgrade: tcp` 协议升级封装（Ktor 3 OutgoingContent.ProtocolUpgrade）。
 */
private class DockerTcpUpgrade(
    override val contentType: ContentType,
    private val handler: suspend (
        input: ByteReadChannel,
        output: ByteWriteChannel,
        engineContext: CoroutineContext,
    ) -> Job,
) : OutgoingContent.ProtocolUpgrade() {
    override val headers: Headers = headersOf(
        HttpHeaders.Connection to listOf("Upgrade"),
        HttpHeaders.Upgrade to listOf("tcp"),
    )

    override suspend fun upgrade(
        input: ByteReadChannel,
        output: ByteWriteChannel,
        engineContext: CoroutineContext,
        userContext: CoroutineContext,
    ): Job = handler(input, output, engineContext)
}

/** 将 TCP 升级通道的 stdin 按行转发到运行中容器的标准输入。 */
private suspend fun forwardStdinLines(
    input: ByteReadChannel,
    containerId: String,
    containers: ContainerRepository,
) {
    val buf = ByteArray(4096)
    val lineBuf = ByteArrayOutputStream()
    while (true) {
        val n = input.readAvailable(buf, 0, buf.size)
        if (n < 0) break
        for (i in 0 until n) {
            val b = buf[i]
            if (b == '\n'.code.toByte()) {
                val line = String(lineBuf.toByteArray(), Charsets.UTF_8).trimEnd('\r')
                lineBuf.reset()
                if (containers.isRunning(containerId)) {
                    runCatching { containers.exec(containerId, line) }
                }
            } else {
                lineBuf.write(b.toInt())
            }
        }
    }
    if (lineBuf.size() > 0 && containers.isRunning(containerId)) {
        val trailing = String(lineBuf.toByteArray(), Charsets.UTF_8).trimEnd('\r')
        runCatching { containers.exec(containerId, trailing) }
    }
}

private fun isTcpUpgradeRequest(call: ApplicationCall): Boolean =
    call.request.headers[HttpHeaders.Upgrade]?.equals("tcp", ignoreCase = true) == true

private val DOCKER_MULTIPLEXED_STREAM: ContentType = ContentType.parse("application/vnd.docker.multiplexed-stream")
private val DOCKER_RAW_STREAM: ContentType = ContentType.parse("application/vnd.docker.raw-stream")

/** pull 进度流总时长上限（审查 P1-8）：悬挂的拉取不得永久占用连接与协程。 */
private const val PULL_STREAM_TIMEOUT_MS = 30 * 60 * 1000L

/** exec/attach 流总时长上限（审查 P1-8）：`tail -f` 一类命令同样必须有界。 */
private const val EXEC_STREAM_TIMEOUT_MS = 30 * 60 * 1000L

/** wait 总时长上限（审查 P1-8）。 */
private const val WAIT_TIMEOUT_MS = 30 * 60 * 1000L

/** docker run 时 /attach 和 /wait 先于 /start 到达：等待启动的最长时间。 */
private const val ATTACH_START_WAIT_MS = 15_000L

private fun parseJsonObject(text: String): JsonObject? =
    runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.content

/** Map internal PullProgress stages to clean Docker CLI status strings without exposing host paths. */
internal fun formatPullStatus(ref: String, progress: PullProgress?): String {
    if (progress == null) return "Pulling $ref"
    return when (progress.stage) {
        PullStage.IDLE,
        PullStage.CHECKING_ENV,
        PullStage.RESOLVING_MANIFEST,
        -> "Pulling $ref"
        PullStage.DOWNLOADING -> "Downloading"
        PullStage.EXTRACTING -> "Extracting"
        PullStage.CREATING_CONTAINER -> "Creating container"
        PullStage.STARTING -> "Starting"
        PullStage.READY -> "Pull complete"
        PullStage.FAILED -> scrubHostPaths(progress.message ?: "pull failed")
        PullStage.CANCELLED -> "Cancelled"
    }
}

private fun JsonObject.boolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
