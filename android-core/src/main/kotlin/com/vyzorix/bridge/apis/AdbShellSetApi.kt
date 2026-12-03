package com.vyzorix.bridge.apis

import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.container.runtime.AdbShellProvisioner

/**
 * Switches the wireless-debugging shell on or off.
 *
 * ## Args
 *
 *  * `enabled` — `true` or `false`.
 *  * `code` — the 6-digit pairing code from the Settings dialog. Required the first
 *    time; a re-enable reuses the pairing key already in the container.
 *  * `host` — optional `ip` or `ip:port`, when mDNS cannot find the service.
 *
 * The pairing **port** is discovered over mDNS, so the user only types the code.
 * The call returns immediately and `adb_shell` reports the step, exactly like the
 * docker toggle.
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
object AdbShellSetApi : ApiHandler {
    const val NAME = "adb_shell_set"

    const val ARG_ENABLED = "enabled"
    const val ARG_CODE = "code"
    const val ARG_HOST = "host"

    override fun handle(call: ApiCall): ApiOutcome {
        val enabled =
            when (call.args[ARG_ENABLED]?.trim()?.lowercase()) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                null -> {
                    return ApiOutcome.fail(
                        BridgeErrorKind.INVALID_ARGS,
                        "nothing to change: pass $ARG_ENABLED=true|false",
                    )
                }
                else -> {
                    return ApiOutcome.fail(
                        BridgeErrorKind.INVALID_ARGS,
                        "$ARG_ENABLED must be true or false",
                    )
                }
            }

        if (!enabled) {
            AdbShellProvisioner.disable(call.context)

            return ApiOutcome.ok(AdbShellApi.describe(call).put("changed", true))
        }

        AdbShellProvisioner.startEnable(
            context = call.context,
            code = call.args[ARG_CODE].orEmpty().trim(),
            host = call.args[ARG_HOST].orEmpty().trim(),
        )

        return ApiOutcome.ok(
            AdbShellApi
                .describe(call)
                .put("changed", true)
                .put("provisioningStarted", true),
        )
    }
}
