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
    /**
     * True when `runsc` will run as an ordinary app uid.
     *
     * The sandbox then shares the caller's namespaces and root: gVisor's syscall
     * emulation, none of its host-side isolation. Reported rather than refused,
     * because it works and the operator should know which one they got.
     */
    val unprivileged: Boolean = false,
)

/**
 * Checks the two things `runsc` needs, in the order that fails fastest.
 *
 * 1. **The binary.** It is not bundled in the core rootfs — it is ~60 MB and most
 *    devices never use it — so on a device that has not fetched it the answer is a
 *    missing file, not a broken sandbox.
 * 2. **That it actually runs.** Present and executable is not the same as runnable.
 *
 * Root and user namespaces are deliberately *not* refusals. `runsc` with
 * `--TESTONLY-unsafe-nonroot` stands a sandbox up in the caller's namespaces with no
 * capabilities at all — which is exactly what an app uid has on Android, where
 * `CONFIG_USER_NS` is unset. Measured on the API 33 emulator: an ordinary app boots a
 * sandbox and runs a dynamically linked shell to exit status 0. The trade is isolation,
 * not availability, so the uid decides [RuntimeAvailability.unprivileged] instead of
 * deciding whether the runtime may start.
 *
 * This does not boot a sandbox. Doing so on a status call would cost seconds and a
 * sandbox's worth of memory; the checks above are what distinguishes "cannot possibly
 * work" from "worth trying".
 */
object RuntimeProbe {
    const val BINARY_IN_CONTAINER = "/usr/lib/vyzorix/runsc/runsc"

    /**
     * The uid the probe judges against.
     *
     * A property rather than a parameter on every call path, because the API handlers
     * reach the probe through [com.vyzorix.container.ContainerLauncher] and have no
     * way to pass one. Tests replace it; production never does.
     */
    @Volatile
    var uidProvider: () -> Int = { android.os.Process.myUid() }

    /** True when this process is an ordinary app uid, which selects the non-root flags. */
    fun unprivileged(): Boolean = uidProvider() != 0

    /** Where the binary would be, whether or not it is there. */
    fun binary(context: Context): File =
        File(ProotLauncher.rootfs(context), BINARY_IN_CONTAINER.trimStart('/'))

    fun check(
        context: Context,
        probe: VersionProbe = ProcessVersionProbe,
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

        val unprivileged = (uid ?: uidProvider)() != 0
        return when (val outcome = probe.version(listOf(binary.absolutePath, "--version"))) {
            is ProbeOutcome.Ran ->
                RuntimeAvailability(
                    available = true,
                    reason =
                        if (unprivileged) {
                            "available: unprivileged sandbox (syscall emulation, no isolation)"
                        } else {
                            "available"
                        },
                    version = outcome.version,
                    runscPath = binary.absolutePath,
                    unprivileged = unprivileged,
                )

            is ProbeOutcome.Failed ->
                RuntimeAvailability(
                    available = false,
                    reason = "runsc is installed but did not run: ${outcome.detail}",
                    runscPath = binary.absolutePath,
                    unprivileged = unprivileged,
                )
        }
    }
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
