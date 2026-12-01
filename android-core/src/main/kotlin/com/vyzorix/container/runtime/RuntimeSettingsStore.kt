package com.vyzorix.container.runtime

import android.content.Context
import java.io.File
import org.json.JSONObject

/**
 * The runtime choice, on disk.
 *
 * ## Why a file and not SharedPreferences
 *
 * Everything else this app persists is a file under `filesDir` (the layer-3 marker,
 * the install markers), and those are readable from a shell inside the container for
 * diagnosis. A preference blob is not. The choice also has to survive an app update
 * the same way the rootfs does, which a file in app storage does.
 *
 * ## Failure policy
 *
 * Reads never throw and never guess: an unreadable, truncated or unknown file is the
 * **default**, because the default (`proot`) is the only setting guaranteed to work
 * on every device. A corrupt file that resolved to `runsc` would leave a device with
 * no shell and no obvious reason.
 *
 * Writes are atomic: the new file is written beside the old one and renamed over it,
 * so a crash mid-write leaves the previous choice intact rather than a half file that
 * the next read would discard.
 */
class RuntimeSettingsStore(
    private val dir: File,
) {
    fun file(): File = File(dir, FILE_NAME)

    /** The stored settings, or the default when there is nothing usable to read. */
    fun read(): RuntimeSettings {
        val text = runCatching { file().readText() }.getOrNull() ?: return RuntimeSettings()

        return parse(text)
    }

    /** Writes [settings], replacing the previous file atomically. */
    fun write(settings: RuntimeSettings): RuntimeSettings {
        dir.mkdirs()
        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.writeText(render(settings))
        check(tmp.renameTo(file())) { "could not replace ${file().absolutePath}" }

        return settings
    }

    companion object {
        const val FILE_NAME = "container-runtime.json"

        /** Where the file lives under `filesDir`. Named so the doc can point at it. */
        const val DIR_NAME = "runtime"

        private const val KEY_RUNTIME = "runtime"
        private const val KEY_DOCKER = "docker"

        fun forContext(context: Context): RuntimeSettingsStore =
            RuntimeSettingsStore(File(context.filesDir, DIR_NAME))

        /**
         * Parses [text], falling back to the default on anything unexpected.
         *
         * An unknown runtime name is treated as corruption rather than as a request
         * for the default: a server that sends `runtime = gvisor` (the product's old
         * name) must not look like it succeeded.
         */
        fun parse(text: String): RuntimeSettings {
            val json = runCatching { JSONObject(text) }.getOrNull() ?: return RuntimeSettings()
            val runtime =
                ContainerRuntime.fromWire(json.optString(KEY_RUNTIME, ""))
                    ?: return RuntimeSettings()

            return RuntimeSettings(runtime = runtime, docker = json.optBoolean(KEY_DOCKER, false))
        }

        fun render(settings: RuntimeSettings): String =
            JSONObject()
                .put(KEY_RUNTIME, settings.runtime.wire)
                .put(KEY_DOCKER, settings.docker)
                .toString(2)
    }
}
