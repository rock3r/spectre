package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.cli.daemon.DaemonErrorCode.OperationFailed
import dev.sebastiano.spectre.cli.daemon.DaemonErrorCode.UnsupportedForSession
import dev.sebastiano.spectre.core.app.ActionEffect
import dev.sebastiano.spectre.core.app.ActionOutcome
import dev.sebastiano.spectre.core.app.ActionSubmission
import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.PinnedProcess
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DaemonAppSessionTest {

    @Test
    fun `open creates app sessions keyed by id alongside an attach session on the same pid`() {
        val fixture = fixture()
        val attached =
            assertIs<DaemonResponse.Attached>(fixture.registry.handle(DaemonRequest.Attach(44)))
        assertEquals("pid-44", attached.sessionId)

        val first =
            assertIs<DaemonResponse.Opened>(fixture.registry.handle(DaemonRequest.Open(pid = 44)))
        val second =
            assertIs<DaemonResponse.Opened>(fixture.registry.handle(DaemonRequest.Open(pid = 44)))

        assertEquals("app-44-1", first.sessionId)
        assertEquals(44, first.targetPid)
        assertEquals("app-44-2", second.sessionId)
        val sessions =
            assertIs<DaemonResponse.Sessions>(fixture.registry.handle(DaemonRequest.ListSessions))
        assertEquals(
            listOf("pid-44", "app-44-1", "app-44-2"),
            sessions.sessions.map { it.sessionId },
        )
        assertEquals(listOf(44L, 44L, 44L), sessions.sessions.map { it.targetPid })
    }

    @Test
    fun `detaching an app session leaves the attached session on the same pid alive`() {
        val fixture = fixture()
        val attached =
            assertIs<DaemonResponse.Attached>(fixture.registry.handle(DaemonRequest.Attach(44)))
        val opened =
            assertIs<DaemonResponse.Opened>(fixture.registry.handle(DaemonRequest.Open(44)))

        assertIs<DaemonResponse.Detached>(
            fixture.registry.handle(DaemonRequest.Detach(opened.sessionId))
        )

        val sessions =
            assertIs<DaemonResponse.Sessions>(fixture.registry.handle(DaemonRequest.ListSessions))
        assertEquals(listOf(attached.sessionId), sessions.sessions.map { it.sessionId })
    }

    @Test
    fun `window selectors parse index title and id forms`() {
        assertEquals(AppWindowSelector.Index(2), AppWindowSelector.parse("2"))
        assertEquals(AppWindowSelector.Index(1), AppWindowSelector.parse("index:1"))
        assertEquals(AppWindowSelector.Title("Details"), AppWindowSelector.parse("Details"))
        assertEquals(AppWindowSelector.Title("2"), AppWindowSelector.parse("title:2"))
        assertEquals(AppWindowSelector.NativeId("w1"), AppWindowSelector.parse("id:w1"))
        kotlin.test.assertFailsWith<IllegalArgumentException> { AppWindowSelector.parse(" ") }
        kotlin.test.assertFailsWith<IllegalArgumentException> { AppWindowSelector.parse("id:") }
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            AppWindowSelector.parse("index:-1")
        }
    }

    @Test
    fun `open pin failure fails closed without creating a session`() {
        val fixture =
            fixture(
                backend =
                    FakeAppSessionBackend(
                        pinAction = { pid ->
                            throw AppSessionBackendException(
                                "target-not-found",
                                "process $pid was not found",
                            )
                        }
                    )
            )

        val response = fixture.registry.handle(DaemonRequest.Open(pid = 44))

        val error = assertIs<DaemonResponse.Error>(response)
        assertEquals(OperationFailed, error.code)
        assertEquals("target-not-found", error.category)
        assertTrue(error.message.contains("target-not-found"))
        val sessions =
            assertIs<DaemonResponse.Sessions>(fixture.registry.handle(DaemonRequest.ListSessions))
        assertTrue(sessions.sessions.isEmpty())
        assertEquals(1, fixture.backend.closeCount)
    }

    @Test
    fun `app session tree uses the pinned helper and filters the selected window`() {
        val fixture =
            fixture(
                backend =
                    FakeAppSessionBackend(
                        snapshotAction = { _, _, _, _, _ ->
                            AccessibilitySnapshotResponse.Success(
                                snapshot(
                                    windows =
                                        listOf(
                                            AccessibilityWindow(
                                                "w0",
                                                "First",
                                                AccessibilityRect(0, 0, 10, 10),
                                                BoundsSpace.Screen,
                                            ),
                                            AccessibilityWindow(
                                                "w1",
                                                "Second",
                                                AccessibilityRect(0, 0, 20, 20),
                                                BoundsSpace.Screen,
                                            ),
                                        ),
                                    nodes =
                                        listOf(
                                            node("w0/root", null),
                                            node("w1/root", null),
                                            node("w1/child", "w1/root"),
                                        ),
                                )
                            )
                        }
                    )
            )
        val opened =
            assertIs<DaemonResponse.Opened>(
                fixture.registry.handle(DaemonRequest.Open(pid = 44, window = "title:Second"))
            )

        val response =
            fixture.registry.handle(
                DaemonRequest.AccessibilityTree(sessionId = opened.sessionId, windowIndex = 0)
            )

        val success = assertIs<DaemonResponse.AccessibilitySnapshotResult>(response)
        assertEquals(listOf("w1"), success.snapshot.windows.map { it.key })
        assertEquals(listOf("w1/root", "w1/child"), success.snapshot.nodes.map { it.key })
        assertEquals(PinnedProcess(44, "fake-start-44"), fixture.backend.pinnedProcess)
    }

    @Test
    fun `app session tree surfaces target exited from the helper`() {
        val fixture =
            fixture(
                backend =
                    FakeAppSessionBackend(
                        snapshotAction = { _, _, _, _, _ ->
                            AccessibilitySnapshotResponse.Failure(
                                AccessibilityError(
                                    AccessibilityErrorCode.TargetExited,
                                    "process 44 exited",
                                )
                            )
                        }
                    )
            )
        val opened =
            assertIs<DaemonResponse.Opened>(fixture.registry.handle(DaemonRequest.Open(44)))

        val failure =
            assertIs<DaemonResponse.AccessibilityErrorResult>(
                fixture.registry.handle(
                    DaemonRequest.AccessibilityTree(sessionId = opened.sessionId)
                )
            )

        assertEquals(AccessibilityErrorCode.TargetExited, failure.error.code)
    }

    @Test
    fun `pinned pid reuse fails closed through the app session tree`() {
        val fixture =
            fixture(
                backend =
                    FakeAppSessionBackend(
                        snapshotAction = { _, _, _, _, _ ->
                            AccessibilitySnapshotResponse.Failure(
                                AccessibilityError(
                                    AccessibilityErrorCode.TargetExited,
                                    "pid reused after the process exited",
                                )
                            )
                        }
                    )
            )
        val opened =
            assertIs<DaemonResponse.Opened>(fixture.registry.handle(DaemonRequest.Open(44)))

        val failure =
            assertIs<DaemonResponse.AccessibilityErrorResult>(
                fixture.registry.handle(
                    DaemonRequest.AccessibilityTree(sessionId = opened.sessionId)
                )
            )

        assertEquals(AccessibilityErrorCode.TargetExited, failure.error.code)
        assertTrue(failure.error.message.contains("reused"))
    }

    @Test
    fun `commands the app session lacks fail with unsupported-for-session and name the operation`() {
        val fixture = fixture()
        val opened =
            assertIs<DaemonResponse.Opened>(fixture.registry.handle(DaemonRequest.Open(44)))
        val sessionId = opened.sessionId

        val checks =
            listOf(
                DaemonRequest.AllNodes(sessionId) to "a11y tree --session",
                DaemonRequest.FindByTestTag(sessionId, "tag") to "test tag",
                DaemonRequest.Click(sessionId, "w0/root") to "click",
                DaemonRequest.WaitForNode(sessionId, tag = "never") to "waitForNode",
                DaemonRequest.WaitForReloadSettled(sessionId) to "waitForReloadSettled",
            )
        for ((request, operation) in checks) {
            val error = assertIs<DaemonResponse.Error>(fixture.registry.handle(request))
            assertEquals(UnsupportedForSession, error.code, operation)
            assertEquals(AppSessionErrorCode.UnsupportedForSession.wireName, error.category)
            assertTrue(error.message.contains(operation), error.message)
        }
    }

    @Test
    fun `capture refuses a unique title and frame match and writes no files`() {
        val fixture = fixture()
        val opened =
            assertIs<DaemonResponse.Opened>(
                fixture.registry.handle(DaemonRequest.Open(44, window = "title:Fixture"))
            )
        val outDir = java.nio.file.Files.createTempDirectory("app-capture-")
        try {
            for (source in DaemonCaptureSource.entries) {
                val error =
                    assertIs<DaemonResponse.Error>(
                        fixture.registry.handle(
                            DaemonRequest.Capture(
                                opened.sessionId,
                                outDir = outDir.toString(),
                                source = source,
                            )
                        )
                    )
                assertEquals(AppSessionErrorCode.UnsupportedForBinding.wireName, error.category)
            }
            assertEquals(emptyList(), outDir.toFile().list().orEmpty().toList())
        } finally {
            outDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `listing apps names each process and closes the helper`() {
        var closed = false
        val self = ProcessHandle.current().pid()
        val helper = FakeAppSessionBackend(closeAction = { closed = true })
        val registry =
            DaemonSessionRegistry(
                hotReloadSessionFactory = { null },
                attachAutomator = { TestDaemonSessionAutomator() },
                appSessionBackendFactory = {
                    object : AppSessionBackend by helper {
                        override fun apps() =
                            AppWindowOwnerList(
                                AppWindowDiscovery.Complete,
                                listOf(DaemonAppSummary(self, windowTitles = listOf("Main"))),
                                emptyList(),
                            )
                    }
                },
            )

        val apps = assertIs<DaemonResponse.Apps>(registry.handle(DaemonRequest.ListApps))

        val app = apps.apps.single()
        assertEquals(self, app.pid)
        assertTrue(app.name.orEmpty().startsWith("java"), "name: ${app.name}")
        assertTrue(closed)
    }

    @Test
    fun `detach cancels a stuck app session tree read and does not block`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fixture =
            fixture(
                backend =
                    FakeAppSessionBackend(
                        snapshotAction = { _, _, _, _, _ ->
                            entered.countDown()
                            release.await(10, TimeUnit.SECONDS)
                            AccessibilitySnapshotResponse.Success(snapshot())
                        },
                        closeAction = { release.countDown() },
                    )
            )
        val opened =
            assertIs<DaemonResponse.Opened>(fixture.registry.handle(DaemonRequest.Open(44)))
        val pool = Executors.newFixedThreadPool(2)
        try {
            val tree =
                pool.submit<DaemonResponse> {
                    fixture.registry.handle(
                        DaemonRequest.AccessibilityTree(sessionId = opened.sessionId)
                    )
                }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val detached =
                pool.submit<DaemonResponse> {
                    fixture.registry.handle(DaemonRequest.Detach(opened.sessionId))
                }
            val detachResponse = detached.get(3, TimeUnit.SECONDS)
            assertIs<DaemonResponse.Detached>(detachResponse)
            assertEquals(1, fixture.backend.closeCount)
            val treeResponse = tree.get(3, TimeUnit.SECONDS)
            val error = assertIs<DaemonResponse.Error>(treeResponse)
            assertTrue(error.message.contains("detached"), error.message)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `app session close releases its helper but never signals the target`() {
        val fixture = fixture()
        val opened =
            assertIs<DaemonResponse.Opened>(fixture.registry.handle(DaemonRequest.Open(44)))
        assertIs<DaemonResponse.Detached>(
            fixture.registry.handle(DaemonRequest.Detach(opened.sessionId))
        )
        assertEquals(1, fixture.backend.closeCount)
        assertEquals(listOf<Long>(), fixture.backend.destroyedTargets)
    }

    private fun fixture(backend: FakeAppSessionBackend = FakeAppSessionBackend()): Fixture {
        val registry =
            DaemonSessionRegistry(
                hotReloadSessionFactory = { null },
                attachAutomator = { TestDaemonSessionAutomator() },
                appSessionBackendFactory = { backend },
            )
        return Fixture(registry, backend)
    }

    private data class Fixture(
        val registry: DaemonSessionRegistry,
        val backend: FakeAppSessionBackend,
    )

    private fun snapshot(
        windows: List<AccessibilityWindow> = emptyList(),
        nodes: List<AccessibilityNode> = emptyList(),
    ) =
        AccessibilitySnapshot(
            schemaVersion = 2,
            source = "os-accessibility",
            capturedAt = "2026-11-25T12:34:56Z",
            windows = windows,
            nodes = nodes,
        )

    private fun node(key: String, parentKey: String?) =
        AccessibilityNode(
            key = key,
            parentKey = parentKey,
            id = null,
            platformRole = null,
            role = "group",
            name = key,
            states = emptyList(),
            value = null,
            bounds = AccessibilityRect(0, 0, 10, 10),
            onScreen = true,
        )
}

internal class FakeAppSessionBackend(
    private val pinAction: (Long) -> PinnedProcess = { pid ->
        PinnedProcess(pid, "fake-start-$pid")
    },
    private val snapshotAction:
        (PinnedProcess, Int, Int, Long, Boolean) -> AccessibilitySnapshotResponse =
        { _, _, _, _, _ ->
            AccessibilitySnapshotResponse.Success(
                AccessibilitySnapshot(
                    2,
                    "os-accessibility",
                    "2026-11-25T12:34:56Z",
                    listOf(
                        AccessibilityWindow(
                            "w0",
                            "Fixture",
                            AccessibilityRect(0, 0, 10, 10),
                            BoundsSpace.Screen,
                        )
                    ),
                    listOf(
                        AccessibilityNode(
                            "w0/root",
                            null,
                            null,
                            null,
                            "window",
                            "Fixture",
                            emptyList(),
                            null,
                            AccessibilityRect(0, 0, 10, 10),
                            true,
                        )
                    ),
                )
            )
        },
    private val windowsAction: (PinnedProcess, Boolean) -> AppSessionWindowList = { _, _ ->
        AppSessionWindowList(
            discovery = AppWindowDiscovery.Complete,
            windows =
                listOf(
                    AppWindowSummary(
                        index = 0,
                        nativeId = "42",
                        title = "Fixture",
                        outerFrame = AccessibilityRect(0, 0, 10, 10),
                        contentFrame = AccessibilityRect(0, 0, 10, 10),
                        scale = 1.0,
                        display = ":99",
                        boundsSpace = "screen",
                        bindings = listOf("native-window"),
                    )
                ),
            notes = emptyList(),
        )
    },
    private val actAction: (Long, String, String, String?, Long) -> ActionOutcome =
        { _, _, _, _, _ ->
            ActionOutcome(ActionSubmission.Complete, ActionEffect.NotChecked)
        },
    private val closeAction: () -> Unit = {},
    private val appsAction: () -> AppWindowOwnerList = { error("apps was not expected") },
) : AppSessionBackend {
    override fun apps(): AppWindowOwnerList = appsAction()

    var pinnedProcess: PinnedProcess? = null
        private set

    var closeCount: Int = 0
        private set

    val destroyedTargets: MutableList<Long> = mutableListOf()

    override fun pin(pid: Long): PinnedProcess {
        val pinned = pinAction(pid)
        pinnedProcess = pinned
        return pinned
    }

    private var nextSnapshotId = 0L

    override fun snapshot(
        pinned: PinnedProcess,
        maximumDepth: Int,
        maximumNodeCount: Int,
        timeoutMs: Long,
        allowAccessibilityEnable: Boolean,
    ): AccessibilitySnapshotResponse {
        pinnedProcess = pinned
        val response =
            snapshotAction(
                pinned,
                maximumDepth,
                maximumNodeCount,
                timeoutMs,
                allowAccessibilityEnable,
            )
        if (response is AccessibilitySnapshotResponse.Success && response.snapshotId == null) {
            nextSnapshotId += 1
            return response.copy(snapshotId = nextSnapshotId)
        }
        return response
    }

    override fun windows(
        pinned: PinnedProcess,
        allowAccessibilityEnable: Boolean,
    ): AppSessionWindowList {
        pinnedProcess = pinned
        return windowsAction(pinned, allowAccessibilityEnable)
    }

    override fun act(
        snapshotId: Long,
        nodeKey: String,
        action: String,
        value: String?,
        timeoutMs: Long,
    ): ActionOutcome = actAction(snapshotId, nodeKey, action, value, timeoutMs)

    override fun close() {
        closeCount += 1
        closeAction()
    }
}
