package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.testing.contract.AutomatorContractCorpus
import dev.sebastiano.spectre.testing.contract.AutomatorContractDriver
import dev.sebastiano.spectre.testing.contract.AutomatorTransport
import dev.sebastiano.spectre.testing.contract.ContractNode
import dev.sebastiano.spectre.testing.contract.ContractWindow
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Runs app sessions on the live AccessKit fixture, through the daemon and the packaged helper.
 *
 * It needs the built fixture (`-Dspectre.accesskit.fixture`) and an accessible desktop, so it is
 * skipped otherwise. The workflows that cite it as evidence check that it was not skipped.
 */
class AppSessionContractCorpusTest {

    @Test
    fun `contract corpus passes against a real app session`() {
        withFixtureSession { driver ->
            val result = AutomatorContractCorpus.run(driver)

            assertEquals(AutomatorTransport.App, result.transport)
            result.requireAllPassed()
            assertEquals(listOf(FIXTURE_TITLE), driver.windows().map { it.title })
            assertEquals(
                listOf("Save changes"),
                driver.findByText("Save changes").map { it.text },
            )
            assertTrue(driver.findByRole("button").any { it.text == "Open details" })
        }
    }

    @Test
    fun `compose-only operations are refused as unsupported`() {
        withFixtureSession { driver ->
            val session = driver.sessionId
            val button = driver.node("primary-button")
            val requests =
                listOf(
                    DaemonRequest.AllNodes(session),
                    DaemonRequest.FindByTestTag(session, "primary-button"),
                    DaemonRequest.Click(session, button.key),
                    DaemonRequest.TypeText(session, "text"),
                    DaemonRequest.WaitForNode(session, tag = "primary-button"),
                )
            for (request in requests) {
                val error = assertIs<DaemonResponse.Error>(driver.handle(request), "$request")
                assertEquals(DaemonErrorCode.UnsupportedForSession, error.code, "$request")
                assertTrue(error.message.startsWith("unsupported-for-session: "), error.message)
            }
        }
    }

    @Test
    fun `an action changes the app and is refused on a disabled control`() {
        withFixtureSession { driver ->
            val toggled = driver.act("newsletter", "toggle")
            assertEquals("complete" to "observed", toggled.submission to toggled.effect)
            assertTrue("checked" !in driver.node("newsletter").states)

            val refused = driver.act("disabled-button", "press")
            assertEquals("none" to "not-checked", refused.submission to refused.effect)
        }
    }

    @Test
    fun `a ref from a detached session is refused`() {
        withFixtureSession { driver ->
            val old = assertNotNull(driver.node("newsletter").ref)
            driver.reopen()

            val error =
                assertIs<DaemonResponse.Error>(
                    driver.handle(DaemonRequest.Act(driver.sessionId, old, "toggle"))
                )

            assertEquals(AppSessionErrorCode.StaleRef.wireName, error.category)
            assertTrue(error.message.startsWith("stale-ref: "), error.message)
        }
    }

    @Test
    fun `a still shows the window that the session reports`() {
        withFixtureSession { driver ->
            val window = driver.appWindows().single()
            // An X11 still covers the client area; the other systems include the window's border.
            val onLinux = System.getProperty("os.name").startsWith("Linux")
            val frame = assertNotNull(if (onLinux) window.contentFrame else window.outerFrame)

            val shot =
                assertIs<DaemonResponse.Screenshot>(
                    driver.handle(DaemonRequest.Screenshot(driver.sessionId))
                )

            val image = ImageIO.read(shot.pngBytes.inputStream())
            // macOS reports frames in points, and a still has the display's pixels.
            val onMac = System.getProperty("os.name").startsWith("Mac")
            val scale = if (onMac) assertNotNull(window.scale) else 1.0
            assertEquals(
                (frame.width * scale).roundToInt() to (frame.height * scale).roundToInt(),
                image.width to image.height,
            )
        }
    }

    @Test
    fun `an app that exits is reported instead of read as an empty tree`() {
        withFixtureSession { driver ->
            driver.stopFixture()

            val response =
                driver.handle(DaemonRequest.AccessibilityTree(sessionId = driver.sessionId))

            val failure = assertIs<DaemonResponse.AccessibilityErrorResult>(response).error
            assertEquals(AccessibilityErrorCode.TargetExited, failure.code, failure.message)
        }
    }

    private fun withFixtureSession(block: (RealAppSessionDriver) -> Unit) {
        val fixture = System.getProperty("spectre.accesskit.fixture").orEmpty()
        assumeTrue(fixture.isNotEmpty(), "Requires -Dspectre.accesskit.fixture=<executable>")
        val executable = Path.of(fixture)
        assertTrue(Files.isRegularFile(executable), "no fixture executable at $executable")
        RealAppSessionDriver(executable).use(block)
    }
}

private const val FIXTURE_TITLE = "Spectre AccessKit Fixture"
private const val READY_MARKER = "SPECTRE_ACCESSKIT_FIXTURE_READY"
private const val TREE_WAIT_MS = 15_000L
private const val READ_TIMEOUT_MS = 5_000L

/** App-session driver over the daemon's own request handling and the real platform helper. */
private class RealAppSessionDriver(executable: Path) : AutomatorContractDriver {
    override val transport: AutomatorTransport = AutomatorTransport.App

    private val fixture: Process =
        ProcessBuilder(executable.toString()).redirectErrorStream(true).start()
    private val registry = DaemonSessionRegistry()
    var sessionId: String = ""
        private set

    init {
        try {
            val ready = fixture.inputReader().readLine().orEmpty()
            check(READY_MARKER in ready) { "fixture did not start: $ready" }
            sessionId = open()
            awaitTree()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun handle(request: DaemonRequest): DaemonResponse = registry.handle(request)

    private fun open(): String =
        when (val response = handle(DaemonRequest.Open(fixture.pid()))) {
            is DaemonResponse.Opened -> response.sessionId
            else -> error("could not open an app session: $response")
        }

    fun reopen() {
        handle(DaemonRequest.Detach(sessionId))
        sessionId = open()
    }

    fun stopFixture() {
        fixture.destroyForcibly()
        check(fixture.waitFor(10, TimeUnit.SECONDS)) { "the fixture did not exit" }
    }

    fun appWindows(): List<AppWindowSummary> =
        when (val response = handle(DaemonRequest.Windows(sessionId))) {
            is DaemonResponse.AppWindows -> response.windows
            else -> error("could not list windows: $response")
        }

    private fun find(role: String? = null, name: String? = null, id: String? = null) =
        when (
            val response =
                handle(
                    DaemonRequest.FindAppNode(
                        sessionId,
                        id = id,
                        role = role,
                        name = name,
                        timeoutMs = READ_TIMEOUT_MS,
                    )
                )
        ) {
            is DaemonResponse.AppNodes -> response.nodes
            else -> error("find failed: $response")
        }

    fun node(id: String): AccessibilityNode = find(id = id).single()

    fun act(id: String, action: String): DaemonResponse.Acted =
        when (
            val response =
                handle(
                    DaemonRequest.Act(
                        sessionId,
                        checkNotNull(node(id).ref),
                        action,
                        timeoutMs = READ_TIMEOUT_MS,
                    )
                )
        ) {
            is DaemonResponse.Acted -> response
            else -> error("$action on $id failed: $response")
        }

    /** The provider publishes its tree shortly after the window appears. */
    private fun awaitTree() {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TREE_WAIT_MS)
        while (true) {
            val last = runCatching { find(id = "primary-button") }
            if (last.getOrNull().orEmpty().isNotEmpty()) return
            check(System.nanoTime() < deadline) { "the fixture tree did not appear: $last" }
            Thread.sleep(100)
        }
    }

    override fun windows(): List<ContractWindow> =
        appWindows().map { ContractWindow(it.nativeId ?: it.providerKey.orEmpty(), it.title) }

    override fun allNodes(): List<ContractNode> =
        when (
            val response =
                handle(
                    DaemonRequest.AccessibilityTree(
                        sessionId = sessionId,
                        timeoutMs = READ_TIMEOUT_MS,
                    )
                )
        ) {
            is DaemonResponse.AccessibilitySnapshotResult ->
                response.snapshot.nodes.map(::contractNode)
            else -> error("tree failed: $response")
        }

    override fun findByTestTag(tag: String): List<ContractNode> = emptyList()

    override fun findByText(text: String, exact: Boolean): List<ContractNode> {
        require(exact) { "app sessions match names exactly" }
        return find(name = text).map(::contractNode)
    }

    override fun findByContentDescription(description: String): List<ContractNode> = emptyList()

    override fun findByRole(role: String): List<ContractNode> =
        find(role = role).map(::contractNode)

    override fun click(nodeKey: String) = refuse(DaemonRequest.Click(sessionId, nodeKey))

    override fun typeText(text: String) = refuse(DaemonRequest.TypeText(sessionId, text))

    private fun refuse(request: DaemonRequest) {
        val response = handle(request)
        check(response !is DaemonResponse.Error) { response }
    }

    private fun contractNode(node: AccessibilityNode) =
        ContractNode(key = node.key, testTag = null, text = node.name)

    override fun close() {
        registry.close()
        fixture.destroyForcibly()
        fixture.waitFor(10, TimeUnit.SECONDS)
    }
}
