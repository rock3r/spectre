@file:OptIn(ExperimentalSpectreInputCoordinationApi::class)

package dev.sebastiano.spectre.input

import java.io.EOFException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LocalInputCoordinatorControlStatusTest {
    @Test
    fun `status propagates EOF after connecting to a coordinator`() {
        withCoordinatorSocket { endpoint, listener, codec ->
            val requestRead = CountDownLatch(1)
            val server =
                Thread.ofVirtual().name("ctl-status-eof").start {
                    runCatching {
                        listener.accept().use { channel ->
                            codec.readOrNull(channel)
                            requestRead.countDown()
                        }
                    }
                }
            try {
                val control = LocalInputCoordinatorControl(endpoint, codec)
                assertFailsWith<EOFException> { control.status(RESOURCE_KEY) }
                assertTrue(requestRead.await(2, TimeUnit.SECONDS), "Server did not read request")
            } finally {
                server.join(2_000L)
            }
        }
    }

    @Test
    fun `status propagates timeout after connecting to an unresponsive coordinator`() {
        withCoordinatorSocket { endpoint, listener, codec ->
            val requestRead = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val server =
                Thread.ofVirtual().name("ctl-status-timeout").start {
                    runCatching {
                        listener.accept().use { channel ->
                            codec.readOrNull(channel)
                            requestRead.countDown()
                            releaseServer.await(10, TimeUnit.SECONDS)
                        }
                    }
                }
            try {
                val control =
                    LocalInputCoordinatorControl(
                        endpoint,
                        controlResponseTimeout = Duration.ofMillis(150),
                        codec = codec,
                    )
                assertFailsWith<SocketTimeoutException> { control.status(RESOURCE_KEY) }
                assertTrue(requestRead.await(2, TimeUnit.SECONDS), "Server did not read request")
            } finally {
                releaseServer.countDown()
                server.join(2_000L)
            }
        }
    }

    @Test
    fun `status preserves caller interruption instead of reporting absence`() {
        withCoordinatorSocket { endpoint, listener, codec ->
            val connected = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val server =
                Thread.ofVirtual().name("ctl-status-interrupt").start {
                    runCatching {
                        listener.accept().use { channel ->
                            connected.countDown()
                            codec.readOrNull(channel)
                            releaseServer.await(10, TimeUnit.SECONDS)
                        }
                    }
                }
            val failureRef = AtomicReference<Throwable?>()
            val interruptPreserved = AtomicBoolean(false)
            val caller =
                Thread.ofVirtual().name("ctl-status-caller").start {
                    try {
                        LocalInputCoordinatorControl(endpoint, codec).status(RESOURCE_KEY)
                    } catch (ex: Throwable) {
                        failureRef.set(ex)
                        interruptPreserved.set(Thread.currentThread().isInterrupted)
                    }
                }
            try {
                assertTrue(connected.await(2, TimeUnit.SECONDS), "Caller did not connect")
                caller.interrupt()
                caller.join(2_000L)
                assertIs<InterruptedIOException>(failureRef.get())
                assertTrue(interruptPreserved.get(), "Caller interrupt flag must stay set")
            } finally {
                releaseServer.countDown()
                caller.join(2_000L)
                server.join(2_000L)
            }
        }
    }

    private fun withCoordinatorSocket(
        block: (CoordinatorEndpoint, ServerSocketChannel, CoordinatorWireCodec) -> Unit
    ) {
        val dir: Path = Files.createTempDirectory("spc-ctl-")
        val endpoint = CoordinatorEndpoint(dir, dir.resolve("c.sock"))
        val codec = CoordinatorWireCodec()
        val listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        listener.bind(UnixDomainSocketAddress.of(endpoint.socketPath))
        try {
            block(endpoint, listener, codec)
        } finally {
            runCatching { listener.close() }
            runCatching { Files.deleteIfExists(endpoint.socketPath) }
            runCatching { Files.deleteIfExists(dir) }
        }
    }

    private companion object {
        val RESOURCE_KEY: DesktopResourceKey = DesktopResourceKey("test/control-status")
    }
}
