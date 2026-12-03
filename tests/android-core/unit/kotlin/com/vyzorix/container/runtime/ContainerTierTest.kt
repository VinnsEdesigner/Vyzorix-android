package com.vyzorix.container.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The tier is the rootfs the gVisor runtime runs on, and three of its files decide
 * whether containers work at all: the marker, `resolv.conf`, and `containers.conf`.
 */
@RunWith(RobolectricTestRunner::class)
class ContainerTierTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `nothing is installed before the marker exists`() {
        assertFalse(ContainerTier.isInstalled(context))
    }

    @Test
    fun `a marker alone is not an install`() {
        // A marker without the binaries would otherwise read as "ready" and the sandbox
        // would fail at exec time instead of the runtime reporting itself unavailable.
        ContainerTier.marker(context).parentFile?.mkdirs()
        ContainerTier.marker(context).writeText("deadbeef")

        assertFalse(ContainerTier.isInstalled(context))
    }

    @Test
    fun `resolv_conf names the device's servers, and falls back when there are none`() {
        val withServers = ContainerTier.resolvConf(listOf("10.0.2.3", "1.1.1.1"))
        assertTrue(withServers, withServers.contains("nameserver 10.0.2.3"))
        assertTrue(withServers, withServers.contains("nameserver 1.1.1.1"))

        // The shipped file points at [::1]; an empty list must still produce something
        // that resolves, or podman cannot reach a registry.
        val empty = ContainerTier.resolvConf(emptyList())
        assertTrue(empty, empty.contains("nameserver 8.8.8.8"))
        assertTrue(empty, empty.contains("nameserver 1.1.1.1"))
    }

    @Test
    fun `containers_conf defaults the inner container to host networking`() {
        val conf = ContainerTier.containersConf()

        // podman's CNI network wants iptables, which the sandbox does not provide.
        assertTrue(conf, conf.contains("[containers]"))
        assertTrue(conf, conf.contains("default_network = \"host\""))
    }

    @Test
    fun `configure writes both files into the tier`() {
        val root = File(context.filesDir, "tier-under-test")

        ContainerTier.configure(root, listOf("10.0.2.3"))

        assertTrue(File(root, "etc/resolv.conf").readText().contains("nameserver 10.0.2.3"))
        assertTrue(
            File(root, "etc/containers/containers.conf")
                .readText()
                .contains("default_network = \"host\""),
        )
    }

    @Test
    fun `the tier lives under filesDir so the app owns what it extracts`() {
        assertTrue(ContainerTier.root(context).absolutePath.startsWith(context.filesDir.path))
        assertTrue(
            ContainerTier
                .runsc(context)
                .absolutePath
                .startsWith(ContainerTier.root(context).absolutePath),
        )
    }
}
