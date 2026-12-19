package com.submodule.branchswitcher.ui

import com.submodule.branchswitcher.git.GitFailureKind
import com.submodule.branchswitcher.git.GitQueryException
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

/**
 * Shared async branch loader used by both [PresetEditor] and [SubmoduleRowManager].
 * Sets the combo to its loading state, runs discovery through [branchLoads], then
 * restores the full list and current selection on the UI thread. The per-row discovery
 * inputs (directory, seed branch, submodule) travel in [target].
 */
@Suppress("TooGenericExceptionCaught") // async-boundary failures are recorded, never thrown
internal fun loadComboBranches(
    combo: JComboBox<String>,
    target: ComboBranchTarget,
    branchLoads: BranchLoadCoordinator,
    log: AppLogger,
    onLoadStart: () -> Unit,
    onLoadEnd: (succeeded: Boolean, superseded: Boolean) -> Unit,
    scheduleUi: ((() -> Unit) -> Unit) = edtSchedule,
    cache: RemoteBranchCache? = null,
): BranchLoadHandle {
    val previousLoad = combo.getClientProperty(KEY_BRANCH_LOAD) as? BranchLoadHandle
    val loadToken = Any()
    combo.putClientProperty(KEY_BRANCH_LOAD_TOKEN, loadToken)
    previousLoad?.cancel()
    onLoadStart()
    // Remember what this load displaces before blanking the combo: a cancellation (collapse,
    // dispose, supersede) leaves the placeholder behind, and every draft read after that must
    // still see the branch the user had rather than "Loading...".
    combo.seedLoadSelection(comboBranchSelection(combo).orEmpty())
    combo.model = DefaultComboBoxModel(arrayOf(LOADING_BRANCH))
    combo.selectedItem = LOADING_BRANCH
    combo.isEnabled = false
    val completionScheduled = AtomicBoolean(false)
    val loadEnded = AtomicBoolean(false)

    fun endLoad(succeeded: Boolean) {
        if (loadEnded.compareAndSet(false, true)) {
            // Always signal the lifecycle end (balances onLoadStart for the caller's
            // in-flight counter). The caller separately decides whether a superseded
            // load (a newer load replaced this combo's token) may touch retry state.
            // Inline is safe here: every caller but finish()'s catch is already inside
            // updateUi, which scheduleUi ran on the EDT.
            val superseded = combo.getClientProperty(KEY_BRANCH_LOAD_TOKEN) !== loadToken
            onLoadEnd(succeeded, superseded)
        }
    }

    fun finish(loadResult: BranchComboLoadResult?) {
        if (!completionScheduled.compareAndSet(false, true)) return
        var uiApplied = false
        val updateUi: () -> Unit = updateUi@{
            try {
                if (combo.getClientProperty(KEY_BRANCH_LOAD_TOKEN) !== loadToken) return@updateUi
                if (!combo.isDisplayable) return@updateUi
                val result = loadResult ?: BranchComboLoadResult(target.current, emptyList())
                val list = mergeBranchChoices(result.selectedBranch, result.branches)
                combo.model = DefaultComboBoxModel(list.toTypedArray())
                combo.selectedItem = result.selectedBranch
                setComboOfferedBranches(combo, list)
                combo.clearLoadSelectionSeed()
                combo.isEnabled = true
                uiApplied = true
            } finally {
                // A successful discovery that could not be applied to the combo (not
                // displayable, or superseded) must not be reported as a successful UI load:
                // callers use this flag to decide whether the row is ready for retry.
                endLoad(uiApplied && (loadResult?.succeeded ?: false))
            }
        }
        try {
            scheduleUi(updateUi)
        } catch (e: Exception) {
            // The schedule itself failed (the application is shutting down), so updateUi
            // never ran and its finally never signalled the end. Signal it here instead --
            // off the EDT, so it must not run on this thread.
            deliverOnEdt(scheduleUi) { endLoad(false) }
            log.logFailure("loadBranches UI update failed for ${target.dir.name}", e)
        }
    }

    val handle = branchLoads.launch { client ->
        val loadResult = try {
            discoverBranchChoices(client, target, log, cache)
        } catch (e: CancellationException) {
            // A cancelled discovery leaves no UI to apply; end the lifecycle without
            // touching the combo. A superseded token still balances the load counter.
            finish(null)
            throw e
        }
        finish(loadResult)
    }
    handle.invokeOnCompletion { failure ->
        if (failure != null && failure !is CancellationException) {
            log.logFailure("loadBranches failed for ${target.dir.name}", failure)
        }
        finish(null)
    }
    combo.putClientProperty(KEY_BRANCH_LOAD, handle)
    return handle
}

/**
 * Refreshes one submodule row's branch combo by fetching the repository (when checked out)
 * and relisting. Unlike [loadComboBranches], a failed fetch never blanks the combo: the
 * previous list and selection are restored. Shares the [KEY_BRANCH_LOAD] slot so a refresh
 * and a normal discovery supersede each other. All UI work and the load-lifecycle callback
 * are routed through [scheduleUi] onto the EDT, so a successful refresh cannot be
 * overwritten by a stale restore from the completion handler.
 *
 * The refresh unions fresh `ls-remote` heads ([submodule.gitRoot] + [SubmoduleSource.url])
 * with the relisted local branches, so an uninitialized submodule (no local `.git`) still
 * lists its remote branches without fetching.
 */
@Suppress("CyclomaticComplexMethod", "ThrowsCount", "TooGenericExceptionCaught")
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
): BranchLoadHandle {
    val previousList = comboOfferedBranches(combo)
    // Via the accessor, not `selectedItem`: if another load is already in flight the raw read
    // yields "Loading...", and a failed refresh would then restore that placeholder as the
    // branch. The accessor also keeps a branch the user typed but has not committed.
    val previousSelected = comboBranchSelection(combo) ?: current
    cancelComboBranchLoad(combo)
    val loadToken = Any()
    combo.putClientProperty(KEY_BRANCH_LOAD_TOKEN, loadToken)
    onLoadStart()
    combo.seedLoadSelection(comboBranchSelection(combo) ?: previousSelected)
    combo.model = DefaultComboBoxModel(arrayOf(LOADING_BRANCH))
    combo.selectedItem = LOADING_BRANCH
    combo.isEnabled = false
    val loadEnded = AtomicBoolean(false)

    fun schedule(ui: () -> Unit): Boolean {
        try {
            scheduleUi(ui)
            return true
        } catch (e: Exception) {
            log.logFailure("refresh branch UI update failed for ${dir.name}", e)
            return false
        }
    }

    fun endLoad(succeeded: Boolean) {
        if (loadEnded.compareAndSet(false, true)) {
            val superseded = combo.getClientProperty(KEY_BRANCH_LOAD_TOKEN) !== loadToken
            // Posted, unlike loadComboBranches' inline call: this one also runs from the
            // job's completion handler, which is off the EDT. deliverOnEdt rather than
            // schedule(), which only logs when the UI queue is gone -- a dropped end signal
            // leaves the caller's in-flight count permanently raised.
            deliverOnEdt(scheduleUi) { onLoadEnd(succeeded, superseded) }
        }
    }

    fun applyList(branches: List<String>, selected: String): Boolean {
        if (combo.getClientProperty(KEY_BRANCH_LOAD_TOKEN) !== loadToken) return false
        if (!combo.isDisplayable) return false
        val list = mergeBranchChoices(selected, branches)
        combo.model = DefaultComboBoxModel(list.toTypedArray())
        combo.selectedItem = selected
        setComboOfferedBranches(combo, list)
        combo.clearLoadSelectionSeed()
        combo.isEnabled = true
        return true
    }

    fun restorePrevious() {
        applyList(previousList, previousSelected)
    }

    // Fetch only when checked out, then union local refs with fresh ls-remote heads (an
    // uninitialized submodule is remote-only).
    val successDeliveryQueued = AtomicBoolean(false)
    val handle = branchLoads.launchWorkflow { client ->
        val branches = try {
            // A fetch failure on the row must keep the previous list: relisting would risk
            // blanking the row, and the user sees the failure directly on that row.
            refreshSubmoduleUnion(client, dir, submodule, cache, log, continueOnFetchFailure = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OperationCancelledException) {
            throw CancellationException("submodule refresh cancelled").apply { initCause(e) }
        } catch (e: GitQueryException) {
            if (e.result.failureKind == GitFailureKind.CANCELLED) {
                throw CancellationException("submodule refresh cancelled").apply { initCause(e) }
            }
            log.logFailure("refresh branches failed for ${dir.name}", e)
            schedule { restorePrevious() }
            endLoad(succeeded = false)
            return@launchWorkflow
        } catch (e: Exception) {
            log.logFailure("refresh branches failed for ${dir.name}", e)
            schedule { restorePrevious() }
            endLoad(succeeded = false)
            return@launchWorkflow
        }
        if (branches != null) {
            val scheduled = schedule {
                // Report success only after the list actually reached the combo. The UI
                // scheduler may legitimately decline (disposed/not displayable); the caller
                // then needs to treat the row as retryable rather than ready.
                endLoad(succeeded = applyList(branches, current))
            }
            if (scheduled) {
                // The queued runnable owns the success/failure verdict; the completion
                // handler below must not balance the lifecycle early with false.
                successDeliveryQueued.set(true)
            } else {
                endLoad(succeeded = false)
            }
        } else {
            schedule { restorePrevious() }
            endLoad(succeeded = false)
        }
    }
    handle.invokeOnCompletion { failure ->
        if (failure != null && failure !is CancellationException) {
            log.logFailure("refresh branches failed for ${dir.name}", failure)
        }
        // Cancel / close can fire without an onResult; balance the lifecycle only.
        if (!successDeliveryQueued.get()) endLoad(succeeded = false)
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
