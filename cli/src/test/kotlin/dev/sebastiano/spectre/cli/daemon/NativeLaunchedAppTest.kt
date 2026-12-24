package dev.sebastiano.spectre.cli.daemon

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.io.TempDir

class NativeLaunchedAppTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `starts the app through the launcher and stops it by closing stdin`() {
        val app = NativeLaunchedApp.start(spec("run", "a b"), launcher("launcher"), 60_000)

        assertEquals(4242, app.pid)
        assertNull(app.exit)
        val request =
            Json.parseToJsonElement(Files.readString(directory.resolve("request"))).jsonObject
        assertEquals(
            listOf("run", "a b"),
            request.getValue("command").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            ProcessHandle.current().pid(),
            request.getValue("daemonPid").jsonPrimitive.long,
        )

        app.close()

        assertEquals("stopped", Files.readString(directory.resolve("end")))
    }

    @Test
    fun `a refused launch carries the launcher's reason`() {
        val failure =
            assertFailsWith<IOException> {
                NativeLaunchedApp.start(spec("missing"), launcher("launcher-refuses"), 60_000)
            }

        assertEquals("could not start missing", failure.message)
    }

    @Test
    fun `a launcher that dies fails the launch`() {
        val failure =
            assertFailsWith<IOException> {
                NativeLaunchedApp.start(spec("run"), launcher("launcher-dies"), 60_000)
            }

        assertEquals("the app launcher exited", failure.message)
    }

    @Test
    fun `bare names are found on the caller's PATH and relative paths in its directory`() {
        val name = if (System.getProperty("os.name").startsWith("Windows")) "tool.exe" else "tool"
        val tool = Files.createFile(directory.resolve(name))
        tool.toFile().setExecutable(true)

        assertEquals(tool.toString(), NativeLaunchedApp.resolveProgram(spec("tool")))
        assertEquals("absent", NativeLaunchedApp.resolveProgram(spec("absent")))
        assertEquals(tool.toString(), NativeLaunchedApp.resolveProgram(spec("./$name")))
    }

    @Test
    fun `relative PATH entries are read from the caller's directory`() {
        val name = if (System.getProperty("os.name").startsWith("Windows")) "tool.exe" else "tool"
        val tool = Files.createFile(Files.createDirectory(directory.resolve("bin")).resolve(name))
        tool.toFile().setExecutable(true)

        assertEquals(
            tool.toString(),
            NativeLaunchedApp.resolveProgram(spec("tool", searchPath = "bin")),
        )
    }

    private fun spec(vararg command: String, searchPath: String = directory.toString()) =
        AppLaunchSpec(
            command.toList(),
            directory.toString(),
            mapOf("PATH" to searchPath),
            directory.resolve("stdout.log"),
            directory.resolve("stderr.log"),
        )

    private fun launcher(mode: String) =
        listOf(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("java.class.path"),
            AccessibilityHelperFixture::class.java.name,
            mode,
            directory.toString(),
        )
}
