package com.vyzorix.bridge.apis

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vyzorix.bridge.ApiCall
import com.vyzorix.bridge.ApiOutcome
import com.vyzorix.bridge.BridgeErrorKind
import com.vyzorix.bridge.SessionTokenRegistry
import com.vyzorix.container.ContainerConfig
import com.vyzorix.container.runtime.RuntimeProbe
import com.vyzorix.container.runtime.RuntimeProvisioner
import com.vyzorix.container.runtime.RuntimeSettingsStore
import com.vyzorix.service.RootfsBootstrap
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The toggle's two halves: what the device reports, and what it refuses.
 *
 * The refusals matter more than the acceptances — an accepted `runsc` on a device that
 * cannot run it would leave a shell that silently falls back while the caller believes
 * docker is on.
 */
@RunWith(RobolectricTestRunner::class)
class ContainerRuntimeApiTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val realUid = RuntimeProbe.uidProvider

    @Before
    fun rootTheProbe() {
        // gVisor needs root on Android; these tests are about the API, not the device,
        // so the probe is told the process is rooted.
        RuntimeProbe.uidProvider = { 0 }
    }

    @After
    fun restoreUid() {
        RuntimeProbe.uidProvider = realUid
    }

    private fun call(
        api: String,
        args: Map<String, String> = emptyMap(),
    ): ApiOutcome {
        val token =
            SessionTokenRegistry().issue(
                "runtime",
                "dev-1",
                "op-1",
                apiAllowlist = setOf(ContainerRuntimeApi.NAME, ContainerRuntimeSetApi.NAME),
            )

        return if (api == ContainerRuntimeApi.NAME) {
            ContainerRuntimeApi.handle(ApiCall(context, token, args))
        } else {
            ContainerRuntimeSetApi.handle(ApiCall(context, token, args))
        }
    }

    private fun json(outcome: ApiOutcome): JSONObject {
        assertTrue("expected success, got ${outcome.error?.detail}", outcome.isOk)

        return JSONObject(outcome.json!!)
    }

    /** A binary that reports a version, so the probe's third check passes for real. */
    private fun installRunsc() {
        val file = RuntimeProbe.binary(context)
        file.parentFile?.mkdirs()
        file.writeText("#!/bin/sh\necho 'runsc version 0.0.0-test'\n")
        file.setExecutable(true)
    }

    private fun settingsFile(): File = RuntimeSettingsStore.forContext(context).file()

    @Test
    fun `a fresh device reports proot, no docker, and why runsc is unavailable`() {
        val state = json(call(ContainerRuntimeApi.NAME))

        assertEquals("proot", state.getString("runtime"))
        assertEquals("proot", state.getString("runtimeEffective"))
        assertFalse(state.getBoolean("docker"))
        assertFalse(state.getBoolean("dockerActive"))
        assertFalse(state.getBoolean("available"))
        assertTrue(state.getString("reason"), state.getString("reason").contains("not installed"))
        assertTrue(state.has("engineArgs"))
    }

    @Test
    fun `docker is refused while the runtime is proot`() {
        val outcome = call(ContainerRuntimeSetApi.NAME, mapOf("docker" to "true"))

        assertFalse(outcome.isOk)
        assertEquals(BridgeErrorKind.INVALID_ARGS, outcome.error?.kind)
        assertTrue(outcome.error!!.detail, outcome.error!!.detail.contains("runsc"))
        assertFalse("a refused call must not write", settingsFile().exists())
    }

    @Test
    fun `runsc is refused when the binary is missing, and nothing is written`() {
        val outcome = call(ContainerRuntimeSetApi.NAME, mapOf("runtime" to "runsc"))

        assertFalse(outcome.isOk)
        assertEquals(BridgeErrorKind.INVALID_ARGS, outcome.error?.kind)
        assertTrue(outcome.error!!.detail, outcome.error!!.detail.contains("not installed"))
        assertFalse("a refused call must not write", settingsFile().exists())
    }

    @Test
    fun `runsc is accepted once the binary is present, and becomes effective`() {
        installRunsc()

        val state = json(call(ContainerRuntimeSetApi.NAME, mapOf("runtime" to "runsc")))

        assertEquals("runsc", state.getString("runtime"))
        assertEquals("runsc", state.getString("runtimeEffective"))
        assertTrue(state.getBoolean("available"))
        assertTrue(state.getBoolean("changed"))
        assertTrue("a running shell keeps its runtime", state.getBoolean("restartRequired"))
        assertTrue(settingsFile().isFile)
    }

    @Test
    fun `docker without the engine is a refusal only when the build cannot fetch it`() {
        installRunsc()

        // No release URL or checksums are installed in this test, so the build has no
        // way to obtain the engine: refusing is the honest answer, not a setting that
        // would leave the shell without docker.
        val outcome =
            call(
                ContainerRuntimeSetApi.NAME,
                mapOf("runtime" to "runsc", "docker" to "true"),
            )

        assertFalse(outcome.isOk)
        assertEquals(BridgeErrorKind.INVALID_ARGS, outcome.error?.kind)
        assertTrue(
            outcome.error!!.detail,
            outcome.error!!.detail.contains("cannot fetch the runtime assets"),
        )
        assertFalse("a refusal must not write", settingsFile().exists())
    }

    @Test
    fun `a provisionable build starts the install instead of writing the setting`() {
        installRunsc()
        // The device is told where the assets live and what to verify them against —
        // the shape the release build compiles in.
        ContainerConfig.install(
            ContainerConfig(
                bundledAbi = "arm64",
                sha256 = "",
                extendedSha256 = "",
                baseUrl = "https://example.invalid/releases/latest/download",
                runscSha256 = "a".repeat(64),
                dockerSha256 = "b".repeat(64),
                open = { java.io.ByteArrayInputStream(ByteArray(0)) },
            ),
        )
        // The rootfs step is not this test's subject, and a real install is slow:
        // make it succeed so the background job has a defined path.
        RuntimeProvisioner.ensureRootfs = { true }

        try {
            val state =
                json(
                    call(
                        ContainerRuntimeSetApi.NAME,
                        mapOf("runtime" to "runsc", "docker" to "true"),
                    ),
                )

            assertTrue(state.getBoolean("provisioningStarted"))
            assertTrue("the next shell starts the engine", state.getBoolean("restartRequired"))
            assertFalse(
                "the setting is written only when provisioning succeeds",
                settingsFile().exists(),
            )
        } finally {
            ContainerConfig.install(null)
            RuntimeProvisioner.ensureRootfs = {
                RootfsBootstrap.ensureInstalled(it)
            }
        }
    }

    @Test
    fun `an unknown runtime is refused with the names this build accepts`() {
        val outcome = call(ContainerRuntimeSetApi.NAME, mapOf("runtime" to "gvisor"))

        assertFalse(outcome.isOk)
        assertEquals(BridgeErrorKind.INVALID_ARGS, outcome.error?.kind)
        assertTrue(outcome.error!!.detail, outcome.error!!.detail.contains("proot"))
        assertTrue(outcome.error!!.detail, outcome.error!!.detail.contains("runsc"))
    }

    @Test
    fun `a call that changes nothing is refused rather than reported as success`() {
        val outcome = call(ContainerRuntimeSetApi.NAME)

        assertFalse(outcome.isOk)
        assertEquals(BridgeErrorKind.INVALID_ARGS, outcome.error?.kind)
    }

    @Test
    fun `a docker value that is not a boolean is refused`() {
        val outcome = call(ContainerRuntimeSetApi.NAME, mapOf("docker" to "maybe"))

        assertFalse(outcome.isOk)
        assertEquals(BridgeErrorKind.INVALID_ARGS, outcome.error?.kind)
    }

    @Test
    fun `the read API reports the fallback when the binary disappears after being chosen`() {
        installRunsc()
        json(call(ContainerRuntimeSetApi.NAME, mapOf("runtime" to "runsc")))

        // The rootfs is re-installed without runsc: the setting survives, the runtime
        // cannot, and the answer must say so instead of pretending.
        RuntimeProbe.binary(context).delete()

        val state = json(call(ContainerRuntimeApi.NAME))
        assertEquals("runsc", state.getString("runtime"))
        assertEquals("proot", state.getString("runtimeEffective"))
        assertTrue(state.getBoolean("fellBack"))
        assertNotNull(state.getString("reason"))
    }
}
