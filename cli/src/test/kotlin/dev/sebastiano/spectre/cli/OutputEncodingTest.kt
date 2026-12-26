package dev.sebastiano.spectre.cli

import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Programs read the CLI's output, so its encoding must not depend on the system's settings. */
class OutputEncodingTest {
    @Test
    fun `redirected output and errors are UTF-8 whatever the system encoding`() {
        // The usage error on stderr repeats the unknown option. Java on Windows can only receive
        // arguments in the system's code page, so this character is one that windows-1252 has.
        val failed = run("guide", "--no-such-option-\u2019", "--json")
        assertContains(failed.stderr, "\u2019")

        val guide = run("guide", "accessibility")
        assertEquals(0, guide.exitCode, guide.stderr)
        assertContains(guide.stdout, "\u2014")
    }

    private class Finished(val exitCode: Int, val stdout: String, val stderr: String)

    private fun run(vararg arguments: String): Finished {
        val directory = kotlin.io.path.createTempDirectory("spectre-encoding-")
        val stdout = directory.resolve("stdout").toFile()
        val stderr = directory.resolve("stderr").toFile()
        try {
            val process =
                ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        // What the JVM picks by itself on a system that does not use UTF-8.
                        "-Dstdout.encoding=windows-1252",
                        "-Dstderr.encoding=windows-1252",
                        "-cp",
                        System.getProperty("spectre.cli.testRuntimeClasspath"),
                        "dev.sebastiano.spectre.cli.SpectreCliKt",
                        *arguments,
                    )
                    .redirectOutput(stdout)
                    .redirectError(stderr)
                    .start()
            assertTrue(process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            return Finished(process.exitValue(), stdout.readText(), stderr.readText())
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private companion object {
        const val PROCESS_TIMEOUT_SECONDS = 60L
    }
}
