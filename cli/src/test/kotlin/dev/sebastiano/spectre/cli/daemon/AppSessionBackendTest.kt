package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.ActionEffect
import dev.sebastiano.spectre.core.app.ActionSideEffect
import dev.sebastiano.spectre.core.app.ActionSubmission
import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.AppSessionException
import dev.sebastiano.spectre.core.app.PinnedProcess
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class AppSessionBackendTest {

    @Test
    fun `helper session pins and serves validated snapshots over line protocol`() {
        val backend = backend("session")
        try {
            val pinned = backend.pin(123)
            assertEquals(PinnedProcess(123, "start-123"), pinned)

            val response =
                backend.snapshot(
                    pinned = pinned,
                    maximumDepth = 4,
                    maximumNodeCount = 10,
                    timeoutMs = 1_000,
                    allowAccessibilityEnable = false,
                )

            val success = assertIs<AccessibilitySnapshotResponse.Success>(response)
            assertEquals(42L, success.snapshotId)
            assertEquals(listOf("w0"), success.snapshot.windows.map { it.key })
            assertEquals("Fixture", success.snapshot.windows.single().title)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `helper session lists complete windows and partial Wayland discovery`() {
        val x11 = backend("session")
        try {
            val pinned = x11.pin(123)
            val windows = x11.windows(pinned)
            assertEquals(AppWindowDiscovery.Complete, windows.discovery)
            val window = windows.windows.single()
            assertEquals("w0", window.providerKey)
            assertEquals("123", window.nativeId)
            assertEquals("Fixture", window.title)
            assertEquals(AccessibilityRect(0, 0, 100, 80), window.outerFrame)
            assertEquals(1.0, window.scale)
            assertEquals(listOf("native-window"), window.bindings)
        } finally {
            x11.close()
        }
        val wayland = backend("session-wayland")
        try {
            val pinned = wayland.pin(123)
            val windows = wayland.windows(pinned)
            assertEquals(AppWindowDiscovery.Partial, windows.discovery)
            assertTrue(windows.notes.single().contains("partial"))
        } finally {
            wayland.close()
        }
    }

    @Test
    fun `helper session decodes target exited errors`() {
        val backend = backend("session-target-exited")
        try {
            val pinned = backend.pin(7)
            val response = backend.snapshot(pinned, 4, 10, 1_000, allowAccessibilityEnable = false)
            val failure = assertIs<AccessibilitySnapshotResponse.Failure>(response)
            assertEquals(AccessibilityErrorCode.TargetExited, failure.error.code)
        } finally {
            backend.close()
        }
    }

    @Test
    fun `stuck helper call fails closed at its deadline and kills the helper`() {
        val backend = backend("session-stuck")
        val pinned = backend.pin(9)
        val elapsed = measureTime {
            val response =
                backend.snapshot(
                    pinned = pinned,
                    maximumDepth = 4,
                    maximumNodeCount = 10,
                    timeoutMs = 50,
                    allowAccessibilityEnable = false,
                )
            val failure = assertIs<AccessibilitySnapshotResponse.Failure>(response)
            assertEquals(AccessibilityErrorCode.Timeout, failure.error.code)
        }
        assertTrue(elapsed < 3.seconds, "timeout took $elapsed")
        assertFailsWith<java.io.IOException> { backend.pin(10) }
    }

    @Test
    fun `a helper that never answers names what it needs on Windows`() {
        val backend =
            HelperSessionAppSessionBackend(
                helperExecutable = { Path.of("fixture") },
                command = { fixtureCommand("silent") },
                startTimeoutMs = 50,
                windows = true,
            )

        val failure = assertFailsWith<HelperSessionTimeoutException> { backend.pin(9) }

        assertContains(failure.message.orEmpty(), "did not answer its first request within 50ms")
        assertContains(failure.message.orEmpty(), "Windows App Runtime 1.8")
    }

    @Test
    fun `apps are listed without pinning a process`() {
        backend("session").use { backend ->
            val owners = backend.apps()

            assertEquals(AppWindowDiscovery.Partial, owners.discovery)
            assertEquals(
                listOf(
                    DaemonAppSummary(7, windowTitles = listOf("One", "Two")),
                    DaemonAppSummary(9),
                ),
                owners.apps,
            )
            assertEquals(listOf("partial list"), owners.notes)
        }
    }

    @Test
    fun `pin failure keeps the helper wire error code`() {
        val backend = backend("session-pin-error")
        val error = assertFailsWith<AppSessionBackendException> { backend.pin(1) }
        assertEquals("target-not-found", error.wireCode)
        assertTrue(error.message.orEmpty().contains("not found"))
        backend.close()
    }

    @Test
    fun `helper process exit before pin fails closed as IOException`() {
        val backend =
            HelperSessionAppSessionBackend(
                helperExecutable = { Path.of("fixture") },
                command = { fixtureCommand("session-exit") },
            )
        assertFailsWith<java.io.IOException> { backend.pin(1) }
        backend.close()
    }

    @Test
    fun `helper session act covers outcomes and side effects`() {
        val backend = backend("session")
        try {
            // Start the fixture JVM first, so its startup does not count against act timeouts.
            backend.pin(123)
            val press = backend.act(1, "w0/opener", "press", null, 1_000)
            assertEquals(ActionSubmission.Complete, press.submission)
            assertEquals(ActionEffect.NotChecked, press.effect)

            val toggle = backend.act(1, "w0/newsletter", "toggle", null, 1_000)
            assertEquals(ActionSubmission.Complete, toggle.submission)
            assertEquals(ActionEffect.Observed, toggle.effect)

            val none = backend.act(1, "w0/none", "press", null, 1_000)
            assertEquals(ActionSubmission.None, none.submission)
            assertEquals(ActionEffect.NotChecked, none.effect)

            val partial = backend.act(1, "w0/partial", "toggle", null, 1_000)
            assertEquals(ActionSubmission.Partial, partial.submission)
            assertEquals(ActionEffect.NotObserved, partial.effect)

            val sided = backend.act(1, "w0/side-effects", "toggle", null, 1_000)
            assertEquals(
                listOf(
                    ActionSideEffect.Activation,
                    ActionSideEffect.FocusChange,
                    ActionSideEffect.CleanupFailed("cleanup broke"),
                ),
                sided.sideEffects,
            )
        } finally {
            backend.close()
        }
    }

    @Test
    fun `helper crash or stuck action reports unknown submission without retrying`() {
        val crashing = backend("session")
        try {
            val pinned = crashing.pin(123)
            assertEquals(PinnedProcess(123, "start-123"), pinned)
            val outcome = crashing.act(1, "w0/unknown-crash", "press", null, 1_000)
            assertEquals(ActionSubmission.Unknown, outcome.submission)
            assertEquals(ActionEffect.NotChecked, outcome.effect)
        } finally {
            crashing.close()
        }
        val stuck = backend("session")
        val elapsed = measureTime {
            val outcome = stuck.act(1, "w0/stuck", "press", null, 50)
            assertEquals(ActionSubmission.Unknown, outcome.submission)
            assertEquals(ActionEffect.NotChecked, outcome.effect)
        }
        assertTrue(elapsed < 3.seconds, "stuck action took $elapsed")
        stuck.close()
    }

    @Test
    fun `helper stale ref and stale node keep their structured codes`() {
        val backend = backend("session")
        try {
            // Start the fixture JVM first, so its startup does not count against act timeouts.
            backend.pin(123)
            val staleRef =
                assertFailsWith<AppSessionException> {
                    backend.act(1, "w0/stale-ref", "press", null, 1_000)
                }
            assertEquals(AppSessionErrorCode.StaleRef, staleRef.code)
            val staleNode =
                assertFailsWith<AppSessionException> {
                    backend.act(1, "w0/stale-node", "press", null, 1_000)
                }
            assertEquals(AppSessionErrorCode.StaleNode, staleNode.code)
        } finally {
            backend.close()
        }
    }

    private fun backend(mode: String) =
        HelperSessionAppSessionBackend(
            helperExecutable = { Path.of("fixture") },
            command = { fixtureCommand(mode) },
            // The fixture is a JVM, which can take over 5 s to start on a busy Windows runner.
            startTimeoutMs = 60_000,
        )

    private fun fixtureCommand(vararg args: String): List<String> =
        listOf(
            Path.of(System.getProperty("java.home"), "bin", if (isWindows()) "java.exe" else "java")
                .toString(),
            "-cp",
            System.getProperty("java.class.path"),
            AccessibilityHelperFixture::class.java.name,
            *args,
        )

    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
}
