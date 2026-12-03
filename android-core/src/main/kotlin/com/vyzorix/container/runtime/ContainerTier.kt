package com.vyzorix.container.runtime

import android.content.Context
import com.vyzorix.container.ContainerConfig
import com.vyzorix.container.TarGz
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * The opt-in container tier: Debian plus `docker.io`, `podman` and gVisor's `runsc`.
 *
 * It is a **separate rootfs**, not an addition to the core one, and it is installed
 * into app storage the same way the core rootfs is: fetched, checksum-verified and
 * extracted by the app itself.
 *
 * ## Why the app must do the extracting
 *
 * An app can only read a tree it owns. A rootfs unpacked by another uid — an `adb`
 * shell, a root helper, a test harness — is `EACCES` to the app even when the modes
 * look right, because Android's SELinux domain for app data is per-uid. Extracting in
 * the app gives the files the app's uid and label by construction.
 *
 * (Android's `tar` also refuses to create hardlinks in app storage, which only affects
 * multi-link files like `perl`; nothing the container runtime needs is a hardlink.)
 */
object ContainerTier {
    /** Where the tier is extracted, under `filesDir`. */
    const val DIR = "container-tier"

    /** Written last, so a partial extraction is never mistaken for an install. */
    private const val MARKER = ".installed"

    /** `podman`'s CLI, and the Docker API server. */
    private const val PODMAN = "usr/bin/podman"

    fun root(context: Context): File = File(context.filesDir, DIR)

    /** The `runsc` binary inside the tier. */
    fun runsc(context: Context): File =
        File(root(context), RunscLauncher.BINARY_IN_CONTAINER.trimStart('/'))

    fun marker(context: Context): File = File(root(context), MARKER)

    /**
     * True when a complete tier is present.
     *
     * The marker is written after extraction finishes and is removed before one
     * starts, so an interrupted install reads as "not installed" rather than as a tree
     * that is missing half its binaries.
     */
    fun isInstalled(context: Context): Boolean =
        marker(context).isFile &&
            runsc(context).canExecute() &&
            File(root(context), PODMAN).canExecute()

    /**
     * Extracts [source] into [root], verifying [expectedSha256], then configures it.
     *
     * The checksum is required: this archive comes off the network, and an unverified
     * userspace is an attacker's userspace — the same rule the core rootfs follows.
     *
     * @return true when a usable tier is present afterwards.
     */
    fun install(
        context: Context,
        source: InputStream,
        expectedSha256: String,
        dnsServers: List<String> = emptyList(),
    ): Boolean {
        if (expectedSha256.isEmpty()) {
            throw IOException("refusing to install the container tier with no checksum")
        }

        val root = root(context)
        // A half-extracted tree is not a state to run in, so the marker goes first and
        // the tree is removed rather than resumed.
        marker(context).delete()
        root.deleteRecursively()

        source.use { TarGz.extract(it, root, expectedSha256) }

        configure(root, dnsServers)
        marker(context).writeText(expectedSha256)

        return isInstalled(context)
    }

    /**
     * Fetches the tier from the release when this build is configured to, and installs
     * it. Returns false when the build has no URL or no checksum, which is a valid
     * state: the runtime then reports itself unavailable rather than half-working.
     */
    fun ensure(
        context: Context,
        config: ContainerConfig?,
        dnsServers: List<String> = emptyList(),
    ): Boolean {
        if (isInstalled(context)) {
            // Rewritten every time: DNS changes with the network, and a stale
            // resolv.conf is a container that cannot resolve anything.
            configure(root(context), dnsServers)

            return true
        }

        val source = config ?: return false
        val sha = source.containerTierSha256
        val base = source.baseUrl
        val abi = source.bundledAbi
        if (sha.isEmpty() || base.isEmpty() || abi.isEmpty()) {
            return false
        }

        val url = "$base/debian-container-$abi.tar.gz"

        return source.open(url).use { install(context, it, sha, dnsServers) }
    }

    /**
     * The two files the tier needs before it can run containers.
     *
     *  * `etc/resolv.conf` — the shipped one points at `[::1]`, so `podman pull`
     *    cannot resolve the registry. Written from the device's own servers, falling
     *    back to public resolvers, the same rule the proot container follows.
     *  * `etc/containers/containers.conf` — `default_network = "host"`. podman's
     *    default CNI network wants iptables, which the sandbox does not provide, so
     *    the first `podman run` otherwise fails with "could not get iptables version".
     *    Host networking is what works, and making it the default means a user does
     *    not have to know that.
     */
    fun configure(
        root: File,
        dnsServers: List<String>,
    ) {
        val resolv = File(root, "etc/resolv.conf")
        resolv.parentFile?.mkdirs()
        runCatching { resolv.writeText(resolvConf(dnsServers)) }

        val conf = File(root, "etc/containers/containers.conf")
        conf.parentFile?.mkdirs()
        runCatching { conf.writeText(containersConf()) }
    }

    /** The `resolv.conf` body. Split out so a test can assert it without a device. */
    fun resolvConf(dnsServers: List<String>): String =
        buildString {
            append("# Written by Vyzorix: the device's DNS servers for the container.\n")
            val servers = dnsServers.filter { it.isNotBlank() }
            if (servers.isEmpty()) {
                append("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
            } else {
                for (server in servers) {
                    append("nameserver ").append(server).append('\n')
                }
            }
        }

    /** The `containers.conf` body. */
    fun containersConf(): String =
        """
        # Written by Vyzorix.
        #
        # Host networking is the default because podman's CNI network needs iptables,
        # which the gVisor sandbox does not provide. A container that wants isolation
        # can still ask for it explicitly.
        [containers]
        default_network = "host"
        """.trimIndent() + "\n"
}
