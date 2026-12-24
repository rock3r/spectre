package dev.sebastiano.spectre.testing.contract

/**
 * Executable capability matrix for Spectre's automator transports.
 *
 * This object is the **single source of truth** for cell states. The published guide page
 * (`docs/guide/capability-matrix.md`) and the fail-closed evidence test both pin against it.
 *
 * Cells are multi-state ([CellState]); only [CellState.Supported] requires non-empty
 * [CapabilityEvidence] that resolves to real files in the repository.
 */
public object CapabilityMatrix {

    private val inProcessHeadlessCorpus =
        CapabilityEvidence(
            id = "in-process-headless-corpus",
            description = "In-process contract corpus (headless Robot, empty window set OK)",
            sourcePath =
                "testing/src/test/kotlin/dev/sebastiano/spectre/testing/contract/InProcessContractCorpusTest.kt",
            workflowPath = ".github/workflows/ci.yml",
            gradleTaskHint = "./gradlew :testing:test --tests \"*InProcessContractCorpusTest*\"",
        )

    private val httpHeadlessCorpus =
        CapabilityEvidence(
            id = "http-headless-corpus",
            description = "HTTP client contract corpus over a real CIO engine (headless automator)",
            sourcePath =
                "server/src/test/kotlin/dev/sebastiano/spectre/server/HttpContractCorpusTest.kt",
            workflowPath = ".github/workflows/ci.yml",
            gradleTaskHint = "./gradlew :server:test --tests \"*HttpContractCorpusTest*\"",
        )

    private val httpTransportExpansion =
        CapabilityEvidence(
            id = "http-transport-expansion",
            description =
                "HTTP data-only expansion envelope (#96): tree, printTree, findOne, TextQuery, " +
                    "clearAndTypeText, node screenshot",
            sourcePath =
                "server/src/test/kotlin/dev/sebastiano/spectre/server/HttpTransportExpansionTest.kt",
            workflowPath = ".github/workflows/ci.yml",
            gradleTaskHint = "./gradlew :server:test --tests \"*HttpTransportExpansionTest*\"",
        )

    private val agentLinuxXvfb =
        CapabilityEvidence(
            id = "agent-attach-linux-xvfb",
            description =
                "Agent attach → exercise → detach against agent-test-fixture under Xvfb " +
                    "(validation-linux verifies JUnit XML executed, not skipped)",
            sourcePath =
                "agent/src/test/kotlin/dev/sebastiano/spectre/agent/AgentContractCorpusTest.kt",
            workflowPath = ".github/workflows/validation-linux.yml",
            gradleTaskHint =
                "./gradlew :agent:test --tests \"*AgentContractCorpusTest*\" " +
                    "(also *AgentAttachIntegrationTest*)",
        )

    private val agentMacOs =
        CapabilityEvidence(
            id = "agent-attach-macos-check",
            description =
                "Agent contract corpus on the macOS check workflow with fail-closed JUnit XML " +
                    "verification (must execute, not assumption-skip)",
            sourcePath =
                "agent/src/test/kotlin/dev/sebastiano/spectre/agent/AgentContractCorpusTest.kt",
            workflowPath = ".github/workflows/macos-check.yml",
            gradleTaskHint = "./gradlew :agent:test --tests \"*AgentContractCorpusTest*\"",
        )

    private val agentAttachLegacyLinux =
        CapabilityEvidence(
            id = "agent-attach-integration-linux",
            description =
                "Full-cycle AgentAttachIntegrationTest under Xvfb (windows/nodes/click/type)",
            sourcePath =
                "agent/src/test/kotlin/dev/sebastiano/spectre/agent/AgentAttachIntegrationTest.kt",
            workflowPath = ".github/workflows/validation-linux.yml",
            gradleTaskHint = "./gradlew :agent:test --tests \"*AgentAttachIntegrationTest*\"",
        )

    private val agentAttachLegacyMacOs =
        CapabilityEvidence(
            id = "agent-attach-integration-macos",
            description =
                "Full-cycle AgentAttachIntegrationTest on macOS check (fail-closed JUnit XML)",
            sourcePath =
                "agent/src/test/kotlin/dev/sebastiano/spectre/agent/AgentAttachIntegrationTest.kt",
            workflowPath = ".github/workflows/macos-check.yml",
            gradleTaskHint = "./gradlew :agent:test --tests \"*AgentAttachIntegrationTest*\"",
        )

    /**
     * Full matrix. Prefer [cellsFor] / [requireSupportedEvidence] helpers over hand-scanning.
     *
     * Not every op × transport × platform triple is listed: omitted combinations default to
     * [CellState.NotYetCiExecuted] for remote growth work (#201–#203) or are covered by a coarser
     * platform row when the op is transport-global.
     */
    public val cells: List<CapabilityCell> = buildList {
        // Release smoke is a hard pre-tag proof, not retrospective CI evidence.
        addAll(accessibilityCapabilityCells())
        addAll(appSessionCapabilityCells())
        // --- Intersection ops already on all three clients ---
        for (op in
            listOf(
                AutomatorOperation.Windows,
                AutomatorOperation.AllNodes,
                AutomatorOperation.FindByTestTag,
            )) {
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.InProcess,
                    platform = PlatformPrerequisite.Headless,
                    state = CellState.Supported,
                    evidence = listOf(inProcessHeadlessCorpus),
                )
            )
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Http,
                    platform = PlatformPrerequisite.Headless,
                    state = CellState.Supported,
                    evidence = listOf(httpHeadlessCorpus),
                )
            )
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Agent,
                    platform = PlatformPrerequisite.LinuxXvfb,
                    state = CellState.Supported,
                    evidence = listOf(agentLinuxXvfb, agentAttachLegacyLinux),
                )
            )
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Agent,
                    platform = PlatformPrerequisite.MacOsDesktop,
                    state = CellState.Supported,
                    evidence = listOf(agentMacOs, agentAttachLegacyMacOs),
                )
            )
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Agent,
                    platform = PlatformPrerequisite.WindowsDesktop,
                    state = CellState.Experimental,
                    rationale =
                        "Native AF_UNIX + owner ACL on Windows 10 1803+ (no named pipes). " +
                            "Full attach→UI fixture e2e is opt-in on physical desktops " +
                            "(-Pspectre.agent.attachE2e.allowWindows=true); not fail-closed on " +
                            "hosted windows-latest. Pre-tag release smoke covers headed boxes.",
                )
            )
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Agent,
                    platform = PlatformPrerequisite.Headless,
                    state = CellState.UnsupportedByDesign,
                    rationale =
                        "Compose Desktop fixture and java.awt.Robot require a display; " +
                            "AgentAttachIntegrationTest assumption-skips when headless.",
                )
            )
        }

        // Click — in-process/HTTP headless cover error path; agent covers happy path on UI.
        add(
            CapabilityCell(
                operation = AutomatorOperation.Click,
                transport = AutomatorTransport.InProcess,
                platform = PlatformPrerequisite.Headless,
                state = CellState.Supported,
                evidence = listOf(inProcessHeadlessCorpus),
                rationale = "Corpus exercises missing-node failure shape without a live UI.",
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.Click,
                transport = AutomatorTransport.Http,
                platform = PlatformPrerequisite.Headless,
                state = CellState.Supported,
                evidence = listOf(httpHeadlessCorpus),
                rationale = "HTTP corpus asserts non-2xx for unknown node keys (404 path).",
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.Click,
                transport = AutomatorTransport.Agent,
                platform = PlatformPrerequisite.LinuxXvfb,
                state = CellState.Supported,
                evidence = listOf(agentLinuxXvfb, agentAttachLegacyLinux),
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.Click,
                transport = AutomatorTransport.Agent,
                platform = PlatformPrerequisite.MacOsDesktop,
                state = CellState.Supported,
                evidence = listOf(agentMacOs, agentAttachLegacyMacOs),
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.Click,
                transport = AutomatorTransport.Agent,
                platform = PlatformPrerequisite.WindowsDesktop,
                state = CellState.Experimental,
                rationale =
                    "Same physical-desktop / opt-in e2e story as agent Windows surface " +
                        "listing; not fail-closed on hosted Windows CI.",
            )
        )

        // typeText — needs a live surface / non-throwing Robot; headless adapters throw.
        add(
            CapabilityCell(
                operation = AutomatorOperation.TypeText,
                transport = AutomatorTransport.InProcess,
                platform = PlatformPrerequisite.Headless,
                state = CellState.UnsupportedByDesign,
                rationale =
                    "RobotDriver.headless() throws on key/clipboard paths; in-process " +
                        "typeText is exercised under display-backed validation, not headless CI.",
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.TypeText,
                transport = AutomatorTransport.Http,
                platform = PlatformPrerequisite.Headless,
                state = CellState.UnsupportedByDesign,
                rationale =
                    "HTTP typeText delegates to the host Robot; headless hosts throw. " +
                        "Display-backed HTTP typeText is not-yet-CI-executed (#203 lineage).",
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.TypeText,
                transport = AutomatorTransport.Http,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.NotYetCiExecuted,
                rationale = "Display-backed HTTP typeText fixture not yet on CI.",
            )
        )
        addAll(
            agentTypeTextCapabilityCells(
                agentAttachLegacyLinux = agentAttachLegacyLinux,
                agentAttachLegacyMacOs = agentAttachLegacyMacOs,
            )
        )

        // Screenshot / capture — headless screen-capture adapters throw; agent has fixture path.
        add(
            CapabilityCell(
                operation = AutomatorOperation.Screenshot,
                transport = AutomatorTransport.InProcess,
                platform = PlatformPrerequisite.Headless,
                state = CellState.UnsupportedByDesign,
                rationale =
                    "Headless screen-capture adapter throws; screenshot needs a display " +
                        "or synthetic path outside this matrix cell.",
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.Screenshot,
                transport = AutomatorTransport.Http,
                platform = PlatformPrerequisite.Headless,
                state = CellState.UnsupportedByDesign,
                rationale = "HTTP screenshot uses host Robot screen capture; headless throws.",
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.Screenshot,
                transport = AutomatorTransport.Agent,
                platform = PlatformPrerequisite.LinuxXvfb,
                state = CellState.Supported,
                evidence = listOf(agentLinuxXvfb, agentAttachLegacyLinux),
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.Screenshot,
                transport = AutomatorTransport.Agent,
                platform = PlatformPrerequisite.MacOsDesktop,
                state = CellState.Supported,
                evidence = listOf(agentMacOs, agentAttachLegacyMacOs),
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.Capture,
                transport = AutomatorTransport.InProcess,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.Experimental,
                rationale = "Atomic capture is in-process; agent also exposes it.",
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.Capture,
                transport = AutomatorTransport.Agent,
                platform = PlatformPrerequisite.LinuxXvfb,
                state = CellState.Supported,
                evidence = listOf(agentLinuxXvfb),
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.Capture,
                transport = AutomatorTransport.Http,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.UnsupportedByDesign,
                rationale = "HTTP surface does not yet expose atomic capture.",
            )
        )

        // --- Deliberate exclusions (remote + live-JVM-object ops) ---
        // RegisterIdlingResource / withTracing stay in-process-only (live callbacks).
        // waitForIdle fingerprint wait is available over Agent (#362); HTTP still deferred.
        for (op in
            listOf(AutomatorOperation.RegisterIdlingResource, AutomatorOperation.WithTracing)) {
            for (transport in listOf(AutomatorTransport.Http, AutomatorTransport.Agent)) {
                add(
                    CapabilityCell(
                        operation = op,
                        transport = transport,
                        platform = PlatformPrerequisite.AnyJvm,
                        state = CellState.UnsupportedByDesign,
                        rationale =
                            "Requires live JVM objects (idling resources / tracer hooks) " +
                                "that cannot cross the transport boundary without a different design.",
                    )
                )
            }
        }
        add(
            CapabilityCell(
                operation = AutomatorOperation.WaitForIdle,
                transport = AutomatorTransport.Http,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.UnsupportedByDesign,
                rationale =
                    "HTTP waitForIdle not in #362 scope; use in-process or agent attach. " +
                        "Idling-resource registration remains in-process-only.",
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.WaitForIdle,
                transport = AutomatorTransport.Agent,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.Supported,
                rationale =
                    "Fingerprint-only waitForIdle over attach (#362) on the agent-owned " +
                        "ComposeAutomator. Absolute deadline on the wire like waitForNode. Does " +
                        "not observe app-registered idling resources on another automator " +
                        "instance; registration remains in-process-only.",
                evidence =
                    listOf(
                        CapabilityEvidence(
                            id = "agent-wait-for-idle-reflective",
                            description =
                                "WaitOpsReflectiveHandlerTest WaitForIdle success + timeout taxonomy",
                            sourcePath =
                                "agent/src/test/kotlin/dev/sebastiano/spectre/agent/runtime/" +
                                    "WaitOpsReflectiveHandlerTest.kt",
                            workflowPath = ".github/workflows/ci.yml",
                            gradleTaskHint =
                                "./gradlew :agent:test --tests \"*WaitOpsReflectiveHandlerTest*\"",
                        ),
                        CapabilityEvidence(
                            id = "agent-wait-for-idle-ipc",
                            description =
                                "WaitOpsInfrastructureTest WaitForIdle Ok + timeout over multiplexed IPC",
                            sourcePath =
                                "agent/src/test/kotlin/dev/sebastiano/spectre/agent/transport/" +
                                    "WaitOpsInfrastructureTest.kt",
                            workflowPath = ".github/workflows/ci.yml",
                            gradleTaskHint =
                                "./gradlew :agent:test --tests \"*WaitOpsInfrastructureTest*\"",
                        ),
                    ),
            )
        )

        // In-process owns the full wait/idling surface
        fun coreEvidence(id: String, file: String, description: String) =
            CapabilityEvidence(
                id = id,
                description = description,
                sourcePath = "core/src/test/kotlin/dev/sebastiano/spectre/core/$file",
                workflowPath = ".github/workflows/ci.yml",
                gradleTaskHint = "./gradlew :core:test --tests \"*${file.removeSuffix(".kt")}*\"",
            )
        add(
            CapabilityCell(
                operation = AutomatorOperation.WaitForIdle,
                transport = AutomatorTransport.InProcess,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.Supported,
                evidence =
                    listOf(
                        coreEvidence(
                            "core-wait-for-idle",
                            "WaitForIdleTest.kt",
                            "Core waitForIdle unit tests",
                        )
                    ),
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.WaitForVisualIdle,
                transport = AutomatorTransport.InProcess,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.Supported,
                evidence =
                    listOf(
                        coreEvidence(
                            "core-wait-for-visual-idle",
                            "WaitForVisualIdleTest.kt",
                            "Core waitForVisualIdle unit tests",
                        )
                    ),
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.WaitForNode,
                transport = AutomatorTransport.InProcess,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.Supported,
                evidence =
                    listOf(
                        coreEvidence(
                            "core-wait-for-node",
                            "WaitForNodeTest.kt",
                            "Core waitForNode unit tests",
                        )
                    ),
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.WaitUntilGone,
                transport = AutomatorTransport.InProcess,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.Supported,
                evidence =
                    listOf(
                        coreEvidence(
                            "core-wait-until-gone",
                            "WaitUntilGoneTest.kt",
                            "Core waitUntilGone unit tests, including the timeout diagnostics",
                        )
                    ),
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.RegisterIdlingResource,
                transport = AutomatorTransport.InProcess,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.Supported,
                evidence =
                    listOf(
                        coreEvidence(
                            "core-wait-for-idle-idling",
                            "WaitForIdleTest.kt",
                            "Idling resources exercised via waitForIdle tests",
                        )
                    ),
            )
        )
        add(
            CapabilityCell(
                operation = AutomatorOperation.WithTracing,
                transport = AutomatorTransport.InProcess,
                platform = PlatformPrerequisite.AnyJvm,
                state = CellState.Supported,
                evidence =
                    listOf(
                        coreEvidence(
                            "core-with-tracing",
                            "WithTracingTest.kt",
                            "Core withTracing unit tests",
                        )
                    ),
            )
        )

        // #201–#203 agent fixture-backed cells (AgentContractCorpusTest under Xvfb/macOS).
        // The keyboard rows of this family live in agentPressKeyCapabilityCells below; see its
        // KDoc for why their evidence is CI-only (RealKeyboardGate, #449).
        for (op in
            listOf(
                AutomatorOperation.WaitForNode,
                AutomatorOperation.WaitUntilGone,
                AutomatorOperation.FindByText,
                AutomatorOperation.FindByRole,
                AutomatorOperation.FindByContentDescription,
                AutomatorOperation.DoubleClick,
                AutomatorOperation.Swipe,
                AutomatorOperation.ScrollWheel,
            )) {
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Agent,
                    platform = PlatformPrerequisite.LinuxXvfb,
                    state = CellState.Supported,
                    evidence = listOf(agentLinuxXvfb),
                )
            )
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Agent,
                    platform = PlatformPrerequisite.MacOsDesktop,
                    state = CellState.Supported,
                    evidence = listOf(agentMacOs),
                )
            )
        }
        addAll(
            agentPressKeyCapabilityCells(agentLinuxXvfb = agentLinuxXvfb, agentMacOs = agentMacOs)
        )
        addAll(
            focusWindowCapabilityCells(
                agentLinuxXvfb = agentLinuxXvfb,
                agentMacOs = agentMacOs,
                agentAttachLegacyLinux = agentAttachLegacyLinux,
                agentAttachLegacyMacOs = agentAttachLegacyMacOs,
            )
        )
        // HTTP selector routes exist; headless HttpContractCorpusTest only proves entry points
        // with empty trees (expectsFixtureSemantics=false), not fixture-backed matches.
        for (op in
            listOf(
                AutomatorOperation.FindByText,
                AutomatorOperation.FindByRole,
                AutomatorOperation.FindByContentDescription,
            )) {
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Http,
                    platform = PlatformPrerequisite.AnyJvm,
                    state = CellState.NotYetCiExecuted,
                    rationale =
                        "HTTP routes wired; needs display-backed HTTP fixture corpus for Supported.",
                    evidence = listOf(httpHeadlessCorpus),
                )
            )
        }
        addAll(httpExpansionCapabilityCells(httpTransportExpansion))
        addAll(inProcessTreeCapabilityCells(inProcessHeadlessCorpus))
        for (op in listOf(AutomatorOperation.LongClick, AutomatorOperation.WaitForVisualIdle)) {
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Agent,
                    platform = PlatformPrerequisite.AnyJvm,
                    state = CellState.NotYetCiExecuted,
                    rationale =
                        "Wired on agent; dedicated fixture scenario not yet in AgentContractCorpus.",
                )
            )
        }
        for (op in
            listOf(
                AutomatorOperation.DoubleClick,
                AutomatorOperation.LongClick,
                AutomatorOperation.Swipe,
                AutomatorOperation.ScrollWheel,
                AutomatorOperation.PressKey,
            )) {
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Http,
                    platform = PlatformPrerequisite.AnyJvm,
                    state = CellState.NotYetCiExecuted,
                    rationale =
                        "HTTP routes exist (#203); display-backed HTTP fixture corpus still open.",
                )
            )
        }
        // Waits are a different gap from the input verbs above: `SpectreServer` exposes no wait
        // route at all, so these are unrouted rather than routed-but-unexercised. `waitUntilGone`
        // (#438) inherits `waitForNode`'s position exactly — it is not added to a transport that
        // carries no waits.
        for (op in
            listOf(
                AutomatorOperation.WaitForNode,
                AutomatorOperation.WaitUntilGone,
                AutomatorOperation.WaitForVisualIdle,
            )) {
            add(
                CapabilityCell(
                    operation = op,
                    transport = AutomatorTransport.Http,
                    platform = PlatformPrerequisite.AnyJvm,
                    state = CellState.NotYetCiExecuted,
                    rationale =
                        "The HTTP transport has no wait routes (#201 was agent-scoped); use " +
                            "in-process or agent attach until HTTP waits are designed.",
                )
            )
        }
    }

    /** All cells currently claimed [CellState.Supported]. */
    public fun supportedCells(): List<CapabilityCell> = cells.filter {
        it.state == CellState.Supported
    }

    /** Lookup cells for a transport (any platform/op). */
    public fun cellsFor(transport: AutomatorTransport): List<CapabilityCell> = cells.filter {
        it.transport == transport
    }

    /**
     * Returns the cell for the triple, or `null` if the matrix has no explicit row (callers should
     * treat missing rows as [CellState.NotYetCiExecuted] unless a coarser row applies).
     */
    public fun cell(
        operation: AutomatorOperation,
        transport: AutomatorTransport,
        platform: PlatformPrerequisite,
    ): CapabilityCell? = cells.find {
        it.operation == operation && it.transport == transport && it.platform == platform
    }
}
