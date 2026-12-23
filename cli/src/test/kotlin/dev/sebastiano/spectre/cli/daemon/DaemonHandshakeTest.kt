package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.agent.ExperimentalSpectreAgentApi
import dev.sebastiano.spectre.agent.transport.NodeSnapshotDto
import dev.sebastiano.spectre.agent.transport.RectDto
import dev.sebastiano.spectre.agent.transport.WindowSummaryDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.ExperimentalSerializationApi

@OptIn(ExperimentalSerializationApi::class)
class DaemonHandshakeTest {
    @Test
    fun `hello request round trips through cbor with current protocol version`() {
        val wire: DaemonRequest = DaemonRequest.Hello(clientVersion = DaemonProtocol.CurrentVersion)

        val bytes = DaemonProtocol.cbor.encodeToByteArray(DaemonRequest.serializer(), wire)
        val decoded = DaemonProtocol.cbor.decodeFromByteArray(DaemonRequest.serializer(), bytes)

        val hello = assertIs<DaemonRequest.Hello>(decoded)
        assertEquals(1, hello.clientVersion.major)
        assertEquals(DaemonProtocol.CurrentVersion.minor, hello.clientVersion.minor)
    }

    @Test
    fun `version compatibility requires matching major and daemon minor not older than client`() {
        assertEquals(
            VersionCompatibility.Compatible,
            DaemonProtocol.checkCompatibility(
                client = DaemonProtocolVersion(major = 1, minor = 0),
                daemon = DaemonProtocolVersion(major = 1, minor = 1),
            ),
        )
        assertEquals(
            VersionCompatibility.MajorMismatch,
            DaemonProtocol.checkCompatibility(
                client = DaemonProtocolVersion(major = 1, minor = 0),
                daemon = DaemonProtocolVersion(major = 2, minor = 0),
            ),
        )
        assertEquals(
            VersionCompatibility.DaemonTooOld,
            DaemonProtocol.checkCompatibility(
                client = DaemonProtocolVersion(major = 1, minor = 1),
                daemon = DaemonProtocolVersion(major = 1, minor = 0),
            ),
        )
    }

    @Test
    fun `JVM process listing requires the daemon protocol minor that introduced it`() {
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 1),
            DaemonProtocol.minimumDaemonVersion(DaemonRequest.ListSessions),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 2),
            DaemonProtocol.minimumDaemonVersion(DaemonRequest.Windows(sessionId = "session-1234")),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 3),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.ListJvmProcesses(requesterPid = 1234)
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 6),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.StartRecording("session-1234", "/tmp/capture.mp4")
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 6),
            DaemonProtocol.minimumDaemonVersion(DaemonRequest.RecordingStatus("session-1234")),
        )
        // Capture and Screenshot moved to the screen-pixel floor; see the dedicated test below.
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 8),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.StartRecording(
                    sessionId = "session-1234",
                    outputPath = "/tmp/capture.mp4",
                    fullscreen = true,
                )
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 9),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.DoubleClick(sessionId = "session-1234", nodeKey = "k")
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 9),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.PressKey(sessionId = "session-1234", keyCode = 10)
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 10),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.WaitForNode(sessionId = "session-1234", tag = "x")
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 10),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.FindByText(sessionId = "session-1234", text = "hi")
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 11),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.WaitForReloadSettled(sessionId = "session-1234")
            ),
        )
        // waitUntilGone (#438) is a new discriminator: an older daemon would reject the frame
        // rather than answer it, so it floors at its own minor.
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 13),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.WaitUntilGone(sessionId = "session-1234", tag = "popup.body")
            ),
        )
    }

    @Test
    fun `client handshake uses only the response shape required by each operation`() {
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 15),
            DaemonProtocol.clientHandshakeVersion(DaemonRequest.ListSessions),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 16),
            DaemonProtocol.clientHandshakeVersion(DaemonRequest.StopRecording("session-1234")),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 19),
            DaemonProtocol.clientHandshakeVersion(DaemonRequest.Open(pid = 1234)),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 17),
            DaemonProtocol.clientHandshakeVersion(
                DaemonRequest.AccessibilityTree(processId = 1234)
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 18),
            DaemonProtocol.clientHandshakeVersion(
                DaemonRequest.AccessibilityTree(
                    processId = 1234,
                    allowAccessibilityEnable = true,
                )
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 17),
            DaemonProtocol.clientHandshakeVersion(
                DaemonRequest.Capture(
                    sessionId = "session-1234",
                    source = DaemonCaptureSource.Accessibility,
                )
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 1),
            DaemonProtocol.clientHandshakeVersion(DaemonRequest.Shutdown),
        )
    }

    @Test
    fun `a handshake below the byte-string floor marks an old client`() {
        // Screenshot pngBytes now go out as a CBOR byte string, which a 1.7-1.11 client decodes as
        // an integer array. Since minimumDaemonVersion floors screenshots at 1.12, anything lower
        // announced for that op is an old client rather than a newer one asking for less.
        assertTrue(
            DaemonProtocol.clientPredatesBinaryPayloads(
                DaemonProtocolVersion(major = 1, minor = 11)
            )
        )
        assertTrue(
            DaemonProtocol.clientPredatesBinaryPayloads(DaemonProtocolVersion(major = 1, minor = 7))
        )
    }

    @Test
    fun `a current handshake is not treated as an old client`() {
        assertFalse(DaemonProtocol.clientPredatesBinaryPayloads(DaemonProtocol.CurrentVersion))
        assertFalse(
            DaemonProtocol.clientPredatesBinaryPayloads(
                DaemonProtocol.minimumDaemonVersion(
                    DaemonRequest.Screenshot(sessionId = "session-1234", fullscreen = true)
                )
            )
        )
    }

    @Test
    fun `still requests require the screen-pixel daemon`() {
        // The daemon endpoint is `daemon-v1.sock`, stable across minors, so an upgraded CLI reaches
        // a daemon that is still running the previous build. Without this floor it would keep
        // serving dp-sized stills on the old 16 MiB budget and the upgrade would silently no-op.
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 12),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.Capture(sessionId = "session-1234", windowIndex = 0, outDir = null)
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 12),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.Capture(
                    sessionId = "session-1234",
                    windowIndex = 0,
                    outDir = null,
                    source = DaemonCaptureSource.Compose,
                )
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 17),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.Capture(
                    sessionId = "session-1234",
                    windowIndex = 0,
                    outDir = null,
                    source = DaemonCaptureSource.Accessibility,
                )
            ),
        )
        assertEquals(
            DaemonProtocolVersion(major = 1, minor = 12),
            DaemonProtocol.minimumDaemonVersion(
                DaemonRequest.Screenshot(sessionId = "session-1234", fullscreen = true)
            ),
        )
    }
}

@OptIn(ExperimentalSerializationApi::class)
class DaemonSessionCommandProtocolTest {
    @OptIn(ExperimentalSpectreAgentApi::class)
    @Test
    fun `session operation requests round trip through cbor`() {
        val requests =
            listOf<DaemonRequest>(
                DaemonRequest.Windows("session-1234"),
                DaemonRequest.AllNodes("session-1234"),
                DaemonRequest.FindByTestTag("session-1234", "submit"),
                DaemonRequest.Click("session-1234", "main:0:1"),
                DaemonRequest.TypeText("session-1234", "hello"),
                DaemonRequest.Screenshot("session-1234"),
                DaemonRequest.StartRecording("session-1234", "/tmp/capture.mp4"),
                DaemonRequest.StopRecording("session-1234"),
            )

        val decoded = requests.map(::roundTripRequest)

        assertEquals(requests, decoded)
    }

    @OptIn(ExperimentalSpectreAgentApi::class)
    @Test
    fun `session operation responses round trip through cbor`() {
        val bounds = RectDto(x = 0, y = 0, width = 100, height = 100)
        val responses =
            listOf<DaemonResponse>(
                DaemonResponse.Windows(
                    sessionId = "session-1234",
                    windows =
                        listOf(
                            WindowSummaryDto(
                                index = 0,
                                surfaceId = "main",
                                title = "Fixture",
                                isPopup = false,
                                bounds = bounds,
                            )
                        ),
                ),
                DaemonResponse.Nodes(
                    sessionId = "session-1234",
                    nodes =
                        listOf(
                            NodeSnapshotDto(
                                key = "main:0:1",
                                testTag = "submit",
                                texts = listOf("Submit"),
                                role = "Button",
                                contentDescription = null,
                                isVisible = true,
                                bounds = bounds,
                            )
                        ),
                ),
                DaemonResponse.Completed("session-1234"),
                DaemonResponse.Screenshot("session-1234", byteArrayOf(1, 2, 3)),
                DaemonResponse.RecordingStarted("session-1234", "/tmp/capture.mp4"),
                DaemonResponse.RecordingStopped("session-1234", "/tmp/capture.mp4"),
            )

        val decoded = responses.map(::roundTripResponse)

        assertEquals(responses, decoded)
    }

    @Test
    fun `recording diagnostics survive stop detach and shutdown over CBOR`() {
        val diagnostics = DaemonResponse.RecordingDiagnostics(13, true)
        val stopped =
            DaemonResponse.RecordingStopped("id", "video.mp4").also { it.diagnostics = diagnostics }
        assertEquals(
            diagnostics,
            assertIs<DaemonResponse.RecordingStopped>(roundTripResponse(stopped)).diagnostics,
        )
        val detached =
            DaemonResponse.Detached("id", "video.mp4").also { it.diagnostics = diagnostics }
        assertEquals(
            diagnostics,
            assertIs<DaemonResponse.Detached>(roundTripResponse(detached)).diagnostics,
        )
        val final =
            DaemonResponse.FinalizedRecording("id", "video.mp4").also {
                it.diagnostics = diagnostics
            }
        val shutdown = DaemonResponse.ShuttingDownWithRecordings(listOf(final))
        assertEquals(
            diagnostics,
            assertIs<DaemonResponse.ShuttingDownWithRecordings>(roundTripResponse(shutdown))
                .recordings
                .single()
                .diagnostics,
        )
    }

    @Test
    fun `session lifecycle requests round trip through cbor`() {
        val requests =
            listOf<DaemonRequest>(
                DaemonRequest.Attach(targetPid = 1234),
                DaemonRequest.Detach(sessionId = "session-1234"),
                DaemonRequest.ListSessions,
                DaemonRequest.ListJvmProcesses(requesterPid = 1234),
                DaemonRequest.Shutdown,
            )

        val decoded = requests.map(::roundTripRequest)

        assertEquals(requests, decoded)
    }

    @Test
    fun `session lifecycle responses round trip through cbor`() {
        val responses =
            listOf<DaemonResponse>(
                DaemonResponse.Attached(sessionId = "session-1234", targetPid = 1234),
                DaemonResponse.Detached(sessionId = "session-1234"),
                DaemonResponse.Sessions(
                    sessions =
                        listOf(DaemonSessionSummary(sessionId = "session-1234", targetPid = 1234))
                ),
                DaemonResponse.JvmProcesses(
                    processes = listOf(DaemonJvmProcessSummary(pid = 1234, displayName = "Fixture"))
                ),
                DaemonResponse.ShuttingDown,
                DaemonResponse.Error(code = DaemonErrorCode.SessionNotFound, message = "missing"),
            )

        val decoded = responses.map(::roundTripResponse)

        assertEquals(responses, decoded)
    }

    private fun roundTripRequest(request: DaemonRequest): DaemonRequest {
        val bytes = DaemonProtocol.cbor.encodeToByteArray(DaemonRequest.serializer(), request)
        return DaemonProtocol.cbor.decodeFromByteArray(DaemonRequest.serializer(), bytes)
    }

    private fun roundTripResponse(response: DaemonResponse): DaemonResponse {
        val bytes = DaemonProtocol.cbor.encodeToByteArray(DaemonResponse.serializer(), response)
        return DaemonProtocol.cbor.decodeFromByteArray(DaemonResponse.serializer(), bytes)
    }
}
