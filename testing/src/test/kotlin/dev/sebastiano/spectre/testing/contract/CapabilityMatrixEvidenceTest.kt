package dev.sebastiano.spectre.testing.contract

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Fail-closed gate for the multi-state capability matrix (#198).
 *
 * Every [CellState.Supported] cell must carry at least one [CapabilityEvidence] entry whose
 * [CapabilityEvidence.sourcePath] (and optional [CapabilityEvidence.workflowPath]) resolves to a
 * real file in the repository. This is the opposite of the silent-skip failure mode that let docs
 * claim Linux agent support while headless CI never executed the attach fixture.
 */
class CapabilityMatrixEvidenceTest {
    @Test
    fun `skipped scenarios are not counted as passes`() {
        val skipped =
            AutomatorContractCorpus.ScenarioResult(
                id = "skip",
                transport = AutomatorTransport.Agent,
                outcome = AutomatorContractCorpus.ScenarioOutcome.Skipped,
                detail = "not available",
            )
        assertFalse(skipped.passed)
    }

    @Test
    fun `every supported cell has non-empty resolvable evidence`() {
        val supported = CapabilityMatrix.supportedCells()
        assertTrue(supported.isNotEmpty(), "Matrix must declare at least one Supported cell")

        val failures = mutableListOf<String>()
        for (cell in supported) {
            val label = "${cell.operation}/${cell.transport}/${cell.platform}"
            if (cell.evidence.isEmpty()) {
                failures += "$label: Supported but evidence is empty"
                continue
            }
            for (ev in cell.evidence) {
                val source = root.resolve(ev.sourcePath)
                if (!Files.isRegularFile(source)) {
                    failures +=
                        "$label evidence '${ev.id}': missing sourcePath ${ev.sourcePath} " +
                            "(resolved $source)"
                }
                val workflow = ev.workflowPath
                if (workflow != null) {
                    val wf = root.resolve(workflow)
                    if (!Files.isRegularFile(wf)) {
                        failures +=
                            "$label evidence '${ev.id}': missing workflowPath $workflow " +
                                "(resolved $wf)"
                    } else if (!workflowCoversEvidence(wf.toFile().readText(), ev)) {
                        failures +=
                            "$label evidence '${ev.id}': workflow $workflow does not reference " +
                                "the test class, module test task, or full ./gradlew check " +
                                "for ${ev.sourcePath}"
                    }
                }
            }
        }

        assertTrue(
            failures.isEmpty(),
            "Supported cells missing executable evidence:\n" + failures.joinToString("\n"),
        )
    }

    /**
     * Ensures a cited workflow actually runs (or re-runs) the evidence test, not just that the YAML
     * file exists.
     *
     * Agent fixture attach/corpus tests must cite a display-backed workflow that both names the
     * class and fail-closes (`--rerun-tasks` and/or JUnit XML skipped verification). Headless
     * `ci.yml` only annotates soft-skips and must not count as Supported evidence for those
     * classes.
     */
    private fun workflowCoversEvidence(
        workflowText: String,
        evidence: CapabilityEvidence,
    ): Boolean {
        val className = evidence.sourcePath.substringAfterLast('/').removeSuffix(".kt")
        val module = evidence.sourcePath.substringBefore('/')

        if (isLiveFixtureEvidence(module, className)) {
            val namesClass = className.isNotEmpty() && workflowText.contains(className)
            val failClosed =
                workflowText.contains("--rerun-tasks") ||
                    workflowText.contains("verify_agent_xml") ||
                    (workflowText.contains("skipped") && workflowText.contains("tests="))
            return namesClass && failClosed
        }

        if (className.isNotEmpty() && workflowText.contains(className)) return true
        if (module.isNotEmpty() && workflowText.contains(":$module:test")) return true

        // Full check covers non-fixture library unit tests (not agent attach/corpus).
        if (workflowText.contains("./gradlew check") || workflowText.contains("gradlew check")) {
            return module in setOf("core", "testing", "server", "cli", "recording")
        }

        val hint = evidence.gradleTaskHint.orEmpty()
        if (hint.isNotEmpty()) {
            val tokens = Regex(""":[\w-]+:\w+|[\w]+Test""").findAll(hint).map { it.value }.toList()
            if (tokens.any { it in workflowText }) return true
        }
        return false
    }

    private fun isLiveFixtureEvidence(module: String, className: String): Boolean =
        className == "AppSessionContractCorpusTest" ||
            module == "agent" &&
                (className.contains("AgentAttach") ||
                    className.contains("AgentContractCorpus") ||
                    className.contains("ContractCorpus"))

    @Test
    fun `unsupported-by-design cells carry a rationale`() {
        val bare =
            CapabilityMatrix.cells.filter {
                it.state == CellState.UnsupportedByDesign && it.rationale.isNullOrBlank()
            }
        assertTrue(
            bare.isEmpty(),
            "UnsupportedByDesign without rationale: " +
                bare.joinToString { "${it.operation}/${it.transport}/${it.platform}" },
        )
    }

    @Test
    fun `deliberate remote exclusions for idling and tracing are recorded`() {
        // Idling-resource registration / withTracing stay remote-unsupported. waitForIdle
        // fingerprint wait is Supported on Agent (#362); HTTP waitForIdle remains excluded.
        for (transport in listOf(AutomatorTransport.Http, AutomatorTransport.Agent)) {
            for (op in
                listOf(AutomatorOperation.RegisterIdlingResource, AutomatorOperation.WithTracing)) {
                val cell =
                    CapabilityMatrix.cell(op, transport, PlatformPrerequisite.AnyJvm)
                        ?: error("Missing exclusion cell for $op on $transport")
                assertTrue(
                    cell.state == CellState.UnsupportedByDesign,
                    "Expected UnsupportedByDesign for $op/$transport, got ${cell.state}",
                )
            }
        }
        val httpIdle =
            CapabilityMatrix.cell(
                AutomatorOperation.WaitForIdle,
                AutomatorTransport.Http,
                PlatformPrerequisite.AnyJvm,
            ) ?: error("Missing HTTP WaitForIdle exclusion")
        assertTrue(
            httpIdle.state == CellState.UnsupportedByDesign,
            "Expected HTTP WaitForIdle UnsupportedByDesign, got ${httpIdle.state}",
        )
        val agentIdle =
            CapabilityMatrix.cell(
                AutomatorOperation.WaitForIdle,
                AutomatorTransport.Agent,
                PlatformPrerequisite.AnyJvm,
            ) ?: error("Missing Agent WaitForIdle cell")
        assertTrue(
            agentIdle.state == CellState.Supported,
            "Expected Agent WaitForIdle Supported (#362), got ${agentIdle.state}",
        )
    }

    @Test
    fun `in-process tree and printTree are supported on headless`() {
        for (op in listOf(AutomatorOperation.Tree, AutomatorOperation.PrintTree)) {
            val cell =
                CapabilityMatrix.cell(
                    op,
                    AutomatorTransport.InProcess,
                    PlatformPrerequisite.Headless,
                ) ?: error("Missing InProcess Headless cell for $op")
            assertEquals(
                CellState.Supported,
                cell.state,
                "$op InProcess Headless must not default to NotYetCiExecuted; empty-tree reads work",
            )
            assertTrue(
                cell.evidence.isNotEmpty(),
                "$op InProcess Headless Supported must cite executable evidence",
            )
        }
    }

    @Test
    fun `HTTP node screenshot and clearAndTypeText are unsupported on headless`() {
        for (op in listOf(AutomatorOperation.NodeScreenshot, AutomatorOperation.ClearAndTypeText)) {
            val cell =
                CapabilityMatrix.cell(op, AutomatorTransport.Http, PlatformPrerequisite.Headless)
                    ?: error("Missing HTTP Headless cell for $op")
            assertEquals(
                CellState.UnsupportedByDesign,
                cell.state,
                "$op HTTP Headless must not claim Supported on negative-path-only evidence",
            )
        }
    }

    @Test
    fun `published capability matrix guide pins contract-form decision and multi-state cells`() {
        val doc = root.resolve("docs/guide/capability-matrix.md").toFile().readText()
        assertTrue(doc.contains("contract-test corpus"), "Doc must state corpus contract form")
        assertTrue(doc.contains("Supported"), "Doc must describe Supported state")
        assertTrue(doc.contains("Unsupported by design"), "Doc must describe exclusions")
        assertTrue(doc.contains("Not yet CI-executed"), "Doc must describe not-yet state")
        assertTrue(doc.contains("CapabilityMatrix"), "Doc must point at the Kotlin source of truth")
        assertTrue(
            doc.contains("fail closed") || doc.contains("fail-closed"),
            "Doc must mention fail-closed evidence",
        )
    }

    @Test
    fun `accessibility tree records an honest cell for every native OS`() {
        for (platform in
            listOf(
                PlatformPrerequisite.MacOsDesktop,
                PlatformPrerequisite.WindowsDesktop,
                PlatformPrerequisite.LinuxDesktop,
            )) {
            val cell =
                CapabilityMatrix.cell(
                    AutomatorOperation.AccessibilityTree,
                    AutomatorTransport.Cli,
                    platform,
                ) ?: error("Missing accessibility tree CLI cell for $platform")
            assertEquals(CellState.NotYetCiExecuted, cell.state)
            assertTrue(cell.rationale?.contains("not yet", ignoreCase = true) == true)
        }
    }

    @Test
    fun `app sessions offer only what a job on that OS runs`() {
        val states =
            CapabilityMatrix.cells
                .filter { it.transport == AutomatorTransport.App }
                .groupBy { it.operation }
        for (op in listOf(AutomatorOperation.Click, AutomatorOperation.Capture)) {
            assertEquals(listOf(CellState.UnsupportedByDesign), states[op]?.map { it.state }, "$op")
        }
        // Each desktop has its own job, so evidence from one OS must not stand in for another.
        val workflows =
            mapOf(
                PlatformPrerequisite.LinuxXvfb to "validation-linux.yml",
                PlatformPrerequisite.WindowsDesktop to "windows.yml",
                PlatformPrerequisite.MacOsDesktop to "macos-check.yml",
            )
        for ((platform, workflow) in workflows) {
            val offered = states.values.flatten().filter { it.platform == platform }
            assertTrue(offered.isNotEmpty(), "$platform")
            for (cell in offered) {
                assertEquals(CellState.Supported, cell.state, "$platform ${cell.operation}")
                assertTrue(
                    cell.evidence.all { it.workflowPath.orEmpty().endsWith("/$workflow") },
                    "$platform ${cell.operation}",
                )
            }
        }
    }

    private companion object {
        // Tests run with module dir as cwd (testing/), so repo root is parent.
        val root: Path = Path.of("..").toAbsolutePath().normalize()
    }
}
