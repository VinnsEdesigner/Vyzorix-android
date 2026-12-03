package com.vyzorix.container.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.container.ProotLauncher
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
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
 * The on-demand runtime assets: gVisor and the docker engine are fetched from the
 * release, verified against the build's checksum, and extracted into the rootfs.
 *
 * The interesting cases are the refusals — no checksum, a mismatched checksum — and
 * the marker that makes a second call a no-op.
 */
@RunWith(RobolectricTestRunner::class)
class RuntimeAssetsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** `runsc-<abi>.tar.gz`: the launcher's path. */
    private val runscArchive: ByteArray =
        tarGz(mapOf("usr/lib/vyzorix/runsc/runsc" to "#!/bin/sh\n"))

    /** `docker-<abi>.tar.gz`: the CLI and the engine. */
    private val dockerArchive: ByteArray =
        tarGz(
            mapOf(
                "usr/bin/docker" to "#!/bin/sh\n",
                "usr/bin/podman" to "#!/bin/sh\n",
            ),
        )

    private fun installer(
        download: ((String) -> InputStream)? = null,
        abi: String = "arm64",
        runscSha256: String = sha256(runscArchive),
        dockerSha256: String = sha256(dockerArchive),
    ) = RuntimeAssetsInstaller(
        context = context,
        download = download,
        baseUrl = "https://example.invalid/releases/latest/download",
        abi = abi,
        runscSha256 = runscSha256,
        dockerSha256 = dockerSha256,
    )

    @After
    fun cleanUp() {
        ProotLauncher.rootfs(context).deleteRecursively()
        File(context.filesDir, RuntimeAssetsInstaller.RUNSC_MARKER).delete()
        File(context.filesDir, RuntimeAssetsInstaller.DOCKER_MARKER).delete()
    }

    @Test
    fun `runsc is fetched from the release and extracted at the launcher's path`() {
        installRootfs()
        val served = mutableListOf<String>()
        val assets =
            installer(download = { url ->
                served += url
                ByteArrayInputStream(runscArchive)
            })

        assertTrue(assets.ensureRunsc())

        assertEquals(
            "https://example.invalid/releases/latest/download/runsc-arm64.tar.gz",
            served.single(),
        )
        assertTrue(assets.runscBinary().canExecute())
        assertTrue(assets.isRunscInstalled())
        assertEquals(
            "arm64:${sha256(runscArchive)}",
            File(context.filesDir, RuntimeAssetsInstaller.RUNSC_MARKER).readText().trim(),
        )
    }

    @Test
    fun `the docker asset brings both the cli and the engine`() {
        installRootfs()
        val served = mutableListOf<String>()
        val assets =
            installer(download = { url ->
                served += url
                ByteArrayInputStream(dockerArchive)
            })

        assertTrue(assets.ensureDocker())

        assertEquals(
            "https://example.invalid/releases/latest/download/docker-arm64.tar.gz",
            served.single(),
        )
        assertTrue(assets.dockerBinary().canExecute())
        assertTrue(assets.podmanBinary().canExecute())
        assertTrue(assets.isDockerInstalled())
    }

    @Test
    fun `a second call is a no-op once the marker matches`() {
        installRootfs()
        val served = mutableListOf<String>()
        val assets =
            installer(download = { url ->
                served += url
                ByteArrayInputStream(runscArchive)
            })

        assertTrue(assets.ensureRunsc())
        assertTrue(assets.ensureRunsc())

        assertEquals("a no-op must not re-fetch", 1, served.size)
    }

    @Test
    fun `an asset with no checksum is refused rather than fetched unverified`() {
        installRootfs()
        var fetched = false
        val assets =
            installer(
                download = {
                    fetched = true
                    ByteArrayInputStream(runscArchive)
                },
                runscSha256 = "",
            )

        val failed =
            runCatching { assets.ensureRunsc() }.exceptionOrNull()

        assertTrue("expected a refusal, got $failed", failed != null)
        assertTrue(failed!!.message.orEmpty(), failed.message.orEmpty().contains("checksum"))
        assertFalse("nothing may be fetched", fetched)
    }

    @Test
    fun `a checksum mismatch is refused`() {
        installRootfs()
        val assets =
            installer(
                download = { ByteArrayInputStream(runscArchive) },
                runscSha256 = "0".repeat(64),
            )

        assertFalse(runCatching { assets.ensureRunsc() }.isSuccess)
        assertFalse(assets.isRunscInstalled())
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

    /** A minimal ustar tar.gz, mirroring the installer tests' fixture. */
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
