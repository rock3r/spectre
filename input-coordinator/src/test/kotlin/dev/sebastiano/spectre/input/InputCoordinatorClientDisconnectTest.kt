@file:OptIn(ExperimentalSpectreInputCoordinationApi::class)

package dev.sebastiano.spectre.input

import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class InputCoordinatorClientDisconnectTest {
    @Test
    fun `maximum acquisition timeout does not overflow the response deadline`() {
        val observedTimeout = AtomicReference<Long?>()
        withMockCoordinator(
            resourceName = "test/max-timeout",
            serverScript = { server ->
                server.acceptAcquireGrant { acquire -> observedTimeout.set(acquire.timeoutMillis) }
                server.acceptReleaseAndAck()
            },
        ) { client, _ ->
            val lease = client.acquire(Duration.ofMillis(Long.MAX_VALUE), "max-timeout")
            assertEquals(Long.MAX_VALUE, observedTimeout.get())
            lease.close()
        }
    }

    @Test
    fun `heartbeat IO failure closes the sentinel session`() {
        withMockCoordinator(
            resourceName = "test/heartbeat-io",
            serverScript = { server ->
                server.acceptAcquireGrant()
                server.acceptAndDrop(CoordinatorWireKind.HEARTBEAT)
            },
        ) { client, sentinelClosed ->
            val lease = client.acquire(Duration.ofSeconds(2), "op")
            assertFailsWith<IOException> { lease.checkpoint() }
            assertTrue(
                sentinelClosed.await(2, TimeUnit.SECONDS),
                "Sentinel session must close immediately on heartbeat IO failure",
            )
        }
    }

    @Test
    fun `ambiguous acquisition IO failure closes the sentinel session`() {
        val cancelSeen = CountDownLatch(1)
        withMockCoordinator(
            resourceName = "test/ambiguous-acquire",
            serverScript = { server ->
                server.acceptAndDrop(CoordinatorWireKind.ACQUIRE)
                server.acceptOptionalCancelAndAck(cancelSeen)
            },
        ) { client, sentinelClosed ->
            assertFailsWith<IOException> { client.acquire(Duration.ofSeconds(2), "op") }
            assertTrue(cancelSeen.await(2, TimeUnit.SECONDS), "Client must send CANCEL")
            assertTrue(
                sentinelClosed.await(2, TimeUnit.SECONDS),
                "Sentinel session must close after ambiguous acquire IO failure",
            )
        }
    }

    @Test
    fun `unacknowledged cancellation after interrupted acquisition closes the sentinel session`() {
        val acquireRead = CountDownLatch(1)
        withMockCoordinator(
            resourceName = "test/interrupt-unacked-cancel",
            serverScript = { server ->
                server.listener.accept().use { channel ->
                    val request = server.codec.read(channel)
                    assertEquals(CoordinatorWireKind.ACQUIRE, request.kind)
                    acquireRead.countDown()
                    // Keep the ACQUIRE channel open until the interrupted client closes it so
                    // the caller reliably observes InterruptedIOException rather than EOF.
                    server.codec.readOrNull(channel)
                }
                // Drop CANCEL without response.
                server.acceptAndDrop(CoordinatorWireKind.CANCEL)
            },
        ) { client, sentinelClosed ->
            val failureRef = AtomicReference<Throwable?>()
            val caller =
                Thread.ofVirtual().name("interrupt-acquire-caller").start {
                    try {
                        client.acquire(Duration.ofSeconds(5), "op")
                    } catch (ex: Throwable) {
                        failureRef.set(ex)
                    }
                }
            assertTrue(acquireRead.await(2, TimeUnit.SECONDS), "Server did not read ACQUIRE")
            caller.interrupt()
            caller.join(3_000L)
            assertFalse(caller.isAlive, "Caller thread did not finish after interrupt")

            assertIs<InterruptedIOException>(failureRef.get())
            assertTrue(
                sentinelClosed.await(2, TimeUnit.SECONDS),
                "Sentinel session must close when CANCEL is unacknowledged",
            )
        }
    }

    @Test
    fun `release persistence failure remains retryable on the same live session`() {
        val backgroundReleaseCompleted = CountDownLatch(1)
        withMockCoordinator(
            resourceName = "test/release-persistence",
            heartbeatIntervalMillis = FAST_HEARTBEAT_INTERVAL_MILLIS,
            serverScript = { server ->
                val requestId = server.acceptAcquireGrant()
                repeat(3) {
                    server.listener.accept().use { channel ->
                        val release = server.codec.read(channel)
                        assertEquals(CoordinatorWireKind.RELEASE, release.kind)
                        assertEquals(requestId, release.requestId)
                        server.codec.write(
                            channel,
                            CoordinatorWireMessage(
                                kind = CoordinatorWireKind.RESPONSE,
                                ok = false,
                                errorCode = "RECOVERY_PERSISTENCE_FAILED",
                                message = "Could not persist lease release",
                            ),
                        )
                    }
                }
                server.listener.accept().use { channel ->
                    val release = server.codec.read(channel)
                    assertEquals(CoordinatorWireKind.RELEASE, release.kind)
                    assertEquals(requestId, release.requestId)
                    server.codec.write(
                        channel,
                        CoordinatorWireMessage(kind = CoordinatorWireKind.RESPONSE),
                    )
                    backgroundReleaseCompleted.countDown()
                }
            },
        ) { client, sentinelClosed ->
            val lease = client.acquire(Duration.ofSeconds(2), "op")

            val failure = assertFailsWith<InputCoordinatorException> { lease.close() }
            assertEquals("RECOVERY_PERSISTENCE_FAILED", failure.errorCode)
            assertFalse(
                sentinelClosed.await(100, TimeUnit.MILLISECONDS),
                "Sentinel session must stay open while release retry is pending",
            )

            client.close()
            assertFalse(lease.isValid(), "Lease must be invalid after close")
            assertTrue(
                backgroundReleaseCompleted.await(3, TimeUnit.SECONDS),
                "Background retry did not complete",
            )
            assertTrue(
                sentinelClosed.await(3, TimeUnit.SECONDS),
                "Sentinel session must close once pending release is acknowledged",
            )
        }
    }

    @Test
    fun `release IO failure retries before closing the sentinel session`() {
        withMockCoordinator(
            resourceName = "test/release-io-retry",
            serverScript = { server ->
                val requestId = server.acceptAcquireGrant()
                server.acceptAndDrop(CoordinatorWireKind.RELEASE) { release ->
                    assertEquals(requestId, release.requestId)
                }
                server.acceptReleaseAndAck(expectedRequestId = requestId)
            },
        ) { client, sentinelClosed ->
            val lease = client.acquire(Duration.ofSeconds(2), "op")
            lease.close()
            assertFalse(
                sentinelClosed.await(150, TimeUnit.MILLISECONDS),
                "Sentinel session must remain open when release retry succeeds",
            )
        }
    }

    @Test
    fun `release IO failure after retry fails the lease owner and fences the session`() {
        withMockCoordinator(
            resourceName = "test/release-io-exhausted",
            serverScript = { server ->
                val requestId = server.acceptAcquireGrant()
                repeat(2) {
                    server.acceptAndDrop(CoordinatorWireKind.RELEASE) { release ->
                        assertEquals(requestId, release.requestId)
                    }
                }
            },
        ) { client, sentinelClosed ->
            val lease = client.acquire(Duration.ofSeconds(2), "op")
            assertFailsWith<EOFException> { lease.close() }
            assertFalse(lease.isValid(), "Lease must be invalidated after failed release")
            assertTrue(
                sentinelClosed.await(2, TimeUnit.SECONDS),
                "Sentinel session must close after release retry fails",
            )
        }
    }

    @Test
    fun `closing a reentrant lease preserves heartbeats for the outer lease`() {
        val heartbeatsAfterNestedClose = CountDownLatch(2)
        withMockCoordinator(
            resourceName = "test/reentrant-heartbeat",
            heartbeatIntervalMillis = FAST_HEARTBEAT_INTERVAL_MILLIS,
            serverScript = { server ->
                val outerRequestId = server.acceptAcquireGrant()
                val nestedRequestId = server.acceptAcquireGrant()
                var nestedReleased = false
                var done = false
                while (!done) {
                    val channel = runCatching { server.listener.accept() }.getOrNull()
                    if (channel == null) {
                        done = true
                    } else {
                        done = channel.use {
                            val message = server.codec.readOrNull(it) ?: return@use false
                            when (message.kind) {
                                CoordinatorWireKind.HEARTBEAT -> {
                                    if (nestedReleased) heartbeatsAfterNestedClose.countDown()
                                    server.codec.write(
                                        it,
                                        CoordinatorWireMessage(kind = CoordinatorWireKind.RESPONSE),
                                    )
                                    false
                                }
                                CoordinatorWireKind.RELEASE -> {
                                    val expected =
                                        if (!nestedReleased) nestedRequestId else outerRequestId
                                    assertEquals(expected, message.requestId)
                                    server.codec.write(
                                        it,
                                        CoordinatorWireMessage(kind = CoordinatorWireKind.RESPONSE),
                                    )
                                    if (!nestedReleased) {
                                        nestedReleased = true
                                        false
                                    } else {
                                        true
                                    }
                                }
                                else -> error("Unexpected coordinator message: ${message.kind}")
                            }
                        }
                    }
                }
            },
        ) { client, _ ->
            val outer = client.acquire(Duration.ofSeconds(2), "outer")
            val nested = client.acquire(Duration.ofSeconds(2), "nested")
            assertEquals(outer.token, nested.token)

            nested.close()
            assertTrue(
                heartbeatsAfterNestedClose.await(2, TimeUnit.SECONDS),
                "Client stopped sending periodic heartbeats after closing nested reentrant lease",
            )
            assertTrue(outer.isValid(), "Outer lease must remain valid after nested close")
            outer.checkpoint()
            outer.close()
        }
    }

    private fun withMockCoordinator(
        resourceName: String,
        heartbeatIntervalMillis: Long = DEFAULT_HEARTBEAT_INTERVAL_MILLIS,
        serverScript: (MockCoordinatorServer) -> Unit,
        block: (LocalInputCoordinatorClient, CountDownLatch) -> Unit,
    ) {
        val dir: Path = Files.createTempDirectory("spc-disc-")
        val endpoint = CoordinatorEndpoint(dir, dir.resolve("c.sock"))
        val codec = CoordinatorWireCodec()
        val listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        listener.bind(UnixDomainSocketAddress.of(endpoint.socketPath))
        val sentinelClosed = CountDownLatch(1)
        val mockServer = MockCoordinatorServer(listener, codec, sentinelClosed)
        val serverThread =
            Thread.ofVirtual().name("mock-coord-$resourceName").start {
                runCatching {
                    mockServer.acceptSession()
                    serverScript(mockServer)
                }
            }
        val client =
            LocalInputCoordinatorClient.connectForTest(
                endpoint = endpoint,
                resourceKey = DesktopResourceKey(resourceName),
                ownerLabel = "disconnect-test",
                codec = codec,
                heartbeatIntervalMillis = heartbeatIntervalMillis,
            )
        try {
            block(client, sentinelClosed)
        } finally {
            runCatching { client.close() }
            runCatching { listener.close() }
            serverThread.join(2_000L)
            runCatching { Files.deleteIfExists(endpoint.socketPath) }
            runCatching { Files.deleteIfExists(dir) }
        }
    }

    private class MockCoordinatorServer(
        val listener: ServerSocketChannel,
        val codec: CoordinatorWireCodec,
        private val sentinelClosed: CountDownLatch,
    ) {
        fun acceptSession() {
            val session: SocketChannel = listener.accept()
            assertEquals(CoordinatorWireKind.SESSION_OPEN, codec.read(session).kind)
            codec.write(
                session,
                CoordinatorWireMessage(
                    kind = CoordinatorWireKind.RESPONSE,
                    coordinatorEpoch = EPOCH,
                ),
            )
            Thread.ofVirtual().name("mock-coord-sentinel").start {
                runCatching { codec.readOrNull(session) }
                runCatching { session.close() }
                sentinelClosed.countDown()
            }
        }

        fun acceptAcquireGrant(inspect: (CoordinatorWireMessage) -> Unit = {}): String =
            listener.accept().use { channel ->
                val acquire = codec.read(channel)
                assertEquals(CoordinatorWireKind.ACQUIRE, acquire.kind)
                inspect(acquire)
                codec.write(
                    channel,
                    CoordinatorWireMessage(
                        kind = CoordinatorWireKind.RESPONSE,
                        requestId = acquire.requestId,
                        coordinatorEpoch = EPOCH,
                        leaseId = LEASE_ID,
                        resourceKey = acquire.resourceKey,
                        fence = 1,
                    ),
                )
                requireNotNull(acquire.requestId)
            }

        fun acceptReleaseAndAck(expectedRequestId: String? = null) {
            listener.accept().use { channel ->
                val release = codec.read(channel)
                assertEquals(CoordinatorWireKind.RELEASE, release.kind)
                if (expectedRequestId != null) {
                    assertEquals(expectedRequestId, release.requestId)
                }
                codec.write(channel, CoordinatorWireMessage(kind = CoordinatorWireKind.RESPONSE))
            }
        }

        fun acceptAndDrop(
            expectedKind: CoordinatorWireKind,
            inspect: (CoordinatorWireMessage) -> Unit = {},
        ) {
            listener.accept().use { channel ->
                val message = codec.read(channel)
                assertEquals(expectedKind, message.kind)
                inspect(message)
            }
        }

        fun acceptOptionalCancelAndAck(seen: CountDownLatch) {
            listener.accept().use { channel ->
                val message = codec.read(channel)
                assertEquals(CoordinatorWireKind.CANCEL, message.kind)
                seen.countDown()
                codec.write(channel, CoordinatorWireMessage(kind = CoordinatorWireKind.RESPONSE))
            }
        }
    }

    private companion object {
        const val EPOCH: String = "disconnect-epoch"
        const val LEASE_ID: String = "disconnect-lease"
        const val DEFAULT_HEARTBEAT_INTERVAL_MILLIS: Long = 1_000L
        const val FAST_HEARTBEAT_INTERVAL_MILLIS: Long = 50L
    }
}
