package com.hyalos.player.files

/**
 * What a bulk file operation actually did.
 *
 * Deliberately not a `Result<Unit>`. A folder of twenty films where three
 * cannot be deleted is neither a success nor a failure, and collapsing it to
 * either would lie to the user about sixteen files: reporting success hides
 * that three are still there, and reporting failure suggests nothing happened.
 * Both are worse than saying "17 done, 3 failed, here is why".
 */
data class OperationResult(
    var succeeded: Int = 0,
    val failures: MutableList<Failure> = mutableListOf(),
    /** Names skipped because something with that name was already there. */
    val conflicts: MutableList<String> = mutableListOf(),
    val retryItems: MutableList<RemoteItem> = mutableListOf(),
) {
    /**
     * [leftover] is set when the failure was an unfinished copy standing in the
     * way, and names it. A field of its own rather than something read back out
     * of [reason], because [reason] is the operation's own wording — English,
     * and written for a log — while this has to reach the user in their
     * language, naming the one file they need to deal with.
     */
    data class Failure(val path: String, val reason: String, val leftover: String? = null)

    /** Whether anything was skipped or failed, and so is worth telling the user about. */
    val hasProblems: Boolean get() = failures.isNotEmpty() || conflicts.isNotEmpty()

    fun recordFailure(path: String, error: Throwable) {
        failures += Failure(
            path = path,
            reason = error.message ?: error::class.simpleName ?: "failed",
            leftover = (error as? PartialFileInTheWayException)?.path,
        )
    }

    fun recordConflict(path: String) {
        conflicts += path
    }

    /** Fold another result into this one, when several operations run together. */
    fun merge(other: OperationResult) {
        succeeded += other.succeeded
        failures += other.failures
        conflicts += other.conflicts
        retryItems += other.retryItems
    }
}
