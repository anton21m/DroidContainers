/**
 * Unit tests for extended Docker Engine API features in Droid Containers.
 *
 * Feature overview:
 * Tests Docker network registry lifecycle, Dockerfile instruction parsing, POSIX UStar tar
 * streaming (`docker cp`), and extended `DockerJson.containerInspect` metadata fields
 * (PortBindings, Labels, NetworkMode, WorkingDir, Entrypoint).
 */
package cn.yzapp.androidcontainer.core.server

import cn.yzapp.androidcontainer.core.data.DockerWriteState
import cn.yzapp.androidcontainer.core.data.db.ContainerEntity
import cn.yzapp.androidcontainer.core.model.ContainerStatus
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files

class DockerExtensionsTest {

    @Test
    fun `DockerNetworkRegistry create, lookup, connect, disconnect, and remove lifecycle`() {
        val net = DockerNetworkRegistry.createNetwork("test-ext-net", "bridge")
        try {
            assertEquals("test-ext-net", net.name)
            assertEquals("bridge", net.driver)
            assertEquals(64, net.id.length)

            assertNotNull(DockerNetworkRegistry.findNetwork("test-ext-net"))
            assertNotNull(DockerNetworkRegistry.findNetwork(net.id))
            assertNotNull(DockerNetworkRegistry.findNetwork(net.id.take(12)))

            assertTrue(DockerNetworkRegistry.connectContainer("test-ext-net", "cid-1"))
            val inspect = DockerNetworkRegistry.networkInspect(net)
            val containersObj = inspect["Containers"]!!.jsonObject
            assertTrue(containersObj.containsKey("cid-1"))

            assertTrue(DockerNetworkRegistry.disconnectContainer(net.id, "cid-1"))
            val inspectAfterDisconnect = DockerNetworkRegistry.networkInspect(net)
            assertFalse(inspectAfterDisconnect["Containers"]!!.jsonObject.containsKey("cid-1"))

            assertTrue(DockerNetworkRegistry.removeNetwork("test-ext-net"))
            assertNull(DockerNetworkRegistry.findNetwork("test-ext-net"))
        } finally {
            DockerNetworkRegistry.removeNetwork(net.id)
        }
    }

    @Test
    fun `DockerfileParser parses instructions, continuations, comments, env, and commands`() {
        val lines = listOf(
            "# base image",
            "",
            "FROM alpine:latest",
            "WORKDIR /app",
            "ENV APP_ENV=\"production\"",
            "ENV PORT 8080",
            "RUN apk add --no-cache \\",
            "    curl \\",
            "    ca-certificates",
            "ENTRYPOINT [\"/bin/sh\"]",
            "CMD [\"-c\", \"echo hello\"]",
        )
        val parsed = DockerfileParser.parseDockerfileLines(lines)
        assertEquals(7, parsed.size)
        assertEquals("FROM", parsed[0].type)
        assertEquals("alpine:latest", parsed[0].args)
        assertEquals("WORKDIR", parsed[1].type)
        assertEquals("/app", parsed[1].args)
        assertEquals("RUN", parsed[4].type)
        assertEquals("apk add --no-cache curl ca-certificates", parsed[4].args)

        assertEquals(mapOf("APP_ENV" to "production"), DockerfileParser.parseEnvArgs(parsed[2].args))
        assertEquals(mapOf("PORT" to "8080"), DockerfileParser.parseEnvArgs(parsed[3].args))

        assertEquals(listOf("/bin/sh"), DockerfileParser.parseCommandArray(parsed[5].args))
        assertEquals(listOf("-c", "echo hello"), DockerfileParser.parseCommandArray(parsed[6].args))
        assertEquals(listOf("/bin/sh", "-c", "echo hi"), DockerfileParser.parseCommandArray("echo hi"))
    }

    @Test
    fun `DockerTarWriter generates valid POSIX UStar header and trailer`() {
        val tempDir = Files.createTempDirectory("tar-writer-test").toFile()
        try {
            val file = java.io.File(tempDir, "hello.txt").apply {
                writeText("hello docker cp")
            }
            val out = ByteArrayOutputStream()
            DockerTarWriter.writeArchive(file, "hello.txt", out)
            val bytes = out.toByteArray()

            // Header (512) + 1 content block (512) + 2 trailer blocks (1024) = 2048 bytes
            assertEquals(2048, bytes.size)
            val name = String(bytes, 0, 9, Charsets.UTF_8)
            assertEquals("hello.txt", name)
            val magic = String(bytes, 257, 5, Charsets.ISO_8859_1)
            assertEquals("ustar", magic)
            val payload = String(bytes, 512, 15, Charsets.UTF_8)
            assertEquals("hello docker cp", payload)
            // Trailer zero blocks
            assertTrue(bytes.copyOfRange(1024, 2048).all { it == 0.toByte() })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `containerInspect includes custom Labels, PortBindings, NetworkMode, WorkingDir, and Entrypoint`() {
        val id = "c-ext-inspect"
        DockerWriteState.clear(id)
        try {
            DockerWriteState.setLabels(id, mapOf("com.example.test" to "1", "env" to "ci"))
            DockerWriteState.setPortBindings(
                id,
                mapOf("8080/tcp" to listOf(DockerWriteState.HostPortBinding("127.0.0.1", "18080"))),
            )
            DockerWriteState.setNetworkMode(id, "custom-net")
            DockerWriteState.setWorkdir(id, "/workspace")
            DockerWriteState.setEntrypoint(id, listOf("/bin/sh"))

            val entity = ContainerEntity(
                id = id,
                name = "ext-test",
                imageRef = "alpine:latest",
                status = ContainerStatus.RUNNING,
                createdAt = 1_700_000_000_000L,
                dockerId = "b".repeat(64),
            )
            val json = DockerJson.containerInspect(entity, isRunning = true, pid = 1234)
            val hostConfig = json["HostConfig"]!!.jsonObject
            assertEquals("custom-net", hostConfig["NetworkMode"]!!.jsonPrimitive.content)

            val ports = json["NetworkSettings"]!!.jsonObject["Ports"]!!.jsonObject
            val binding = ports["8080/tcp"]!!.jsonArray[0].jsonObject
            assertEquals("127.0.0.1", binding["HostIp"]!!.jsonPrimitive.content)
            assertEquals("18080", binding["HostPort"]!!.jsonPrimitive.content)

            val config = json["Config"]!!.jsonObject
            assertEquals("/workspace", config["WorkingDir"]!!.jsonPrimitive.content)
            assertEquals("/bin/sh", config["Entrypoint"]!!.jsonArray[0].jsonPrimitive.content)
            assertEquals("1", config["Labels"]!!.jsonObject["com.example.test"]!!.jsonPrimitive.content)
            assertEquals("ci", config["Labels"]!!.jsonObject["env"]!!.jsonPrimitive.content)
        } finally {
            DockerWriteState.clear(id)
        }
    }
}
