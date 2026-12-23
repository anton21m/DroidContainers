package cn.yzapp.androidcontainer.core.server

import cn.yzapp.androidcontainer.core.data.DockerWriteState
import cn.yzapp.androidcontainer.core.data.db.ContainerEntity
import cn.yzapp.androidcontainer.core.data.db.ImageEntity
import cn.yzapp.androidcontainer.core.model.ContainerStatus
import cn.yzapp.androidcontainer.core.model.PullProgress
import cn.yzapp.androidcontainer.core.model.PullStage
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DockerHelpersTest {

    @Test
    fun `resolvePullRef handles ports, tags, and digests`() {
        assertEquals("alpine:latest", DockerJson.resolvePullRef("alpine", null))
        assertEquals("alpine:3.20", DockerJson.resolvePullRef("alpine", "3.20"))
        assertEquals("alpine:3.20", DockerJson.resolvePullRef("alpine:3.20", "3.20"))
        assertEquals("alpine:3.20", DockerJson.resolvePullRef("alpine:3.20", "latest"))
        assertEquals("localhost:5000/app:latest", DockerJson.resolvePullRef("localhost:5000/app", null))
        assertEquals("localhost:5000/app:1.2", DockerJson.resolvePullRef("localhost:5000/app", "1.2"))
        assertEquals("repo@sha256:abc", DockerJson.resolvePullRef("repo@sha256:abc", "latest"))
    }

    @Test
    fun `decodeImagePath handles multi-segment and percent-encoded refs`() {
        assertEquals(
            "ghcr.io/org/app:1.0+build",
            DockerJson.decodeImagePath(listOf("ghcr.io", "org", "app:1.0+build")),
        )
        assertEquals(
            "library/alpine:3.20",
            DockerJson.decodeImagePath(listOf("library%2Falpine%3A3.20")),
        )
    }

    @Test
    fun `shellJoin quotes arguments with spaces and apostrophes`() {
        assertEquals("sh -c 'echo hello world'", DockerJson.shellJoin(listOf("sh", "-c", "echo hello world")))
        assertEquals("echo 'it'\"'\"'s ok'", DockerJson.shellJoin(listOf("echo", "it's ok")))
    }

    @Test
    fun `imageSummary emits Created in unix seconds and normalized RepoTags`() {
        val ms = 1_766_340_836_123L
        val entity = ImageEntity(
            ref = "alpine",
            repo = "library/alpine",
            tag = "latest",
            manifestDigest = "",
            rootfsPath = "/tmp/rootfs",
            sizeBytes = 4096L,
            createdAt = ms,
        )
        val json = DockerJson.imageSummary(entity)
        assertEquals(ms / 1000, json["Created"]!!.jsonPrimitive.long)
        assertEquals("alpine:latest", json["RepoTags"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun `findImageForDocker matches exact ref, latest fallback, and id prefix`() {
        val img = ImageEntity(
            ref = "alpine:3.20",
            repo = "library/alpine",
            tag = "3.20",
            manifestDigest = "",
            rootfsPath = "/tmp/rootfs",
            sizeBytes = 4096L,
            createdAt = 1_700_000_000_000L,
        )
        val id = DockerJson.imageId(img.ref)
        assertNotNull(DockerJson.findImageForDocker(listOf(img), "alpine:3.20"))
        assertNotNull(DockerJson.findImageForDocker(listOf(img), id))
        assertNotNull(DockerJson.findImageForDocker(listOf(img), id.removePrefix("sha256:").take(12)))
        assertNull(DockerJson.findImageForDocker(listOf(img), "nonexistent:latest"))
    }

    @Test
    fun `canonicalImageRef matches Docker Hub short and fully qualified aliases`() {
        val fqImg = ImageEntity(
            ref = "docker.io/library/nginx:alpine",
            repo = "library/nginx",
            tag = "alpine",
            manifestDigest = "",
            rootfsPath = "/tmp/rootfs",
            sizeBytes = 4096L,
            createdAt = 1_700_000_000_000L,
        )
        assertEquals("nginx:alpine", DockerJson.canonicalImageRef("docker.io/library/nginx:alpine"))
        assertEquals("nginx:alpine", DockerJson.canonicalImageRef("library/nginx:alpine"))
        assertEquals("nginx:alpine", DockerJson.canonicalImageRef("index.docker.io/library/nginx:alpine"))
        assertEquals("alpine:latest", DockerJson.canonicalImageRef("docker.io/library/alpine"))
        assertEquals("ghcr.io/org/app:1.0", DockerJson.canonicalImageRef("ghcr.io/org/app:1.0"))
        assertNotNull(DockerJson.findImageForDocker(listOf(fqImg), "nginx:alpine"))
        assertNotNull(DockerJson.findImageForDocker(listOf(fqImg), "library/nginx:alpine"))
    }

    @Test
    fun `formatPullStatus never leaks host rootfs path`() {
        val ready = PullProgress(
            imageRef = "alpine:latest",
            stage = PullStage.READY,
            message = "/data/user/0/cn.yzapp.androidcontainer/files/engine/layers/alpine/rootfs",
        )
        assertEquals("Pull complete", formatPullStatus("alpine:latest", ready))
        assertEquals("Pulling alpine:latest", formatPullStatus("alpine:latest", null))
        assertEquals(
            "Downloading",
            formatPullStatus("alpine:latest", PullProgress("alpine:latest", PullStage.DOWNLOADING)),
        )
        assertEquals(
            "Extracting",
            formatPullStatus("alpine:latest", PullProgress("alpine:latest", PullStage.EXTRACTING)),
        )
        val failed = PullProgress(
            imageRef = "alpine:latest",
            stage = PullStage.FAILED,
            message = "open /data/user/0/cn.yzapp.androidcontainer/files/x failed",
        )
        assertEquals("open <host> failed", formatPullStatus("alpine:latest", failed))
    }

    @Test
    fun `DockerWriteState waits for start on next-exit and removed until started or failed`() {
        val id = "test-wait-state"
        DockerWriteState.clear(id)
        DockerWriteState.markCreated(id)
        assertTrue(DockerWriteState.shouldWaitForStart("next-exit", ContainerStatus.CREATED, false, id))
        assertTrue(DockerWriteState.shouldWaitForStart("removed", ContainerStatus.CREATED, false, id))
        assertFalse(DockerWriteState.shouldWaitForStart("not-running", ContainerStatus.CREATED, false, id))
        assertFalse(DockerWriteState.shouldWaitForStart("removed", ContainerStatus.STOPPED, false, id))
        assertFalse(DockerWriteState.shouldWaitForStart("removed", ContainerStatus.CREATED, true, id))

        DockerWriteState.markStarted(id)
        assertFalse(DockerWriteState.shouldWaitForStart("removed", ContainerStatus.CREATED, false, id))
        assertTrue(DockerWriteState.hasStarted(id))

        DockerWriteState.markStartFailed(id)
        assertFalse(DockerWriteState.shouldWaitForStart("next-exit", ContainerStatus.CREATED, false, id))
        assertTrue(DockerWriteState.didStartFail(id))
        DockerWriteState.clear(id)
    }

    @Test
    fun `containerInspect keeps zero FinishedAt while CREATED`() {
        val entity = ContainerEntity(
            id = "c1",
            name = "test",
            imageRef = "alpine:latest",
            status = ContainerStatus.CREATED,
            createdAt = 1_700_000_000_000L,
            dockerId = "a".repeat(64),
        )
        val state = DockerJson.containerInspect(entity, isRunning = false, pid = null)["State"]!!.jsonObject
        assertEquals("0001-01-01T00:00:00Z", state["StartedAt"]!!.jsonPrimitive.content)
        assertEquals("0001-01-01T00:00:00Z", state["FinishedAt"]!!.jsonPrimitive.content)
    }

    @Test
    fun `containerStats, hostNetwork, and volumeSummary return valid v1_43 payloads`() {
        val entity = ContainerEntity(
            id = "c2",
            name = "web",
            imageRef = "nginx:alpine",
            status = ContainerStatus.RUNNING,
            createdAt = 1_700_000_000_000L,
            dockerId = "b".repeat(64),
        )
        val stats = DockerJson.containerStats(entity, isRunning = true, memoryUsageBytes = 4096L, memoryLimitBytes = 1024L * 1024L, onlineCpus = 8)
        assertEquals("/web", stats["name"]!!.jsonPrimitive.content)
        assertEquals(4096L, stats["memory_stats"]!!.jsonObject["usage"]!!.jsonPrimitive.long)
        assertEquals(1L, stats["pids_stats"]!!.jsonObject["current"]!!.jsonPrimitive.long)

        val net = DockerJson.hostNetwork()
        assertEquals("host", net["Name"]!!.jsonPrimitive.content)
        assertEquals("host", net["Driver"]!!.jsonPrimitive.content)

        val vol = DockerJson.volumeSummary("dbdata", 1_700_000_000_000L)
        assertEquals("dbdata", vol["Name"]!!.jsonPrimitive.content)
        assertEquals("local", vol["Driver"]!!.jsonPrimitive.content)
        assertEquals("/volumes/dbdata", vol["Mountpoint"]!!.jsonPrimitive.content)
    }
}
