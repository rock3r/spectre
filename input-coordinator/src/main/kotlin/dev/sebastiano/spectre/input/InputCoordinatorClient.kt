@file:OptIn(ExperimentalSpectreInputCoordinationApi::class)

package dev.sebastiano.spectre.input

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.SerializationException

/** Public, redacted holder diagnostics returned by coordinator inspection. */
@ExperimentalSpectreInputCoordinationApi
public data class CoordinatorHolderStatus(
    public val leaseId: String,
    public val owner: LeaseOwner,
    public val state: String,
    public val fence: Long,
    public val acquisitionAgeMillis: Long,
    public val heartbeatAgeMillis: Long,
    public val currentOperation: String?,
)

/** Public, redacted queued-owner diagnostics returned by coordinator inspection. */
@ExperimentalSpectreInputCoordinationApi
public data class CoordinatorWaiterStatus(
    public val requestId: String,
    public val owner: LeaseOwner,
    public val position: Int,
)

/** Public recovery quarantine details returned by coordinator inspection. */
@ExperimentalSpectreInputCoordinationApi
public data class CoordinatorQuarantineStatus(
    public val predecessorLeaseId: String,
    public val predecessorEpoch: String,
    public val owner: LeaseOwner,
    public val releaseEligibleAtMillis: Long,
)

/** Current redacted coordination state for one desktop key. */
@ExperimentalSpectreInputCoordinationApi
public data class CoordinatorStatus(
    public val resourceKey: DesktopResourceKey,
    public val holder: CoordinatorHolderStatus?,
    public val waiters: List<CoordinatorWaiterStatus>,
    public val quarantine: CoordinatorQuarantineStatus?,
)

/** Result of an observe/control request that deliberately never launches a coordinator. */
@ExperimentalSpectreInputCoordinationApi
public sealed interface CoordinatorControlResult {
    public data object NoActiveCoordinator : CoordinatorControlResult

    public data class Active(public val status: CoordinatorStatus) : CoordinatorControlResult
}

/** Result of an exact-ID revoke request. */
@ExperimentalSpectreInputCoordinationApi
public data class CoordinatorRevokeResult(public val unsafeTakeover: Boolean)

/** Stable coordinator acquisition or fencing failure. */
@ExperimentalSpectreInputCoordinationApi
public class InputCoordinatorException(public val errorCode: String, message: String) :
    IllegalStateException(message)

/** One epoch- and generation-fenced desktop input lease. */
@ExperimentalSpectreInputCoordinationApi
public interface CoordinatedInputLease : AutoCloseable {
    public val token: LeaseToken

    /** Returns false after release, coordinator disconnect, epoch change, or fencing. */
    public fun isValid(): Boolean

    /** Fails closed when the lease can no longer start coordinated work. */
    public fun checkpoint()

    /**
     * Releases this hold.
     *
     * @throws IOException when the coordinator does not acknowledge release after one retry.
     * @throws InputCoordinatorException when the coordinator rejects release. For a persistence
     *   failure, the client retains the exact request and retries it in the background while its
     *   session is connected.
     */
    override fun close()
}

/** Client session for one desktop resource and one local owner identity. */
@ExperimentalSpectreInputCoordinationApi
public class LocalInputCoordinatorClient
private constructor(
    private val endpoint: CoordinatorEndpoint,
    private val resourceKey: DesktopResourceKey,
    private val clientId: String,
    private val owner: LeaseOwner,
    private val sessionChannel: SocketChannel,
    public val coordinatorEpoch: String,
    private val codec: CoordinatorWireCodec,
    private val heartbeatExecutor: ScheduledExecutorService,
    private val heartbeatIntervalMillis: Long = HEARTBEAT_INTERVAL_MILLIS,
) : AutoCloseable {
    private val connected = AtomicBoolean(true)
    private val closeRequested = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val leaseRegistrations = ConcurrentHashMap<String, LeaseRegistration>()

    init {
        Thread.ofVirtual().name("spectre-input-session-watch").start {
            try {
                codec.readOrNull(sessionChannel)
            } catch (_: IOException) {
                // Connection loss is represented by the shared connected fence below.
            } finally {
                disconnect()
            }
        }
        heartbeatExecutor.scheduleWithFixedDelay(
            ::heartbeatAll,
            heartbeatIntervalMillis,
            heartbeatIntervalMillis,
            TimeUnit.MILLISECONDS,
        )
    }

    /** Acquires or queues for this client's desktop resource for at most [timeout]. */
    public fun acquire(timeout: Duration, currentOperation: String? = null): CoordinatedInputLease {
        return acquire(timeout, currentOperation, waitForLease = true)
    }

    /** Acquires only when immediately available, without joining the FIFO waiter queue. */
    public fun tryAcquire(currentOperation: String? = null): CoordinatedInputLease {
        return acquire(MINIMUM_ACQUIRE_TIMEOUT, currentOperation, waitForLease = false)
    }

    private fun acquire(
        timeout: Duration,
        currentOperation: String?,
        waitForLease: Boolean,
    ): CoordinatedInputLease {
        require(!timeout.isNegative && !timeout.isZero) { "Acquire timeout must be positive" }
        ensureConnected()
        val requestId = UUID.randomUUID().toString()
        val response =
            try {
                send(
                    CoordinatorWireMessage(
                        kind = CoordinatorWireKind.ACQUIRE,
                        requestId = requestId,
                        clientId = clientId,
                        resourceKey = resourceKey.value,
                        processId = owner.processId,
                        ownerLabel = owner.label,
                        timeoutMillis = timeout.toMillis(),
                        waitForLease = waitForLease,
                        currentOperation = currentOperation,
                    )
                )
            } catch (failure: IOException) {
                failAmbiguousAcquire(requestId, failure, ::cancelAcquire, ::close)
            } catch (failure: CoordinatorProtocolException) {
                failAmbiguousAcquire(requestId, failure, ::cancelAcquire, ::close)
            } catch (failure: SerializationException) {
                failAmbiguousAcquire(requestId, failure, ::cancelAcquire, ::close)
            }
        response.requireSuccess()
        return try {
            // Socket I/O can finish a grant after the caller thread is interrupted. Treat that
            // as an unobserved acquire: cancel/release the exact request instead of returning
            // a lease the cancelled caller will drop.
            if (Thread.currentThread().isInterrupted) {
                failAmbiguousAcquire(
                    requestId,
                    InterruptedIOException(
                        "Input coordinator acquisition was interrupted after grant"
                    ),
                    ::cancelAcquire,
                    ::close,
                )
            }
            val token =
                LeaseToken(
                    coordinatorEpoch = requireNotNull(response.coordinatorEpoch),
                    leaseId = requireNotNull(response.leaseId),
                    resourceKey = resourceKey,
                    fence = requireNotNull(response.fence),
                )
            val registration =
                requireNotNull(
                    leaseRegistrations.compute(token.leaseId) { _, existing ->
                        if (existing == null) {
                            LeaseRegistration(token)
                        } else {
                            check(existing.token == token) {
                                "Coordinator reused lease ID ${token.leaseId} for a different token"
                            }
                            existing.retain()
                            existing
                        }
                    }
                )
            LocalLease(registration, requestId)
        } catch (failure: IllegalArgumentException) {
            failAmbiguousAcquire(requestId, failure, ::cancelAcquire, ::close)
        } catch (failure: IllegalStateException) {
            failAmbiguousAcquire(requestId, failure, ::cancelAcquire, ::close)
        }
    }

    @Synchronized
    override fun close() {
        closeRequested.set(true)
        if (leaseRegistrations.values.any(LeaseRegistration::hasPendingRelease)) return
        disconnect()
    }

    @Synchronized
    private fun disconnect() {
        if (!closed.compareAndSet(false, true)) return
        connected.set(false)
        heartbeatExecutor.shutdownNow()
        runCatching { sessionChannel.close() }
        leaseRegistrations.values.forEach(LeaseRegistration::invalidate)
        leaseRegistrations.clear()
    }

    private fun heartbeatAll() {
        if (!connected.get()) return
        leaseRegistrations.values.filter(LeaseRegistration::isValid).forEach { registration ->
            if (!connected.get()) return
            val pendingRequestId = registration.pendingReleaseRequestId()
            if (pendingRequestId != null) {
                val releaseFailure = runCatching {
                    send(
                            tokenMessage(
                                CoordinatorWireKind.RELEASE,
                                registration.token,
                                pendingRequestId,
                            )
                        )
                        .requireSuccess()
                }
                    .exceptionOrNull()
                if (releaseFailure == null) {
                    completePendingRelease(registration, pendingRequestId)
                    return@forEach
                }
                if (
                    releaseFailure !is IOException && !releaseFailure.isReleasePersistenceFailure()
                ) {
                    registration.invalidate()
                    disconnect()
                    return
                }
                return@forEach
            }
            runCatching {
                send(tokenMessage(CoordinatorWireKind.HEARTBEAT, registration.token))
                    .requireSuccess()
            }
                .onFailure {
                    registration.invalidate()
                    if (
                        it !is InputCoordinatorException ||
                            it.errorCode == LeaseErrorCode.STALE_EPOCH.name
                    ) {
                        disconnect()
                    }
                }
        }
    }

    @Synchronized
    private fun releaseRegistration(registration: LeaseRegistration) {
        leaseRegistrations.computeIfPresent(registration.token.leaseId) { _, existing ->
            if (
                existing !== registration || existing.release() > 0 || existing.hasPendingRelease()
            ) {
                existing
            } else {
                null
            }
        }
    }

    @Synchronized
    private fun completePendingRelease(registration: LeaseRegistration, requestId: String) {
        registration.completePendingRelease(requestId)
        leaseRegistrations.computeIfPresent(registration.token.leaseId) { _, existing ->
            if (existing !== registration || !existing.canRemove()) existing else null
        }
        if (
            closeRequested.get() &&
                leaseRegistrations.values.none(LeaseRegistration::hasPendingRelease)
        ) {
            disconnect()
        }
    }

    private fun cancelAcquire(requestId: String): Boolean {
        val wasInterrupted = Thread.interrupted()
        return try {
            runCatching {
                send(
                        CoordinatorWireMessage(
                            kind = CoordinatorWireKind.CANCEL,
                            requestId = requestId,
                            clientId = clientId,
                            resourceKey = resourceKey.value,
                        )
                    )
                    .requireSuccess()
            }
                .isSuccess
        } finally {
            if (wasInterrupted) Thread.currentThread().interrupt()
        }
    }

    private fun send(message: CoordinatorWireMessage): CoordinatorWireMessage =
        sendCoordinatorMessage(endpoint, codec, message, responseTimeout(message))

    private fun responseTimeout(message: CoordinatorWireMessage): Duration =
        when {
            message.kind != CoordinatorWireKind.ACQUIRE -> REQUEST_RESPONSE_TIMEOUT
            !message.waitForLease -> IMMEDIATE_RESPONSE_TIMEOUT
            else -> acquireResponseTimeout(requireNotNull(message.timeoutMillis))
        }

    private fun acquireResponseTimeout(timeoutMillis: Long): Duration =
        Duration.ofMillis(
            timeoutMillis.coerceAtMost(Long.MAX_VALUE - ACQUIRE_RESPONSE_GRACE_MILLIS) +
                ACQUIRE_RESPONSE_GRACE_MILLIS
        )

    private fun tokenMessage(
        kind: CoordinatorWireKind,
        token: LeaseToken,
        requestId: String? = null,
    ): CoordinatorWireMessage =
        CoordinatorWireMessage(
            kind = kind,
            requestId = requestId,
            clientId = clientId,
            resourceKey = token.resourceKey.value,
            coordinatorEpoch = token.coordinatorEpoch,
            leaseId = token.leaseId,
            fence = token.fence,
        )

    private fun ensureConnected() {
        if (!connected.get()) {
            throw InputCoordinatorException(
                errorCode = LeaseErrorCode.STALE_EPOCH.name,
                message =
                    "Input coordinator session is disconnected; acquire from the current epoch",
            )
        }
    }

    private inner class LocalLease(
        private val registration: LeaseRegistration,
        private val requestId: String,
    ) : CoordinatedInputLease {
        private val closed = AtomicBoolean()

        override val token: LeaseToken
            get() = registration.token

        override fun isValid(): Boolean =
            !closed.get() &&
                registration.isValid() &&
                connected.get() &&
                token.coordinatorEpoch == coordinatorEpoch

        override fun checkpoint() {
            if (isValid()) {
                val response =
                    try {
                        send(tokenMessage(CoordinatorWireKind.HEARTBEAT, token))
                    } catch (failure: IOException) {
                        registration.invalidate()
                        this@LocalInputCoordinatorClient.disconnect()
                        throw failure
                    }
                if (response.ok) return
                registration.invalidate()
            }
            if (!isValid()) {
                throw InputCoordinatorException(
                    errorCode = LeaseErrorCode.FENCED.name,
                    message =
                        "Input lease ${token.leaseId} is released, fenced, or from a stale epoch",
                )
            }
        }

        @Synchronized
        override fun close() {
            if (closed.get()) return
            val release = tokenMessage(CoordinatorWireKind.RELEASE, token, requestId)
            val firstAttempt = runCatching { send(release).requireSuccess() }
            val result =
                if (firstAttempt.exceptionOrNull().isRetryableReleaseFailure() && connected.get()) {
                    runCatching { send(release).requireSuccess() }
                } else {
                    firstAttempt
                }
            val failure = result.exceptionOrNull()
            val persistenceFailure =
                if (result.isSuccess) {
                    null
                } else {
                    failure.takeIf { it.isReleasePersistenceFailure() }
                        ?: firstAttempt.exceptionOrNull().takeIf {
                            it.isReleasePersistenceFailure()
                        }
                }
            if (persistenceFailure != null && connected.get()) {
                registration.markReleasePending(requestId)
                closed.set(true)
                releaseRegistration(registration)
                throw persistenceFailure
            }

            closed.set(true)
            releaseRegistration(registration)
            if (failure != null) {
                this@LocalInputCoordinatorClient.disconnect()
                throw failure
            }
        }

        private fun Throwable?.isRetryableReleaseFailure(): Boolean =
            this is IOException || isReleasePersistenceFailure()

        private fun Throwable?.isReleasePersistenceFailure(): Boolean =
            this is InputCoordinatorException && errorCode == RELEASE_PERSISTENCE_ERROR
    }

    private class LeaseRegistration(val token: LeaseToken) {
        private val valid = AtomicBoolean(true)
        private val references = AtomicInteger(1)
        private val pendingReleaseRequestId = AtomicReference<String?>()

        fun isValid(): Boolean = valid.get()

        fun retain() {
            references.incrementAndGet()
        }

        fun release(): Int = references.decrementAndGet()

        fun markReleasePending(requestId: String) {
            check(pendingReleaseRequestId.compareAndSet(null, requestId)) {
                "Lease ${token.leaseId} already has a pending release"
            }
        }

        fun pendingReleaseRequestId(): String? = pendingReleaseRequestId.get()

        fun hasPendingRelease(): Boolean = pendingReleaseRequestId.get() != null

        fun completePendingRelease(requestId: String) {
            check(pendingReleaseRequestId.compareAndSet(requestId, null)) {
                "Lease ${token.leaseId} pending release changed before acknowledgement"
            }
        }

        fun canRemove(): Boolean = references.get() == 0 && !hasPendingRelease()

        fun invalidate() {
            valid.set(false)
        }
    }

    private fun Throwable?.isReleasePersistenceFailure(): Boolean =
        this is InputCoordinatorException && errorCode == RELEASE_PERSISTENCE_ERROR

    public companion object {
        /** Connects to an already-running compatible coordinator and opens an owner session. */
        @Throws(IOException::class)
        public fun connect(
            endpoint: CoordinatorEndpoint,
            resourceKey: DesktopResourceKey,
            ownerLabel: String? = null,
            codec: CoordinatorWireCodec = CoordinatorWireCodec(),
        ): LocalInputCoordinatorClient =
            connectInternal(endpoint, resourceKey, ownerLabel, codec, HEARTBEAT_INTERVAL_MILLIS)

        @Throws(IOException::class)
        internal fun connectForTest(
            endpoint: CoordinatorEndpoint,
            resourceKey: DesktopResourceKey,
            ownerLabel: String? = null,
            codec: CoordinatorWireCodec = CoordinatorWireCodec(),
            heartbeatIntervalMillis: Long = HEARTBEAT_INTERVAL_MILLIS,
        ): LocalInputCoordinatorClient =
            connectInternal(endpoint, resourceKey, ownerLabel, codec, heartbeatIntervalMillis)

        private fun connectInternal(
            endpoint: CoordinatorEndpoint,
            resourceKey: DesktopResourceKey,
            ownerLabel: String?,
            codec: CoordinatorWireCodec,
            heartbeatIntervalMillis: Long,
        ): LocalInputCoordinatorClient {
            val clientId = UUID.randomUUID().toString()
            val processId = ProcessHandle.current().pid()
            // The coordinator may have had to bind a fallback path (#462), so locate it before
            // opening the session. Only the connect step is retried across candidates: once a
            // coordinator answers, its protocol failures are real and must surface unchanged.
            val located =
                CoordinatorSocketDiscovery.firstReachable(
                    CoordinatorSocketCandidates.candidates(endpoint.socketPath)
                ) { path ->
                    if (path.isPositivelyUnusableSocketCandidate()) return@firstReachable null
                    val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
                    try {
                        runCoordinatorIo(SESSION_OPEN_TIMEOUT) {
                            channel.connect(UnixDomainSocketAddress.of(path))
                        }
                        ConnectedSocket(path, channel)
                    } catch (interrupted: InterruptedIOException) {
                        // Being interrupted is a real failure, not an empty candidate.
                        runCatching { channel.close() }
                        throw interrupted
                    } catch (failure: IOException) {
                        runCatching { channel.close() }
                        if (failure.isCoordinatorNotListening(path)) null else throw failure
                    }
                }
                    ?: throw ConnectException(
                        "No coordinator is listening at ${endpoint.socketPath} or its fallbacks"
                    )
            val session = located.channel
            var sessionTransferred = false
            try {
                val response =
                    runCoordinatorIo(SESSION_OPEN_TIMEOUT) {
                        codec.writeThenRead(
                            session,
                            CoordinatorWireMessage(
                                kind = CoordinatorWireKind.SESSION_OPEN,
                                clientId = clientId,
                                processId = processId,
                                ownerLabel = ownerLabel,
                            ),
                        )
                    }
                response.requireSuccess()
                val client =
                    LocalInputCoordinatorClient(
                        endpoint = endpoint.copy(socketPath = located.path),
                        resourceKey = resourceKey,
                        clientId = clientId,
                        owner = LeaseOwner(clientId, processId, ownerLabel),
                        sessionChannel = session,
                        coordinatorEpoch = requireNotNull(response.coordinatorEpoch),
                        codec = codec,
                        heartbeatExecutor = daemonScheduler(),
                        heartbeatIntervalMillis = heartbeatIntervalMillis,
                    )
                sessionTransferred = true
                return client
            } finally {
                if (!sessionTransferred) session.close()
            }
        }

        private fun daemonScheduler(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "spectre-input-heartbeat").apply { isDaemon = true }
            }

        private const val HEARTBEAT_INTERVAL_MILLIS: Long = 1_000
        private const val ACQUIRE_RESPONSE_GRACE_MILLIS: Long = 1_000
        private const val RELEASE_PERSISTENCE_ERROR: String = "RECOVERY_PERSISTENCE_FAILED"
        private val MINIMUM_ACQUIRE_TIMEOUT: Duration = Duration.ofMillis(1)
        private val IMMEDIATE_RESPONSE_TIMEOUT: Duration = Duration.ofSeconds(1)
        private val REQUEST_RESPONSE_TIMEOUT: Duration = Duration.ofSeconds(5)
        private val SESSION_OPEN_TIMEOUT: Duration = Duration.ofSeconds(5)
    }
}

/** Observe/revoke client that never launches a missing coordinator. */
@ExperimentalSpectreInputCoordinationApi
public class LocalInputCoordinatorControl
private constructor(
    private val endpoint: CoordinatorEndpoint,
    private val codec: CoordinatorWireCodec,
    private val controlResponseTimeout: Duration,
) {
    public constructor(
        endpoint: CoordinatorEndpoint,
        codec: CoordinatorWireCodec = CoordinatorWireCodec(),
    ) : this(endpoint, codec, CONTROL_RESPONSE_TIMEOUT)

    internal constructor(
        endpoint: CoordinatorEndpoint,
        controlResponseTimeout: Duration,
        codec: CoordinatorWireCodec = CoordinatorWireCodec(),
    ) : this(endpoint, codec, controlResponseTimeout)

    /** Returns cleanly when no coordinator is accepting connections. */
    public fun status(resourceKey: DesktopResourceKey): CoordinatorControlResult {
        val response =
            try {
                send(
                    CoordinatorWireMessage(
                        kind = CoordinatorWireKind.STATUS,
                        resourceKey = resourceKey.value,
                    )
                )
            } catch (_: CoordinatorNotListeningException) {
                return CoordinatorControlResult.NoActiveCoordinator
            }
        response.requireSuccess()
        return CoordinatorControlResult.Active(requireNotNull(response.status).toDomain())
    }

    /** Revokes only the exact observed lease ID; [force] is an explicitly unsafe takeover. */
    public fun revoke(
        resourceKey: DesktopResourceKey,
        observedLeaseId: String,
        requesterLabel: String,
        reason: String,
        force: Boolean = false,
    ): CoordinatorRevokeResult {
        require(observedLeaseId.isNotBlank()) { "Observed lease ID must not be blank" }
        require(requesterLabel.isNotBlank()) { "Requester label must not be blank" }
        require(reason.isNotBlank()) { "Revoke reason must not be blank" }
        val response =
            send(
                CoordinatorWireMessage(
                    kind = CoordinatorWireKind.REVOKE,
                    resourceKey = resourceKey.value,
                    leaseId = observedLeaseId,
                    requesterLabel = requesterLabel,
                    reason = reason,
                    force = force,
                )
            )
        response.requireSuccess()
        return CoordinatorRevokeResult(unsafeTakeover = response.unsafeTakeover)
    }

    /**
     * Sends to whichever candidate path the coordinator actually bound (#462).
     *
     * A file-existence pre-check is deliberately absent: on the hosts this works around,
     * `Files.exists` reports `false` for an abandoned socket that still occupies the path, and
     * would equally report `false` for the canonical path when the coordinator fell forward to a
     * fallback. Attempting the connection is the only trustworthy probe.
     */
    private fun send(message: CoordinatorWireMessage): CoordinatorWireMessage {
        val candidates = CoordinatorSocketCandidates.candidates(endpoint.socketPath)
        var firstFailure: IOException? = null
        val response =
            CoordinatorSocketDiscovery.firstReachable(candidates) { path ->
                exchangeIfListening(path, message) { failure ->
                    // Keep the canonical path's failure: it is the one a reader expects to see, and
                    // the later candidates usually fail with an uninteresting "no such file".
                    if (firstFailure == null) firstFailure = failure
                }
            }
        return response
            ?: throw CoordinatorNotListeningException(
                "No coordinator is listening at ${endpoint.socketPath} or its fallbacks",
                firstFailure,
            )
    }

    /**
     * Returns null when nothing is listening at [path]; otherwise completes the exchange.
     *
     * The connect and the exchange are separate on purpose. Once a coordinator has answered, its
     * failures are real — a malformed frame, an incompatible version, an interrupted wait — and
     * must propagate. Letting those advance the walk would turn a protocol fault into a silent
     * `NoActiveCoordinator`.
     */
    private fun exchangeIfListening(
        path: Path,
        message: CoordinatorWireMessage,
        onNotListening: (IOException) -> Unit,
    ): CoordinatorWireMessage? {
        if (path.isPositivelyUnusableSocketCandidate()) return null
        val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
        try {
            try {
                runCoordinatorIo(controlResponseTimeout) {
                    channel.connect(UnixDomainSocketAddress.of(path))
                }
            } catch (interrupted: InterruptedIOException) {
                throw interrupted
            } catch (failure: IOException) {
                if (failure.isCoordinatorNotListening(path)) {
                    onNotListening(failure)
                    return null
                }
                throw failure
            }
            return runCoordinatorIo(controlResponseTimeout) {
                codec.write(channel, message)
                codec.read(channel)
            }
        } finally {
            runCatching { channel.close() }
        }
    }

    private companion object {
        val CONTROL_RESPONSE_TIMEOUT: Duration = Duration.ofSeconds(5)
    }
}

private class CoordinatorNotListeningException(message: String, cause: IOException?) :
    IOException(message, cause)

private fun IOException.isCoordinatorNotListening(path: Path): Boolean {
    if (this is InterruptedIOException) return false
    if (this is ConnectException) return true
    // Before the first coordinator runs, its directory does not exist. Windows then fails with
    // "Network is down", so check the directory instead of the message.
    if (Files.notExists(path.toAbsolutePath().parent)) return true
    val reason = message?.substringAfterLast(": ")?.trim()
    return reason == "No such file or directory" || reason == "Connection refused"
}

/**
 * Identifies existing file types that cannot possibly accept a Unix-domain socket connection.
 *
 * This check deliberately does not follow links and only recognizes file types for which the basic
 * attributes provide positive evidence. Missing candidates still go through connect so the
 * platform's normal absence handling remains authoritative; access and other metadata failures are
 * allowed to propagate.
 */
internal fun Path.isPositivelyUnusableSocketCandidate(): Boolean {
    val attributes =
        try {
            Files.readAttributes(
                this,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (_: NoSuchFileException) {
            return false
        }
    return attributes.isDirectory || attributes.isRegularFile || attributes.isSymbolicLink
}

private fun CoordinatorWireCodec.writeThenRead(
    channel: SocketChannel,
    message: CoordinatorWireMessage,
): CoordinatorWireMessage {
    val writeFailure = runCatching { write(channel, message) }.exceptionOrNull()
    if (writeFailure == null) return read(channel)
    if (writeFailure !is IOException) throw writeFailure
    return try {
        read(channel)
    } catch (readFailure: IOException) {
        writeFailure.addSuppressed(readFailure)
        throw writeFailure
    }
}

internal fun sendCoordinatorMessage(
    endpoint: CoordinatorEndpoint,
    codec: CoordinatorWireCodec,
    message: CoordinatorWireMessage,
    timeout: Duration,
): CoordinatorWireMessage =
    runCoordinatorIo(timeout) {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
            channel.connect(UnixDomainSocketAddress.of(endpoint.socketPath))
            codec.write(channel, message)
            codec.read(channel)
        }
    }

private fun failAmbiguousAcquire(
    requestId: String,
    failure: Exception,
    cancelAcquire: (String) -> Boolean,
    closeSession: () -> Unit,
): Nothing {
    val interrupted = Thread.currentThread().isInterrupted
    val cancellationAcknowledged = cancelAcquire(requestId)
    if (!interrupted || !cancellationAcknowledged) closeSession()
    throw failure
}

/** A candidate socket path that accepted a connection, with the channel already opened on it. */
private data class ConnectedSocket(val path: Path, val channel: SocketChannel)

private fun <T> runCoordinatorIo(timeout: Duration, block: () -> T): T {
    require(!timeout.isNegative && !timeout.isZero) { "Coordinator I/O timeout must be positive" }
    val task = FutureTask<T> { block() }
    Thread.ofVirtual().name("spectre-input-request").start(task)
    try {
        return task.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        task.cancel(true)
        throw SocketTimeoutException(
            "Input coordinator did not respond within ${timeout.toMillis()} ms"
        )
    } catch (_: InterruptedException) {
        task.cancel(true)
        Thread.currentThread().interrupt()
        throw InterruptedIOException("Input coordinator request was interrupted")
    } catch (failure: ExecutionException) {
        val cause = failure.cause ?: failure
        when (cause) {
            is IOException -> throw cause
            is RuntimeException -> throw cause
            is Error -> throw cause
            else -> throw IOException("Input coordinator request failed", cause)
        }
    }
}

private fun CoordinatorWireMessage.requireSuccess() {
    if (!ok) {
        throw InputCoordinatorException(
            errorCode = errorCode ?: "UNKNOWN",
            message = message ?: "Input coordinator request failed",
        )
    }
}

private fun CoordinatorWireStatus.toDomain(): CoordinatorStatus =
    CoordinatorStatus(
        resourceKey = DesktopResourceKey(resourceKey),
        holder =
            holder?.let {
                CoordinatorHolderStatus(
                    leaseId = it.leaseId,
                    owner = LeaseOwner(it.clientId, it.processId, it.ownerLabel),
                    state = it.state,
                    fence = it.fence,
                    acquisitionAgeMillis = it.acquisitionAgeMillis,
                    heartbeatAgeMillis = it.heartbeatAgeMillis,
                    currentOperation = it.currentOperation,
                )
            },
        waiters =
            waiters.map {
                CoordinatorWaiterStatus(
                    requestId = it.requestId,
                    owner = LeaseOwner(it.clientId, it.processId, it.ownerLabel),
                    position = it.position,
                )
            },
        quarantine =
            quarantine?.let {
                CoordinatorQuarantineStatus(
                    predecessorLeaseId = it.predecessorLeaseId,
                    predecessorEpoch = it.predecessorEpoch,
                    owner = LeaseOwner(it.clientId, it.processId, it.ownerLabel),
                    releaseEligibleAtMillis = it.releaseEligibleAtMillis,
                )
            },
    )
