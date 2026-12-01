package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.container.runtime.ContainerRuntime
import com.vyzorix.container.runtime.RuntimeProbe
import com.vyzorix.container.runtime.RuntimeSettings
import com.vyzorix.container.runtime.RuntimeSettingsStore

/**
 * Chooses the container's runtime, and whether docker starts inside it.
 *
 * ## Args
 *
 *  * `runtime` — `proot` or `runsc`. Omit to leave it alone.
 *  * `docker` — `true` or `false`. Omit to leave it alone.
 *
 * At least one must be present; a call that changes nothing is a client bug, and
 * reporting it beats returning the unchanged state as if it had worked.
 *
 * ## Fail-closed
 *
 * Enabling `runsc` on a device that cannot run it is refused here, with the probe's
 * own sentence, rather than written and then quietly ignored. The shell would
 * otherwise fall back to proot and the caller would believe docker was on. Refusals
 * use `invalid_args` because that is the kind the bridge has for "the request cannot
 * be honoured"; the detail carries the reason, which is the part that matters.
 *
 * ## Restart
 *
 * The setting is stored, not applied: a shell already open keeps its runtime, and the
 * next one uses the new one. `restartRequired` says so rather than the API restarting
 * the container behind the caller's back.
 *
 * No runtime permission.
 */
@VyzorixApi(
    tags = [
        ApiTags.DATA_PRIVATE,
        ApiTags.OP_WRITE,
        ApiTags.PROTECTION_NORMAL,
        ApiTags.VISIBILITY_PRIVATE,
    ],
)
object ContainerRuntimeSetApi : ApiHandler {

    const val NAME = "container_runtime_set"

    const val ARG_RUNTIME = "runtime"
    const val ARG_DOCKER = "docker"

    override fun handle(call: ApiCall): ApiOutcome {
        val context = call.context
        val store = RuntimeSettingsStore.forContext(context)
        val current = store.read()

        val runtimeArg = call.args[ARG_RUNTIME]
        val dockerArg = call.args[ARG_DOCKER]
        if (runtimeArg == null && dockerArg == null) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "nothing to change: pass $ARG_RUNTIME and/or $ARG_DOCKER",
            )
        }

        val runtime =
            if (runtimeArg == null) {
                current.runtime
            } else {
                ContainerRuntime.fromWire(runtimeArg)
                    ?: return ApiOutcome.fail(
                        BridgeErrorKind.INVALID_ARGS,
                        "unknown $ARG_RUNTIME '$runtimeArg'; expected one of " +
                            ContainerRuntime.entries.joinToString(", ") { it.wire },
                    )
            }

        val docker =
            if (dockerArg == null) {
                current.docker
            } else {
                parseBoolean(dockerArg)
                    ?: return ApiOutcome.fail(
                        BridgeErrorKind.INVALID_ARGS,
                        "$ARG_DOCKER must be true or false, not '$dockerArg'",
                    )
            }

        val requested = RuntimeSettings(runtime = runtime, docker = docker)

        // Refuse what the device cannot do, before writing anything.
        if (runtime == ContainerRuntime.RUNSC) {
            val availability = RuntimeProbe.check(context)
            if (!availability.available) {
                return ApiOutcome.fail(
                    BridgeErrorKind.INVALID_ARGS,
                    "cannot enable ${runtime.wire}: ${availability.reason}",
                )
            }
        }

        if (requested.docker && !runtime.supportsDocker) {
            return ApiOutcome.fail(
                BridgeErrorKind.INVALID_ARGS,
                "docker needs the ${ContainerRuntime.RUNSC.wire} runtime, which is the only one " +
                    "that can mount; pass $ARG_RUNTIME=${ContainerRuntime.RUNSC.wire} with " +
                    "$ARG_DOCKER=true",
            )
        }

        val written = store.write(requested)

        return ApiOutcome.ok(
            ContainerRuntimeApi
                .describe(call)
                .put("changed", written != current)
                // A shell that is already open keeps the runtime it started on.
                .put("restartRequired", written != current),
        )
    }

    /** Accepts the two spellings a JSON client and a shell client actually send. */
    private fun parseBoolean(value: String): Boolean? =
        when (value.trim().lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> null
        }
}
