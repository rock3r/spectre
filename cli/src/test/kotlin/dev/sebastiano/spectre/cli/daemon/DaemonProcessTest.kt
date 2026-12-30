@file:OptIn(ExperimentalSpectreAgentApi::class)

package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.agent.ExperimentalSpectreAgentApi
import dev.sebastiano.spectre.agent.transport.FrameLimits
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DaemonProcessTest {
    @Test
    fun `closes after the idle timeout`() {
        val dir = createSocketTempDir()
        val socketPath = daemonSocketPath(dir)
        val daemon = DaemonProcess(socketPath, idleTimeoutMillis = 100L)
        val failure = AtomicReference<Throwable?>()
        val runner = startRunner(daemon, failure)
        try {
            awaitCondition("daemon socket to appear", failure) { Files.exists(socketPath) }
            runner.join(3_000L)
            assertFalse(runner.isAlive, "Daemon runner should exit after idle timeout")
            assertFalse(Files.exists(socketPath), "Daemon socket should be removed on idle exit")
        } finally {
            cleanup(daemon, runner, socketPath, dir)
        }
    }

    @Test
    fun `resets the idle timeout after a daemon request`() {
        val dir = createSocketTempDir()
        val socketPath = daemonSocketPath(dir)
        val idleTimeoutMillis = 450L
        val daemon = DaemonProcess(socketPath, idleTimeoutMillis = idleTimeoutMillis)
        val failure = AtomicReference<Throwable?>()
        val runner = startRunner(daemon, failure)
        try {
            awaitCondition("daemon socket to appear", failure) { Files.exists(socketPath) }
            val originalDeadlineNanos =
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(idleTimeoutMillis)
            Thread.sleep(220L)

            val hello =
                sendAndReceive(
                    socketPath,
                    DaemonRequest.Hello(DaemonProtocol.CurrentVersion),
                )
            val helloResponse = assertIs<DaemonResponse.Hello>(hello)
            assertEquals(DaemonProtocol.CurrentVersion, helloResponse.daemonVersion)
            assertEquals(FrameLimits.maxFrameBytes, helloResponse.maxFrameBytes)
            // Literal, not AttachInputCoordination.fromProperty(): pins default coordination
            // (#472).
            assertEquals("required", helloResponse.inputCoordination)

            // Wait past the original idle deadline to confirm the request refreshed the timer.
            val remainingToOriginalMs =
                TimeUnit.NANOSECONDS.toMillis(originalDeadlineNanos - System.nanoTime())
            if (remainingToOriginalMs > 0) Thread.sleep(remainingToOriginalMs)
            Thread.sleep(100L)
            assertTrue(runner.isAlive, "Daemon should remain alive past original idle deadline")

            runner.join(3_000L)
            assertFalse(runner.isAlive, "Daemon should exit after refreshed idle timeout")
            assertFalse(Files.exists(socketPath), "Daemon socket should be removed on exit")
        } finally {
            cleanup(daemon, runner, socketPath, dir)
        }
    }

    @Test
    fun `close before run prevents starting a daemon`() {
        val dir = createSocketTempDir()
        val socketPath = daemonSocketPath(dir)
        val daemon = DaemonProcess(socketPath, idleTimeoutMillis = 1_000L)
        try {
            daemon.close()
            assertFalse(Files.exists(socketPath), "Socket must not exist after pre-run close")
            val runner = startRunner(daemon, AtomicReference())
            runner.join(2_000L)
            assertFalse(runner.isAlive, "Runner should exit immediately when closed before run")
            assertFalse(Files.exists(socketPath), "Socket must not be created after pre-run close")
        } finally {
            cleanup(daemon, null, socketPath, dir)
        }
    }

    @Test
    fun `runs the daemon until a protocol shutdown request`() {
        val dir = createSocketTempDir()
        val socketPath = daemonSocketPath(dir)
        val daemon = DaemonProcess(socketPath, idleTimeoutMillis = 10_000L)
        val failure = AtomicReference<Throwable?>()
        val runner = startRunner(daemon, failure)
        try {
            awaitCondition("daemon socket to appear", failure) { Files.exists(socketPath) }
            SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.connect(UnixDomainSocketAddress.of(socketPath))
                val input = Channels.newInputStream(channel)
                val output = Channels.newOutputStream(channel)

                DaemonWireCodec.writeRequest(
                    output,
                    DaemonRequest.Hello(DaemonProtocol.CurrentVersion),
                )
                val helloResponse =
                    assertIs<DaemonResponse.Hello>(DaemonWireCodec.readResponse(input))
                assertEquals(DaemonProtocol.CurrentVersion, helloResponse.daemonVersion)
                assertEquals(FrameLimits.maxFrameBytes, helloResponse.maxFrameBytes)
                // Literal, not AttachInputCoordination.fromProperty(): pins default coordination
                // (#472).
                assertEquals("required", helloResponse.inputCoordination)

                DaemonWireCodec.writeRequest(output, DaemonRequest.Shutdown)
                val shutdownResponse = DaemonWireCodec.readResponse(input)
                assertEquals(DaemonResponse.ShuttingDown, shutdownResponse)
            }

            runner.join(3_000L)
            assertFalse(runner.isAlive, "Daemon runner should exit after shutdown request")
            assertFalse(Files.exists(socketPath), "Daemon socket should be removed on shutdown")
        } finally {
            cleanup(daemon, runner, socketPath, dir)
        }
    }

    private fun startRunner(daemon: DaemonProcess, failure: AtomicReference<Throwable?>): Thread =
        Thread(
                {
                    try {
                        daemon.runUntilShutdown()
                    } catch (ex: Throwable) {
                        failure.set(ex)
                    }
                },
                "daemon-process-test",
            )
            .apply {
                isDaemon = true
                start()
            }

    private fun sendAndReceive(socketPath: Path, request: DaemonRequest): DaemonResponse? =
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(socketPath))
            DaemonWireCodec.writeRequest(Channels.newOutputStream(channel), request)
            DaemonWireCodec.readResponse(Channels.newInputStream(channel))
        }

    private fun awaitCondition(
        description: String,
        failure: AtomicReference<Throwable?>,
        timeoutMs: Long = 3_000L,
        check: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!check()) {
            failure.get()?.let { ex ->
                throw IllegalStateException(
                    "Daemon runner failed while waiting for $description",
                    ex,
                )
            }
            if (System.nanoTime() >= deadline) {
                error("Timed out after ${timeoutMs}ms waiting for $description")
            }
            Thread.sleep(10L)
        }
    }

    private fun daemonSocketPath(root: Path): Path = root.resolve("daemon").resolve("daemon.sock")

    private fun cleanup(daemon: DaemonProcess, runner: Thread?, socketPath: Path, dir: Path) {
        daemon.close()
        runner?.join(2_000L)
        runCatching { Files.deleteIfExists(socketPath) }
        runCatching { Files.deleteIfExists(socketPath.parent) }
        runCatching { Files.deleteIfExists(dir) }
    }

    private fun createSocketTempDir(): Path =
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            Files.createTempDirectory(Path.of("/tmp"), "spd-")
        } else {
            Files.createTempDirectory("spd-")
        }
}
