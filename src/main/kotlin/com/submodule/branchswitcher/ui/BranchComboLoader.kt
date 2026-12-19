package com.submodule.branchswitcher.ui

import com.submodule.branchswitcher.git.GitWorkflowClient
import com.submodule.branchswitcher.log.AppLogger
import com.submodule.branchswitcher.log.logFailure
import com.submodule.branchswitcher.switch.OperationCancelledException
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.DefaultComboBoxModel
import javax.swing.JComboBox

private const val KEY_BRANCH_LOAD = "submodule.branchswitcher.branchLoad"
private const val KEY_BRANCH_LOAD_TOKEN = "submodule.branchswitcher.branchLoadToken"

/** What one branch load delivers to the combo: new branches (or null on failure), selection, and success. */
private data class ComboLoadOutcome(
    val branches: List<String>?,
    val selected: String,
    val succeeded: Boolean,
)

private data class ComboUiUpdate(
    val branches: List<String>,
    val selection: String,
    val succeeded: Boolean,
)

/**
 * Chooses the list and selection to show for [outcome], or null when the combo must stay
 * untouched (a cancelled refresh). Ordinary discovery failures reset to the target branch;
 * refresh failures restore the list that was visible before the refresh started.
 */
private fun comboUiUpdate(
    outcome: ComboLoadOutcome?,
    restorePreviousOnFailure: Boolean,
    target: ComboBranchTarget,
    previousList: List<String>,
    previousSelection: String?,
): ComboUiUpdate? {
    val success = outcome?.succeeded == true
    return when {
        success -> ComboUiUpdate(
            branches = outcome?.branches.orEmpty(),
            selection = outcome?.selected ?: target.current,
            succeeded = true,
        )
        restorePreviousOnFailure -> if (outcome == null) {
            null
        } else {
            ComboUiUpdate(previousList, previousSelection ?: target.current, succeeded = false)
        }
        else -> ComboUiUpdate(emptyList(), target.current, succeeded = false)
    }
}

/**
 * Shared async branch loader used by both [PresetEditor] and [SubmoduleRowManager].
 * Sets the combo to its loading state, runs discovery through [branchLoads], then
 * restores the full list and current selection on the UI thread.
 */
internal fun loadComboBranches(
    combo: JComboBox<String>,
    target: ComboBranchTarget,
    branchLoads: BranchLoadCoordinator,
    log: AppLogger,
    onLoadStart: () -> Unit,
    onLoadEnd: (succeeded: Boolean, superseded: Boolean) -> Unit,
    scheduleUi: ((() -> Unit) -> Unit) = edtSchedule,
    cache: RemoteBranchCache? = null,
): BranchLoadHandle = startComboBranchLoad(
    combo,
    target,
    branchLoads,
    log,
    onLoadStart,
    onLoadEnd,
    scheduleUi,
    restorePreviousOnFailure = false,
) { client ->
    val result = discoverBranchChoices(client, target, log, cache)
    ComboLoadOutcome(result.branches, result.selectedBranch, result.succeeded)
}

/**
 * Refreshes one submodule row's branch combo by fetching the repository (when checked out)
 * and relisting. Unlike [loadComboBranches], a failed or cancelled fetch keeps the previous
 * list and selection instead of resetting the combo to the fallback branch. Shares the
 * [KEY_BRANCH_LOAD] slot so a refresh and a normal discovery supersede each other.
 */
@Suppress("CyclomaticComplexMethod", "TooGenericExceptionCaught") // refresh failures restore the earlier UI; cancellation propagates
internal fun refreshComboBranches(
    combo: JComboBox<String>,
    dir: File,
    current: String,
    branchLoads: BranchLoadCoordinator,
    log: AppLogger,
    onLoadStart: () -> Unit,
    onLoadEnd: (succeeded: Boolean, superseded: Boolean) -> Unit,
    scheduleUi: ((() -> Unit) -> Unit) = edtSchedule,
    submodule: SubmoduleSource,
    cache: RemoteBranchCache? = null,
): BranchLoadHandle = startComboBranchLoad(
    combo,
    ComboBranchTarget(dir, current, submodule = submodule),
    branchLoads,
    log,
    onLoadStart,
    onLoadEnd,
    scheduleUi,
    restorePreviousOnFailure = true,
) { client ->
    val branches = try {
        refreshSubmoduleUnion(client, dir, submodule, cache, log, continueOnFetchFailure = false)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.logFailure("refresh branches failed for ${dir.name}", e)
        null
    }
    ComboLoadOutcome(branches, current, succeeded = branches != null)
}

/**
 * One branch-load lifecycle: cancel the previous handle, install a fresh token and the
 * loading placeholder, run [load], then apply its outcome to the UI exactly once.
 * The token makes a superseded load unable to overwrite the newer list, while its
 * lifecycle-end callback still balances the caller's in-flight count.
 */
@Suppress("TooGenericExceptionCaught") // UI scheduling can fail with arbitrary platform exceptions during shutdown
private fun startComboBranchLoad(
    combo: JComboBox<String>,
    target: ComboBranchTarget,
    branchLoads: BranchLoadCoordinator,
    log: AppLogger,
    onLoadStart: () -> Unit,
    onLoadEnd: (succeeded: Boolean, superseded: Boolean) -> Unit,
    scheduleUi: ((() -> Unit) -> Unit),
    restorePreviousOnFailure: Boolean,
    load: suspend (GitWorkflowClient) -> ComboLoadOutcome,
): BranchLoadHandle {
    val previousList = comboOfferedBranches(combo)
    val previousSelection = comboBranchSelection(combo)
    val loadToken = Any()
    // Install the new token before cancelling the old load: its cancellation callback may
    // run synchronously and must see that it has already been superseded.
    combo.putClientProperty(KEY_BRANCH_LOAD_TOKEN, loadToken)
    (combo.getClientProperty(KEY_BRANCH_LOAD) as? BranchLoadHandle)?.cancel()
    onLoadStart()
    // Remember what this load displaces before blanking the combo: a cancellation (collapse,
    // dispose, supersede) leaves the placeholder behind, and every draft read after that must
    // still see the branch the user had rather than "Loading...".
    val displaced = previousSelection ?: if (restorePreviousOnFailure) target.current else ""
    combo.seedLoadSelection(displaced)
    combo.model = DefaultComboBoxModel(arrayOf(LOADING_BRANCH))
    combo.selectedItem = LOADING_BRANCH
    combo.isEnabled = false
    val finished = AtomicBoolean(false)
    val ended = AtomicBoolean(false)
    val logPrefix = if (restorePreviousOnFailure) "refresh branches" else "loadBranches"

    fun endLoad(succeeded: Boolean) {
        if (!ended.compareAndSet(false, true)) return
        val superseded = combo.getClientProperty(KEY_BRANCH_LOAD_TOKEN) !== loadToken
        deliverOnEdt(scheduleUi) { onLoadEnd(succeeded, superseded) }
    }

    fun finishUiLoad(succeeded: Boolean) {
        if (restorePreviousOnFailure) {
            endLoad(succeeded)
        } else if (ended.compareAndSet(false, true)) {
            // A normal load's UI work is already running inside scheduleUi on the EDT,
            // so its lifecycle callback can be invoked inline without another dispatch.
            val superseded = combo.getClientProperty(KEY_BRANCH_LOAD_TOKEN) !== loadToken
            onLoadEnd(succeeded, superseded)
        }
    }

    fun refreshUi(outcome: ComboLoadOutcome?) {
        var applied = false
        try {
            if (combo.getClientProperty(KEY_BRANCH_LOAD_TOKEN) !== loadToken) return@refreshUi
            if (!combo.isDisplayable) return@refreshUi
            val update = comboUiUpdate(
                outcome,
                restorePreviousOnFailure,
                target,
                previousList,
                previousSelection,
            ) ?: return@refreshUi
            val list = mergeBranchChoices(update.selection, update.branches)
            combo.model = DefaultComboBoxModel(list.toTypedArray())
            combo.selectedItem = update.selection
            setComboOfferedBranches(combo, list)
            combo.clearLoadSelectionSeed()
            combo.isEnabled = true
            applied = update.succeeded
        } finally {
            // A successful discovery that could not be applied (not displayable, or superseded)
            // must not be reported as a successful UI load: callers use this to reset retry state.
            finishUiLoad(applied)
        }
    }

    fun finish(outcome: ComboLoadOutcome?) {
        if (!finished.compareAndSet(false, true)) return
        try {
            scheduleUi { refreshUi(outcome) }
        } catch (e: Exception) {
            // The schedule itself failed (application shutting down), so refreshUi never ran
            // and its finally never signalled the end. Signal it off the EDT via the fallback.
            log.logFailure("$logPrefix UI update failed for ${target.dir.name}", e)
            endLoad(false)
        }
    }

    val handle = branchLoads.launchWorkflow { client ->
        val outcome = try {
            load(client)
        } catch (e: CancellationException) {
            finish(null)
            throw e
        } catch (e: OperationCancelledException) {
            finish(null)
            throw CancellationException("branch load cancelled").apply { initCause(e) }
        }
        finish(outcome)
    }
    handle.invokeOnCompletion { failure ->
        if (failure != null && failure !is CancellationException) {
            log.logFailure("$logPrefix failed for ${target.dir.name}", failure)
        }
        finish(null)
    }
    combo.putClientProperty(KEY_BRANCH_LOAD, handle)
    return handle
}

/** Cancels the active branch discovery associated with [combo], if any. */
internal fun cancelComboBranchLoad(combo: JComboBox<String>): Boolean {
    val handle = combo.getClientProperty(KEY_BRANCH_LOAD) as? BranchLoadHandle ?: return false
    if (!handle.isActive) return false
    handle.cancel()
    return true
}
