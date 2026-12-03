package com.vyzorix.container.runtime

import android.content.Context
import android.util.Log
import com.vyzorix.container.ContainerConfig
import com.vyzorix.service.RootfsBootstrap
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns "docker on" into a device that can actually run it, with no shell commands.
 *
 * ## The problem
 *
 * Enabling docker needs four things that are not all present on a fresh device: the
 * container's userspace, gVisor's `runsc`, the docker CLI and its engine, and the
 * stored setting that makes the next shell start the engine. Asking a user to
 * download and extract three archives by hand is not a feature; it is a support
 * ticket.
 *
 * ## The shape
 *
 * [startEnable] runs those steps in order on a background thread and records what it
 * is doing in a status file. Every caller can read the same status: the bridge API
 * that toggled it, the `container_runtime` poll, and the `DOCKER_ENABLE` command the
 * server dispatches. The setting is written **last**, so a failed provisioning never
 * leaves a device configured for a runtime it cannot start.
 *
 * ## Why the engine starts with the shell, not here
 *
 * The engine is `podman system service`, started by the same process that starts the
 * user's shell (see `RunscLauncher.shellProcess`). Starting it here would create a
 * daemon nobody supervises and a second sandbox. "Ready" therefore means the next
 * terminal has docker; a shell that is already open keeps what it started with, and
 * `restartRequired` says so.
 *
 * ## Single-flight
 *
 * Two toggles at once must not extract the same archive twice. A running provision is
 * joined rather than duplicated.
 */
object RuntimeProvisioner {
    private const val TAG = "RuntimeProvisioner"

    /** The states a provision can be in. */
    enum class State(
        val wire: String,
    ) {
        /** Nothing has been asked for yet. */
        IDLE("idle"),

        /** Steps are running. [Status.step] names the current one. */
        RUNNING("running"),

        /** Docker is configured; the next terminal starts the engine. */
        READY("ready"),

        /** Docker was switched off. */
        DISABLED("disabled"),

        /** A step failed. [Status.error] carries the reason and [Status.step] where. */
        FAILED("failed"),
    }

    /** What provisioning is doing, or last did. */
    data class Status(
        val state: State,
        val step: String,
        val done: List<String>,
        val error: String,
        val updatedAt: Long,
    ) {
        /** The JSON shape the bridge API and the command result both use. */
        fun toJson(): JSONObject =
            JSONObject()
                .put("state", state.wire)
                .put("step", step)
                .put("done", JSONArray(done))
                .put("error", error)
                .put("updatedAt", updatedAt)
    }

    /** The steps, in order. Named so a status is readable without the code. */
    private const val STEP_ROOTFS = "rootfs"
    private const val STEP_RUNSC = "runsc"
    private const val STEP_DOCKER = "docker"
    private const val STEP_SETTINGS = "settings"
    private const val STEP_DONE = "ready"

    /**
     * The first step: install the container's userspace.
     *
     * A property rather than a direct call so a test can stand in an already-installed
     * rootfs — installing a real Debian tree is the rootfs installer's own test, and
     * repeating it here would only make this one slow. Production never replaces it.
     */
    @Volatile
    var ensureRootfs: (Context) -> Boolean = { RootfsBootstrap.ensureInstalled(it) }

    @Volatile
    private var running: Thread? = null

    private val lock = Any()

    /** The current status. Cheap: one small file read. */
    fun status(context: Context): Status = read(statusFile(context))

    /**
     * Starts provisioning docker in the background and returns immediately.
     *
     * Joins an already-running provision. Returns the status at the moment of the
     * call; callers poll [status] for progress.
     */
    fun startEnable(context: Context): Status {
        synchronized(lock) {
            running?.let { if (it.isAlive) return status(context) }

            val thread =
                Thread(
                    { runEnable(context.applicationContext) },
                    "vyzorix-runtime-provision",
                ).apply { isDaemon = true }
            running = thread
            thread.start()
        }

        return status(context)
    }

    /** Switches docker off, settings and status. Fast, and needs no assets. */
    fun disable(context: Context): Status {
        val store = RuntimeSettingsStore.forContext(context)
        store.write(store.read().copy(docker = false))

        return markDisabled(context)
    }

    /**
     * Records that docker is off without touching the stored settings.
     *
     * The caller that wrote the settings (the bridge API, which may also have changed
     * the runtime in the same call) owns that file; this only keeps the provisioning
     * status from claiming a "ready" that is no longer true.
     */
    fun markDisabled(context: Context): Status =
        write(
            context,
            Status(
                state = State.DISABLED,
                step = STEP_DONE,
                done = emptyList(),
                error = "",
                updatedAt = System.currentTimeMillis(),
            ),
        )

    /**
     * The blocking form, for the command plane.
     *
     * Runs every step and returns the final status. A failure is a status, not an
     * exception, because the caller has to report it over the command result.
     */
    fun enableBlocking(context: Context): Status {
        synchronized(lock) {
            // A background provision already running is joined rather than raced.
            running?.let { thread ->
                if (thread.isAlive && thread !== Thread.currentThread()) {
                    thread.join()
                    return status(context)
                }
            }
        }

        return runEnable(context.applicationContext)
    }

    private fun runEnable(context: Context): Status {
        val done = mutableListOf<String>()
        var step = STEP_ROOTFS

        fun progress(): Status =
            write(
                context,
                Status(
                    state = State.RUNNING,
                    step = step,
                    done = done.toList(),
                    error = "",
                    updatedAt = System.currentTimeMillis(),
                ),
            )

        progress()

        return try {
            if (!ensureRootfs(context)) {
                throw IllegalStateException(
                    "the container's userspace could not be installed; " +
                        "see the rootfs installer log",
                )
            }
            done += STEP_ROOTFS
            step = STEP_RUNSC
            progress()

            val assets = assetsInstaller(context)
            assets.ensureRunsc()
            done += STEP_RUNSC
            step = STEP_DOCKER
            progress()

            assets.ensureDocker()
            done += STEP_DOCKER
            step = STEP_SETTINGS
            progress()

            RuntimeSettingsStore
                .forContext(context)
                .write(RuntimeSettings(runtime = ContainerRuntime.RUNSC, docker = true))
            done += STEP_SETTINGS

            write(
                context,
                Status(
                    state = State.READY,
                    step = STEP_DONE,
                    done = done,
                    error = "",
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        } catch (e: Exception) {
            Log.e(TAG, "provisioning failed at $step", e)
            write(
                context,
                Status(
                    state = State.FAILED,
                    step = step,
                    done = done,
                    error = e.message ?: e.javaClass.simpleName,
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
    }

    /** The installer wired to the build's configuration. */
    fun assetsInstaller(context: Context): RuntimeAssetsInstaller {
        val config = ContainerConfig.get()

        return RuntimeAssetsInstaller(
            context = context,
            download = config?.open,
            baseUrl = config?.baseUrl.orEmpty(),
            abi = config?.bundledAbi.orEmpty(),
            runscSha256 = config?.runscSha256.orEmpty(),
            dockerSha256 = config?.dockerSha256.orEmpty(),
        )
    }

    /**
     * True when this build can provision at all.
     *
     * A build with no release URL or no checksums cannot fetch anything, so the API
     * must say "unavailable" rather than start a job that can only fail.
     */
    fun canProvision(): Boolean {
        val config = ContainerConfig.get() ?: return false

        return config.baseUrl.isNotEmpty() &&
            config.bundledAbi.isNotEmpty() &&
            config.runscSha256.isNotEmpty()
    }

    private fun statusFile(context: Context): File = File(context.filesDir, STATUS_FILE)

    private fun read(file: File): Status {
        val text = runCatching { file.readText() }.getOrNull()
        if (text.isNullOrBlank()) {
            return Status(State.IDLE, "", emptyList(), "", 0)
        }

        val json =
            runCatching { JSONObject(text) }.getOrNull()
                ?: return Status(State.IDLE, "", emptyList(), "", 0)

        val state =
            State.entries.firstOrNull { it.wire == json.optString("state") } ?: State.IDLE
        val doneJson = json.optJSONArray("done") ?: JSONArray()

        return Status(
            state = state,
            step = json.optString("step"),
            done = (0 until doneJson.length()).map { doneJson.optString(it) },
            error = json.optString("error"),
            updatedAt = json.optLong("updatedAt"),
        )
    }

    private fun write(
        context: Context,
        status: Status,
    ): Status {
        val file = statusFile(context)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        runCatching {
            file.parentFile?.mkdirs()
            tmp.writeText(status.toJson().toString(2))
            check(tmp.renameTo(file)) { "could not replace ${file.absolutePath}" }
        }

        return status
    }

    private const val STATUS_FILE = "runtime/provisioning.json"
}
