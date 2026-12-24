package dev.sebastiano.spectre.cli.mcp

import dev.sebastiano.spectre.cli.daemon.AccessibilitySnapshot
import dev.sebastiano.spectre.cli.daemon.AppWindowDiscovery
import dev.sebastiano.spectre.cli.daemon.AppWindowSummary
import dev.sebastiano.spectre.cli.daemon.DaemonRequest
import dev.sebastiano.spectre.cli.daemon.DaemonResponse
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class AppSessionMcpTest {

    @Test
    fun `open tool sends pid and window and returns the app session`() = runBlocking {
        var seen: DaemonRequest? = null
        val server = SpectreMcpServer.create { request ->
            seen = request
            DaemonResponse.Opened("app-42-1", 42)
        }

        val result =
            invokeTool(
                server,
                "open",
                buildJsonObject {
                    put("pid", 42)
                    put("window", "Details")
                },
            )

        assertTrue(result.isError != true, result.toString())
        assertEquals(DaemonRequest.Open(pid = 42, window = "Details"), seen)
        val body = Json.parseToJsonElement((result.content.single() as TextContent).text).jsonObject
        assertEquals("app-42-1", body.getValue("sessionId").jsonPrimitive.content)
        assertEquals(42, body.getValue("targetPid").jsonPrimitive.content.toInt())
    }

    @Test
    fun `open tree and detach cover an app session through MCP`() = runBlocking {
        val seen = mutableListOf<DaemonRequest>()
        val server = SpectreMcpServer.create { request ->
            seen += request
            when (request) {
                is DaemonRequest.Open -> DaemonResponse.Opened("app-${request.pid}-1", request.pid)
                is DaemonRequest.AccessibilityTree ->
                    DaemonResponse.AccessibilitySnapshotResult(
                        AccessibilitySnapshot(
                            2,
                            "os-accessibility",
                            "2026-11-25T12:34:56Z",
                            emptyList(),
                            emptyList(),
                        )
                    )
                is DaemonRequest.Detach -> DaemonResponse.Detached(request.sessionId)
                else -> error("unexpected request $request")
            }
        }

        val opened = invokeTool(server, "open", buildJsonObject { put("pid", 42) })
        assertTrue(opened.isError != true, opened.toString())
        val tree =
            invokeTool(
                server,
                "accessibility_tree",
                buildJsonObject { put("session_id", "app-42-1") },
            )
        assertTrue(tree.isError != true, tree.toString())
        val detached =
            invokeTool(
                server,
                "detach",
                buildJsonObject { put("session_id", "app-42-1") },
            )
        assertTrue(detached.isError != true, detached.toString())

        assertEquals(
            listOf(
                DaemonRequest.Open(42, null),
                DaemonRequest.AccessibilityTree(sessionId = "app-42-1"),
                DaemonRequest.Detach("app-42-1"),
            ),
            seen,
        )
    }

    @Test
    fun `windows tool returns app windows with partial discovery`() = runBlocking {
        val server = SpectreMcpServer.create { request ->
            assertEquals(DaemonRequest.Windows("app-42-1"), request)
            DaemonResponse.AppWindows(
                sessionId = "app-42-1",
                discovery = AppWindowDiscovery.Partial,
                windows = listOf(AppWindowSummary(index = 0, title = "Rune")),
                notes = listOf("discovery is partial"),
            )
        }

        val result =
            invokeTool(
                server,
                "windows",
                buildJsonObject { put("session_id", "app-42-1") },
            )

        assertTrue(result.isError != true, result.toString())
        val body = Json.parseToJsonElement((result.content.single() as TextContent).text).jsonObject
        assertEquals("partial", body.getValue("discovery").jsonPrimitive.content)
    }

    @Test
    fun `find tool forwards app selectors and returns refs`() = runBlocking {
        var seen: DaemonRequest? = null
        val server = SpectreMcpServer.create { request ->
            seen = request
            DaemonResponse.AppNodes("app-42-1", emptyList())
        }

        val result =
            invokeTool(
                server,
                "find",
                buildJsonObject {
                    put("session_id", "app-42-1")
                    put("id", "opener")
                    put("role", "button")
                    put("name", "Open")
                    put("state", "enabled")
                    put("window", "w0")
                },
            )

        assertTrue(result.isError != true, result.toString())
        assertEquals(
            DaemonRequest.FindAppNode(
                sessionId = "app-42-1",
                id = "opener",
                role = "button",
                name = "Open",
                states = listOf("enabled"),
                window = "w0",
            ),
            seen,
        )
    }

    @Test
    fun `open tool rejects non-positive pid and blank window`() = runBlocking {
        val server = SpectreMcpServer.create { error("server must not receive invalid arguments") }

        val badPid = invokeTool(server, "open", buildJsonObject { put("pid", 0) })
        assertTrue(badPid.isError == true)
        val badWindow =
            invokeTool(
                server,
                "open",
                buildJsonObject {
                    put("pid", 42)
                    put("window", " ")
                },
            )
        assertTrue(badWindow.isError == true)
    }
}
