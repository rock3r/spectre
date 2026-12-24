package dev.sebastiano.spectre.cli.daemon

/**
 * Numbers an app's windows in the order the session first saw them. The platforms list windows by
 * stacking order, so a window that comes to the front would otherwise take another one's index.
 * macOS also puts a small window of its own above each window that is being captured, in the same
 * process.
 */
internal class AppWindowOrder {
    private val seen = LinkedHashSet<String>()

    @Synchronized
    fun apply(list: AppSessionWindowList): AppSessionWindowList {
        val current = list.windows.mapNotNull { it.identity() }
        // A window that comes back later goes last, so it does not move the others.
        seen.retainAll(current.toSet())
        seen.addAll(current)
        val rank = seen.withIndex().associate { (position, identity) -> identity to position }
        val ordered = list.windows.sortedBy { rank[it.identity()] ?: Int.MAX_VALUE }
        return list.copy(
            windows = ordered.mapIndexed { index, window -> window.copy(index = index) }
        )
    }

    private fun AppWindowSummary.identity(): String? =
        nativeId?.let { "native:$it" } ?: providerKey?.let { "provider:$it" }
}
