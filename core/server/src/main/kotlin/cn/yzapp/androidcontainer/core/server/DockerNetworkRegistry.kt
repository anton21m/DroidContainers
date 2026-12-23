/**
 * Docker Network Registry for managing user-defined networks in Droid Containers.
 *
 * Feature overview:
 * In Docker Engine API (v1.43), users and orchestration tools (Docker CLI, Portainer, docker compose)
 * create, inspect, connect, disconnect, and delete virtual networks (e.g. `bridge` networks).
 * Under the proot user-space container runtime on Android, network namespaces (netns) are not available
 * without root privileges; containers share the Android host network stack.
 *
 * This registry maintains in-memory tracking of user-defined bridge networks so that:
 * 1. `docker network create` successfully creates a named network with driver metadata and a 64-hex ID.
 * 2. `docker network ls` and `docker network inspect` report the network details along with connected containers.
 * 3. `docker network connect` and `docker network disconnect` track container memberships.
 * 4. `docker network rm` removes user-created networks.
 *
 * Built-in "host" network is statically provided by [DockerJson.hostNetwork].
 */
package cn.yzapp.androidcontainer.core.server

import cn.yzapp.androidcontainer.core.data.AppLogger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

internal object DockerNetworkRegistry {
    private const val TAG = "NetworkRegistry"

    data class NetworkRecord(
        val id: String,
        val name: String,
        val driver: String = "bridge",
        val scope: String = "local",
        val createdAt: String = DockerJson.rfc3339(System.currentTimeMillis()),
        val containers: ConcurrentHashMap<String, String> = ConcurrentHashMap(), // containerId -> endpointId
    )

    private val networks = ConcurrentHashMap<String, NetworkRecord>()

    /**
     * Creates a new user-defined network record with a generated 64-hex ID.
     */
    fun createNetwork(name: String, driver: String = "bridge"): NetworkRecord {
        AppLogger.i(TAG, "createNetwork name=$name driver=$driver")
        val randomBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val id = randomBytes.joinToString("") { "%02x".format(it) }
        val record = NetworkRecord(
            id = id,
            name = name,
            driver = driver.ifBlank { "bridge" },
        )
        networks[id] = record
        return record
    }

    /**
     * Finds a network record by its name, exact ID, or ID prefix (minimum 4 characters).
     */
    fun findNetwork(ref: String): NetworkRecord? {
        AppLogger.i(TAG, "findNetwork ref=$ref")
        val clean = ref.trim()
        if (clean.isEmpty()) return null
        networks[clean]?.let { return it }
        networks.values.firstOrNull { it.name == clean }?.let { return it }
        if (clean.length >= 4) {
            networks.values.firstOrNull { it.id.startsWith(clean) }?.let { return it }
        }
        return null
    }

    /**
     * Lists all user-defined networks.
     */
    fun allNetworks(): List<NetworkRecord> {
        AppLogger.i(TAG, "allNetworks count=${networks.size}")
        return networks.values.toList()
    }

    /**
     * Connects a container to a network.
     */
    fun connectContainer(networkRef: String, containerId: String): Boolean {
        AppLogger.i(TAG, "connectContainer network=$networkRef container=$containerId")
        val net = findNetwork(networkRef) ?: return false
        val endpointBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val endpointId = endpointBytes.joinToString("") { "%02x".format(it) }
        net.containers[containerId] = endpointId
        return true
    }

    /**
     * Disconnects a container from a network.
     */
    fun disconnectContainer(networkRef: String, containerId: String): Boolean {
        AppLogger.i(TAG, "disconnectContainer network=$networkRef container=$containerId")
        val net = findNetwork(networkRef) ?: return false
        net.containers.remove(containerId)
        return true
    }

    /**
     * Removes a network by reference.
     */
    fun removeNetwork(ref: String): Boolean {
        AppLogger.i(TAG, "removeNetwork ref=$ref")
        val net = findNetwork(ref) ?: return false
        networks.remove(net.id)
        return true
    }

    /**
     * Builds a Docker v1.43 inspect JSON payload for a network record.
     */
    fun networkInspect(record: NetworkRecord): JsonObject {
        AppLogger.i(TAG, "networkInspect name=${record.name} id=${record.id}")
        return buildJsonObject {
            put("Name", record.name)
            put("Id", record.id)
            put("Created", record.createdAt)
            put("Scope", record.scope)
            put("Driver", record.driver)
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
            put("Containers", buildJsonObject {
                record.containers.forEach { (cid, epId) ->
                    put(cid, buildJsonObject {
                        put("Name", cid.take(12))
                        put("EndpointID", epId)
                        put("MacAddress", "")
                        put("IPv4Address", "")
                        put("IPv6Address", "")
                    })
                }
            })
            put("Options", buildJsonObject { })
            put("Labels", buildJsonObject { })
        }
    }
}
