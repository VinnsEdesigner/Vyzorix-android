package com.vyzorix.container.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.container.ProotLauncher
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The probe is what stops a device being configured into a shell it cannot start, so
 * each of its three refusals is exercised: missing binary, no user namespaces, and a
 * binary that will not run.
 */
@RunWith(RobolectricTestRunner::class)
class RuntimeProbeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun installBinary(): File {
        val file = RuntimeProbe.binary(context)
        file.parentFile?.mkdirs()
        file.writeText("#!/bin/sh\necho 'runsc version 0.0.0-test'\n")
        file.setExecutable(true)

        return file
    }

    private val namespacesOn: (String) -> String? = { "15000" }

    /** The probe judges the uid; every positive case here is a rooted run. */
    private val rooted: () -> Int = { 0 }

    @Test
    fun `an unrooted process is refused, because runsc will not run rootless here`() {
        installBinary()

        val result =
            RuntimeProbe.check(
                context,
                { ProbeOutcome.Ran("runsc version 1") },
                namespacesOn,
                uid = { 10087 },
            )

        assertFalse(result.available)
        assertTrue(result.reason, result.reason.contains("needs root"))
        assertTrue(result.reason, result.reason.contains("10087"))
    }

    @Test
    fun `a missing binary is named as the reason`() {
        val result =
            RuntimeProbe.check(
                context,
                { ProbeOutcome.Failed("must not run") },
                namespacesOn,
            )

        assertFalse(result.available)
        assertTrue(result.reason, result.reason.contains("not installed"))
        assertTrue(result.runscPath, result.runscPath.endsWith("usr/lib/vyzorix/runsc/runsc"))
    }

    @Test
    fun `user namespaces being off is checked before the binary is run`() {
        installBinary()
        var probed = false

        val result =
            RuntimeProbe.check(
                context,
                probe = {
                    probed = true
                    ProbeOutcome.Ran("should not be reached")
                },
                sysctl = { "0" },
                uid = rooted,
            )

        assertFalse(result.available)
        assertTrue(result.reason, result.reason.contains("does not provide user namespaces"))
        assertFalse("the binary must not be exec'd when it cannot work", probed)
    }

    @Test
    fun `an absent sysctl is a refusal, because Android ships without user namespaces`() {
        // Measured on the Android 13 emulator: the file does not exist, CONFIG_USER_NS
        // is unset, and every container runtime refuses to start. Treating this as
        // "unknown" reported gVisor as available on a device where it cannot work.
        installBinary()

        val result =
            RuntimeProbe.check(context, {
                ProbeOutcome.Ran("runsc version 1")
            }, { null }, uid = rooted)

        assertFalse(result.available)
        assertTrue(result.reason, result.reason.contains("absent"))
        assertTrue(result.reason, result.reason.contains("CONFIG_USER_NS"))
    }

    @Test
    fun `a binary that will not run is reported with what it said`() {
        installBinary()

        val result =
            RuntimeProbe.check(
                context,
                { ProbeOutcome.Failed("exit 127: not found") },
                namespacesOn,
                uid = rooted,
            )

        assertFalse(result.available)
        assertTrue(result.reason, result.reason.contains("did not run"))
        assertTrue(result.reason, result.reason.contains("exit 127"))
    }

    @Test
    fun `the real process probe reads the version the binary prints`() {
        val binary = installBinary()

        val outcome = ProcessVersionProbe.version(listOf(binary.absolutePath, "--version"))

        assertTrue("expected a version line, got $outcome", outcome is ProbeOutcome.Ran)
        assertTrue((outcome as ProbeOutcome.Ran).version.contains("0.0.0-test"))
    }

    @Test
    fun `the real process probe reports a missing binary instead of throwing`() {
        val missing = File(ProotLauncher.rootfs(context), "usr/local/bin/absent").absolutePath

        assertTrue(ProcessVersionProbe.version(listOf(missing)) is ProbeOutcome.Failed)
    }
}
