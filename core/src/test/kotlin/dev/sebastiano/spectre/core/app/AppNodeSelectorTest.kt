package dev.sebastiano.spectre.core.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppNodeSelectorTest {

    private data class Target(
        override val key: String,
        override val windowKey: String = "w0",
        override val windowTitle: String? = "Main",
        override val windowIndex: Int? = 0,
        override val id: String? = null,
        override val role: String? = null,
        override val platformRole: String? = null,
        override val name: String? = null,
        override val states: List<String> = emptyList(),
    ) : AppNodeSelectorTarget

    @Test
    fun `selectors match platform id role name state and window with AND semantics`() {
        val button =
            Target(
                key = "w0/opener",
                id = "opener",
                role = "button",
                platformRole = "AXButton",
                name = "Open",
                states = listOf("enabled", "focusable"),
            )
        assertTrue(AppNodeSelector(id = "opener").matches(button))
        assertTrue(AppNodeSelector(role = "button").matches(button))
        assertTrue(AppNodeSelector(role = "AXButton").matches(button))
        assertTrue(AppNodeSelector(name = "Open").matches(button))
        assertTrue(AppNodeSelector(states = setOf("enabled", "focusable")).matches(button))
        assertTrue(AppNodeSelector(window = "w0").matches(button))
        assertTrue(AppNodeSelector(window = "Main").matches(button))
        assertTrue(AppNodeSelector(window = "0").matches(button))
        assertTrue(
            AppNodeSelector(id = "opener", role = "button", name = "Open", window = "w0")
                .matches(button)
        )
        assertFalse(AppNodeSelector(id = "other").matches(button))
        assertFalse(AppNodeSelector(role = "text-field").matches(button))
        assertFalse(AppNodeSelector(name = "Close").matches(button))
        assertFalse(AppNodeSelector(states = setOf("disabled")).matches(button))
        assertFalse(AppNodeSelector(window = "w1").matches(button))
    }

    @Test
    fun `empty selector matches and duplicate matches are all returned`() {
        val nodes =
            listOf(
                Target("w0/a", id = "opener", name = "First"),
                Target("w0/b", id = "opener", name = "Second"),
                Target("w1/c", windowKey = "w1", id = "other"),
            )
        assertEquals(nodes, nodes.matching(AppNodeSelector()))
        assertEquals(
            listOf("w0/a", "w0/b"),
            nodes.matching(AppNodeSelector(id = "opener")).map { it.key },
        )
    }

    @Test
    fun `selector validation rejects blank criteria`() {
        assertFailsWith<IllegalArgumentException> { AppNodeSelector(id = "") }
        assertFailsWith<IllegalArgumentException> { AppNodeSelector(role = " ") }
        assertFailsWith<IllegalArgumentException> { AppNodeSelector(name = "") }
        assertFailsWith<IllegalArgumentException> { AppNodeSelector(states = setOf(" ")) }
        assertFailsWith<IllegalArgumentException> { AppNodeSelector(window = "") }
    }
}
