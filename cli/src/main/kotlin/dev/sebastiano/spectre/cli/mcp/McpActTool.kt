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

private val ACT_ACTIONS: Set<String> =
    setOf(
        "press",
        "toggle",
        "focus",
        "set-value",
        "expand",
        "collapse",
        "increment",
        "decrement",
        "scroll-into-view",
        "show-menu",
    )

internal fun registerActTool(server: Server, request: (DaemonRequest) -> DaemonResponse) {
    val properties = buildJsonObject {
        put("session_id", buildJsonObject { put("type", "string") })
        put("ref", buildJsonObject { put("type", "string") })
        put("action", buildJsonObject { put("type", "string") })
        put("value", buildJsonObject { put("type", "string") })
    }
    server.addTool(
        name = "act",
        description =
            "Run an accessibility action on an app-session node by opaque ref and report " +
                "submission, observed effect and side effects. Mechanism is accessibility-action.",
        inputSchema =
            ToolSchema(
                properties = properties,
                required = listOf("session_id", "ref", "action"),
            ),
    ) { call ->
        val sessionId =
            requireNotNull(call.actString("session_id")) {
                "MCP tool argument 'session_id' must be a string"
            }
        val ref =
            requireNotNull(call.actString("ref")) { "MCP tool argument 'ref' must be a string" }
        val action =
            requireNotNull(call.actString("action")) {
                "MCP tool argument 'action' must be a string"
            }
        require(action in ACT_ACTIONS) {
            "MCP tool argument 'action' must be one of ${ACT_ACTIONS.joinToString()}"
        }
        val value = call.actString("value")
        request(DaemonRequest.Act(sessionId, ref, action, value)).actAsResult {
            it is DaemonResponse.Acted
        }
    }
}

private fun CallToolRequest.actString(name: String): String? {
    validateKnownArguments()
    val element = arguments?.get(name) ?: return null
    require(element is JsonPrimitive) { "MCP tool argument '$name' must be a string" }
    require(element.isString) { "MCP tool argument '$name' must be a string" }
    return element.content
}

private val ACT_JSON: Json = Json { encodeDefaults = true }

private fun DaemonResponse.actAsResult(expected: (DaemonResponse) -> Boolean): CallToolResult =
    when {
        this is DaemonResponse.Diagnosed -> {
            val result = response.actAsResult(expected)
            result.copy(content = warnings.map { TextContent("warning: $it") } + result.content)
        }
        this is DaemonResponse.Error -> CallToolResult(listOf(TextContent(message)), isError = true)
        expected(this) -> CallToolResult(listOf(TextContent(ACT_JSON.encodeToString(this))))
        else ->
            CallToolResult(
                listOf(TextContent("Spectre daemon returned an unexpected response.")),
                isError = true,
            )
    }
