/**
 * Dockerfile build engine for Droid Containers (M9 / docker build).
 *
 * Feature overview:
 * Implements standard Docker Engine API `POST /build` endpoint to build container images
 * from a Dockerfile context tar archive on Android without root using proot.
 *
 * Supported Dockerfile instructions:
 * - `FROM <image>`: Pulls or resolves local base image, clones rootfs as new layer.
 * - `WORKDIR <dir>`: Updates current working directory, creating it in the target rootfs.
 * - `ENV <k>=<v>` / `ENV <k> <v>`: Injects environment variables into build and runtime config.
 * - `COPY <src> <dest>` / `ADD <src> <dest>`: Copies files from the build context into rootfs.
 * - `RUN <cmd>`: Executes build steps inside the container rootfs via proot user-space execution.
 * - `CMD <args>`: Sets default container run arguments.
 * - `ENTRYPOINT <args>`: Sets default container entrypoint executable.
 * - `EXPOSE <port>`: Documents exposed service ports.
 * - `LABEL <k>=<v>`: Adds image metadata labels.
 *
 * Results are streamed back to Docker CLI as `{"stream": "..."}` or `{"errorDetail": ...}` JSON lines.
 * Upon success, the image is registered in InventoryDao and ready for `docker run` / compose.
 */
package cn.yzapp.androidcontainer.core.server

import cn.yzapp.androidcontainer.core.common.DefaultDispatcherProvider
import cn.yzapp.androidcontainer.core.data.AppLogger
import cn.yzapp.androidcontainer.core.data.ContainerRepository
import cn.yzapp.androidcontainer.core.data.ImageRepository
import cn.yzapp.androidcontainer.core.engine.oci.ImageDefaultEntry
import cn.yzapp.androidcontainer.core.engine.oci.ImageRef
import cn.yzapp.androidcontainer.core.engine.proot.BindMount
import cn.yzapp.androidcontainer.core.engine.proot.ContainerManager
import cn.yzapp.androidcontainer.core.engine.proot.ProotRuntime
import cn.yzapp.androidcontainer.core.engine.tar.LayerFormat
import cn.yzapp.androidcontainer.core.engine.tar.TarExtractor
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import java.util.UUID

internal class DockerBuildEngine(
    private val images: ImageRepository,
    private val containers: ContainerRepository,
    private val engineDir: File,
    private val nativeLibraryDir: File,
) {
    private val dispatchers = DefaultDispatcherProvider()
    private val runtime = ProotRuntime(nativeLibraryDir = nativeLibraryDir, engineDir = engineDir)
    private val manager = ContainerManager(engineDir = engineDir, ioDispatcher = dispatchers.io)
    private val extractor = TarExtractor()

    /**
     * Executes `docker build` streaming output back to Docker CLI.
     */
    suspend fun executeBuild(
        inputChannel: ByteReadChannel,
        outputChannel: ByteWriteChannel,
        tags: List<String>,
        dockerfilePath: String = "Dockerfile",
    ) = withContext(dispatchers.io) {
        AppLogger.i(TAG, "executeBuild tags=$tags dockerfile=$dockerfilePath")
        val buildUuid = UUID.randomUUID().toString().replace("-", "").take(12)
        val contextDir = File(engineDir, "tmp/build_ctx_$buildUuid").apply { mkdirs() }
        val tempTar = File(engineDir, "tmp/context_$buildUuid.tar")

        try {
            // 1. Read context tar archive from incoming request stream
            FileOutputStream(tempTar).use { out ->
                val buf = ByteArray(32 * 1024)
                while (!inputChannel.isClosedForRead) {
                    val n = inputChannel.readAvailable(buf, 0, buf.size)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
            }

            if (tempTar.length() > 0) {
                tempTar.inputStream().buffered(64 * 1024).use { input ->
                    extractor.extract(input, LayerFormat.TAR, contextDir)
                }
            }

            val dfile = File(contextDir, dockerfilePath).takeIf { it.isFile }
                ?: File(contextDir, "Dockerfile").takeIf { it.isFile }
                ?: throw IllegalArgumentException("Cannot find Dockerfile in context: $dockerfilePath")

            val rawLines = dfile.readLines()
            val parsedInstructions = parseDockerfileLines(rawLines)
            if (parsedInstructions.isEmpty()) {
                throw IllegalArgumentException("Dockerfile contains no instructions")
            }

            val totalSteps = parsedInstructions.size
            var currentStep = 0

            val targetSafeName = "build_$buildUuid"
            val targetRootfs = File(engineDir, "layers/$targetSafeName/rootfs").apply { mkdirs() }
            val currentEnv = mutableMapOf<String, String>()
            var currentWorkDir = "/"
            var cmdList: List<String> = emptyList()
            var entrypointList: List<String> = emptyList()
            val exposedPorts = mutableListOf<Int>()
            val labels = mutableMapOf<String, String>()
            var baseImageRef = "alpine:latest"

            for (inst in parsedInstructions) {
                currentStep++
                sendStream(outputChannel, "Step $currentStep/$totalSteps : ${inst.raw}\n")

                when (inst.type.uppercase()) {
                    "FROM" -> {
                        baseImageRef = inst.args.trim().split(' ').first()
                        sendStream(outputChannel, " ---> Pulling / resolving base image $baseImageRef\n")
                        var baseImg = DockerJson.findImageForDocker(images.inventory.first(), baseImageRef)
                        if (baseImg == null) {
                            try {
                                images.pull(baseImageRef)
                                baseImg = DockerJson.findImageForDocker(images.inventory.first(), baseImageRef)
                            } catch (e: Throwable) {
                                sendError(outputChannel, "Failed to pull base image $baseImageRef: ${e.message}")
                                return@withContext
                            }
                        }
                        if (baseImg == null) {
                            sendError(outputChannel, "Base image $baseImageRef not found")
                            return@withContext
                        }

                        val baseRootfs = File(baseImg.rootfsPath)
                        if (baseRootfs.isDirectory) {
                            baseRootfs.copyRecursively(targetRootfs, overwrite = true)
                        }
                        val baseConfigFile = File(baseRootfs.parentFile, "config")
                        if (baseConfigFile.isFile) {
                            baseConfigFile.copyTo(File(targetRootfs.parentFile, "config"), overwrite = true)
                            currentEnv.putAll(ImageDefaultEntry.envFromConfig(baseConfigFile))
                            ImageDefaultEntry.workingDirFromConfig(baseConfigFile)?.let { currentWorkDir = it }
                            val baseArgv = ImageDefaultEntry.argvFromConfig(baseConfigFile)
                            if (baseArgv.isNotEmpty()) cmdList = baseArgv
                        }
                        sendStream(outputChannel, " ---> ${DockerJson.imageId(baseImg.ref).take(12)}\n")
                    }

                    "WORKDIR" -> {
                        val path = inst.args.trim()
                        currentWorkDir = if (path.startsWith("/")) path else "$currentWorkDir/$path"
                        currentWorkDir = File(currentWorkDir).normalize().path
                        File(targetRootfs, currentWorkDir.trimStart('/')).mkdirs()
                        sendStream(outputChannel, " ---> ${UUID.randomUUID().toString().take(12)}\n")
                    }

                    "ENV" -> {
                        DockerfileParser.parseEnvArgs(inst.args).forEach { (k, v) ->
                            currentEnv[k] = v
                        }
                        sendStream(outputChannel, " ---> ${UUID.randomUUID().toString().take(12)}\n")
                    }

                    "COPY", "ADD" -> {
                        val parts = inst.args.trim().split(Regex("\\s+"))
                        if (parts.size >= 2) {
                            val srcRel = parts[0]
                            val destRel = parts[1]
                            val srcFile = File(contextDir, srcRel)
                            val destFile = if (destRel.startsWith("/")) {
                                File(targetRootfs, destRel.trimStart('/'))
                            } else {
                                File(File(targetRootfs, currentWorkDir.trimStart('/')), destRel)
                            }
                            if (srcFile.isDirectory) {
                                destFile.mkdirs()
                                srcFile.copyRecursively(destFile, overwrite = true)
                            } else if (srcFile.isFile) {
                                destFile.parentFile?.mkdirs()
                                srcFile.copyTo(destFile, overwrite = true)
                            }
                        }
                        sendStream(outputChannel, " ---> ${UUID.randomUUID().toString().take(12)}\n")
                    }

                    "RUN" -> {
                        val stepContainerId = "build-$buildUuid-$currentStep"
                        sendStream(outputChannel, " ---> Running in ${stepContainerId.take(12)}\n")
                        val runCmd = listOf("/bin/sh", "-c", inst.args.trim())
                        val spec = runtime.launch(
                            rootfs = targetRootfs,
                            workdir = currentWorkDir,
                            command = runCmd,
                        )
                        val env = currentEnv + spec.environment
                        val pid = manager.start(stepContainerId, spec.argv, env)

                        // Follow output until completion
                        var offset = 0L
                        while (manager.isRunning(stepContainerId)) {
                            val chunk = manager.readLogFrom(stepContainerId, offset)
                            if (chunk.lines.isNotEmpty()) {
                                chunk.lines.forEach { line ->
                                    sendStream(outputChannel, "$line\n")
                                }
                                offset = chunk.nextOffset
                            }
                            delay(50)
                        }
                        // Flush any remaining lines after exit
                        val finalChunk = manager.readLogFrom(stepContainerId, offset)
                        finalChunk.lines.forEach { line ->
                            sendStream(outputChannel, "$line\n")
                        }
                        sendStream(outputChannel, " ---> ${stepContainerId.take(12)}\n")
                    }

                    "CMD" -> {
                        cmdList = DockerfileParser.parseCommandArray(inst.args)
                        sendStream(outputChannel, " ---> ${UUID.randomUUID().toString().take(12)}\n")
                    }

                    "ENTRYPOINT" -> {
                        entrypointList = DockerfileParser.parseCommandArray(inst.args)
                        sendStream(outputChannel, " ---> ${UUID.randomUUID().toString().take(12)}\n")
                    }

                    "EXPOSE" -> {
                        inst.args.trim().split(Regex("\\s+")).forEach {
                            it.substringBefore('/').toIntOrNull()?.let { p -> exposedPorts.add(p) }
                        }
                    }

                    "LABEL" -> {
                        DockerfileParser.parseEnvArgs(inst.args).forEach { (k, v) -> labels[k] = v }
                    }
                }
            }

            // Write final config blob
            val configObj = buildJsonObject {
                put("config", buildJsonObject {
                    put("Cmd", buildJsonArray { cmdList.forEach { add(JsonPrimitive(it)) } })
                    put("Entrypoint", buildJsonArray { entrypointList.forEach { add(JsonPrimitive(it)) } })
                    put("WorkingDir", currentWorkDir)
                    put("Env", buildJsonArray { currentEnv.forEach { (k, v) -> add(JsonPrimitive("$k=$v")) } })
                    put("Labels", buildJsonObject { labels.forEach { (k, v) -> put(k, v) } })
                })
            }
            File(targetRootfs.parentFile, "config").writeText(configObj.toString())

            // Register images for specified tags
            val assignedTags = if (tags.isNotEmpty()) tags else listOf("build-$buildUuid:latest")
            val primaryTag = assignedTags.first()
            val parsedRef = runCatching { ImageRef.parse(primaryTag) }.getOrNull()
            val primaryEntity = images.registerImage(
                ref = primaryTag,
                repo = parsedRef?.apiRepo ?: primaryTag.substringBeforeLast(':'),
                tag = parsedRef?.tag ?: primaryTag.substringAfterLast(':', "latest"),
                rootfs = targetRootfs,
            )

            // Register any additional tags
            assignedTags.drop(1).forEach { extraTag ->
                val p = runCatching { ImageRef.parse(extraTag) }.getOrNull()
                images.registerImage(
                    ref = extraTag,
                    repo = p?.apiRepo ?: extraTag.substringBeforeLast(':'),
                    tag = p?.tag ?: extraTag.substringAfterLast(':', "latest"),
                    rootfs = targetRootfs,
                )
            }

            val shortId = buildUuid
            sendStream(outputChannel, "Successfully built $shortId\n")
            assignedTags.forEach { t ->
                sendStream(outputChannel, "Successfully tagged $t\n")
            }
            val auxMsg = buildJsonObject {
                put("aux", buildJsonObject {
                    put("ID", DockerJson.imageId(primaryEntity.ref))
                })
            }.toString()
            outputChannel.writeFully((auxMsg + "\n").toByteArray())
            outputChannel.flush()

        } catch (e: Throwable) {
            AppLogger.e(TAG, "Build failed: ${e.message}", e)
            sendError(outputChannel, e.message ?: "docker build failed")
        } finally {
            runCatching { contextDir.deleteRecursively() }
            runCatching { tempTar.delete() }
        }
    }

    /**
     * Writes a build stream progress message JSON line to the HTTP response channel.
     */
    private suspend fun sendStream(channel: ByteWriteChannel, text: String) {
        val payload = buildJsonObject { put("stream", text) }.toString() + "\n"
        channel.writeFully(payload.toByteArray(Charsets.UTF_8))
        channel.flush()
    }

    /**
     * Writes a build failure error JSON line to the HTTP response channel.
     */
    private suspend fun sendError(channel: ByteWriteChannel, message: String) {
        AppLogger.i(TAG, "sendError message=$message")
        val payload = buildJsonObject {
            put("error", message)
            put("errorDetail", buildJsonObject { put("message", message) })
        }.toString() + "\n"
        channel.writeFully(payload.toByteArray(Charsets.UTF_8))
        channel.flush()
    }

    /**
     * Delegates line parsing to [DockerfileParser.parseDockerfileLines].
     */
    internal fun parseDockerfileLines(lines: List<String>): List<DockerfileParser.Instruction> =
        DockerfileParser.parseDockerfileLines(lines)

    private companion object {
        const val TAG = "DockerBuildEngine"
    }
}

/**
 * Pure JVM parser for Dockerfile instructions (`FROM`, `RUN`, `COPY`, `ENV`, `CMD`, etc.).
 */
internal object DockerfileParser {
    private const val TAG = "DockerfileParser"

    data class Instruction(val type: String, val args: String, val raw: String)

    /**
     * Parses Dockerfile lines combining line continuations (`\`) and stripping comments.
     */
    fun parseDockerfileLines(lines: List<String>): List<Instruction> {
        AppLogger.i(TAG, "parseDockerfileLines lineCount=${lines.size}")
        val instructions = mutableListOf<Instruction>()
        var buffer = StringBuilder()
        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("#") || trimmed.isEmpty()) continue
            if (trimmed.endsWith("\\")) {
                buffer.append(trimmed.removeSuffix("\\").trim()).append(" ")
                continue
            }
            buffer.append(trimmed)
            val fullLine = buffer.toString().trim()
            buffer = StringBuilder()
            val spaceIdx = fullLine.indexOf(' ')
            if (spaceIdx > 0) {
                val type = fullLine.substring(0, spaceIdx).uppercase()
                val args = fullLine.substring(spaceIdx + 1).trim()
                instructions.add(Instruction(type, args, fullLine))
            }
        }
        return instructions
    }

    /**
     * Parses `ENV` or `LABEL` key-value arguments (`KEY=VAL` or `KEY VAL`).
     */
    fun parseEnvArgs(args: String): Map<String, String> {
        AppLogger.i(TAG, "parseEnvArgs args=$args")
        val result = mutableMapOf<String, String>()
        val eqIdx = args.indexOf('=')
        if (eqIdx > 0) {
            val key = args.substring(0, eqIdx).trim()
            val value = args.substring(eqIdx + 1).trim().trim('"', '\'')
            result[key] = value
        } else {
            val spIdx = args.indexOf(' ')
            if (spIdx > 0) {
                val key = args.substring(0, spIdx).trim()
                val value = args.substring(spIdx + 1).trim().trim('"', '\'')
                result[key] = value
            }
        }
        return result
    }

    /**
     * Parses `CMD` or `ENTRYPOINT` arguments in exec-form JSON array or shell-form string.
     */
    fun parseCommandArray(args: String): List<String> {
        AppLogger.i(TAG, "parseCommandArray args=$args")
        val clean = args.trim()
        if (clean.startsWith("[")) {
            val parsed = runCatching { Json.parseToJsonElement(clean).jsonArray }.getOrNull()
            if (parsed != null) {
                return parsed.mapNotNull { (it as? JsonPrimitive)?.content }
            }
        }
        return listOf("/bin/sh", "-c", clean)
    }
}
