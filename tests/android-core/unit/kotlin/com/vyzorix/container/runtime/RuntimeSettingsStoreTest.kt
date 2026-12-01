package com.vyzorix.container.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The stored choice decides what the container runs on, so its failure modes are
 * asserted rather than assumed: a corrupt file must resolve to proot, because proot is
 * the only runtime that always works.
 */
@RunWith(RobolectricTestRunner::class)
class RuntimeSettingsStoreTest {
    private val dir: File = Files.createTempDirectory("runtime-settings").toFile()
    private val store = RuntimeSettingsStore(dir)

    @Test
    fun `with no file the answer is the default`() {
        assertEquals(RuntimeSettings(), store.read())
        assertEquals(ContainerRuntime.PROOT, store.read().runtime)
        assertFalse(store.read().docker)
    }

    @Test
    fun `a written choice is read back`() {
        store.write(RuntimeSettings(runtime = ContainerRuntime.RUNSC, docker = true))

        val read = store.read()
        assertEquals(ContainerRuntime.RUNSC, read.runtime)
        assertTrue(read.docker)
        assertTrue(read.dockerActive)
    }

    @Test
    fun `an unknown runtime name is corruption, not a request for the default`() {
        // A server that sends the product's old name must not look like it worked.
        store.file().writeText("""{"runtime":"gvisor","docker":true}""")

        val read = store.read()
        assertEquals(ContainerRuntime.PROOT, read.runtime)
        assertFalse("docker must not survive an unusable runtime", read.docker)
    }

    @Test
    fun `a truncated file falls back to the default`() {
        store.file().writeText("""{"runtime":"runsc",""")

        assertEquals(RuntimeSettings(), store.read())
    }

    @Test
    fun `a write leaves no temporary file behind`() {
        store.write(RuntimeSettings(runtime = ContainerRuntime.RUNSC, docker = false))

        val leftovers = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("no .tmp file may survive a successful write: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun `docker is remembered while the runtime cannot honour it`() {
        // The flag is kept so that switching to runsc later does not lose the request.
        store.write(RuntimeSettings(runtime = ContainerRuntime.PROOT, docker = true))

        val read = store.read()
        assertTrue("the request is stored", read.docker)
        assertFalse("but it cannot be active on proot", read.dockerActive)
    }

    @Test
    fun `fromWire is case and whitespace tolerant, and null for anything else`() {
        assertEquals(ContainerRuntime.RUNSC, ContainerRuntime.fromWire("  RUNSC "))
        assertEquals(ContainerRuntime.PROOT, ContainerRuntime.fromWire("proot"))
        assertNull(ContainerRuntime.fromWire("docker"))
        assertNull(ContainerRuntime.fromWire(null))
    }
}
