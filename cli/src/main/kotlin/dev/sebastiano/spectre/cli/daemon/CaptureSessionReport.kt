package dev.sebastiano.spectre.cli.daemon

/** Session-scoped leftover capture reporting for detach. */
internal object CaptureSessionReport {
    fun forDetach(
        sessionId: String,
        finalized: DaemonResponse.FinalizedRecording?,
    ): DaemonResponse.Detached =
        forDetach(
                sessionId,
                finalizedRecordingPath = finalized?.takeIf { it.error == null }?.outputPath,
            )
            .also {
                it.diagnostics = finalized?.diagnostics
                it.recordingError =
                    finalized?.error?.let { error ->
                        "Could not finalize ${finalized.outputPath}: $error"
                    }
            }

    fun forDetach(
        sessionId: String,
        ledger: CaptureLedger = CaptureLifecycle.ledger(),
        finalizedRecordingPath: String? = null,
    ): DaemonResponse.Detached {
        val entries = ledger.entriesForSession(sessionId)
        val bytes = entries.sumOf { it.sizeBytes }
        val paths = entries.map { it.path }
        return DaemonResponse.Detached(
            sessionId = sessionId,
            finalizedRecordingPath = finalizedRecordingPath,
            captureCount = entries.size,
            captureBytes = bytes,
            capturePaths = paths,
            pruneCommand =
                if (entries.isEmpty()) {
                    null
                } else {
                    "spectre captures prune --session $sessionId"
                },
            skillHint =
                if (entries.isEmpty()) {
                    null
                } else {
                    CAPTURE_SKILL_NAME
                },
        )
    }

    internal const val CAPTURE_SKILL_NAME: String = "spectre-capture"
}
