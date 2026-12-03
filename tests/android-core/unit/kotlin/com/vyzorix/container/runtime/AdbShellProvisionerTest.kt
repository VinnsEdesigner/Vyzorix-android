package com.vyzorix.container.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.container.ContainerExec
import com.vyzorix.container.ExecResult
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The wireless-debugging flow: discover over mDNS, pair with the code once, connect,
 * verify — and report the step that failed.
 *
 * The runner is a fake, so this is the sequence and the state machine; the real adb
 * invocation is the same argv the container receives.
 */
@RunWith(RobolectricTestRunner::class)
class AdbShellProvisionerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val mdns =
        """
        List of discovered mdns services
        adb-ABC	_adb-tls-pairing._tcp.	10.0.0.5:37001
        adb-ABC	_adb-tls-connect._tcp.	10.0.0.5:37002
        """.trimIndent()

    @Before
    fun install() {
        AdbShellProvisioner.ensureAdb = { true }
        AdbShellProvisioner.wirelessEnabled = { true }
    }

    @After
    fun reset() {
        AdbShellProvisioner.exec = null
        AdbShellProvisioner.ensureAdb = { true }
        AdbShellProvisioner.wirelessEnabled = { true }
        File(context.filesDir, "runtime/adb-shell.json").delete()
    }

    private fun fakeRunner(
        pairOk: Boolean = true,
        verifyOk: Boolean = true,
        seen: MutableList<String> = mutableListOf(),
    ): ContainerExec =
        ContainerExec { argv, _ ->
            val line = argv.joinToString(" ")
            seen += line

            when {
                line.contains("mdns services") -> ExecResult(0, mdns)
                line.contains(" pair ") -> ExecResult(if (pairOk) 0 else 1, "failed to pair")
                line.contains(" connect ") -> ExecResult(0, "connected to 10.0.0.5:37002")
                line.contains("shell echo") ->
                    ExecResult(if (verifyOk) 0 else 1, if (verifyOk) "vyzorix-shell-ok" else "")
                else -> ExecResult(1, "")
            }
        }

    @Test
    fun `pairing with the code reaches a verified shell`() {
        val seen = mutableListOf<String>()
        AdbShellProvisioner.exec = fakeRunner(seen = seen)

        val status = AdbShellProvisioner.enableBlocking(context, "123456")

        assertEquals(AdbShellProvisioner.State.READY, status.state)
        assertEquals("10.0.0.5:37002", status.serial)
        assertEquals(
            listOf("adb", "wireless", "discover", "pair", "connect", "verify"),
            status.done,
        )
        assertTrue(AdbShellProvisioner.isReady(context))
        // The pairing port was discovered, not typed: the pair call names 37001.
        assertTrue(seen.toString(), seen.any { it.contains("pair 10.0.0.5:37001 123456") })
        // And the shell tier is 2.
        assertEquals(2, AdbShellProvisioner.tierHint(context))
    }

    @Test
    fun `wireless debugging off is the reported step`() {
        AdbShellProvisioner.wirelessEnabled = { false }
        AdbShellProvisioner.exec = fakeRunner()

        val status = AdbShellProvisioner.enableBlocking(context, "123456")

        assertEquals(AdbShellProvisioner.State.FAILED, status.state)
        assertEquals("wireless", status.step)
        assertTrue(status.error.contains("wireless debugging is off"))
    }

    @Test
    fun `a failed pair stops before connect`() {
        AdbShellProvisioner.exec = fakeRunner(pairOk = false)

        val status = AdbShellProvisioner.enableBlocking(context, "000000")

        assertEquals(AdbShellProvisioner.State.FAILED, status.state)
        assertEquals("pair", status.step)
        assertTrue(status.error.contains("adb pair failed"))
    }

    @Test
    fun `a shell that does not answer fails verification`() {
        AdbShellProvisioner.exec = fakeRunner(verifyOk = false)

        val status = AdbShellProvisioner.enableBlocking(context, "123456")

        assertEquals(AdbShellProvisioner.State.FAILED, status.state)
        assertEquals("verify", status.step)
    }

    @Test
    fun `no shell is routed to SHELL_EXEC until it is ready`() {
        assertNull(AdbShellProvisioner.shellArgv(context, "id"))
    }

    @Test
    fun `disabling keeps the pairing and clears the serial`() {
        AdbShellProvisioner.exec = fakeRunner()
        AdbShellProvisioner.enableBlocking(context, "123456")

        val status = AdbShellProvisioner.disable(context)

        assertEquals(AdbShellProvisioner.State.DISABLED, status.state)
        assertNull(AdbShellProvisioner.shellArgv(context, "id"))
        assertTrue(status.host.isNotEmpty())
    }
}
