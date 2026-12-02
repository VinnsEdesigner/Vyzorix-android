package com.vyzorix.container.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.container.ProotLauncher
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The command line and the OCI spec are the contract with gVisor.
 *
 * Every assertion here corresponds to a failure measured on an Android 13 emulator:
 * a missing flag did not fail fast, it produced a sandbox that started and then
 * exited with a message about something else.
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
    fun `runsc runs natively, on the ptrace platform, with host networking`() {
        val request = RunscLauncher.loginShellRequest(context, token = "t0ken")
        val binary = RunscLauncher.binary(context).absolutePath

        // No proot: runsc is a static binary and Android execs it directly. Wrapping it
        // would put a second syscall interceptor under the one doing the intercepting.
        assertEquals(binary, request.executable)
        assertEquals(binary, request.arguments.first())
        assertFalse(request.arguments.contains("-r"))
        assertTrue(request.environment.isEmpty())

        val args = request.arguments
        assertTrue(args.toString(), args.contains("--platform=ptrace"))
        assertTrue(args.toString(), args.contains("--network=host"))
        // Android has no /dev/cpuset/<id>/cpuset.cpus; without this the boot fails.
        assertTrue(args.toString(), args.contains("--ignore-cgroups"))
        assertTrue(
            args.toString(),
            args.contains("--root=" + RunscLauncher.stateDir(context).absolutePath),
        )
        assertTrue(
            args.toString(),
            args.contains("--bundle=" + RunscLauncher.bundleDir(context).absolutePath),
        )
        assertTrue(args.toString(), args.contains(RunscLauncher.SHELL_CONTAINER_ID))
    }

    @Test
    fun `an unprivileged run passes the non-root flag, a rooted one does not`() {
        // Stock Android is the unprivileged case: no capabilities, no user namespaces.
        val unprivileged = RunscLauncher.runscArgs(context, "c", unprivileged = true)
        assertTrue(unprivileged.toString(), unprivileged.contains("--TESTONLY-unsafe-nonroot"))

        val rooted = RunscLauncher.runscArgs(context, "c", unprivileged = false)
        assertFalse(rooted.toString(), rooted.contains("--TESTONLY-unsafe-nonroot"))
    }

    @Test
    fun `the bridge token is in the sandbox environment, never in argv`() {
        val request = RunscLauncher.loginShellRequest(context, token = "secret-token")

        assertFalse(request.arguments.any { it.contains("secret-token") })
        assertTrue("nothing is passed in the outer environment", request.environment.isEmpty())
        val env = bundleSpec().getJSONObject("process").getJSONArray("env").toString()
        assertTrue(env, env.contains("VYZORIX_BRIDGE_TOKEN=secret-token"))
    }

    @Test
    fun `the spec does not mount over tmp, where the bridge socket lives`() {
        val spec = RunscLauncher.ociSpec("/rootfs", listOf("/bin/bash"), emptyList(), "/root")
        val destinations = mountDestinations(spec)

        assertFalse(destinations.toString(), destinations.contains("/tmp"))
        assertTrue(destinations.toString(), destinations.contains("/proc"))
        assertTrue(destinations.toString(), destinations.contains("/dev/pts"))
        assertTrue(destinations.toString(), destinations.contains("/dev/shm"))
    }

    @Test
    fun `the spec mounts a cgroup, which dockerd requires`() {
        val spec = RunscLauncher.ociSpec("/rootfs", listOf("/bin/sh"), emptyList(), "/")
        val destinations = mountDestinations(spec)

        // Without this dockerd exits with "Devices cgroup isn't mounted".
        assertTrue(destinations.toString(), destinations.contains("/sys/fs/cgroup"))
    }

    @Test
    fun `the sandbox is rooted at the debian tree and names no pid or network namespace`() {
        val rootfs = ProotLauncher.rootfs(context).absolutePath
        RunscLauncher.loginShellRequest(context, token = "t")
        val spec = bundleSpec()

        assertEquals(rootfs, spec.getJSONObject("root").getString("path"))

        val namespaces = spec.getJSONObject("linux").getJSONArray("namespaces")
        val types =
            (0 until namespaces.length()).map {
                namespaces
                    .getJSONObject(
                        it,
                    ).getString("type")
            }
        // Android has neither PID_NS nor USER_NS, and host networking means no netns.
        assertFalse(types.toString(), types.contains("pid"))
        assertFalse(types.toString(), types.contains("network"))
        assertFalse(types.toString(), types.contains("user"))
        assertTrue(types.toString(), types.contains("mount"))
    }

    @Test
    fun `the capability set includes the ones runc and dockerd cannot start without`() {
        val spec = RunscLauncher.ociSpec("/rootfs", listOf("/bin/sh"), emptyList(), "/")
        val caps = spec.getJSONObject("process").getJSONObject("capabilities")

        for (kind in listOf("bounding", "effective", "permitted", "inheritable", "ambient")) {
            val set = caps.getJSONArray(kind).toString()
            // CAP_SYS_RESOURCE: runc raises NPROC/NOFILE on start and gVisor refuses
            // without it — "error setting rlimit type 6: operation not permitted".
            assertTrue("$kind must carry CAP_SYS_RESOURCE: $set", set.contains("CAP_SYS_RESOURCE"))
            assertTrue("$kind must carry CAP_SYS_ADMIN: $set", set.contains("CAP_SYS_ADMIN"))
            assertTrue("$kind must carry CAP_CHOWN: $set", set.contains("CAP_CHOWN"))
        }
    }

    @Test
    fun `the engine is podman serving the Docker API, not dockerd`() {
        val args = RunscLauncher.engineArgs()

        // dockerd cannot unpack layers in this sandbox (its helper needs a chroot and
        // an unshare the sandbox refuses), so the Docker API is served by podman and
        // the `docker` CLI keeps working.
        assertEquals(RunscLauncher.PODMAN_IN_CONTAINER, args.first())
        assertTrue(args.toString(), args.contains("system"))
        assertTrue(args.toString(), args.contains("service"))
        assertTrue(
            args.toString(),
            args.contains("unix:///var/run/docker.sock"),
        )
        assertTrue(args.toString(), args.contains("--storage-driver=vfs"))
    }

    @Test
    fun `the engine starts before the shell, in the same process`() {
        val process = RunscLauncher.shellProcess(tmuxSession = null, docker = true)

        assertEquals(listOf("/bin/sh", "-c"), process.take(2))
        val script = process.last()
        assertTrue(script, script.contains(RunscLauncher.PODMAN_IN_CONTAINER))
        assertTrue("the daemon must be backgrounded", script.contains("&"))
        assertTrue("the shell must replace sh", script.contains("exec"))
        assertTrue(script.indexOf("podman") < script.indexOf("exec"))
        assertTrue(script, script.endsWith("/bin/bash --login"))
    }

    @Test
    fun `without docker the sandbox runs the shell directly`() {
        assertEquals(listOf("/bin/bash", "--login"), RunscLauncher.shellProcess(null, false))
    }

    @Test
    fun `the bundle and state live in app storage, not the container's view`() {
        RunscLauncher.loginShellRequest(context, token = "t")

        val bundle = RunscLauncher.bundleDir(context)
        assertTrue(File(bundle, "config.json").isFile)
        // runsc is native, so it needs ordinary writable paths; the overlay is for the
        // container's own filesystem.
        assertTrue(bundle.absolutePath, bundle.absolutePath.startsWith(context.filesDir.path))
        assertTrue(
            RunscLauncher
                .stateDir(context)
                .absolutePath
                .startsWith(context.filesDir.path),
        )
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
