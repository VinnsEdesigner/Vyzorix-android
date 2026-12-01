package com.vyzorix.container.runtime

/**
 * What executes the container's processes.
 *
 * ## Why there is a choice
 *
 * proot is a **path translator**. It rewrites paths and fakes uid 0; it does not
 * give the process a kernel it can call `mount(2)` on. That is enough for apt, git
 * and a shell — and it is the only reason the container works at all on an
 * unprivileged Android app, which cannot mount anything.
 *
 * It is not enough for docker. `dockerd` needs a mount namespace it can populate, a
 * place to put container root filesystems, and a network stack it can decline to
 * manage. Under proot every one of those calls fails with `EPERM`, which is why
 * `docker run -v` cannot work there — and why the usual workaround (mounting a FUSE
 * overlay from an `adb` shell) is not available to a service that has no shell.
 *
 * gVisor's `runsc` supplies the missing half. It is a **user-space kernel**: syscalls
 * are intercepted (the `ptrace` platform) and implemented by runsc itself, so
 * `mount(2)` inside the sandbox succeeds without the host granting the app anything.
 * That is what makes docker possible.
 *
 * The two compose rather than compete. proot still runs, because `runsc` is a glibc
 * binary that needs the Debian tree to load at all; runsc runs *inside* it and
 * provides the kernel. See `doc/CONTAINER_RUNTIME.md`.
 */
enum class ContainerRuntime(
    /**
     * The name used by the API and the settings file.
     *
     * Deliberately not `name`: an enum rename must not silently change the wire
     * value a server already sends.
     */
    val wire: String,
) {
    /** Path translation only. The default, and the only one that needs nothing. */
    PROOT("proot"),

    /** gVisor's user-space kernel. Requires the `runsc` binary in the rootfs. */
    RUNSC("runsc"),
    ;

    /** True when this runtime can host a docker daemon, which needs `mount(2)`. */
    val supportsDocker: Boolean get() = this == RUNSC

    companion object {
        /** What every device did before this feature existed, and the fallback. */
        val DEFAULT: ContainerRuntime = PROOT

        /**
         * Parses a wire name, or null when this build does not know it.
         *
         * Null rather than a default: a caller that asked for `runsc` and got `proot`
         * without being told would think docker works. The API reports the fallback.
         */
        fun fromWire(value: String?): ContainerRuntime? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
    }
}

/**
 * The operator's choice about how the container runs.
 *
 * [docker] is stored even when it cannot take effect, so that toggling docker on,
 * then switching to `runsc`, does not silently lose the first half of the request.
 * What actually happens is [dockerActive], and the API reports both.
 */
data class RuntimeSettings(
    val runtime: ContainerRuntime = ContainerRuntime.DEFAULT,
    /** Whether a docker daemon should be started inside the sandbox. */
    val docker: Boolean = false,
) {
    /**
     * docker is real only where the runtime can mount.
     *
     * A `docker = true` with `runtime = proot` is a request the platform cannot
     * honour; it is reported as inactive rather than attempted and failed at runtime.
     */
    val dockerActive: Boolean get() = docker && runtime.supportsDocker
}
