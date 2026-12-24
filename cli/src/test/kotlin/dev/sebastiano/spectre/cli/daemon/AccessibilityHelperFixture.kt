package dev.sebastiano.spectre.cli.daemon

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * Cross-platform subprocess fixture: it uses the same JVM and needs no shell or POSIX permissions.
 */
object AccessibilityHelperFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args.first()) {
            "sleep" -> TimeUnit.SECONDS.sleep(30)
            "descendant" -> {
                ProcessBuilder(
                        javaExecutable(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        AccessibilityHelperFixture::class.java.name,
                        "ready",
                        args[1],
                    )
                    .start()
                System.`in`.readAllBytes()
                Files.createFile(Path.of(args[1]).resolve("request-received"))
                TimeUnit.SECONDS.sleep(30)
            }
            "session",
            "session-stuck",
            "session-target-exited",
            "session-pin-error",
            "session-wayland" -> sessionLoop(args.first())
            "launcher" -> {
                val directory = Path.of(args[1])
                Files.writeString(directory.resolve("request"), readln())
                println("""{"ok":true,"pid":4242}""")
                System.`in`.readAllBytes()
                Files.writeString(directory.resolve("end"), "stopped")
                println("""{"exited":null}""")
            }
            "launcher-refuses" -> {
                readln()
                println("""{"ok":false,"error":"could not start missing"}""")
            }
            "launcher-dies" -> readln()
            "silent" -> System.`in`.readAllBytes()
            "ready" -> {
                val directory = Path.of(args[1])
                Files.writeString(
                    directory.resolve("child.pid"),
                    ProcessHandle.current().pid().toString(),
                )
                Files.createFile(directory.resolve("child-ready"))
                TimeUnit.SECONDS.sleep(30)
            }
            else -> error("Unknown fixture mode ${args.first()}")
        }
    }

    private fun sessionLoop(mode: String) {
        val reader = System.`in`.bufferedReader()
        val writer = System.out.bufferedWriter()
        while (true) {
            val line = reader.readLine() ?: return
            val request = Json.parseToJsonElement(line).jsonObject
            val id = request.getValue("id").jsonPrimitive.long
            when (request.getValue("op").jsonPrimitive.content) {
                "pin" ->
                    writeLine(
                        writer,
                        if (mode == "session-pin-error") {
                            sessionErrorResponse(id, "target-not-found", "process was not found")
                        } else {
                            sessionPinResponse(id, request)
                        },
                    )
                "snapshot" -> writeLine(writer, sessionSnapshotResponse(id, mode))
                "windows" ->
                    writeLine(
                        writer,
                        if (mode == "session-wayland")
                            sessionWindowsResponse(
                                id,
                                discovery = "partial",
                                note = "discovery is partial: Wayland has no compositor list",
                            )
                        else sessionWindowsResponse(id, discovery = "complete"),
                    )
                "apps" ->
                    writeLine(
                        writer,
                        Json.parseToJsonElement(
                                """{"id":$id,"ok":true,"discovery":"partial",""" +
                                    """"apps":[{"pid":7,"titles":["One","Two"]},""" +
                                    """{"pid":9,"titles":[]}],"notes":["partial list"]}"""
                            )
                            .jsonObject,
                    )
                "act" -> {
                    val response = sessionActResponse(id, request)
                    if (response == null) return
                    writeLine(writer, response)
                }
                else -> error("unexpected session op")
            }
        }
    }

    private fun sessionActResponse(id: Long, request: JsonObject): JsonObject? {
        val nodeKey = request.getValue("nodeKey").jsonPrimitive.content
        val action = request.getValue("action").jsonPrimitive.content
        if ("unknown-crash" in nodeKey) return null
        if ("stale-ref" in nodeKey) {
            return sessionErrorResponse(id, "stale-ref", "snapshot was evicted")
        }
        if ("stale-node" in nodeKey) {
            return sessionErrorResponse(id, "stale-node", "element is defunct")
        }
        if ("stuck" in nodeKey) {
            TimeUnit.SECONDS.sleep(30)
        }
        val submission: String
        val effect: String
        val sideEffects = mutableListOf<JsonObject>()
        when {
            "none" in nodeKey -> {
                submission = "none"
                effect = "not-checked"
            }
            "partial" in nodeKey -> {
                submission = "partial"
                effect = "not-observed"
            }
            action == "press" -> {
                submission = "complete"
                effect = "not-checked"
            }
            else -> {
                submission = "complete"
                effect = "observed"
            }
        }
        if ("side-effects" in nodeKey) {
            sideEffects += buildJsonObject { put("kind", "activation") }
            sideEffects += buildJsonObject { put("kind", "focus-change") }
            sideEffects += buildJsonObject {
                put("kind", "cleanup-failed")
                put("detail", "cleanup broke")
            }
        }
        return buildJsonObject {
            put("id", id)
            put("ok", true)
            put(
                "outcome",
                buildJsonObject {
                    put("submission", submission)
                    put("effect", effect)
                    put("sideEffects", kotlinx.serialization.json.JsonArray(sideEffects))
                },
            )
        }
    }

    private fun sessionErrorResponse(id: Long, code: String, message: String): JsonObject =
        buildJsonObject {
            put("id", id)
            put("ok", false)
            put(
                "error",
                buildJsonObject {
                    put("code", code)
                    put("message", message)
                },
            )
        }

    private fun sessionWindowsResponse(
        id: Long,
        discovery: String,
        note: String? = null,
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("ok", true)
        put("discovery", discovery)
        put(
            "windows",
            kotlinx.serialization.json.buildJsonArray {
                add(
                    buildJsonObject {
                        put("index", 0)
                        put("providerKey", "w0")
                        put("nativeId", "123")
                        put("title", "Fixture")
                        put(
                            "outerFrame",
                            buildJsonObject {
                                put("x", 0)
                                put("y", 0)
                                put("width", 100)
                                put("height", 80)
                            },
                        )
                        put(
                            "contentFrame",
                            buildJsonObject {
                                put("x", 0)
                                put("y", 0)
                                put("width", 100)
                                put("height", 80)
                            },
                        )
                        put("scale", 1.0)
                        put("display", ":99")
                        put("boundsSpace", "screen")
                        put("providerState", null)
                        put(
                            "bindings",
                            kotlinx.serialization.json.buildJsonArray {
                                add(kotlinx.serialization.json.JsonPrimitive("native-window"))
                            },
                        )
                    }
                )
            },
        )
        put(
            "notes",
            kotlinx.serialization.json.buildJsonArray {
                if (note != null) add(kotlinx.serialization.json.JsonPrimitive(note))
            },
        )
    }

    private fun sessionPinResponse(id: Long, request: JsonObject): JsonObject {
        val pid = request.getValue("pid").jsonPrimitive.long
        return buildJsonObject {
            put("id", id)
            put("ok", true)
            put(
                "pin",
                buildJsonObject {
                    put("pid", pid)
                    put("startIdentity", "start-$pid")
                },
            )
        }
    }

    private fun sessionSnapshotResponse(id: Long, mode: String): JsonObject {
        if (mode == "session-stuck") TimeUnit.SECONDS.sleep(30)
        if (mode == "session-target-exited") {
            return buildJsonObject {
                put("id", id)
                put("ok", false)
                put(
                    "error",
                    buildJsonObject {
                        put("code", "target-exited")
                        put("message", "pinned process exited")
                    },
                )
            }
        }
        return buildJsonObject {
            put("id", id)
            put("ok", true)
            put("snapshotId", 42)
            put("snapshot", sessionSnapshot())
        }
    }

    private fun sessionSnapshot(): JsonObject {
        val bounds = buildJsonObject {
            put("x", 0)
            put("y", 0)
            put("width", 10)
            put("height", 10)
        }
        return buildJsonObject {
            put("schemaVersion", 2)
            put("source", "os-accessibility")
            put("capturedAt", "2026-11-25T12:34:56Z")
            put(
                "windows",
                kotlinx.serialization.json.buildJsonArray {
                    add(
                        buildJsonObject {
                            put("key", "w0")
                            put("title", "Fixture")
                            put("bounds", bounds)
                            put("boundsSpace", "screen")
                        }
                    )
                },
            )
            put(
                "nodes",
                kotlinx.serialization.json.buildJsonArray {
                    add(
                        buildJsonObject {
                            put("key", "w0/root")
                            put("parentKey", null)
                            put("id", "root")
                            put("platformRole", "AXWindow")
                            put("role", "window")
                            put("name", "Fixture")
                            put("states", kotlinx.serialization.json.buildJsonArray {})
                            put("value", null)
                            put("bounds", bounds)
                            put("onScreen", true)
                        }
                    )
                },
            )
            put("notes", kotlinx.serialization.json.buildJsonArray {})
        }
    }

    private fun writeLine(writer: java.io.BufferedWriter, payload: JsonObject) {
        writer.write(payload.toString())
        writer.newLine()
        writer.flush()
    }

    private fun javaExecutable(): String =
        Path.of(
                System.getProperty("java.home"),
                "bin",
                if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java",
            )
            .toString()
}
