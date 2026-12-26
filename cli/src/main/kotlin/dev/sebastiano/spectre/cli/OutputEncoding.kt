package dev.sebastiano.spectre.cli

import com.sun.jna.Function
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import java.io.PrintStream

/**
 * Makes standard output and standard error UTF-8, so that programs can read them.
 *
 * The JVM uses the system's encoding instead, which on Windows is an old code page that cannot
 * represent every window title. A Windows console keeps the JVM's choice, because it decodes bytes
 * with its own code page.
 */
internal fun useUtf8Output() {
    if (!isWindowsConsole(STD_OUTPUT_HANDLE)) {
        System.setOut(PrintStream(System.out, true, Charsets.UTF_8))
    }
    if (!isWindowsConsole(STD_ERROR_HANDLE)) {
        System.setErr(PrintStream(System.err, true, Charsets.UTF_8))
    }
}

private fun isWindowsConsole(standardHandle: Int): Boolean {
    if (!System.getProperty("os.name").startsWith("Windows")) return false
    val handle: Pointer? =
        Function.getFunction("kernel32", "GetStdHandle").invokePointer(arrayOf<Any>(standardHandle))
    // Succeeds only for a console, not for a file or a pipe.
    return Function.getFunction("kernel32", "GetConsoleMode")
        .invokeInt(arrayOf(handle, IntByReference())) != 0
}

private const val STD_OUTPUT_HANDLE = -11
private const val STD_ERROR_HANDLE = -12
