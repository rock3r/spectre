package dev.sebastiano.spectre.cli

import dev.sebastiano.spectre.cli.daemon.AccessibilityNode
import dev.sebastiano.spectre.cli.daemon.AccessibilityRect
import dev.sebastiano.spectre.cli.daemon.AccessibilitySnapshot
import dev.sebastiano.spectre.cli.daemon.AppWindowDiscovery
import dev.sebastiano.spectre.cli.daemon.AppWindowSummary
import dev.sebastiano.spectre.cli.daemon.DaemonRequest
import dev.sebastiano.spectre.cli.daemon.DaemonResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class AppSessionCliTest {

    @Test
    fun `open sends pid and window selector and prints stable JSON`() {
        val output = StringBuilder()
        var seen: DaemonRequest? = null
        val cli =
            SpectreCli(
                request = { request ->
                    seen = request
                    DaemonResponse.Opened(sessionId = "app-42-1", targetPid = 42)
                },
                output = output,
            )

        assertEquals(
            0,
            cli.run(listOf("open", "--pid", "42", "--window", "title:Details", "--json")),
        )
        assertEquals(DaemonRequest.Open(pid = 42, window = "title:Details"), seen)
        assertEquals(
            "{\"version\":1,\"id\":\"app-42-1\",\"sessionId\":\"app-42-1\",\"pid\":42," +
                "\"sessionInfo\":null}\n",
            output.toString(),
        )
    }

    @Test
    fun `app windows print partial discovery and bindings in human and JSON output`() {
        val response =
            DaemonResponse.AppWindows(
                sessionId = "app-42-1",
                discovery = AppWindowDiscovery.Partial,
                windows =
                    listOf(
                        AppWindowSummary(
                            index = 0,
                            nativeId = null,
                            title = "Rune",
                            outerFrame = AccessibilityRect(0, 0, 640, 480),
                            contentFrame = AccessibilityRect(0, 0, 640, 480),
                            boundsSpace = "window",
                            bindings = listOf("provider-frame"),
                        )
                    ),
                notes = listOf("discovery is partial: no compositor window list"),
            )
        val human = StringBuilder()
        val humanCli =
            SpectreCli(
                request = { request ->
                    assertEquals(DaemonRequest.Windows("app-42-1"), request)
                    response
                },
                output = human,
            )
        assertEquals(0, humanCli.run(listOf("windows", "app-42-1")))
        assertTrue(human.contains("Window discovery is partial."), human.toString())
        assertTrue(human.contains("provider-frame"), human.toString())
        assertTrue(human.contains("Rune"), human.toString())

        val json = StringBuilder()
        val jsonCli =
            SpectreCli(
                request = { response },
                output = json,
            )
        assertEquals(0, jsonCli.run(listOf("windows", "app-42-1", "--json")))
        val body = Json.parseToJsonElement(json.toString().trim()).jsonObject
        assertEquals("partial", body.getValue("discovery").jsonPrimitive.content)
        assertTrue(body.toString().contains("provider-frame"))
    }

    @Test
    fun `find app selectors print keys and opaque refs`() {
        val output = StringBuilder()
        var seen: DaemonRequest? = null
        val cli =
            SpectreCli(
                request = { request ->
                    seen = request
                    DaemonResponse.AppNodes(
                        sessionId = "app-42-1",
                        nodes =
                            listOf(
                                AccessibilityNode(
                                    key = "w0/opener",
                                    parentKey = "w0/root",
                                    id = "opener",
                                    platformRole = "AXButton",
                                    role = "button",
                                    name = "Open",
                                    states = listOf("enabled"),
                                    value = null,
                                    bounds = AccessibilityRect(0, 0, 20, 20),
                                    onScreen = true,
                                    ref = "opaque-ref",
                                )
                            ),
                    )
                },
                output = output,
            )
        assertEquals(
            0,
            cli.run(
                listOf(
                    "find",
                    "app-42-1",
                    "--id",
                    "opener",
                    "--role",
                    "button",
                    "--state",
                    "enabled",
                    "--window",
                    "w0",
                    "--json",
                )
            ),
        )
        assertEquals(
            DaemonRequest.FindAppNode(
                sessionId = "app-42-1",
                id = "opener",
                role = "button",
                states = listOf("enabled"),
                window = "w0",
            ),
            seen,
        )
        val body = Json.parseToJsonElement(output.toString().trim()).jsonObject
        val node = body.getValue("nodes").let { it as kotlinx.serialization.json.JsonArray }[0]
        val nodeObject = node as kotlinx.serialization.json.JsonObject
        assertEquals("w0/opener", nodeObject.getValue("key").jsonPrimitive.content)
        assertEquals("opaque-ref", nodeObject.getValue("ref").jsonPrimitive.content)
    }

    @Test
    fun `open prints human-readable app session output`() {
        val output = StringBuilder()
        val cli =
            SpectreCli(
                request = { DaemonResponse.Opened(sessionId = "app-42-1", targetPid = 42) },
                output = output,
            )

        assertEquals(0, cli.run(listOf("open", "--pid", "42")))
        assertEquals("app-42-1 (pid 42)\n", output.toString())
    }

    @Test
    fun `open tree and detach cover an app session through the CLI`() {
        val output = StringBuilder()
        val seen = mutableListOf<DaemonRequest>()
        val cli =
            SpectreCli(
                request = { request ->
                    seen += request
                    when (request) {
                        is DaemonRequest.Open ->
                            DaemonResponse.Opened("app-${request.pid}-1", request.pid)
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
                },
                output = output,
            )

        assertEquals(0, cli.run(listOf("open", "--pid", "42")))
        assertEquals(0, cli.run(listOf("a11y", "tree", "--session", "app-42-1")))
        assertEquals(0, cli.run(listOf("detach", "app-42-1")))

        assertEquals(
            listOf(
                DaemonRequest.Open(42, null),
                DaemonRequest.AccessibilityTree(sessionId = "app-42-1"),
                DaemonRequest.Detach("app-42-1"),
            ),
            seen,
        )
        assertIs<DaemonRequest.Open>(seen.first())
        val detachedLine = output.lines().last { it.isNotBlank() }
        assertTrue(detachedLine.contains("Detached app-42-1"), output.toString())
        // The tree output line is schema-v2 JSON.
        assertTrue(
            output.lines().any { line ->
                runCatching {
                    Json.parseToJsonElement(line)
                }
                    .isSuccess
            },
            output.toString(),
        )
    }
}
