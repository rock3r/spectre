package dev.sebastiano.spectre.cli.daemon

/**
 * Numbers an app's windows in the order the session first saw them. The platforms list windows by
 * stacking order, so a window that comes to the front would otherwise take another one's index.
 */
internal class AppWindowOrder {
    private val seen = LinkedHashSet<String>()

    @Synchronized
    fun apply(list: AppSessionWindowList): AppSessionWindowList {
        list.windows.forEach { window -> window.identity()?.let(seen::add) }
        val rank = seen.withIndex().associate { (position, identity) -> identity to position }
        val ordered = list.windows.sortedBy { rank[it.identity()] ?: Int.MAX_VALUE }
        return list.copy(
            windows = ordered.mapIndexed { index, window -> window.copy(index = index) }
        )
    }

    private fun AppWindowSummary.identity(): String? =
        nativeId?.let { "native:$it" } ?: providerKey?.let { "provider:$it" }
}
