package dev.sebastiano.spectre.cli.mcp

import dev.sebastiano.spectre.cli.daemon.DaemonRequest
import dev.sebastiano.spectre.cli.daemon.DaemonResponse
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun registerFindTool(server: Server, request: (DaemonRequest) -> DaemonResponse) {
    val properties = buildJsonObject {
        put("session_id", buildJsonObject { put("type", "string") })
        put("test_tag", buildJsonObject { put("type", "string") })
        put("id", buildJsonObject { put("type", "string") })
        put("role", buildJsonObject { put("type", "string") })
        put("name", buildJsonObject { put("type", "string") })
        put("state", buildJsonObject { put("type", "string") })
        put("window", buildJsonObject { put("type", "string") })
    }
    server.addTool(
        name = "find",
        description =
            "Find nodes. On attached sessions pass a Compose test_tag; on app sessions use " +
                "id, role, name, state and window selectors. App nodes carry key and an opaque " +
                "ref for act.",
        inputSchema = ToolSchema(properties = properties, required = listOf("session_id")),
    ) { call ->
        val sessionId =
            requireNotNull(call.findString("session_id")) {
                "MCP tool argument 'session_id' must be a string"
            }
        val testTag = call.findString("test_tag")
        val id = call.findString("id")
        val role = call.findString("role")
        val name = call.findString("name")
        val state = call.findString("state")
        val window = call.findString("window")
        val appSelector =
            id != null || role != null || name != null || state != null || window != null
        require(testTag != null || appSelector) {
            "find requires test_tag or an app selector (id, role, name, state, window)"
        }
        require(testTag == null || !appSelector) {
            "test_tag cannot be combined with app selectors"
        }
        if (testTag != null) {
            request(DaemonRequest.FindByTestTag(sessionId, testTag)).findAsResult {
                it is DaemonResponse.Nodes
            }
        } else {
            request(
                    DaemonRequest.FindAppNode(
                        sessionId = sessionId,
                        id = id,
                        role = role,
                        name = name,
                        states = listOfNotNull(state),
                        window = window,
                    )
                )
                .findAsResult { it is DaemonResponse.AppNodes }
        }
    }
}

private fun CallToolRequest.findString(name: String): String? {
    validateKnownArguments()
    val element = arguments?.get(name) ?: return null
    require(element is JsonPrimitive) { "MCP tool argument '$name' must be a string" }
    require(element.isString) { "MCP tool argument '$name' must be a string" }
    return element.content
}

private val FIND_JSON: Json = Json { encodeDefaults = true }

private fun DaemonResponse.findAsResult(expected: (DaemonResponse) -> Boolean): CallToolResult =
    when {
        this is DaemonResponse.Diagnosed -> {
            val result = response.findAsResult(expected)
            result.copy(content = warnings.map { TextContent("warning: $it") } + result.content)
        }
        this is DaemonResponse.Error -> CallToolResult(listOf(TextContent(message)), isError = true)
        this is DaemonResponse.AccessibilityErrorResult ->
            CallToolResult(listOf(TextContent(FIND_JSON.encodeToString(this))), isError = true)
        expected(this) -> CallToolResult(listOf(TextContent(FIND_JSON.encodeToString(this))))
        else ->
            CallToolResult(
                listOf(TextContent("Spectre daemon returned an unexpected response.")),
                isError = true,
            )
    }
