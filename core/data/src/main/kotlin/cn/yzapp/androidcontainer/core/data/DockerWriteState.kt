/**
 * In-memory state tracking for Docker container lifecycles in Droid Containers.
 *
 * Feature overview:
 * When Docker CLI runs commands such as `docker run --rm -it --label ... -p ... -w ...`, it requires
 * coordinating runtime state and Docker metadata flags without altering the persistent Room DB schema:
 * 1. `--rm` (AutoRemove): When a container finishes its execution, it should be deleted.
 * 2. `-t` / `-i` (TTY/Interactive): When running in TTY mode, the terminal shell should be
 *    configured with interactive flags (e.g. `TERM=xterm-256color`, `PS1=/ # `, and `-i` for `/bin/sh`).
 * 3. Labels, PortBindings, NetworkMode, WorkingDir, and Entrypoint: Persisted in-memory for
 *    `docker inspect`, `docker port`, and `docker ps`.
 * 4. Lifecycle transitions (PENDING -> STARTING -> STARTED / FAILED):
 *    Docker CLI sends `POST /containers/{id}/wait` and `POST /containers/{id}/attach` BEFORE
 *    `POST /containers/{id}/start`. Wait and attach handlers need to coordinate and wait for startup.
 *
 * Use cases:
 * - `docker run --rm alpine ls`: container marked auto-remove; removed upon exit.
 * - `docker run -it alpine sh`: container marked tty; shell given interactive prompt and term.
 * - `docker run -p 127.0.0.1:18080:8080 ...` + `docker port`: returns exact host mapping.
 * - `POST /containers/{id}/wait`: awaits process exit or startup failure.
 */
package cn.yzapp.androidcontainer.core.data

import cn.yzapp.androidcontainer.core.model.ContainerStatus
import java.util.concurrent.ConcurrentHashMap

public object DockerWriteState {
    private const val TAG = "DockerWriteState"

    public enum class StartState { PENDING, STARTING, STARTED, FAILED }

    public data class HostPortBinding(
        val hostIp: String,
        val hostPort: String,
    )

    private val autoRemoveContainers: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val ttyContainers: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val startStates: ConcurrentHashMap<String, StartState> = ConcurrentHashMap()
    private val labelsMap: ConcurrentHashMap<String, Map<String, String>> = ConcurrentHashMap()
    private val portBindingsMap: ConcurrentHashMap<String, Map<String, List<HostPortBinding>>> = ConcurrentHashMap()
    private val networkModes: ConcurrentHashMap<String, String> = ConcurrentHashMap()
    private val workdirs: ConcurrentHashMap<String, String> = ConcurrentHashMap()
    private val entrypoints: ConcurrentHashMap<String, List<String>> = ConcurrentHashMap()

    /**
     * Sets whether a container has the --rm auto-remove flag enabled.
     */
    public fun setAutoRemove(containerId: String, enabled: Boolean) {
        AppLogger.i(TAG, "setAutoRemove containerId=$containerId enabled=$enabled")
        if (enabled) autoRemoveContainers.add(containerId) else autoRemoveContainers.remove(containerId)
    }

    /**
     * Checks if a container has the --rm auto-remove flag enabled.
     */
    public fun isAutoRemove(containerId: String): Boolean {
        return autoRemoveContainers.contains(containerId)
    }

    /**
     * Consumes (reads and clears) the auto-remove flag for a container.
     */
    public fun consumeAutoRemove(containerId: String): Boolean {
        AppLogger.i(TAG, "consumeAutoRemove containerId=$containerId")
        return autoRemoveContainers.remove(containerId)
    }

    /**
     * Sets whether a container was created with TTY enabled (-t).
     */
    public fun setTty(containerId: String, enabled: Boolean) {
        AppLogger.i(TAG, "setTty containerId=$containerId enabled=$enabled")
        if (enabled) ttyContainers.add(containerId) else ttyContainers.remove(containerId)
    }

    /**
     * Checks if a container was created with TTY enabled.
     */
    public fun isTty(containerId: String): Boolean {
        return ttyContainers.contains(containerId)
    }

    /**
     * Stores custom Docker labels for a container.
     */
    public fun setLabels(containerId: String, labels: Map<String, String>) {
        AppLogger.i(TAG, "setLabels containerId=$containerId count=${labels.size}")
        if (labels.isNotEmpty()) labelsMap[containerId] = labels else labelsMap.remove(containerId)
    }

    /**
     * Retrieves stored Docker labels for a container.
     */
    public fun getLabels(containerId: String): Map<String, String> = labelsMap[containerId].orEmpty()

    /**
     * Stores host-to-container port bindings (e.g. "8080/tcp" -> [HostPortBinding("127.0.0.1", "18080")]).
     */
    public fun setPortBindings(containerId: String, bindings: Map<String, List<HostPortBinding>>) {
        AppLogger.i(TAG, "setPortBindings containerId=$containerId count=${bindings.size}")
        if (bindings.isNotEmpty()) portBindingsMap[containerId] = bindings else portBindingsMap.remove(containerId)
    }

    /**
     * Retrieves stored port bindings for a container.
     */
    public fun getPortBindings(containerId: String): Map<String, List<HostPortBinding>> =
        portBindingsMap[containerId].orEmpty()

    /**
     * Stores the configured Docker network mode for a container.
     */
    public fun setNetworkMode(containerId: String, mode: String?) {
        AppLogger.i(TAG, "setNetworkMode containerId=$containerId mode=$mode")
        if (!mode.isNullOrBlank()) networkModes[containerId] = mode else networkModes.remove(containerId)
    }

    /**
     * Retrieves the stored Docker network mode for a container.
     */
    public fun getNetworkMode(containerId: String): String? = networkModes[containerId]

    /**
     * Stores the configured working directory (-w) for a container.
     */
    public fun setWorkdir(containerId: String, dir: String?) {
        AppLogger.i(TAG, "setWorkdir containerId=$containerId dir=$dir")
        if (!dir.isNullOrBlank()) workdirs[containerId] = dir else workdirs.remove(containerId)
    }

    /**
     * Retrieves the configured working directory (-w) for a container.
     */
    public fun getWorkdir(containerId: String): String? = workdirs[containerId]

    /**
     * Stores the configured entrypoint (--entrypoint) for a container.
     */
    public fun setEntrypoint(containerId: String, entrypoint: List<String>) {
        AppLogger.i(TAG, "setEntrypoint containerId=$containerId entrypoint=$entrypoint")
        if (entrypoint.isNotEmpty()) entrypoints[containerId] = entrypoint else entrypoints.remove(containerId)
    }

    /**
     * Retrieves the configured entrypoint for a container.
     */
    public fun getEntrypoint(containerId: String): List<String> = entrypoints[containerId].orEmpty()

    /**
     * Marks a container as created (pending start).
     */
    public fun markCreated(containerId: String) {
        AppLogger.i(TAG, "markCreated containerId=$containerId")
        startStates[containerId] = StartState.PENDING
    }

    /**
     * Marks a container as actively starting up.
     */
    public fun markStarting(containerId: String) {
        AppLogger.i(TAG, "markStarting containerId=$containerId")
        startStates[containerId] = StartState.STARTING
    }

    /**
     * Marks a container as successfully started.
     */
    public fun markStarted(containerId: String) {
        AppLogger.i(TAG, "markStarted containerId=$containerId")
        startStates[containerId] = StartState.STARTED
    }

    /**
     * Marks a container startup as failed.
     */
    public fun markStartFailed(containerId: String) {
        AppLogger.i(TAG, "markStartFailed containerId=$containerId")
        startStates[containerId] = StartState.FAILED
    }

    /**
     * Checks if a container has successfully started.
     */
    public fun hasStarted(containerId: String): Boolean {
        return startStates[containerId] == StartState.STARTED
    }

    /**
     * Checks if a container failed during startup.
     */
    public fun didStartFail(containerId: String): Boolean {
        return startStates[containerId] == StartState.FAILED
    }

    /**
     * docker run sends /wait?condition=next-exit (or ?condition=removed for --rm) before /start.
     * Wait for startup when the container is still CREATED and has neither started nor failed yet.
     */
    public fun shouldWaitForStart(
        condition: String,
        initialStatus: ContainerStatus,
        isRunning: Boolean,
        containerId: String,
    ): Boolean =
        !isRunning &&
            (condition == "next-exit" || condition == "removed") &&
            initialStatus == ContainerStatus.CREATED &&
            !hasStarted(containerId) &&
            !didStartFail(containerId)

    /**
     * Clears all in-memory state associated with a container.
     */
    public fun clear(containerId: String) {
        AppLogger.i(TAG, "clear containerId=$containerId")
        autoRemoveContainers.remove(containerId)
        ttyContainers.remove(containerId)
        startStates.remove(containerId)
        labelsMap.remove(containerId)
        portBindingsMap.remove(containerId)
        networkModes.remove(containerId)
        workdirs.remove(containerId)
        entrypoints.remove(containerId)
    }
}
