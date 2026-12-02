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
 * each refusal is exercised: missing binary, and a binary that will not run.
 *
 * Root and user namespaces are not refusals any more: runsc's non-root mode works
 * without either, so they select a reported flag instead of blocking the runtime.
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

    /** A rooted run: gVisor's sandbox is a real boundary. */
    private val rooted: () -> Int = { 0 }

    @Test
    fun `an unrooted process is available, and reported as unprivileged`() {
        // Measured on the API 33 emulator: runsc with --TESTONLY-unsafe-nonroot boots a
        // sandbox as an app uid, so the uid selects a report flag, not a refusal.
        installBinary()

        val result =
            RuntimeProbe.check(
                context,
                { ProbeOutcome.Ran("runsc version 1") },
                uid = { 10087 },
            )

        assertTrue(result.reason, result.available)
        assertTrue(result.reason, result.unprivileged)
        assertTrue(result.reason, result.reason.contains("unprivileged"))
    }

    @Test
    fun `a rooted process is available and not marked unprivileged`() {
        installBinary()

        val result =
            RuntimeProbe.check(
                context,
                { ProbeOutcome.Ran("runsc version 1") },
                uid = rooted,
            )

        assertTrue(result.reason, result.available)
        assertFalse(result.unprivileged)
    }

    @Test
    fun `a missing binary is named as the reason`() {
        val result =
            RuntimeProbe.check(
                context,
                { ProbeOutcome.Failed("must not run") },
            )

        assertFalse(result.available)
        assertTrue(result.reason, result.reason.contains("not installed"))
        assertTrue(result.runscPath, result.runscPath.endsWith("usr/lib/vyzorix/runsc/runsc"))
    }

    @Test
    fun `a binary that will not run is reported with what it said`() {
        installBinary()

        val result =
            RuntimeProbe.check(
                context,
                { ProbeOutcome.Failed("exit 127: not found") },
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
