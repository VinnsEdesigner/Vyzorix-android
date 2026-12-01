package com.vyzorix.container.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The command line and the OCI spec are the contract with gVisor: a flag in the wrong
 * place is a sandbox that starts without the bridge socket, or one that tries to manage
 * the host's network. Both are asserted here rather than discovered on a device.
 */
@RunWith(RobolectricTestRunner::class)
class RunscLauncherTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun bundleSpec(): JSONObject =
        JSONObject(File(RunscLauncher.bundleDir(context), "config.json").readText())

    private fun mountDestinations(spec: JSONObject): List<String> {
        val mounts = spec.getJSONArray("mounts")

        return (0 until mounts.length()).map { mounts.getJSONObject(it).getString("destination") }
    }

    @Test
    fun `runsc runs inside proot, on the ptrace platform, with host networking`() {
        val request = RunscLauncher.loginShellRequest(context, token = "t0ken")
        val args = request.arguments

        // proot must come first: runsc is a glibc binary that needs the Debian tree.
        assertTrue(request.executable, request.executable.endsWith("libproot.so"))
        assertTrue(args.contains(RunscLauncher.BINARY_IN_CONTAINER))
        assertTrue(args.contains("--platform=ptrace"))
        assertTrue(args.contains("--network=host"))
        assertTrue(args.contains("--root=${RunscLauncher.STATE_IN_CONTAINER}"))
        assertTrue(args.contains("--bundle=${RunscLauncher.BUNDLE_IN_CONTAINER}"))
        assertTrue(args.contains(RunscLauncher.SHELL_CONTAINER_ID))
        assertTrue(
            "proot's rootfs must be set before runsc is named",
            args.indexOf("-r") < args.indexOf(RunscLauncher.BINARY_IN_CONTAINER),
        )
    }

    @Test
    fun `the bridge token is in the sandbox environment, never in argv`() {
        val request = RunscLauncher.loginShellRequest(context, token = "secret-token")

        assertFalse(request.arguments.any { it.contains("secret-token") })
        assertFalse(
            "the token must not ride in the environment runsc itself is started with",
            request.environment.any { it.contains("secret-token") },
        )
        val env = bundleSpec().getJSONObject("process").getJSONArray("env").toString()
        assertTrue(env, env.contains("VYZORIX_BRIDGE_TOKEN=secret-token"))
    }

    @Test
    fun `the spec does not mount over tmp, where the bridge socket lives`() {
        val spec = RunscLauncher.ociSpec(listOf("/bin/bash"), emptyList(), "/root")
        val destinations = mountDestinations(spec)

        // A tmpfs on /tmp would hide /tmp/android.sock and every API call from inside
        // the container would fail with ENOENT.
        assertFalse(destinations.toString(), destinations.contains("/tmp"))
        assertTrue(destinations.toString(), destinations.contains("/proc"))
        assertTrue(destinations.toString(), destinations.contains("/dev/pts"))
        assertTrue(destinations.toString(), destinations.contains("/dev/shm"))
    }

    @Test
    fun `the sandbox root is the debian tree rather than a copy of it`() {
        val spec = RunscLauncher.ociSpec(listOf("/bin/bash"), emptyList(), "/root")

        assertEquals("/", spec.getJSONObject("root").getString("path"))
        assertEquals("/root", spec.getJSONObject("process").getString("cwd"))
        assertTrue(spec.getJSONObject("process").getBoolean("terminal"))
    }

    @Test
    fun `the spec declares no network namespace, because runsc joins the host's`() {
        val spec = RunscLauncher.ociSpec(listOf("/bin/bash"), emptyList(), "/root")
        val namespaces = spec.getJSONObject("linux").getJSONArray("namespaces")
        val types =
            (0 until namespaces.length()).map {
                namespaces
                    .getJSONObject(
                        it,
                    ).getString("type")
            }

        assertFalse(types.toString(), types.contains("network"))
        assertTrue(types.toString(), types.contains("pid"))
    }

    @Test
    fun `docker refuses the host features the sandbox does not have`() {
        val args = RunscLauncher.dockerArgs()

        assertTrue(args.toString(), args.contains("--storage-driver=vfs"))
        assertTrue(args.toString(), args.contains("--iptables=false"))
        assertTrue(args.toString(), args.contains("--ip6tables=false"))
        assertTrue(args.toString(), args.contains("--bridge=none"))
        assertTrue(args.toString(), args.contains("--ip-forward=false"))
    }

    @Test
    fun `docker starts before the shell, in the same process`() {
        val process = RunscLauncher.shellProcess(tmuxSession = null, docker = true)

        assertEquals(listOf("/bin/sh", "-c"), process.take(2))
        val script = process.last()
        assertTrue(script, script.contains(RunscLauncher.DOCKERD_IN_CONTAINER))
        assertTrue("the daemon must be backgrounded", script.contains("&"))
        assertTrue("the shell must replace sh", script.contains("exec"))
        assertTrue(script.indexOf("dockerd") < script.indexOf("exec"))
        assertTrue(script, script.endsWith("/bin/bash --login"))
    }

    @Test
    fun `without docker the sandbox runs the shell directly`() {
        assertEquals(listOf("/bin/bash", "--login"), RunscLauncher.shellProcess(null, false))
    }

    @Test
    fun `the bundle is written where the container can already see it`() {
        RunscLauncher.loginShellRequest(context, token = "t")

        val bundle = RunscLauncher.bundleDir(context)
        assertTrue(File(bundle, "config.json").isFile)
        // Under the overlay, which is already bound to /opt: no new bind, no new path.
        assertTrue(bundle.absolutePath, bundle.absolutePath.contains("overlay"))
    }

    @Test
    fun `docker's environment points the cli at the sandbox socket`() {
        val env = RunscLauncher.innerEnv("t", identityJson = null, docker = true, tmux = false)

        assertTrue(env.toString(), env.contains("DOCKER_HOST=unix:///var/run/docker.sock"))
        assertFalse(
            "no DOCKER_HOST when docker is off",
            RunscLauncher
                .innerEnv("t", null, docker = false, tmux = false)
                .toString()
                .contains("DOCKER_HOST"),
        )
    }
}
