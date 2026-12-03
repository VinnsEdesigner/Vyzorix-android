package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.container.ContainerLauncher
import com.vyzorix.container.runtime.RunscLauncher
import com.vyzorix.container.runtime.RuntimeProvisioner
import com.vyzorix.container.runtime.RuntimeSettingsStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Which runtime the container is on, and whether it can be the one that was asked for.
 *
 * ## Why this is its own API
 *
 * `container_status` answers "is the shell installed". This answers a different
 * question: "is the shell running on proot or on gVisor, and if gVisor, why not".
 * They fail for unrelated reasons — a rootfs is missing versus a kernel has user
 * namespaces off — and merging them would make one verdict stand for two states.
 *
 * ## Read-only
 *
 * It reports. It does not enable, write, or restart anything; `container_runtime_set`
 * is the write half. A status read that changed state would make the API unsafe to
 * poll.
 *
 * No runtime permission.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_READ,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object ContainerRuntimeApi : ApiHandler {

    const val NAME = "container_runtime"

    override fun handle(call: ApiCall): ApiOutcome = ApiOutcome.ok(describe(call))

    /**
     * The one response shape, shared with [ContainerRuntimeSetApi].
     *
     * Shared rather than duplicated so a client can parse one schema whether it read
     * or wrote: a set that returned a different shape is the kind of drift that shows
     * up as a missing field in a UI.
     */
    fun describe(call: ApiCall): JSONObject {
        val context = call.context
        val state = ContainerLauncher.state(context)
        val store = RuntimeSettingsStore.forContext(context)

        return JSONObject()
            // What was asked for...
            .put("runtime", state.settings.runtime.wire)
            .put("docker", state.settings.docker)
            // ...and what will happen.
            .put("runtimeEffective", state.effective.wire)
            .put("dockerActive", state.dockerActive)
            .put("fellBack", state.fellBack)
            // Why, in a sentence the operator can act on.
            .put("available", state.availability.available)
            .put("reason", state.availability.reason)
            // Whether the sandbox is a boundary (root) or just emulation (app uid).
            .put("unprivileged", state.availability.unprivileged)
            // The on-demand install of runsc + the docker engine. `state` is one of
            // idle/running/ready/disabled/failed; `step` names where it is.
            .put("provisioning", RuntimeProvisioner.status(context).toJson())
            // True when this build can fetch the assets at all (release URL and
            // checksums compiled in). False is the honest answer for a debug build.
            .put("provisioningSupported", RuntimeProvisioner.canProvision())
            .put("runscVersion", state.availability.version)
            .put("runscPath", state.availability.runscPath)
            // Where the pieces are, so a support call does not need a filesystem listing.
            .put("bundlePath", RunscLauncher.bundleDir(context).absolutePath)
            .put("statePath", RunscLauncher.stateDir(context).absolutePath)
            .put("settingsPath", store.file().absolutePath)
            // The engine's flags, so "which daemon is this / why vfs" is answerable
            // from the API rather than from the launcher's source.
            .put("engineArgs", JSONArray(RunscLauncher.engineArgs()))
    }
}
