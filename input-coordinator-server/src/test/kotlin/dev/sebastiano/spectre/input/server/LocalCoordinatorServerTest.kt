@file:OptIn(dev.sebastiano.spectre.input.ExperimentalSpectreInputCoordinationApi::class)

package dev.sebastiano.spectre.input.server

import dev.sebastiano.spectre.input.CoordinatorControlResult
import dev.sebastiano.spectre.input.CoordinatorEndpoint
import dev.sebastiano.spectre.input.CoordinatorWireCodec
import dev.sebastiano.spectre.input.CoordinatorWireKind
import dev.sebastiano.spectre.input.CoordinatorWireMessage
import dev.sebastiano.spectre.input.DesktopResourceKey
import dev.sebastiano.spectre.input.ExperimentalSpectreInputCoordinationApi
import dev.sebastiano.spectre.input.InputCoordinatorException
import dev.sebastiano.spectre.input.LocalInputCoordinatorClient
import dev.sebastiano.spectre.input.LocalInputCoordinatorControl
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.OverlappingFileLockException
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LocalCoordinatorServerTest {
    @Test
    fun `closing a server after failed election permanently closes its resources`() {
        withEndpoint { endpoint ->
            val winner = LocalCoordinatorServer(endpoint)
            val contender = LocalCoordinatorServer(endpoint)
            winner.start()
            try {
                assertFailsWith<OverlappingFileLockException> { contender.start() }
                contender.close()

                assertTrue(Files.exists(endpoint.socketPath), "Winner socket must stay intact")
                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "winner-check").use { c ->
                    c.acquire(Duration.ofSeconds(2), "op").use { assertTrue(it.isValid()) }
                }

                val restartError = assertFailsWith<IllegalStateException> { contender.start() }
                assertTrue(
                    restartError.message.orEmpty().contains("closed", ignoreCase = true),
                    "Expected closed message, got: ${restartError.message}",
                )
            } finally {
                contender.close()
                winner.close()
            }
        }
    }

    @Test
    fun `two independent clients receive one desktop lease in FIFO order`() {
        withServer { endpoint, _ ->
            val control = LocalInputCoordinatorControl(endpoint)
            LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "first").use { first ->
                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "second").use { second ->
                    val firstLease = first.acquire(Duration.ofSeconds(2), "first-op")
                    val secondFuture = CompletableFuture.supplyAsync {
                        second.acquire(Duration.ofSeconds(5), "second-op")
                    }
                    awaitStatus(control) { it.waiters.size == 1 }

                    firstLease.close()
                    val secondLease = secondFuture.get(3, TimeUnit.SECONDS)
                    try {
                        assertNotEquals(firstLease.token.leaseId, secondLease.token.leaseId)
                    } finally {
                        secondLease.close()
                    }
                }
            }
        }
    }

    @Test
    fun `maximum acquisition timeout remains queued until the holder releases`() {
        withServer { endpoint, _ ->
            val control = LocalInputCoordinatorControl(endpoint)
            LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "first").use { first ->
                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "second").use { second ->
                    val firstLease = first.acquire(Duration.ofSeconds(2), "hold")
                    val secondFuture = CompletableFuture.supplyAsync {
                        second.acquire(Duration.ofMillis(Long.MAX_VALUE), "wait")
                    }
                    awaitStatus(control) { it.waiters.size == 1 }

                    firstLease.close()
                    val secondLease = secondFuture.get(3, TimeUnit.SECONDS)
                    secondLease.close()
                }
            }
        }
    }

    @Test
    fun `closing owner session fences its lease until operation cleanup acknowledges release`() {
        withServer { endpoint, _ ->
            val control = LocalInputCoordinatorControl(endpoint)
            val first = LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "first")
            LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "second").use { second ->
                val firstLease = first.acquire(Duration.ofSeconds(2), "hold")
                val secondFuture = CompletableFuture.supplyAsync {
                    second.acquire(Duration.ofSeconds(5), "wait")
                }
                awaitStatus(control) { it.waiters.size == 1 }

                first.close()
                awaitStatus(control) {
                    it.holder?.leaseId == firstLease.token.leaseId &&
                        it.holder?.state == "revoking" &&
                        it.waiters.size == 1
                }
                assertFalse(secondFuture.isDone, "Second waiter must wait for release cleanup")

                firstLease.close()
                secondFuture.get(3, TimeUnit.SECONDS).close()
            }
        }
    }

    @Test
    fun `interrupting a queued acquisition removes it without disturbing FIFO`() {
        withServer { endpoint, _ ->
            val control = LocalInputCoordinatorControl(endpoint)
            LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "first").use { first ->
                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "second").use { second ->
                    LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "third").use { third ->
                        val firstLease = first.acquire(Duration.ofSeconds(2), "hold")
                        val secondThread =
                            Thread.ofVirtual().name("fifo-second").start {
                                runCatching { second.acquire(Duration.ofSeconds(5), "middle") }
                            }
                        awaitStatus(control) { it.waiters.size == 1 }

                        val thirdFuture = CompletableFuture.supplyAsync {
                            third.acquire(Duration.ofSeconds(5), "tail")
                        }
                        awaitStatus(control) { it.waiters.size == 2 }

                        secondThread.interrupt()
                        secondThread.join(3_000L)
                        awaitStatus(control) { it.waiters.size == 1 }

                        firstLease.close()
                        val thirdLease = thirdFuture.get(3, TimeUnit.SECONDS)
                        thirdLease.close()
                    }
                }
            }
        }
    }

    @Test
    fun `cancelling one queued acquire preserves a sibling on the same client session`() {
        withServer { endpoint, _ ->
            val control = LocalInputCoordinatorControl(endpoint)
            LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "holder").use { holder ->
                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "waiter").use { waiter ->
                    val held = holder.acquire(Duration.ofSeconds(2), "hold")
                    val firstWait =
                        Thread.ofVirtual().name("sibling-1").start {
                            runCatching { waiter.acquire(Duration.ofSeconds(5), "wait-1") }
                        }
                    awaitStatus(control) { it.waiters.size == 1 }

                    val siblingFuture = CompletableFuture.supplyAsync {
                        waiter.acquire(Duration.ofSeconds(5), "wait-2")
                    }
                    awaitStatus(control) { it.waiters.size == 2 }

                    firstWait.interrupt()
                    firstWait.join(3_000L)
                    awaitStatus(control) { it.waiters.size == 1 }

                    held.close()
                    val siblingLease = siblingFuture.get(3, TimeUnit.SECONDS)
                    siblingLease.close()
                }
            }
        }
    }

    @Test
    fun `coordinator restart changes epoch and old lease checkpoint fails closed`() {
        withEndpoint { endpoint ->
            val firstServer = LocalCoordinatorServer(endpoint)
            firstServer.start()
            val firstClient = LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "first")
            val oldLease = firstClient.acquire(Duration.ofSeconds(2), "hold")
            val oldEpoch = firstClient.coordinatorEpoch
            firstServer.close()

            val secondServer = LocalCoordinatorServer(endpoint, recoveryGrace = Duration.ZERO)
            secondServer.start()
            try {
                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "second").use { second ->
                    assertNotEquals(oldEpoch, second.coordinatorEpoch)
                }
                assertFailsWith<InputCoordinatorException> { oldLease.checkpoint() }
                assertFalse(oldLease.isValid())
            } finally {
                runCatching { firstClient.close() }
                secondServer.close()
            }
        }
    }

    @Test
    fun `successor quarantines a crashed holder until exact-id unsafe recovery`() {
        withEndpoint { endpoint ->
            val control = LocalInputCoordinatorControl(endpoint)
            val firstServer = LocalCoordinatorServer(endpoint)
            firstServer.start()
            val firstClient = LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "crashed")
            val oldLease = firstClient.acquire(Duration.ofSeconds(2), "hold")
            firstServer.close()

            val successor = LocalCoordinatorServer(endpoint, recoveryGrace = Duration.ZERO)
            successor.start()
            try {
                val active = assertIs<CoordinatorControlResult.Active>(control.status(RESOURCE))
                val quarantine = assertNotNull(active.status.quarantine)
                assertEquals(oldLease.token.leaseId, quarantine.predecessorLeaseId)

                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "waiter").use { waiter ->
                    val waiterFuture = CompletableFuture.supplyAsync {
                        waiter.acquire(Duration.ofSeconds(5), "wait")
                    }
                    awaitStatus(control) { it.waiters.size == 1 }

                    val stale =
                        assertFailsWith<InputCoordinatorException> {
                            control.revoke(RESOURCE, "stale", "operator", "stale check", true)
                        }
                    assertEquals("STALE_LEASE", stale.errorCode)
                    assertFalse(waiterFuture.isDone)

                    val revoked =
                        control.revoke(
                            RESOURCE,
                            oldLease.token.leaseId,
                            "operator",
                            "recover crashed holder",
                            force = true,
                        )
                    assertTrue(revoked.unsafeTakeover)
                    waiterFuture.get(3, TimeUnit.SECONDS).close()
                }
            } finally {
                runCatching { firstClient.close() }
                successor.close()
            }
        }
    }

    @Test
    fun `corrupt recovery ledger quarantines every desktop key until exact force`() {
        withEndpoint { endpoint ->
            Files.createDirectories(endpoint.directory)
            Files.writeString(endpoint.directory.resolve("recovery.properties"), "not-properties")
            val server = LocalCoordinatorServer(endpoint, recoveryGrace = Duration.ZERO)
            server.start()
            try {
                val control = LocalInputCoordinatorControl(endpoint)
                val active = assertIs<CoordinatorControlResult.Active>(control.status(RESOURCE))
                val quarantine = assertNotNull(active.status.quarantine)

                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "waiter").use { waiter ->
                    val waiterFuture = CompletableFuture.supplyAsync {
                        waiter.acquire(Duration.ofSeconds(5), "wait")
                    }
                    awaitStatus(control) { it.waiters.size == 1 }
                    assertFalse(waiterFuture.isDone)

                    val revoked =
                        control.revoke(
                            RESOURCE,
                            quarantine.predecessorLeaseId,
                            "operator",
                            "clear corrupt ledger",
                            force = true,
                        )
                    assertTrue(revoked.unsafeTakeover)
                    waiterFuture.get(3, TimeUnit.SECONDS).close()
                }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `acquisition timeout while quarantined returns stable diagnostics`() {
        withEndpoint { endpoint ->
            Files.createDirectories(endpoint.directory)
            Files.writeString(endpoint.directory.resolve("recovery.properties"), "not-properties")
            val server = LocalCoordinatorServer(endpoint, recoveryGrace = Duration.ZERO)
            server.start()
            try {
                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "blocked").use { client ->
                    val ex =
                        assertFailsWith<InputCoordinatorException> {
                            client.acquire(Duration.ofMillis(50), "blocked-op")
                        }
                    assertEquals("ACQUIRE_TIMEOUT", ex.errorCode)
                    assertTrue(
                        ex.message.orEmpty().contains("quarantine", ignoreCase = true),
                        "Expected quarantine diagnostic, got: ${ex.message}",
                    )
                }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `status without active coordinator is observe-only and clean`() {
        withEndpoint { endpoint ->
            val result = LocalInputCoordinatorControl(endpoint).status(RESOURCE)
            assertEquals(CoordinatorControlResult.NoActiveCoordinator, result)
            assertFalse(Files.exists(endpoint.socketPath), "status must not create socket file")
        }
    }

    @Test
    fun `coordinator exits after bounded idle period with no holder or waiters`() {
        withEndpoint { endpoint ->
            val server = LocalCoordinatorServer(endpoint, idleTimeout = Duration.ofMillis(50))
            server.start()
            try {
                val terminated = CompletableFuture.runAsync { server.awaitTermination() }
                terminated.get(3, TimeUnit.SECONDS)
                assertFalse(
                    Files.exists(endpoint.socketPath),
                    "Socket must be removed on idle exit",
                )
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `client that never sends its first frame cannot suppress idle shutdown`() {
        withEndpoint { endpoint ->
            val server = LocalCoordinatorServer(endpoint, idleTimeout = Duration.ofMillis(100))
            server.start()
            try {
                SocketChannel.open(StandardProtocolFamily.UNIX).use { silentClient ->
                    silentClient.connect(UnixDomainSocketAddress.of(endpoint.socketPath))
                    val terminated = CompletableFuture.runAsync { server.awaitTermination() }
                    terminated.get(3, TimeUnit.SECONDS)
                }
                assertFalse(
                    Files.exists(endpoint.socketPath),
                    "Socket must be removed on idle exit",
                )
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `connection above the active limit receives a structured busy error`() {
        withEndpoint { endpoint ->
            val accepted = CountDownLatch(1)
            val server =
                LocalCoordinatorServer(
                    endpoint = endpoint,
                    idleTimeout = Duration.ofSeconds(5),
                    activeConnectionLimit = 1,
                    connectionAccepted = { accepted.countDown() },
                )
            server.start()
            val codec = CoordinatorWireCodec()
            try {
                SocketChannel.open(StandardProtocolFamily.UNIX).use { stalled ->
                    stalled.connect(UnixDomainSocketAddress.of(endpoint.socketPath))
                    assertTrue(accepted.await(2, TimeUnit.SECONDS), "First connection not accepted")
                    assertEquals(1, server.activeConnectionCount)

                    SocketChannel.open(StandardProtocolFamily.UNIX).use { second ->
                        second.connect(UnixDomainSocketAddress.of(endpoint.socketPath))
                        codec.write(
                            second,
                            CoordinatorWireMessage(
                                kind = CoordinatorWireKind.SESSION_OPEN,
                                clientId = "over-limit",
                                processId = ProcessHandle.current().pid(),
                            ),
                        )
                        val response = codec.read(second)
                        assertFalse(response.ok)
                        assertEquals("CONNECTION_LIMIT_EXCEEDED", response.errorCode)
                    }

                    assertTrue(stalled.isOpen, "Stalled client must remain open")
                    assertEquals(1, server.activeConnectionCount)
                }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `exact-id revoke rejects stale observation and fences the actual holder`() {
        withServer { endpoint, _ ->
            val control = LocalInputCoordinatorControl(endpoint)
            LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "holder").use { client ->
                val lease = client.acquire(Duration.ofSeconds(2), "hold")

                val stale =
                    assertFailsWith<InputCoordinatorException> {
                        control.revoke(RESOURCE, "stale-id", "operator", "stale check")
                    }
                assertEquals("STALE_LEASE", stale.errorCode)
                assertTrue(lease.isValid())

                val revoked =
                    control.revoke(RESOURCE, lease.token.leaseId, "operator", "normal revoke")
                assertFalse(revoked.unsafeTakeover)
                val fenced = assertFailsWith<InputCoordinatorException> { lease.checkpoint() }
                assertEquals("FENCED", fenced.errorCode)
                lease.close()
            }
        }
    }

    @Test
    fun `normal revoke invalidates only its lease and client can acquire again`() {
        withServer { endpoint, _ ->
            val control = LocalInputCoordinatorControl(endpoint)
            LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "first").use { first ->
                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "second").use { second ->
                    val firstLease = first.acquire(Duration.ofSeconds(2), "hold")
                    val secondFuture = CompletableFuture.supplyAsync {
                        second.acquire(Duration.ofSeconds(5), "wait")
                    }
                    awaitStatus(control) { it.waiters.size == 1 }

                    control.revoke(RESOURCE, firstLease.token.leaseId, "operator", "normal revoke")
                    assertFailsWith<InputCoordinatorException> { firstLease.checkpoint() }
                    firstLease.close()

                    val secondLease = secondFuture.get(3, TimeUnit.SECONDS)
                    secondLease.close()

                    val reacquired = first.acquire(Duration.ofSeconds(2), "again")
                    assertTrue(reacquired.isValid())
                    reacquired.close()
                }
            }
        }
    }

    @Test
    fun `closing a reentrant lease preserves heartbeats for the outer lease`() {
        // Periodic background heartbeat preservation after nested close is covered at 50ms
        // cadence in InputCoordinatorClientDisconnectTest (via internal seam). Here we verify
        // against the real server with a short heartbeatTimeout that closing the nested hold
        // leaves the outer lease alive and checkpointable across the timeout window.
        withEndpoint { endpoint ->
            val heartbeatTimeout = Duration.ofMillis(300)
            val server = LocalCoordinatorServer(endpoint, heartbeatTimeout = heartbeatTimeout)
            server.start()
            try {
                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "reentrant").use { c ->
                    val outer = c.acquire(Duration.ofSeconds(2), "outer")
                    val inner = c.acquire(Duration.ofSeconds(2), "inner")
                    assertEquals(outer.token, inner.token)

                    inner.close()
                    val endNanos =
                        System.nanoTime() +
                            TimeUnit.MILLISECONDS.toNanos(heartbeatTimeout.toMillis() + 150L)
                    while (System.nanoTime() < endNanos) {
                        outer.checkpoint()
                        Thread.sleep(50L)
                    }

                    assertTrue(outer.isValid(), "Outer lease must remain valid after inner close")
                    outer.checkpoint()
                    outer.close()
                }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `explicit force advances FIFO and reports unsafe takeover`() {
        withEndpoint { endpoint ->
            val server = LocalCoordinatorServer(endpoint, revokeGrace = Duration.ZERO)
            server.start()
            try {
                val control = LocalInputCoordinatorControl(endpoint)
                LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "first").use { first ->
                    LocalInputCoordinatorClient.connect(endpoint, RESOURCE, "second").use { second
                        ->
                        val firstLease = first.acquire(Duration.ofSeconds(2), "hold")
                        val secondFuture = CompletableFuture.supplyAsync {
                            second.acquire(Duration.ofSeconds(5), "wait")
                        }
                        awaitStatus(control) { it.waiters.size == 1 }

                        val revoked =
                            control.revoke(
                                RESOURCE,
                                firstLease.token.leaseId,
                                "operator",
                                "force handoff",
                                force = true,
                            )
                        assertTrue(revoked.unsafeTakeover)
                        val secondLease = secondFuture.get(3, TimeUnit.SECONDS)
                        try {
                            assertNotEquals(firstLease.token.leaseId, secondLease.token.leaseId)
                        } finally {
                            secondLease.close()
                        }
                    }
                }
            } finally {
                server.close()
            }
        }
    }

    private fun withServer(block: (CoordinatorEndpoint, LocalCoordinatorServer) -> Unit) {
        withEndpoint { endpoint ->
            val server = LocalCoordinatorServer(endpoint)
            server.start()
            try {
                block(endpoint, server)
            } finally {
                server.close()
            }
        }
    }

    private fun withEndpoint(block: (CoordinatorEndpoint) -> Unit) {
        val dir: Path = Files.createTempDirectory("spc-srv-")
        val endpoint = CoordinatorEndpoint(dir, dir.resolve("c.sock"))
        try {
            block(endpoint)
        } finally {
            runCatching { Files.deleteIfExists(endpoint.socketPath) }
            runCatching { Files.deleteIfExists(dir.resolve("coordinator.lock")) }
            runCatching { Files.deleteIfExists(dir.resolve("recovery.properties")) }
            runCatching { Files.deleteIfExists(dir.resolve("recovery.properties.tmp")) }
            runCatching { Files.deleteIfExists(dir) }
        }
    }

    private fun awaitStatus(
        control: LocalInputCoordinatorControl,
        timeoutMs: Long = 3_000L,
        predicate: (dev.sebastiano.spectre.input.CoordinatorStatus) -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val result = control.status(RESOURCE)
            if (result is CoordinatorControlResult.Active && predicate(result.status)) return
            Thread.sleep(10L)
        }
        error("Timed out after ${timeoutMs}ms waiting for coordinator status condition")
    }

    private companion object {
        val RESOURCE: DesktopResourceKey = DesktopResourceKey("test/desktop")
    }
}
