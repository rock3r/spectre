package dev.sebastiano.spectre.cli.daemon

import java.io.IOException

internal sealed interface WindowChoice {
    data class Selected(val window: AccessibilityWindow) : WindowChoice

    data class Failed(val message: String) : WindowChoice
}

/**
 * Finds the accessibility window a selector means. Indexes and native ids refer to the native
 * window list, which is then matched to the snapshot; an ambiguous match is a failure, never a
 * guess.
 */
internal class AppWindowChooser(
    private val listNative: (allowAccessibilityEnable: Boolean) -> AppSessionWindowList
) {
    fun choose(
        snapshot: AccessibilitySnapshot,
        request: DaemonRequest.AccessibilityTree,
        chosen: AppWindowSelector?,
    ): WindowChoice {
        val windows = snapshot.windows
        if (windows.isEmpty()) {
            return WindowChoice.Failed("accessibility snapshot has no windows")
        }
        val selector = chosen ?: AppWindowSelector.Index(request.windowIndex)
        if (selector is AppWindowSelector.Title) {
            return chooseByTitle(windows, selector.title)
        }
        return chooseNativeWindow(windows, selector, request)
    }

    private fun chooseProviderIndexFallback(
        windows: List<AccessibilityWindow>,
        selector: AppWindowSelector,
    ): WindowChoice =
        when (selector) {
            is AppWindowSelector.Index -> {
                val matches = listOfNotNull(windows.getOrNull(selector.index))
                if (matches.size == 1) WindowChoice.Selected(matches.single())
                else
                    WindowChoice.Failed(
                        "window selector ${describe(selector)} did not match any window; " +
                            "candidates: ${candidates(windows)}"
                    )
            }
            else ->
                WindowChoice.Failed(
                    "window selector ${describe(selector)} requires native window enumeration"
                )
        }

    private fun chooseNativeWindow(
        windows: List<AccessibilityWindow>,
        selector: AppWindowSelector,
        request: DaemonRequest.AccessibilityTree,
    ): WindowChoice {
        val native =
            try {
                listNative(request.allowAccessibilityEnable)
            } catch (exception: AppSessionBackendException) {
                if (exception.wireCode == "invalid-request" || exception.wireCode == "unknown") {
                    return chooseProviderIndexFallback(windows, selector)
                }
                return WindowChoice.Failed(
                    "could not resolve native window selector ${describe(selector)}: " +
                        "${exception.wireCode}: ${exception.message}"
                )
            } catch (exception: IOException) {
                return WindowChoice.Failed(
                    "could not resolve native window selector ${describe(selector)}: " +
                        (exception.message ?: "helper failed")
                )
            }
        val nativeMatches =
            when (selector) {
                is AppWindowSelector.Index ->
                    listOfNotNull(native.windows.getOrNull(selector.index))
                is AppWindowSelector.NativeId ->
                    native.windows.filter { it.nativeId == selector.id }
                is AppWindowSelector.Title -> error("handled above")
            }
        if (nativeMatches.size != 1) {
            val reason =
                if (nativeMatches.isEmpty()) {
                    "window selector ${describe(selector)} did not match any native window"
                } else {
                    "window selector ${describe(selector)} matched ${nativeMatches.size} native windows"
                }
            return WindowChoice.Failed("$reason; candidates: ${nativeCandidates(native.windows)}")
        }
        return correlateProviderWindow(windows, nativeMatches.single(), selector)
    }

    private fun correlateProviderWindow(
        windows: List<AccessibilityWindow>,
        chosen: AppWindowSummary,
        selector: AppWindowSelector,
    ): WindowChoice {
        val providerKey = chosen.providerKey
        val providerMatches =
            if (providerKey != null) windows.filter { it.key == providerKey } else emptyList()
        val matches =
            if (providerMatches.size == 1) {
                providerMatches
            } else {
                val titleCandidates =
                    if (chosen.title == null) emptyList()
                    else windows.filter { it.title == chosen.title }
                if (titleCandidates.size == 1) {
                    titleCandidates
                } else {
                    windows.filter { window ->
                        val outer = chosen.outerFrame
                        val content = chosen.contentFrame
                        (outer != null && window.bounds.matches(outer)) ||
                            (content != null && window.bounds.matches(content))
                    }
                }
            }
        if (matches.size != 1) {
            val reason =
                if (matches.isEmpty()) {
                    "native window ${describe(selector)} could not be correlated with an " +
                        "accessibility window"
                } else {
                    "native window ${describe(selector)} matched ${matches.size} accessibility " +
                        "windows"
                }
            return WindowChoice.Failed("$reason; candidates: ${candidates(windows)}")
        }
        return WindowChoice.Selected(matches.single())
    }

    private fun chooseByTitle(windows: List<AccessibilityWindow>, title: String): WindowChoice {
        val matches = windows.filter { it.title == title }
        if (matches.size != 1) {
            val reason =
                if (matches.isEmpty()) {
                    "window selector title \"$title\" did not match any window"
                } else {
                    "window selector title \"$title\" matched ${matches.size} windows"
                }
            return WindowChoice.Failed("$reason; candidates: ${candidates(windows)}")
        }
        return WindowChoice.Selected(matches.single())
    }

    private fun AccessibilityRect.matches(rect: AccessibilityRect): Boolean =
        x == rect.x && y == rect.y && width == rect.width && height == rect.height

    private fun nativeCandidates(windows: List<AppWindowSummary>): String =
        windows.joinToString(prefix = "[", postfix = "]") { window ->
            "${window.index} ${window.providerKey ?: window.nativeId ?: "(no id)"} " +
                "${window.title ?: "(untitled)"}"
        }

    private fun candidates(windows: List<AccessibilityWindow>): String =
        windows.joinToString(prefix = "[", postfix = "]") { window ->
            "${window.key} ${window.title ?: "(untitled)"}"
        }

    private fun describe(selector: AppWindowSelector): String =
        when (selector) {
            is AppWindowSelector.Index -> "index ${selector.index}"
            is AppWindowSelector.Title -> "title \"${selector.title}\""
            is AppWindowSelector.NativeId -> "id \"${selector.id}\""
        }
}
