package dev.sebastiano.spectre.testing.contract

import dev.sebastiano.spectre.core.app.AppSessionErrorCode
import dev.sebastiano.spectre.core.app.AppSessionException
import dev.sebastiano.spectre.core.app.PinnedProcess
import dev.sebastiano.spectre.core.app.ProviderFrameId
import dev.sebastiano.spectre.core.app.ProviderState
import dev.sebastiano.spectre.core.app.WindowBinding

/**
 * In-memory app-session driver for [AutomatorContractCorpus], usable before any native backend
 * exists.
 *
 * The fake window and tree mirror the deterministic AccessKit fixture from #632: a labelled button,
 * checked checkbox, valued text field, nested groups, duplicate ids, a disabled button, an
 * off-window button and an open dialog overlay. App sessions do not offer Compose-only selector or
 * input operations, so [findByTestTag] and [findByContentDescription] return no matches and [click]
 * / [typeText] fail with [AppSessionErrorCode.UnsupportedForSession].
 */
public class FakeAppSessionDriver(
    public val process: PinnedProcess =
        PinnedProcess(pid = 4242, startIdentity = "fake-start-identity"),
    public val windowBinding: WindowBinding = WindowBinding.ProviderFrame(ProviderFrameId("w0")),
    public val providerState: ProviderState = ProviderState.Settled,
    public val windowTitle: String = "Spectre AccessKit Fixture",
) : AutomatorContractDriver {
    override val transport: AutomatorTransport = AutomatorTransport.App

    override val expectsFixtureSemantics: Boolean = false

    private val nodes: List<FakeNode> = fixtureNodes()

    override fun windows(): List<ContractWindow> =
        listOf(ContractWindow(surfaceId = "w0", title = windowTitle))

    override fun allNodes(): List<ContractNode> = nodes.map(FakeNode::toContractNode)

    override fun findByTestTag(tag: String): List<ContractNode> = emptyList()

    override fun findByText(text: String, exact: Boolean): List<ContractNode> =
        nodes
            .filter { node ->
                if (exact) node.name == text else node.name.contains(text, ignoreCase = true)
            }
            .map(FakeNode::toContractNode)

    override fun findByContentDescription(description: String): List<ContractNode> = emptyList()

    override fun findByRole(role: String): List<ContractNode> =
        nodes.filter { it.role.equals(role, ignoreCase = true) }.map(FakeNode::toContractNode)

    override fun click(nodeKey: String) {
        throw unsupported("OS pointer input (click on $nodeKey)")
    }

    override fun typeText(text: String) {
        throw unsupported("real OS text input")
    }

    private fun unsupported(what: String): AppSessionException =
        AppSessionException(
            code = AppSessionErrorCode.UnsupportedForSession,
            message =
                "App sessions do not offer $what; use accessibility actions on a snapshot ref",
        )
}

private data class FakeNode(val key: String, val role: String, val name: String) {
    fun toContractNode(): ContractNode = ContractNode(key = key, testTag = null, text = name)
}

private fun fixtureNodes(): List<FakeNode> =
    listOf(
        FakeNode("w0", "window", "Spectre AccessKit Fixture"),
        FakeNode("w0/primary-button", "button", "Save changes"),
        FakeNode("w0/newsletter", "check box", "Receive updates"),
        FakeNode("w0/account-name", "text field", "Account name"),
        FakeNode("w0/group-a", "group", "First group"),
        FakeNode("w0/group-a/repeated", "label", "Repeated in first group"),
        FakeNode("w0/group-a/nested-group", "group", "Nested group"),
        FakeNode("w0/group-a/nested-group/nested-label", "label", "Nested content"),
        FakeNode("w0/group-b", "group", "Second group"),
        FakeNode("w0/group-b/repeated/0", "label", "Repeated sibling one"),
        FakeNode("w0/group-b/repeated/1", "label", "Repeated sibling two"),
        FakeNode("w0/disabled-button", "button", "Unavailable action"),
        FakeNode("w0/popover-trigger", "button", "Open details"),
        FakeNode("w0/offscreen-button", "button", "Scrolled away"),
        FakeNode("w0/details-popover", "dialog", "Details"),
        FakeNode("w0/details-popover/popover-content", "label", "Overlay content"),
    )
