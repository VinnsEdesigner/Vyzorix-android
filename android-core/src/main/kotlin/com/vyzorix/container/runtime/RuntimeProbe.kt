package com.vyzorix.container.runtime

import android.content.Context
import com.vyzorix.container.ProotLauncher
import java.io.File
import java.util.concurrent.TimeUnit

/** What a version probe found. Split rather than nullable so the failure has a reason. */
sealed interface ProbeOutcome {
    data class Ran(
        val version: String,
    ) : ProbeOutcome

    data class Failed(
        val detail: String,
    ) : ProbeOutcome
}

/**
 * Runs `runsc --version`.
 *
 * An interface so the availability logic is testable without a binary: the rules
 * about *what counts as available* are the interesting part and they must not need
 * a 60 MB Go program to exercise.
 */
fun interface VersionProbe {
    fun version(argv: List<String>): ProbeOutcome
}

/**
 * Whether gVisor can run here, and the sentence to show when it cannot.
 *
 * [reason] is written to be read by whoever flipped the toggle: it names the missing
 * piece and where it was looked for, because "unavailable" alone sends people to the
 * logs for something the device already knew.
 */
data class RuntimeAvailability(
    val available: Boolean,
    val reason: String,
    val version: String = "",
    val runscPath: String = "",
)

/**
 * Checks the three things `runsc` needs, in the order that fails fastest.
 *
 * 1. **The binary.** It is not bundled in the core rootfs — it is ~60 MB and most
 *    devices never use it — so on a device that has not fetched it the answer is a
 *    missing file, not a broken sandbox.
 * 2. **User namespaces.** gVisor creates its sandbox with them, so a kernel without
 *    them cannot run any container runtime at all. Both `max_user_namespaces = 0`
 *    and an *absent* `/proc/sys/user/max_user_namespaces` are refusals: the knob has
 *    existed since Linux 4.6, so its absence means the feature is compiled out, not
 *    that the kernel is old.
 *
 *    Measured on the Android 13 emulator: `runsc --version` succeeds, and then
 *    nothing can run, because the kernel is built with `CONFIG_USER_NS` and
 *    `CONFIG_PID_NS` unset. Treating an unreadable knob as "unknown, carry on" made
 *    the probe report gVisor as available on a device where it can never start.
 * 3. **Root.** `runsc` refuses to start a rootless container on a kernel with no user
 *    namespaces — "unable to run a rootless container without userns" — and there is
 *    no way to satisfy that as an ordinary app uid. Measured on the emulator: the same
 *    binary that boots a sandbox as root refuses as `shell`, before it creates
 *    anything.
 * 4. **That it actually runs.** Present and executable is not the same as runnable.
 *
 * This does not boot a sandbox. Doing so on a status call would cost seconds and a
 * sandbox's worth of memory; the three checks above are what distinguishes "cannot
 * possibly work" from "worth trying".
 */
object RuntimeProbe {
    const val BINARY_IN_CONTAINER = "/usr/lib/vyzorix/runsc/runsc"

    /** The sysctl that decides whether a sandbox can be created at all. */
    const val MAX_USER_NAMESPACES = "/proc/sys/user/max_user_namespaces"

    /**
     * The uid the probe judges against.
     *
     * A property rather than a parameter on every call path, because the API handlers
     * reach the probe through [com.vyzorix.container.ContainerLauncher] and have no
     * way to pass one. Tests replace it; production never does.
     */
    @Volatile
    var uidProvider: () -> Int = { android.os.Process.myUid() }

    /** Where the binary would be, whether or not it is there. */
    fun binary(context: Context): File =
        File(ProotLauncher.rootfs(context), BINARY_IN_CONTAINER.trimStart('/'))

    fun check(
        context: Context,
        probe: VersionProbe = ProcessVersionProbe,
        sysctl: (String) -> String? = ::readFirstLine,
        uid: (() -> Int)? = null,
    ): RuntimeAvailability {
        val binary = binary(context)
        if (!binary.isFile || !binary.canExecute()) {
            return RuntimeAvailability(
                available = false,
                reason =
                    "runsc is not installed in the rootfs ($BINARY_IN_CONTAINER), so the " +
                        "gVisor runtime cannot be enabled",
                runscPath = binary.absolutePath,
            )
        }

        // Root, before the namespace checks: on a device with the binary but no root
        // the namespace answer is academic, and "needs root" is the sentence the
        // operator can act on.
        val effectiveUid = (uid ?: uidProvider)()
        if (effectiveUid != 0) {
            return RuntimeAvailability(
                available = false,
                reason =
                    "gVisor needs root on Android: runsc refuses a rootless container " +
                        "without user namespaces, and this process runs as uid $effectiveUid",
                runscPath = binary.absolutePath,
            )
        }

        val namespaces = sysctl(MAX_USER_NAMESPACES)?.trim()
        if (namespaces == null || namespaces.toIntOrNull() == 0) {
            return RuntimeAvailability(
                available = false,
                reason =
                    "this kernel does not provide user namespaces " +
                        "($MAX_USER_NAMESPACES is ${if (namespaces == null) "absent" else "0"}), " +
                        "so runsc cannot create a sandbox. Android ships this way: " +
                        "CONFIG_USER_NS is not set.",
                runscPath = binary.absolutePath,
            )
        }

        return when (val outcome = probe.version(listOf(binary.absolutePath, "--version"))) {
            is ProbeOutcome.Ran ->
                RuntimeAvailability(
                    available = true,
                    reason = "available",
                    version = outcome.version,
                    runscPath = binary.absolutePath,
                )

            is ProbeOutcome.Failed ->
                RuntimeAvailability(
                    available = false,
                    reason = "runsc is installed but did not run: ${outcome.detail}",
                    runscPath = binary.absolutePath,
                )
        }
    }

    private fun readFirstLine(path: String): String? =
        runCatching { File(path).readLines().firstOrNull() }.getOrNull()
}

/** The real probe: one short-lived process, bounded, with its output captured. */
object ProcessVersionProbe : VersionProbe {
    private const val TIMEOUT_S = 10L

    /** How much of a failing binary's output is worth reporting. */
    private const val MAX_DETAIL_CHARS = 200

    override fun version(argv: List<String>): ProbeOutcome {
        val process =
            runCatching { ProcessBuilder(argv).redirectErrorStream(true).start() }
                .getOrElse { return ProbeOutcome.Failed(it.message ?: it.javaClass.simpleName) }

        return try {
            // Closing stdin keeps a binary that reads it from blocking until the timeout.
            process.outputStream.close()
            if (!process.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) {
                process.destroyForcibly()

                return ProbeOutcome.Failed("did not exit within ${TIMEOUT_S}s")
            }

            // Read after exit: `--version` prints one line, far below the pipe buffer,
            // so this cannot deadlock the way an unbounded stream would.
            val output =
                process.inputStream
                    .bufferedReader()
                    .use { it.readText() }
                    .trim()
            val code = process.exitValue()
            if (code != 0) {
                return ProbeOutcome.Failed("exit $code: ${output.take(MAX_DETAIL_CHARS)}")
            }

            val line =
                output.lineSequence().firstOrNull { it.isNotBlank() }
                    ?: return ProbeOutcome.Failed("printed no version")

            ProbeOutcome.Ran(line)
        } catch (t: Throwable) {
            ProbeOutcome.Failed("${t.javaClass.simpleName}: ${t.message}")
        } finally {
            process.destroy()
        }
    }
}
