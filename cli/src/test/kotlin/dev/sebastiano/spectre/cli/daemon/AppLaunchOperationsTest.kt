package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.PinnedProcess
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class AppLaunchOperationsTest {
    @TempDir lateinit var temporary: Path

    private val app = FakeLaunchedApp(pid = 100)
    private var spec: AppLaunchSpec? = null
    private var owners = listOf(100L)
    private var children = emptySet<Long>()
    private var discovery = AppWindowDiscovery.Complete
    private var openedWith: PinnedProcess? = null
    private val nodeCounts = ArrayDeque<Int>()
    private var failure: AccessibilityErrorCode? = null

    @Test
    fun `a visible window and a stable tree open a session`() {
        val launched = assertIs<DaemonResponse.AppLaunched>(launch())

        assertEquals(100, launched.launchedPid)
        assertEquals(100, launched.targetPid)
        assertEquals(AppProviderState.Settled, launched.provider)
        assertNull(launched.providerDetail)
        assertEquals(launched.stdoutPath, spec?.stdout.toString())
        assertFalse(app.closed, "the session owns the app now")
    }

    @Test
    fun `the session targets a descendant that owns the window`() {
        owners = listOf(7, 102)
        children = setOf(101, 102)

        val launched = assertIs<DaemonResponse.AppLaunched>(launch())

        assertEquals(100, launched.launchedPid)
        assertEquals(102, launched.targetPid)
        assertEquals(102, openedWith?.pid)
    }

    @Test
    fun `no window in time stops the app`() {
        owners = listOf(7)

        val error = assertIs<DaemonResponse.Error>(launch(timeoutMs = 50))

        assertEquals("readiness-timeout", error.category)
        assertTrue("stderr=" in error.message, error.message)
        assertTrue(app.closed)
        assertNull(openedWith)
    }

    @Test
    fun `an app that exits early is reported with its code`() {
        owners = emptyList()
        app.exit = AppExit(3)

        val error = assertIs<DaemonResponse.Error>(launch())

        assertEquals("app-exited", error.category)
        assertTrue("code 3" in error.message, error.message)
        assertTrue(app.closed)
    }

    @Test
    fun `the warm-up read does not count towards a settled tree`() {
        nodeCounts.addAll(listOf(1, 1, 40, 40))

        assertEquals(
            AppProviderState.Settled,
            assertIs<DaemonResponse.AppLaunched>(launch()).provider,
        )
        assertTrue(nodeCounts.isEmpty(), "settled on the warm-up read: $nodeCounts left")
    }

    @Test
    fun `denied access is reported and fails only when the tree is required`() {
        failure = AccessibilityErrorCode.PermissionMissing

        val launched = assertIs<DaemonResponse.AppLaunched>(launch())
        assertEquals(AppProviderState.Denied, launched.provider)
        assertFalse(app.closed)

        val error = assertIs<DaemonResponse.Error>(launch(requireTree = true))
        assertEquals("tree-not-settled", error.category)
        assertTrue(app.closed)
    }

    @Test
    fun `a missing tree is absent once the time is up`() {
        failure = AccessibilityErrorCode.NoAccessibilityTree

        val launched = assertIs<DaemonResponse.AppLaunched>(launch(timeoutMs = 50))

        assertEquals(AppProviderState.Absent, launched.provider)
    }

    @Test
    fun `Wayland needs the tree and nothing is started without it`() {
        discovery = AppWindowDiscovery.Partial

        val error = assertIs<DaemonResponse.Error>(launch())

        assertEquals("tree-required", error.category)
        assertNull(spec, "the app was started")
        assertIs<DaemonResponse.AppLaunched>(launch(requireTree = true))
    }

    @Test
    fun `a Rune launch waits for the receipt of the launched process`() {
        val launched =
            assertIs<DaemonResponse.AppLaunched>(
                launch(runeReady = true) { directory ->
                    Files.writeString(directory.resolve("dev.other.999"), """{"source":"other"}""")
                    Files.writeString(
                        directory.resolve("dev.app.100"),
                        """{"pid":100,"bundle_id":"dev.app","source":"presented"}""",
                    )
                }
            )

        assertEquals("presented", launched.runeReady)
        assertFalse(Files.exists(Path.of(spec!!.environment.getValue("RUNE_READY_DIR"))))
    }

    @Test
    fun `a Rune launch without a receipt times out and stops the app`() {
        val error = assertIs<DaemonResponse.Error>(launch(timeoutMs = 50, runeReady = true))

        assertEquals("readiness-timeout", error.category)
        assertTrue(app.closed)
    }

    @Test
    fun `a session that cannot be opened stops the app`() {
        val refused = DaemonResponse.Error(DaemonErrorCode.ShutdownInProgress, "stopping")

        assertEquals(refused, launch(openResult = refused))
        assertTrue(app.closed)
    }

    private fun launch(
        timeoutMs: Long = 10_000,
        requireTree: Boolean = false,
        runeReady: Boolean = false,
        openResult: DaemonResponse? = null,
        onStart: (Path) -> Unit = {},
    ): DaemonResponse =
        AppLaunchOperations(
                backendFactory = ::backend,
                isShutdown = { false },
                startApp = { started ->
                    spec = started
                    started.environment["RUNE_READY_DIR"]?.let { onStart(Path.of(it)) }
                    app
                },
                descendants = { children },
                createDirectory = { Files.createTempDirectory(temporary, "launch") },
                isLinux = true,
            )
            .launch(
                DaemonRequest.LaunchApp(
                    command = listOf("app"),
                    timeoutMs = timeoutMs,
                    requireTree = requireTree,
                    runeReady = runeReady,
                )
            ) { pinned, _ ->
                openedWith = pinned
                openResult ?: DaemonResponse.Opened("app-${pinned.pid}-1", pinned.pid)
            }

    private fun backend() =
        FakeAppSessionBackend(
            snapshotAction = { _, _, _, _, _ ->
                failure?.let {
                    AccessibilitySnapshotResponse.Failure(AccessibilityError(it, "no tree"))
                }
                    ?: AccessibilitySnapshotResponse.Success(
                        tree(nodeCounts.removeFirstOrNull() ?: 5)
                    )
            },
            appsAction = {
                AppWindowOwnerList(discovery, owners.map { DaemonAppSummary(it) }, emptyList())
            },
        )

    private fun tree(nodes: Int) =
        AccessibilitySnapshot(
            schemaVersion = 2,
            source = "os-accessibility",
            capturedAt = "2026-12-24T12:00:00Z",
            windows = emptyList(),
            nodes =
                List(nodes) { index ->
                    AccessibilityNode(
                        key = "w0/$index",
                        parentKey = null,
                        id = null,
                        platformRole = null,
                        role = "group",
                        name = null,
                        states = emptyList(),
                        value = null,
                        bounds = AccessibilityRect(0, 0, 1, 1),
                        onScreen = true,
                    )
                },
        )
}

internal class FakeLaunchedApp(override val pid: Long) : LaunchedApp {
    override var exit: AppExit? = null
    var closed = false
        private set

    override fun close() {
        closed = true
    }
}
