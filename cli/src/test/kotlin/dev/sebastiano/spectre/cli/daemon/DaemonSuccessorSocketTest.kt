package dev.sebastiano.spectre.cli.daemon

import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DaemonSuccessorSocketTest {
    @Test
    fun `closing a daemon keeps the socket of the daemon that replaced it`() {
        val socketPath = temporarySocketPath()
        val replaced = DaemonServer(socketPath)
        // A temporary-file cleaner can remove the socket of a daemon that still runs.
        Files.delete(socketPath)
        val successor = DaemonServer(socketPath)

        try {
            replaced.close()
            assertTrue(replaced.awaitTermination())

            SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                assertTrue(channel.connect(UnixDomainSocketAddress.of(socketPath)))
            }
        } finally {
            successor.close()
            assertTrue(successor.awaitTermination())
        }
        assertFalse(Files.exists(socketPath))
        Files.deleteIfExists(socketPath.parent)
        Files.deleteIfExists(socketPath.parent.parent)
    }

    private fun temporarySocketPath(): Path =
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            Path.of("/tmp", "sp-s-${UUID.randomUUID().toString().take(8)}", "daemon", "daemon.sock")
        } else {
            Files.createTempDirectory("spectre-daemon-test")
                .resolve("daemon")
                .resolve("daemon.sock")
        }
}
