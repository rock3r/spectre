package dev.sebastiano.spectre.core.app

/** What reached the platform when an accessibility action was submitted. */
public enum class ActionSubmission(public val wireName: String) {
    /** Known: nothing was dispatched. A check failed first and the error names it. */
    None("none"),

    /** The platform accepted the whole request. The app may run its handler on a later frame. */
    Complete("complete"),

    /** Some of the request was accepted. */
    Partial("partial"),

    /**
     * Spectre cannot tell: for example the helper died after the call and before replying, or the
     * call was still running at its deadline. A timed-out call is never [None].
     */
    Unknown("unknown"),
}

/** Whether the action's postcondition was observed on a fresh read of the same live node. */
public enum class ActionEffect(public val wireName: String) {
    /** The postcondition was observed. This does not prove that this call caused it. */
    Observed("observed"),

    /** The postcondition was checked and did not hold. */
    NotObserved("not-observed"),

    /** No postcondition is defined for the action. */
    NotChecked("not-checked"),
}

/** Side effects reported alongside an action outcome. */
public sealed interface ActionSideEffect {
    /** The target application was activated. */
    public data object Activation : ActionSideEffect

    /** Focus changed. This is not a claim about OS window focus. */
    public data object FocusChange : ActionSideEffect

    /** Cleanup failed after the action. */
    public data class CleanupFailed(public val detail: String) : ActionSideEffect {
        init {
            require(detail.isNotBlank()) { "cleanup failure detail must not be blank" }
        }
    }
}

/**
 * What Spectre knows about an accessibility action.
 *
 * Submission, effect and side effects are separate: an accepted request is not proof of an effect,
 * and an observed effect is not proof of causation.
 */
public data class ActionOutcome(
    public val submission: ActionSubmission,
    public val effect: ActionEffect,
    public val sideEffects: List<ActionSideEffect> = emptyList(),
)
