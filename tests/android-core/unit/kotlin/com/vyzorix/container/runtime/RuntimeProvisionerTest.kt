package com.vyzorix.container.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.container.ContainerConfig
import com.vyzorix.container.ProotLauncher
import com.vyzorix.service.RootfsBootstrap
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Provisioning docker is a sequence with a persisted status: install the userspace,
 * gVisor, the engine, then write the setting.
 *
 * The two things that matter are the order (the setting last, so a failure never
 * leaves a device configured for a runtime it cannot start) and the status a caller
 * polls.
 */
@RunWith(RobolectricTestRunner::class)
class RuntimeProvisionerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val runscArchive: ByteArray =
        tarGz(mapOf("usr/lib/vyzorix/runsc/runsc" to "#!/bin/sh\n"))
    private val dockerArchive: ByteArray =
        tarGz(
            mapOf(
                "usr/bin/docker" to "#!/bin/sh\n",
                "usr/bin/podman" to "#!/bin/sh\n",
            ),
        )

    @After
    fun cleanUp() {
        ProotLauncher.rootfs(context).deleteRecursively()
        File(context.filesDir, "runtime").deleteRecursively()
        val markers =
            listOf(RuntimeAssetsInstaller.RUNSC_MARKER, RuntimeAssetsInstaller.DOCKER_MARKER)
        for (name in markers) {
            File(context.filesDir, name).delete()
        }
        ContainerConfig.install(null)
        RuntimeProvisioner.ensureRootfs = {
            RootfsBootstrap.ensureInstalled(it)
        }
    }

    private fun installConfig(runscSha: String = sha256(runscArchive)) {
        ContainerConfig.install(
            ContainerConfig(
                bundledAbi = "arm64",
                sha256 = "",
                extendedSha256 = "",
                baseUrl = "https://example.invalid/releases/latest/download",
                runscSha256 = runscSha,
                dockerSha256 = sha256(dockerArchive),
                open = { url ->
                    when {
                        url.endsWith("runsc-arm64.tar.gz") -> ByteArrayInputStream(runscArchive)
                        url.endsWith("docker-arm64.tar.gz") -> ByteArrayInputStream(dockerArchive)
                        else -> throw java.io.IOException("unexpected url $url")
                    }
                },
            ),
        )
    }

    @Test
    fun `enabling installs every piece and writes the setting last`() {
        installRootfs()
        installConfig()
        RuntimeProvisioner.ensureRootfs = { true }

        val status = RuntimeProvisioner.enableBlocking(context)

        assertEquals(RuntimeProvisioner.State.READY, status.state)
        assertEquals(listOf("rootfs", "runsc", "docker", "settings"), status.done)
        assertTrue(RuntimeProvisioner.assetsInstaller(context).isRunscInstalled())
        assertTrue(RuntimeProvisioner.assetsInstaller(context).isDockerInstalled())

        val saved = RuntimeSettingsStore.forContext(context).read()
        assertEquals(ContainerRuntime.RUNSC, saved.runtime)
        assertTrue(saved.docker)
    }

    @Test
    fun `a failed asset install leaves the setting untouched`() {
        installRootfs()
        // No checksum for runsc: the asset is refused, so the run must stop at that
        // step and never write "runsc + docker" into the settings.
        installConfig(runscSha = "")
        RuntimeProvisioner.ensureRootfs = { true }

        val status = RuntimeProvisioner.enableBlocking(context)

        assertEquals(RuntimeProvisioner.State.FAILED, status.state)
        assertEquals("runsc", status.step)
        assertFalse(status.error.isEmpty())
        assertFalse(RuntimeSettingsStore.forContext(context).read().docker)
    }

    @Test
    fun `the status survives as a file the API can poll`() {
        installRootfs()
        installConfig()
        RuntimeProvisioner.ensureRootfs = { true }

        RuntimeProvisioner.enableBlocking(context)

        val reloaded = RuntimeProvisioner.status(context)
        assertEquals(RuntimeProvisioner.State.READY, reloaded.state)
        assertEquals("ready", reloaded.step)
    }

    @Test
    fun `disabling keeps the runtime and switches docker off`() {
        RuntimeSettingsStore
            .forContext(context)
            .write(RuntimeSettings(runtime = ContainerRuntime.RUNSC, docker = true))

        RuntimeProvisioner.disable(context)

        val saved = RuntimeSettingsStore.forContext(context).read()
        assertEquals(ContainerRuntime.RUNSC, saved.runtime)
        assertFalse(saved.docker)
        assertEquals(RuntimeProvisioner.State.DISABLED, RuntimeProvisioner.status(context).state)
    }

    private fun installRootfs() {
        val rootfs = ProotLauncher.rootfs(context)
        File(rootfs, "bin").mkdirs()
        File(rootfs, "bin/bash").writeText("#!/bin/sh\n")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun tarGz(entries: Map<String, String>): ByteArray {
        val block = 512
        val out = ByteArrayOutputStream()

        GZIPOutputStream(out).use { gz ->
            for ((name, content) in entries) {
                val data = content.toByteArray(Charsets.UTF_8)
                val header = ByteArray(block)
                put(header, 0, 100, name)
                put(header, 100, 8, "0000755")
                put(header, 108, 8, "0000000")
                put(header, 116, 8, "0000000")
                put(header, 124, 12, data.size.toString(8).padStart(11, '0'))
                put(header, 136, 12, "00000000000")
                header[156] = '0'.code.toByte()
                put(header, 257, 6, "ustar")
                put(header, 263, 2, "00")

                var sum = 0
                for (b in header) sum += b.toInt() and 0xFF
                put(header, 148, 8, sum.toString(8).padStart(6, '0') + "\u0000 ")

                gz.write(header)
                gz.write(data)
                gz.write(ByteArray((block - (data.size % block)) % block))
            }
            gz.write(ByteArray(block * 2))
        }

        return out.toByteArray()
    }

    private fun put(
        target: ByteArray,
        offset: Int,
        length: Int,
        value: String,
    ) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        System.arraycopy(bytes, 0, target, offset, minOf(bytes.size, length))
    }
}
