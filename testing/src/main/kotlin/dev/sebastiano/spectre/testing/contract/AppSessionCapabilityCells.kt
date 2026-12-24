package dev.sebastiano.spectre.testing.contract

private const val APP_CORPUS =
    "cli/src/test/kotlin/dev/sebastiano/spectre/cli/daemon/AppSessionContractCorpusTest.kt"

private val appSessionLinux =
    CapabilityEvidence(
        id = "app-session-linux-xvfb",
        description = "App session on the live AccessKit fixture, X11 under Xvfb",
        sourcePath = APP_CORPUS,
        workflowPath = ".github/workflows/validation-linux.yml",
        gradleTaskHint = "./gradlew :cli:test --tests \"*AppSessionContractCorpusTest*\"",
    )

private val appSessionWindows =
    CapabilityEvidence(
        id = "app-session-windows",
        description = "App session on the live AccessKit fixture, Windows desktop",
        sourcePath = APP_CORPUS,
        workflowPath = ".github/workflows/windows.yml",
        gradleTaskHint = "./gradlew :cli:test --tests \"*AppSessionContractCorpusTest*\"",
    )

private val appSessionMacOs =
    CapabilityEvidence(
        id = "app-session-macos",
        description = "App session on the live AccessKit fixture, macOS desktop",
        sourcePath = APP_CORPUS,
        workflowPath = ".github/workflows/macos-check.yml",
        gradleTaskHint = "./gradlew :cli:test --tests \"*AppSessionContractCorpusTest*\"",
    )

/** What [AutomatorTransport.App] offers on each backend. The corpus test covers each of these. */
private val offeredOperations =
    listOf(
        AutomatorOperation.Windows,
        AutomatorOperation.AccessibilityTree,
        AutomatorOperation.FindByText,
        AutomatorOperation.FindByRole,
        AutomatorOperation.AccessibilityAction,
        AutomatorOperation.Screenshot,
    )

/** App-session cells (#697): an operation is Supported only where its negative tests run in CI. */
internal fun appSessionCapabilityCells(): List<CapabilityCell> =
    offeredOperations.flatMap(::offeredCells) + refusedCells()

private fun offeredCells(operation: AutomatorOperation): List<CapabilityCell> =
    listOf(
        appCell(
            operation,
            PlatformPrerequisite.LinuxXvfb,
            CellState.Supported,
            evidence = listOf(appSessionLinux),
        ),
        appCell(
            operation,
            PlatformPrerequisite.WindowsDesktop,
            CellState.Supported,
            evidence = listOf(appSessionWindows),
        ),
        appCell(
            operation,
            PlatformPrerequisite.MacOsDesktop,
            CellState.Supported,
            evidence = listOf(appSessionMacOs),
        ),
        if (operation == AutomatorOperation.Screenshot) {
            appCell(
                operation,
                PlatformPrerequisite.LinuxWayland,
                CellState.UnsupportedByDesign,
                "Wayland gives no way to select another app's window from outside.",
            )
        } else {
            appCell(
                operation,
                PlatformPrerequisite.LinuxWayland,
                CellState.NotYetCiExecuted,
                "No CI job runs a Wayland session with an accessibility bus.",
            )
        },
    )

private fun refusedCells(): List<CapabilityCell> {
    val composeOnly = "App sessions read the OS accessibility tree, which has no Compose semantics."
    val input = "Real OS input needs a proof that the target receives it. Use an action on a ref."
    val waits = "App sessions have no waits or idle detection yet (#675)."
    val joined =
        "No backend can prove that pixels and tree belong to one window. Take a still and a tree " +
            "separately."
    val reasons =
        mapOf(
            AutomatorOperation.AllNodes to composeOnly,
            AutomatorOperation.FindByTestTag to composeOnly,
            AutomatorOperation.FindByContentDescription to composeOnly,
            AutomatorOperation.Click to input,
            AutomatorOperation.DoubleClick to input,
            AutomatorOperation.LongClick to input,
            AutomatorOperation.Swipe to input,
            AutomatorOperation.ScrollWheel to input,
            AutomatorOperation.TypeText to input,
            AutomatorOperation.ClearAndTypeText to input,
            AutomatorOperation.PressKey to input,
            AutomatorOperation.FocusWindow to input,
            AutomatorOperation.WaitForNode to waits,
            AutomatorOperation.WaitUntilGone to waits,
            AutomatorOperation.WaitForVisualIdle to waits,
            AutomatorOperation.WaitForIdle to waits,
            AutomatorOperation.Capture to joined,
        )
    return reasons.map { (operation, reason) ->
        appCell(operation, PlatformPrerequisite.AnyJvm, CellState.UnsupportedByDesign, reason)
    }
}

private fun appCell(
    operation: AutomatorOperation,
    platform: PlatformPrerequisite,
    state: CellState,
    rationale: String? = null,
    evidence: List<CapabilityEvidence> = emptyList(),
): CapabilityCell =
    CapabilityCell(operation, AutomatorTransport.App, platform, state, evidence, rationale)
