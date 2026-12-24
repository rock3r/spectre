package dev.sebastiano.spectre.cli.daemon

import dev.sebastiano.spectre.agent.ExperimentalSpectreAgentApi
import dev.sebastiano.spectre.agent.transport.FrameLimits
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.EnumSet
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Long-lived local daemon endpoint for the CLI/MCP protocol.
 *
 * Each accepted client is handled on its own worker thread so a long wait on one connection does
 * not block detach / attach / ps from another client (#201 / #413). Session lifecycle remains
 * deterministic in [DaemonSessionRegistry].
 */
public class DaemonServer
@Throws(IOException::class)
public constructor(
    socketPath: Path,
    private val registry: DaemonSessionRegistry = DaemonSessionRegistry(),
) : AutoCloseable {
    private val socketPath: Path = socketPath.also { path ->
        require(path == path.normalize()) { "Daemon socket path must not contain dot segments" }
    }
    private val running: AtomicBoolean = AtomicBoolean(true)
    private val closed: AtomicBoolean = AtomicBoolean(false)
    /** Signaled when [close] finishes socket/parent teardown (accept may exit earlier). */
    private val closeFinished: CountDownLatch = CountDownLatch(1)
    private val activityLock: Any = Any()
    private var lastActivityNanos: Long = System.nanoTime()
    /** Live client channels; connection close does not detach registry sessions (#413). */
    private val activeClients: MutableSet<SocketChannel> = ConcurrentHashMap.newKeySet()
    private val socketProtection: DaemonSocketProtection =
        DaemonSocketProtection.forPath(socketPath)
    private val createdParents: List<Path> = socketProtection.createMissingParents(socketPath)
    private val recoveryLockPath: Path = daemonRecoveryLockPath(socketPath)
    private val recoveryLockProtection: DaemonSocketProtection =
        DaemonSocketProtection.forPath(recoveryLockPath)

    init {
        recoveryLockProtection.createMissingParents(recoveryLockPath, validateAncestor = false)
    }

    private val serverChannel: ServerSocketChannel =
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).also { channel ->
            var bound = false
            var socketBound = false
            try {
                bindOrRecoverStaleSocket(channel)
                socketBound = true
                socketProtection.protectSocket(socketPath)
                bound = true
            } finally {
                if (!bound) {
                    // Preserve the original bind/protection error. Best-effort cleanup must not
                    // obscure the actionable failure or leak an opened native socket descriptor.
                    runCatching { channel.close() }
                    if (socketBound) runCatching { Files.deleteIfExists(socketPath) }
                    removeCreatedParents()
                }
            }
        }

    /** Tells this server's socket file from one that another daemon bound at the same path. */
    private val socketIdentity: Any? = readSocketIdentity(socketPath)

    private val acceptThread: Thread =
        Thread(::acceptLoop, "spectre-daemon-accept").apply {
            isDaemon = true
            start()
        }

    /** The local socket path currently owned by this server. */
    public val listeningAt: Path
        get() = socketPath

    /**
     * Waits for the accept thread to exit and for [close] teardown to finish (socket unlink +
     * parent removal), returning false only when [timeoutMillis] elapses.
     */
    @Throws(InterruptedException::class)
    public fun awaitTermination(timeoutMillis: Long = DEFAULT_TERMINATION_TIMEOUT_MILLIS): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must be non-negative" }
        if (timeoutMillis == 0L) {
            return !acceptThread.isAlive && (!closed.get() || closeFinished.count == 0L)
        }
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        acceptThread.join(timeoutMillis)
        if (acceptThread.isAlive) return false
        if (!closed.get()) return true
        val remainingMs =
            TimeUnit.NANOSECONDS.toMillis((deadlineNs - System.nanoTime()).coerceAtLeast(0))
        return closeFinished.await(remainingMs, TimeUnit.MILLISECONDS)
    }

    /** Milliseconds elapsed since the most recently received daemon request. */
    public fun idleMillis(): Long = synchronized(activityLock) { idleMillisLocked() }

    /** Stops this server only when it remains inactive for at least [timeoutMillis]. */
    public fun closeIfIdle(timeoutMillis: Long): Boolean {
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }
        synchronized(activityLock) {
            if (
                activeClients.isNotEmpty() ||
                    registry.hasSessions ||
                    idleMillisLocked() < timeoutMillis
            ) {
                return false
            }
            close()
            return true
        }
    }

    private fun idleMillisLocked(): Long =
        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastActivityNanos)

    private fun acceptLoop() {
        while (running.get()) {
            val client =
                try {
                    serverChannel.accept() ?: return
                } catch (_: ClosedChannelException) {
                    return
                } catch (exception: IOException) {
                    if (running.get()) logConnectionFailure(exception)
                    return
                }
            val accepted =
                synchronized(activityLock) {
                    if (!running.get()) {
                        false
                    } else {
                        activeClients.add(client)
                        true
                    }
                }
            if (!accepted) {
                runCatching { client.close() }
                return
            }
            Thread(
                    {
                        @Suppress("TooGenericExceptionCaught")
                        try {
                            handleConnection(client)
                        } catch (exception: Exception) {
                            if (running.get()) logConnectionFailure(exception)
                        }
                    },
                    "spectre-daemon-client",
                )
                .apply {
                    isDaemon = true
                    start()
                }
        }
    }

    @Suppress("TooGenericExceptionCaught") // RPC boundary must preserve an error response.
    private fun handleConnection(client: SocketChannel) {
        var shutdownAfterResponse = false
        try {
            client.use { channel ->
                val input = Channels.newInputStream(channel)
                val output = Channels.newOutputStream(channel)
                val handshake = ConnectionHandshake()
                while (running.get()) {
                    val request = DaemonWireCodec.readRequest(input) ?: return
                    synchronized(activityLock) { lastActivityNanos = System.nanoTime() }
                    val response = processRequest(request, handshake)
                    handshake.record(request, response)
                    val isShutdown = request is DaemonRequest.Shutdown && handshake.complete
                    if (isShutdown) {
                        // Mark before write: a disconnected client must not leave this process
                        // listening after Shutdown (registry is already closed by handleRequest).
                        shutdownAfterResponse = true
                    }
                    if (runCatching { DaemonWireCodec.writeResponse(output, response) }.isFailure) {
                        // A rejected or disconnected write cannot produce a response to a later
                        // request on this stream. Close promptly instead of leaving the caller
                        // waiting forever for a frame that was never written.
                        return
                    }
                    if (isShutdown) break
                }
            }
        } finally {
            activeClients.remove(client)
            // Defer server close until this client channel is fully released so socket ancestor
            // dirs can be unlinked; always run when Shutdown was handled (write may have failed).
            if (shutdownAfterResponse) close()
        }
    }

    @Suppress("TooGenericExceptionCaught") // RPC boundary must preserve an error response.
    private fun processRequest(
        request: DaemonRequest,
        handshake: ConnectionHandshake,
    ): DaemonResponse {
        if (request is DaemonRequest.Hello) {
            return handleRequest(request, handshake.complete, handshake.version)
        }
        val (operationResponse, warnings) =
            RequestDiagnostics.capture(diagnosticSessionId(request)) {
                try {
                    handleRequest(request, handshake.complete, handshake.version)
                } catch (exception: Exception) {
                    logConnectionFailure(exception)
                    operationFailure(exception)
                }
            }
        val compatibleResponse = handshake.compatibleResponse(operationResponse)
        return diagnosedResponse(compatibleResponse, warnings, handshake.acceptsDiagnosedResponses)
    }

    private fun handleRequest(
        request: DaemonRequest,
        handshakeComplete: Boolean,
        handshakeVersion: DaemonProtocolVersion?,
    ): DaemonResponse =
        when (request) {
            is DaemonRequest.Hello ->
                when (
                    DaemonProtocol.checkCompatibility(
                        request.clientVersion,
                        DaemonProtocol.CurrentVersion,
                    )
                ) {
                    VersionCompatibility.Compatible -> registry.handle(request)
                    else ->
                        DaemonResponse.Error(
                            code = DaemonErrorCode.ProtocolError,
                            message = "incompatible daemon protocol version",
                        )
                }
            is DaemonRequest.Screenshot ->
                if (!handshakeComplete) {
                    DaemonResponse.Error(
                        code = DaemonErrorCode.ProtocolError,
                        message = "send a compatible Hello request before session commands",
                    )
                } else if (
                    handshakeVersion != null &&
                        DaemonProtocol.clientPredatesBinaryPayloads(handshakeVersion)
                ) {
                    DaemonResponse.Error(
                        code = DaemonErrorCode.ProtocolError,
                        message =
                            "This Spectre client is too old for the running daemon: screenshot " +
                                "PNG bytes are sent in a format it cannot decode. Upgrade the " +
                                "client, or run `spectre daemon kill` and retry with it.",
                    )
                } else {
                    registry.handle(request)
                }
            DaemonRequest.Shutdown ->
                if (handshakeComplete) registry.handle(request) else protocolHandshakeRequired()
            else ->
                if (
                    handshakeComplete &&
                        handshakeVersion?.let(DaemonProtocol::supportsDiagnosedResponses) != true
                ) {
                    DaemonResponse.Error(
                        code = DaemonErrorCode.ProtocolError,
                        message =
                            "This Spectre client is too old to preserve daemon configuration " +
                                "and diagnostics. Upgrade the client and retry.",
                    )
                } else if (handshakeComplete) registry.handle(request)
                else {
                    protocolHandshakeRequired()
                }
        }

    private class ConnectionHandshake {
        var complete: Boolean = false
            private set

        var version: DaemonProtocolVersion? = null
            private set

        private var acceptsShutdownRecordings: Boolean = false
        var acceptsDiagnosedResponses: Boolean = false
            private set

        fun record(request: DaemonRequest, response: DaemonResponse) {
            if (request !is DaemonRequest.Hello) return
            complete = response is DaemonResponse.Hello
            version = request.clientVersion.takeIf { complete }
            acceptsShutdownRecordings = complete && request.acceptsShutdownRecordings
            acceptsDiagnosedResponses =
                complete &&
                    (request.acceptsDiagnosedResponses ||
                        DaemonProtocol.supportsDiagnosedResponses(request.clientVersion))
        }

        fun compatibleResponse(response: DaemonResponse): DaemonResponse =
            if (
                response is DaemonResponse.ShuttingDownWithRecordings && !acceptsShutdownRecordings
            ) {
                DaemonResponse.ShuttingDown
            } else {
                response
            }
    }

    private fun logConnectionFailure(exception: Exception) {
        System.err.println(
            "[spectre-daemon] connection terminated " +
                "(${exception.javaClass.simpleName}): ${exception.message ?: "<no message>"}"
        )
    }

    private fun bindOrRecoverStaleSocket(channel: ServerSocketChannel) {
        try {
            channel.bind(UnixDomainSocketAddress.of(socketPath))
            return
        } catch (exception: IOException) {
            if (!Files.exists(socketPath)) throw exception
        }

        withStaleSocketRecoveryLock {
            // Another process may have recovered the stale path while this process waited for the
            // lock. Rebinding before the liveness probe avoids unlinking its live socket.
            try {
                channel.bind(UnixDomainSocketAddress.of(socketPath))
                return@withStaleSocketRecoveryLock
            } catch (exception: IOException) {
                if (!Files.exists(socketPath)) throw exception
            }

            if (isDaemonListening(socketPath)) throw DaemonAlreadyRunningException(socketPath)

            requireStaleSocket(socketPath)
            Files.deleteIfExists(socketPath)
            channel.bind(UnixDomainSocketAddress.of(socketPath))
        }
    }

    private inline fun withStaleSocketRecoveryLock(action: () -> Unit) {
        val jvmLock = staleSocketRecoveryLocks.computeIfAbsent(recoveryLockPath) { Any() }
        synchronized(jvmLock) {
            FileChannel.open(recoveryLockPath, CREATE, WRITE).use { channel ->
                channel.lock().use { action() }
            }
        }
    }

    private fun requireStaleSocket(path: Path) {
        if ("unix" in path.fileSystem.supportedFileAttributeViews()) {
            val mode = Files.getAttribute(path, "unix:mode", NOFOLLOW_LINKS) as Int
            if (mode and FILE_TYPE_MASK != UNIX_SOCKET_FILE_TYPE) {
                throw IOException("Refusing to replace non-socket daemon path $path")
            }
            return
        }

        // Windows exposes an AF_UNIX socket as an "other" filesystem entry, while it does not
        // expose Unix FIFO/device nodes at an ordinary Path. Keep this platform-specific fallback
        // so a crashed Windows daemon can recover its socket without weakening Unix's exact mode
        // check, which protects user-owned FIFOs and device nodes.
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!isWindows() || !attributes.isOther) {
            throw IOException("Refusing to replace non-socket daemon path $path")
        }
    }

    private fun isDaemonListening(path: Path): Boolean =
        try {
            SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.connect(UnixDomainSocketAddress.of(path))
                true
            }
        } catch (_: java.net.ConnectException) {
            false
        } catch (_: java.net.SocketException) {
            false
        } catch (_: NoSuchFileException) {
            false
        }

    /** Stops accepting clients and attempts to remove the socket plus server-created parents. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) {
            // Another closer is in progress or finished; wait so callers observe full teardown.
            runCatching {
                closeFinished.await(DEFAULT_TERMINATION_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
            }
            return
        }
        try {
            running.set(false)
            runCatching { registry.close() }
            // Snapshot before close: client workers may remove themselves concurrently during
            // shutdown.
            val clients = ArrayList<SocketChannel>(activeClients.size)
            activeClients.forEach { channel -> clients.add(channel) }
            activeClients.clear()
            clients.forEach { channel -> runCatching { channel.close() } }
            val removedSocket = runCatching {
                // Hold the same lock as stale recovery before closing the channel.
                // Otherwise a
                // successor can bind after close and before this server unlinks the path.
                withStaleSocketRecoveryLock {
                    // Read before the channel closes: until then the OS cannot reuse the file id.
                    val ownsSocket =
                        socketIdentity == null || readSocketIdentity(socketPath) == socketIdentity
                    try {
                        serverChannel.close()
                    } finally {
                        // Keep the recovery lock until the delete has at least been
                        // attempted.
                        // Retrying after releasing the lock could unlink a successor
                        // daemon.
                        if (ownsSocket) runCatching { Files.deleteIfExists(socketPath) }
                    }
                }
            }
                .isSuccess
            if (!removedSocket) runCatching { serverChannel.close() }
            removeCreatedParents()
            acceptThread.interrupt()
        } finally {
            closeFinished.countDown()
        }
    }

    private fun removeCreatedParents() {
        createdParents.forEach { parent -> runCatching { Files.deleteIfExists(parent) } }
    }

    private companion object {
        private const val DEFAULT_TERMINATION_TIMEOUT_MILLIS: Long = 5_000

        private fun isWindows(): Boolean =
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

        private val staleSocketRecoveryLocks: ConcurrentHashMap<Path, Any> = ConcurrentHashMap()

        private fun daemonRecoveryLockPath(socketPath: Path): Path {
            val canonicalSocketPath =
                (socketPath.parent ?: Path.of("")).toRealPath().resolve(socketPath.fileName)
            val digest =
                HexFormat.of()
                    .formatHex(
                        MessageDigest.getInstance("SHA-256")
                            .digest(canonicalSocketPath.toString().toByteArray())
                    )
            return Path.of(System.getProperty("user.home"), ".spectre", "daemon-locks", digest)
        }
    }
}

/**
 * The file key, or the modification time on Windows, which has no file keys. NTFS can give a file
 * the creation time of one that was just deleted at the same path, so that time cannot be used.
 */
private fun readSocketIdentity(socketPath: Path): Any? = runCatching {
    Files.readAttributes(socketPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
}
    .getOrNull()
    ?.let { it.fileKey() ?: it.lastModifiedTime() }

private fun protocolHandshakeRequired(): DaemonResponse.Error =
    DaemonResponse.Error(
        code = DaemonErrorCode.ProtocolError,
        message = "send a compatible Hello request before session commands",
    )

private fun operationFailure(exception: Exception): DaemonResponse.Error =
    DaemonResponse.Error(
        DaemonErrorCode.OperationFailed,
        "${exception.javaClass.simpleName}: " + (exception.message ?: "daemon operation failed"),
    )

private fun diagnosticSessionId(request: DaemonRequest): String? =
    (request as? DaemonRequest.SessionRequest)?.sessionId

@OptIn(ExperimentalSpectreAgentApi::class)
internal fun diagnosedResponse(
    response: DaemonResponse,
    warnings: List<String>,
    acceptsDiagnosedResponses: Boolean,
    maxFrameBytes: Int = FrameLimits.maxFrameBytes,
    encoder: (DaemonResponse) -> ByteArray = DaemonWireCodec::encodeResponse,
): DaemonResponse {
    if (warnings.isEmpty() || !acceptsDiagnosedResponses) {
        return response
    }

    val sizer = DiagnosedResponseSizer(response, encoder)
    if (sizer.encodedSize(warnings) <= maxFrameBytes) {
        return DaemonResponse.Diagnosed(response, warnings)
    }

    // The encoded size is monotone as retainedCount increases: each step adds a CBOR text item
    // (at least one byte), while decrementing the marker's decimal count can remove at most one
    // byte; CBOR list headers can only stay equal or grow. Binary search therefore finds the true
    // maximal prefix, including across both marker-digit and CBOR-length header boundaries. The
    // large polymorphic response was encoded once above; probes encode only a compact placeholder
    // response plus the real warning envelope.
    var smallest = 0
    var largest = warnings.lastIndex
    var retainedCount = -1
    while (smallest <= largest) {
        val candidateCount = (smallest + largest).ushr(1)
        val candidateWarnings =
            warnings.take(candidateCount) + truncationMarker(warnings.size - candidateCount)
        if (sizer.encodedSize(candidateWarnings) <= maxFrameBytes) {
            retainedCount = candidateCount
            smallest = candidateCount + 1
        } else {
            largest = candidateCount - 1
        }
    }
    if (retainedCount >= 0) {
        return DaemonResponse.Diagnosed(
            response,
            warnings.take(retainedCount) + truncationMarker(warnings.size - retainedCount),
        )
    }

    // A result can sit so close to the limit that even the envelope and shortest truthful marker
    // do not fit. The negotiated protocol permits a bare response; preserve the user's result
    // rather than replacing it with a warning/error envelope or attempting an impossible write.
    return response
}

internal fun truncationMarker(discardedCount: Int): String =
    "[spectre-daemon] diagnostics truncated to fit IPC frame " +
        "(discarded $discardedCount warning(s)); see the per-socket daemon log"

/** Thrown instead of replacing an existing daemon that is still accepting local connections. */
public class DaemonAlreadyRunningException(socketPath: Path) :
    IOException("A Spectre daemon is already listening at $socketPath")

/**
 * Keeps the daemon's per-user UDS directory and socket private on POSIX and Windows filesystems.
 */
internal sealed interface DaemonSocketProtection {
    @Throws(IOException::class)
    fun createMissingParents(socketPath: Path, validateAncestor: Boolean = true): List<Path> {
        val parent = (socketPath.parent ?: Path.of("")).toAbsolutePath().normalize()
        val missingParents =
            generateSequence(parent) { path -> path.parent }
                .takeWhile { path -> !Files.exists(path, NOFOLLOW_LINKS) }
                .toList()
        if (missingParents.isEmpty()) {
            rejectSymbolicLink(parent)
            parent.parent?.let { validateAncestorChain(it, validateAncestor) }
            validateExistingDirectory(parent)
            return emptyList()
        }
        missingParents.last().parent?.let { validateAncestorChain(it, validateAncestor) }
        val createdParents = mutableListOf<Path>()
        try {
            missingParents.asReversed().forEach { path ->
                try {
                    createProtectedDirectory(path)
                    createdParents.add(path)
                } catch (_: FileAlreadyExistsException) {
                    rejectSymbolicLink(path)
                    validateExistingDirectory(path)
                }
            }
        } catch (exception: IOException) {
            createdParents.asReversed().forEach { path ->
                runCatching { Files.deleteIfExists(path) }
            }
            throw exception
        }
        return createdParents.asReversed()
    }

    fun prepareDiagnosticLog(path: Path) {
        if (!Files.exists(path, NOFOLLOW_LINKS)) {
            try {
                createProtectedFile(path)
            } catch (_: FileAlreadyExistsException) {
                // A concurrent first launch published its private log.
            }
        }
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            throw IOException("Daemon diagnostic log must be a regular file: $path")
        }
        if (
            Files.getOwner(path, NOFOLLOW_LINKS) !=
                Files.getOwner(path.toAbsolutePath().parent, NOFOLLOW_LINKS)
        ) {
            throw IOException(
                "Existing daemon diagnostic log $path must belong to the directory owner"
            )
        }
        validatePrivateFile(path)
    }

    fun createProtectedFile(path: Path)

    fun validatePrivateFile(path: Path)

    @Throws(IOException::class) fun createProtectedDirectory(directory: Path)

    @Throws(IOException::class) fun validateExistingDirectory(directory: Path)

    private fun validateAncestorChain(ancestor: Path, validateAncestor: Boolean) {
        generateSequence(ancestor) { path -> path.parent }
            .forEach { path ->
                if (validateAncestor) {
                    validateExistingAncestor(path)
                } else {
                    if (!isTrustedTempAlias(path)) rejectSymbolicLink(path)
                }
            }
    }

    private fun validateExistingAncestor(directory: Path) {
        if (isTrustedTempAlias(directory)) return
        rejectSymbolicLink(directory)
        if ("unix" in directory.fileSystem.supportedFileAttributeViews()) {
            val mode = Files.getAttribute(directory, "unix:mode", NOFOLLOW_LINKS) as Int
            if (!isTrustedOwner(directory)) {
                throw IOException(
                    socketAncestorOwnerError(
                        directory,
                        owner = Files.getOwner(directory, NOFOLLOW_LINKS).name,
                        currentUser = System.getProperty("user.name"),
                    )
                )
            }
            if (mode and STICKY_BIT != 0) return
            if (mode and GROUP_OR_OTHER_WRITE_BITS == 0) return
            throw IOException(socketAncestorWritableError(directory))
        }
    }

    private fun rejectSymbolicLink(path: Path) {
        if (Files.isSymbolicLink(path)) {
            throw IOException("Daemon socket directories must not be symbolic links: $path")
        }
    }

    private fun isTrustedTempAlias(path: Path): Boolean =
        path == Path.of("/tmp") &&
            runCatching { Files.readSymbolicLink(path) == Path.of("private/tmp") }
                .getOrDefault(false)

    private fun isTrustedOwner(directory: Path): Boolean {
        val owner = Files.getOwner(directory, NOFOLLOW_LINKS).name
        val currentUser = System.getProperty("user.name")
        return owner == "root" || owner == currentUser
    }

    @Throws(IOException::class) fun protectSocket(socketPath: Path)

    companion object {
        fun forPath(path: Path): DaemonSocketProtection =
            if ("posix" in path.fileSystem.supportedFileAttributeViews()) Posix else WindowsAcl
    }
}

private data object Posix : DaemonSocketProtection {
    override fun createProtectedDirectory(directory: Path) {
        Files.createDirectory(
            directory,
            PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIRECTORY_PERMISSIONS),
        )
    }

    override fun createProtectedFile(path: Path) {
        Files.createFile(path, PosixFilePermissions.asFileAttribute(OWNER_ONLY_SOCKET_PERMISSIONS))
    }

    override fun validatePrivateFile(path: Path) {
        if (Files.getPosixFilePermissions(path, NOFOLLOW_LINKS) != OWNER_ONLY_SOCKET_PERMISSIONS) {
            throw IOException("Existing daemon diagnostic log $path must be owner-only")
        }
    }

    override fun protectSocket(socketPath: Path) {
        Files.setPosixFilePermissions(socketPath, OWNER_ONLY_SOCKET_PERMISSIONS)
    }

    override fun validateExistingDirectory(directory: Path) {
        if (Files.getPosixFilePermissions(directory) != OWNER_ONLY_DIRECTORY_PERMISSIONS) {
            throw IOException("Existing daemon socket directory $directory must be owner-only")
        }
        val owner = Files.getOwner(directory, NOFOLLOW_LINKS).name
        val currentUser = System.getProperty("user.name")
        if (owner != "root" && owner != currentUser) {
            throw IOException(
                "Existing daemon socket directory $directory must be owned by root or user"
            )
        }
    }
}

private data object WindowsAcl : DaemonSocketProtection {
    override fun createProtectedDirectory(directory: Path) {
        publishWithPrivateAcl(directory, Files.createTempDirectory(directory.parent, ".spectre-"))
    }

    override fun createProtectedFile(path: Path) {
        publishWithPrivateAcl(
            path,
            Files.createTempFile(path.toAbsolutePath().parent, ".spectre-", ".tmp"),
        )
    }

    // Windows needs the newly created object's actual owner to build its DACL. Publish only
    // after setting that ACL so a concurrent launcher never observes an inherited intermediate ACL.
    private fun publishWithPrivateAcl(path: Path, temporary: Path) {
        try {
            setOwnerOnlyAcl(temporary)
            try {
                Files.move(temporary, path)
            } catch (exception: AccessDeniedException) {
                // Windows can report an existing destination directory as access denied.
                if (!Files.exists(path, NOFOLLOW_LINKS)) throw exception
                throw FileAlreadyExistsException(path.toString()).apply { initCause(exception) }
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    override fun protectSocket(socketPath: Path) {
        setOwnerOnlyAcl(socketPath)
    }

    override fun validateExistingDirectory(directory: Path) {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            throw IOException("Daemon socket parent must be a directory: $directory")
        }
        validateOwnerOnlyAcl(directory)
    }

    override fun validatePrivateFile(path: Path) {
        validateOwnerOnlyAcl(path)
    }

    private fun validateOwnerOnlyAcl(path: Path) {
        val view =
            Files.getFileAttributeView(path, AclFileAttributeView::class.java, NOFOLLOW_LINKS)
                ?: throw IOException("Filesystem at $path does not support ACLs")
        if (view.acl != listOf(ownerOnlyAcl(view))) {
            throw IOException("Existing daemon path $path must be owner-only")
        }
    }

    private fun setOwnerOnlyAcl(path: Path) {
        val view =
            Files.getFileAttributeView(path, AclFileAttributeView::class.java)
                ?: throw IOException("Filesystem at $path does not support ACLs")
        view.acl = listOf(ownerOnlyAcl(view))
    }

    private fun ownerOnlyAcl(view: AclFileAttributeView): AclEntry =
        AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(view.owner)
            .setPermissions(ALL_ACL_PERMISSIONS)
            .build()
}

private val OWNER_ONLY_DIRECTORY_PERMISSIONS = PosixFilePermissions.fromString("rwx------")
private val OWNER_ONLY_SOCKET_PERMISSIONS = PosixFilePermissions.fromString("rw-------")
private val ALL_ACL_PERMISSIONS: Set<AclEntryPermission> =
    EnumSet.allOf(AclEntryPermission::class.java)
private const val FILE_TYPE_MASK: Int = 0xF000
private const val UNIX_SOCKET_FILE_TYPE: Int = 0xC000
private const val STICKY_BIT: Int = 0x200
private const val GROUP_OR_OTHER_WRITE_BITS: Int = 0x12
