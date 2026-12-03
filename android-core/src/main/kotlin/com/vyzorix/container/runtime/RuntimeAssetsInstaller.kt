package com.vyzorix.container.runtime

import android.content.Context
import android.util.Log
import com.vyzorix.container.ProotLauncher
import com.vyzorix.container.TarGz
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Installs the runtime's two optional pieces on demand: gVisor's `runsc` and the
 * docker-compatible engine.
 *
 * ## Why they are not in the APK
 *
 * `runsc` is ~48 MB with its sidecars and the engine is ~40 MB compressed; neither
 * is used by a device that only ever opens a shell. Bundling them would put ~90 MB
 * into every APK for a feature most devices never enable, so they are published as
 * separate release assets and fetched when the runtime is switched on.
 *
 * ## What each asset is
 *
 * - `runsc-<abi>.tar.gz` — `runsc`, `gvisor-bin/gvisor_sentry` and the three small
 *   sidecars, laid out at `/usr/lib/vyzorix/runsc`, which is where
 *   [RunscLauncher.binary] looks.
 * - `docker-<abi>.tar.gz` — the `docker` CLI, `podman` (which serves the Docker
 *   API), `runc`, `conmon` and the containers-common configuration, laid out at the
 *   rootfs's `/` so it layers over any core tier.
 *
 * Both extract into the existing rootfs. They are additive: a rootfs replacement
 * removes them, and the next provisioning installs them again.
 *
 * ## Verification
 *
 * A fetched archive is bytes off the network, so an expected SHA-256 is required.
 * An empty checksum disables the asset rather than fetching it unverified — the
 * same rule the rootfs tiers follow.
 *
 * ## Idempotence
 *
 * A marker per asset records `abi:sha256`. An unchanged asset is a no-op; a rebuilt
 * one (new checksum) reinstalls. The binary probe is also checked, so a marker left
 * behind by a deleted rootfs does not claim the asset is there.
 */
class RuntimeAssetsInstaller(
    private val context: Context,
    /** Fetches a URL as a stream. Null disables downloads. */
    private val download: ((url: String) -> InputStream)? = null,
    /** Where the assets are published. */
    private val baseUrl: String = "",
    /** This device's ABI, so the right archive is fetched. */
    private val abi: String = "",
    /** SHA-256 `runsc-<abi>.tar.gz` must match. Empty disables the asset. */
    private val runscSha256: String = "",
    /** SHA-256 `docker-<abi>.tar.gz` must match. Empty disables the asset. */
    private val dockerSha256: String = "",
) {
    /** True when gVisor's runtime is installed and runnable. */
    fun isRunscInstalled(): Boolean =
        runscBinary().let { it.isFile && it.canExecute() } &&
            marker(RUNSC_MARKER).readTextOrNull() == key(runscSha256)

    /** True when the docker CLI and its engine are installed. */
    fun isDockerInstalled(): Boolean =
        dockerBinary().let { it.isFile && it.canExecute() } &&
            podmanBinary().let { it.isFile && it.canExecute() } &&
            marker(DOCKER_MARKER).readTextOrNull() == key(dockerSha256)

    /**
     * Installs `runsc` if it is not already there. Returns whether it is present.
     *
     * Throws [IOException] on a failed download or extraction: the caller is a
     * provisioning step that must report *why* it stopped, not swallow it.
     */
    fun ensureRunsc(): Boolean {
        if (isRunscInstalled()) return true
        install("runsc", RUNSC_MARKER, runscSha256)
        if (!runscBinary().canExecute()) {
            throw IOException(
                "$RUNSC_PATH is missing or not executable after extracting the archive",
            )
        }

        return true
    }

    /** Installs the docker CLI and engine if they are not already there. */
    fun ensureDocker(): Boolean {
        if (isDockerInstalled()) return true
        install("docker", DOCKER_MARKER, dockerSha256)
        if (!dockerBinary().canExecute() || !podmanBinary().canExecute()) {
            throw IOException(
                "docker/podman are missing or not executable after extracting the archive",
            )
        }

        return true
    }

    /** The `runsc` the launcher executes. */
    fun runscBinary(): File = File(ProotLauncher.rootfs(context), RUNSC_PATH)

    /** The docker CLI the container calls. */
    fun dockerBinary(): File = File(ProotLauncher.rootfs(context), DOCKER_PATH)

    /** podman, which serves the Docker API. */
    fun podmanBinary(): File = File(ProotLauncher.rootfs(context), PODMAN_PATH)

    private fun install(
        name: String,
        markerName: String,
        sha256: String,
    ) {
        val fetcher = download ?: throw IOException("no download configured for the $name asset")
        if (baseUrl.isEmpty() || abi.isEmpty()) {
            throw IOException("no $name download configured for ABI '$abi'")
        }
        if (sha256.isEmpty()) {
            // Refusing is the point: an unverified archive is arbitrary code in the
            // container's root.
            throw IOException("the $name asset is not configured with a checksum")
        }

        val rootfs = ProotLauncher.rootfs(context)
        if (!rootfs.isDirectory) {
            throw IOException("the rootfs is not installed at ${rootfs.absolutePath}")
        }

        // A stale marker from a failed extraction must not survive the retry.
        marker(markerName).delete()

        val url = "$baseUrl/$name-$abi.tar.gz"
        Log.i(TAG, "fetching $url")

        fetcher(url).use { TarGz.extract(it, rootfs, sha256) }

        val markerFile = marker(markerName)
        markerFile.parentFile?.mkdirs()
        markerFile.writeText(key(sha256))

        Log.i(TAG, "$name asset installed")
    }

    private fun key(sha256: String): String = "$abi:$sha256"

    private fun marker(name: String): File = File(context.filesDir, name)

    private fun File.readTextOrNull(): String? = if (isFile) readText().trim() else null

    companion object {
        private const val TAG = "RuntimeAssets"

        /** Where the runsc asset lands, relative to the rootfs. */
        const val RUNSC_PATH = "usr/lib/vyzorix/runsc/runsc"

        /** The docker CLI and the engine, relative to the rootfs. */
        const val DOCKER_PATH = "usr/bin/docker"
        const val PODMAN_PATH = "usr/bin/podman"

        /** Markers under `filesDir`, so a rootfs replacement invalidates them. */
        const val RUNSC_MARKER = "runsc.installed"
        const val DOCKER_MARKER = "docker.installed"
    }
}
