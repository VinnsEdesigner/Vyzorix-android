package com.vyzorix.bridge.apis

import android.provider.Settings
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiHandler
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.ApiTags
import com.vyzorix.bridge.VyzorixApi
import com.vyzorix.container.runtime.AdbShellProvisioner
import org.json.JSONObject

/**
 * The wireless-debugging shell: is it on, and what is the provisioning doing.
 *
 * Read-only. `adb_shell_set` is the write half: it takes the pairing code once and
 * drives pair → connect → verify in the background.
 *
 * The shell is tier 2: `adb shell` runs as uid 2000, which reaches `pm`, `am`,
 * `dumpsys`, the full logcat and the platform's shell tools, but not `/data` or the
 * app's private tree. Root remains tier 3.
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
object AdbShellApi : ApiHandler {
    const val NAME = "adb_shell"

    override fun handle(call: ApiCall): ApiOutcome = ApiOutcome.ok(describe(call))

    fun describe(call: ApiCall): JSONObject {
        val context = call.context
        val status = AdbShellProvisioner.status(context)
        val wirelessOn =
            Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) != 0

        return JSONObject()
            .put("wirelessDebuggingEnabled", wirelessOn)
            .put("ready", status.state == AdbShellProvisioner.State.READY)
            .put("tier", AdbShellProvisioner.tierHint(context))
            // The provisioning state machine, the same shape container_runtime uses.
            .put("provisioning", status.toJson())
            .put("serial", status.serial)
            .put("host", status.host)
    }
}
