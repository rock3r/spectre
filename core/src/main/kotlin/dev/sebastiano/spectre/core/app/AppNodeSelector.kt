package dev.sebastiano.spectre.core.app

/** Normalised view of one accessibility node for selector matching without AWT or Compose. */
public interface AppNodeSelectorTarget {
    public val key: String
    public val windowKey: String
    public val windowTitle: String?
    public val windowIndex: Int?
    public val id: String?
    public val role: String?
    public val platformRole: String?
    public val name: String?
    public val states: List<String>
}

/**
 * App-session selector: every set criterion must match (logical AND). `id` is the platform id
 * (`AXIdentifier`, `AutomationId`, `accessible_id`), never the Compose testTag.
 */
public data class AppNodeSelector(
    public val id: String? = null,
    public val role: String? = null,
    public val name: String? = null,
    public val states: Set<String> = emptySet(),
    public val window: String? = null,
) {
    init {
        require(id == null || id.isNotEmpty()) { "id selector must not be empty" }
        require(role == null || role.isNotBlank()) { "role selector must not be blank" }
        require(name == null || name.isNotEmpty()) { "name selector must not be empty" }
        require(states.none { it.isBlank() }) { "state selector must not be blank" }
        require(window == null || window.isNotBlank()) { "window selector must not be blank" }
    }

    public fun matches(target: AppNodeSelectorTarget): Boolean {
        if (id != null && target.id != id) return false
        if (role != null && !matchesRole(target, role)) return false
        if (name != null && target.name != name) return false
        if (states.isNotEmpty()) {
            val actual = target.states.map { it.lowercase() }.toSet()
            if (!states.all { it.trim().lowercase() in actual }) return false
        }
        if (window != null && !matchesWindow(target, window)) return false
        return true
    }

    private fun matchesRole(target: AppNodeSelectorTarget, expected: String): Boolean =
        target.role?.equals(expected, ignoreCase = true) == true ||
            target.platformRole?.equals(expected, ignoreCase = true) == true

    private fun matchesWindow(target: AppNodeSelectorTarget, expected: String): Boolean =
        target.windowKey == expected ||
            target.windowTitle == expected ||
            (target.windowIndex != null && target.windowIndex.toString() == expected)
}

public fun List<AppNodeSelectorTarget>.matching(
    selector: AppNodeSelector
): List<AppNodeSelectorTarget> = filter(selector::matches)
