package dev.sebastiano.spectre.cli

import dev.sebastiano.spectre.cli.daemon.AccessibilitySnapshot
import dev.sebastiano.spectre.cli.daemon.DaemonRequest
import dev.sebastiano.spectre.cli.daemon.DaemonResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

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
