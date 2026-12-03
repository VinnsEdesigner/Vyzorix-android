package com.vyzorix.container.runtime

import android.content.Context
import android.util.Log
import com.vyzorix.container.ProotLauncher
import com.vyzorix.container.TarGz
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Installs the wireless-debugging `adb` client on demand.
 *
 * ## Why it is an asset
 *
 * Android ships `adbd`, not `adb`. The client is a Linux binary linked against
 * glibc and Android's own `libbase`/`libcrypto`, so it cannot run as an app process;
 * it runs **inside the container**, which is where the pairing flow drives it.
 *
 * ## Where it lands
 *
 * The overlay's `/usr/local`, not the rootfs: `/usr/local` is a bind target of the
 * overlay, so a rootfs replacement leaves the client (and its `~/.android` keys,
 * which live in the overlay's `/root`) in place. The asset's layout is
 * `lib/vyzorix/adb/bin/adb` + `lib/vyzorix/adb/lib/` (all libraries), which is what the
 * `adbwireless` wrapper beside it expects.
 *
 * A fetched archive is verified against the build's SHA-256; an empty checksum
 * disables the asset rather than fetching it unverified.
 */
class AdbShellInstaller(
    private val context: Context,
    private val download: ((url: String) -> InputStream)? = null,
    private val baseUrl: String = "",
    private val abi: String = "",
    private val sha256: String = "",
) {
    /** True when the client is installed for this build. */
    fun isInstalled(): Boolean =
        adbBinary().canExecute() && marker().readTextOrNull() == "$abi:$sha256"

    /** Installs the client if needed. Throws [IOException] on a failed fetch. */
    fun ensureInstalled(): Boolean {
        if (isInstalled()) return true

        val fetcher = download ?: fail("no download configured for the adb asset")
        if (baseUrl.isEmpty() || abi.isEmpty()) {
            fail("no adb download configured for ABI '$abi'")
        }
        if (sha256.isEmpty()) {
            fail("the adb asset is not configured with a checksum")
        }

        val target = File(ProotLauncher.overlay(context), OVERLAY_SUB_DIR)
        if (!target.isDirectory && !target.mkdirs()) {
            fail("could not create ${target.absolutePath}")
        }

        marker().delete()
        val url = "$baseUrl/adb-$abi.tar.gz"
        Log.i(TAG, "fetching $url")
        fetcher(url).use { TarGz.extract(it, target, sha256) }

        if (!adbBinary().canExecute()) {
            fail("$ADB_IN_CONTAINER is missing after extracting the archive")
        }

        marker().writeText("$abi:$sha256")
        Log.i(TAG, "adb client installed")

        return true
    }

    /** The host path of the client (what a test can stat). */
    fun adbBinary(): File =
        File(File(ProotLauncher.overlay(context), OVERLAY_SUB_DIR), ADB_IN_CONTAINER)

    private fun marker(): File = File(context.filesDir, MARKER)

    private fun fail(message: String): Nothing = throw IOException(message)

    private fun File.readTextOrNull(): String? = if (isFile) readText().trim() else null

    companion object {
        private const val TAG = "AdbShell"

        /** The overlay subdirectory the asset's `lib/` sits under. */
        const val OVERLAY_SUB_DIR = "usr-local"

        /** The wrapper the container calls: sets LD_LIBRARY_PATH, wraps pair/connect. */
        const val ADB_IN_CONTAINER = "lib/vyzorix/adb/bin/adbwireless"

        /** The client itself, for commands the wrapper does not cover (mdns, shell). */
        const val ADB_BIN_IN_CONTAINER = "lib/vyzorix/adb/bin/adb"

        /** Where the asset's libraries live, relative to the container's root. */
        const val ADB_LIB_IN_CONTAINER = "/usr/local/lib/vyzorix/adb/lib"

        const val MARKER = "adb.installed"
    }
}
