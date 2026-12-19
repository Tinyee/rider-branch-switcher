package com.submodule.branchswitcher.ui

import com.submodule.branchswitcher.git.GitFailureKind
import com.submodule.branchswitcher.git.GitQueryException
import com.submodule.branchswitcher.git.GitWorkflowClient
import com.submodule.branchswitcher.git.PresetDiscoveryGitClient
import com.submodule.branchswitcher.log.AppLogger
import com.submodule.branchswitcher.log.logFailure
import com.submodule.branchswitcher.switch.OperationCancelledException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/**
 * A submodule row's discovery inputs: the superproject root ([gitRoot], where
 * `git ls-remote` runs), the submodule [path], and its registered URL from `.gitmodules`
 * (null when unregistered or when `.gitmodules` omits a URL).
 */
internal data class SubmoduleSource(
    val gitRoot: File,
    val path: String,
    val url: String?,
)

/**
 * Immutable discovery inputs for one branch combo. [dir] is the repository whose local
 * branches are listed (a submodule row's own directory, or the main repository's root),
 * [current] seeds the selection, and [submodule] (null for the main-repo row) adds the
 * submodule's remote heads via its registered URL. [discoverCurrent] and [loadChoices]
 * tune the ordinary discovery pass only.
 */
internal data class ComboBranchTarget(
    val dir: File,
    val current: String,
    val discoverCurrent: Boolean = false,
    val loadChoices: Boolean = true,
    val submodule: SubmoduleSource? = null,
)

/**
 * Fetches (when checked out) and re-lists one submodule's fresh branch union.
 *
 * A checked-out submodule (`.git` present) is fetched first. With [continueOnFetchFailure]
 * false a failed fetch returns null so the caller restores the previous list (the single-row
 * refresh never blanks a row); with it true the failure is logged as a warning and the relist
 * continues (the global refresh-all pass wants one offline submodule not to abort the sweep).
 * Either way a registered URL is re-listed fresh via `ls-remote` (cache invalidated first)
 * and unioned with the relisted local branches. Returns the deduplicated union, or null when
 * neither listing produced branches; cancellation propagates as [CancellationException].
 */
@Suppress("TooGenericExceptionCaught", "ThrowsCount") // a fetch failure degrades to WARN (or an early null), never throws
internal suspend fun refreshSubmoduleUnion(
    client: GitWorkflowClient,
    dir: File,
    submodule: SubmoduleSource,
    cache: RemoteBranchCache?,
    log: AppLogger,
    continueOnFetchFailure: Boolean,
): List<String>? {
    val git = File(dir, ".git").exists()
    if (git) {
        // A fetch failure is reported one way regardless of whether it surfaced as a non-ok
        // result or a thrown exception: a WARN ("refresh warn") when the sweep continues past
        // it, a failure line otherwise; the single-row refresh then abandons (returns null).
        fun reportFetchFailure(details: () -> String) {
            if (continueOnFetchFailure) {
                log.warn("refresh warn: ${dir.name}: ${details()}")
            } else {
                log.warn("refresh branches failed for ${dir.name}: ${details()}")
            }
        }
        try {
            val fetched = client.fetch(dir)
            if (!fetched.ok) {
                reportFetchFailure { fetched.diagnostic() }
                if (!continueOnFetchFailure) return null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OperationCancelledException) {
            throw e
        } catch (e: Exception) {
            reportFetchFailure { e.message ?: e.javaClass.simpleName }
            if (!continueOnFetchFailure) return null
        }
    }
    return listSubmoduleUnion(client, dir, submodule, cache, log)
}

/**
 * Re-lists a submodule's local branches and fresh `ls-remote` heads (cache invalidated
 * first), returning their deduplicated, sorted union, or null when neither listing produced
 * branches. Does not fetch; cancellation propagates as [CancellationException].
 */
@Suppress("TooGenericExceptionCaught", "ThrowsCount") // ls-remote / listAllBranches failures degrade to empty, never blank
private suspend fun listSubmoduleUnion(
    client: GitWorkflowClient,
    dir: File,
    submodule: SubmoduleSource,
    cache: RemoteBranchCache?,
    log: AppLogger,
): List<String>? {
    val git = File(dir, ".git").exists()

    var remote = emptyList<String>()
    var remoteOk = false
    val url = submodule.url
    if (url != null) {
        cache?.invalidate(url)
        try {
            remote = client.listRemoteHeads(submodule.gitRoot, url)
            remoteOk = true
            cache?.put(url, remote)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OperationCancelledException) {
            throw e
        } catch (e: GitQueryException) {
            if (e.result.failureKind == GitFailureKind.CANCELLED) throw e
            log.warn("ls-remote failed for ${submodule.path}", e)
        } catch (e: Exception) {
            log.warn("ls-remote failed for ${submodule.path}", e)
        }
    }

    var local = emptyList<String>()
    var localOk = false
    if (git) {
        try {
            local = client.listAllBranches(dir)
            localOk = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: OperationCancelledException) {
            throw e
        } catch (e: GitQueryException) {
            if (e.result.failureKind == GitFailureKind.CANCELLED) throw e
            log.warn("list branches failed for ${dir.name}", e)
        } catch (e: Exception) {
            log.warn("list branches failed for ${dir.name}", e)
        }
    }

    return if (localOk || remoteOk) dedupSortedUnion(local, remote) else null
}

/**
 * Reads the current branch and branch list for one combo in the background.
 * A [CancellationException] (coroutine cancel or a CANCELLED Git query) propagates so
 * the caller ends the lifecycle without applying any UI; any other query failure
 * degrades to a non-succeeded result the caller may use to reset retry state.
 */
@Suppress("TooGenericExceptionCaught", "ThrowsCount") // Git query adapters vary; each cancellation type propagates via its own explicit catch
internal suspend fun discoverBranchChoices(
    client: PresetDiscoveryGitClient,
    target: ComboBranchTarget,
    log: AppLogger,
    cache: RemoteBranchCache? = null,
): BranchComboLoadResult {
    return try {
        // A submodule row is "git" only when it is checked out (a `.git` entry exists); an
        // uninitialized submodule still has remote heads via its registered URL. The main-repo
        // row keeps the original `dir.exists()` gate and never reaches the remote path.
        val git = if (target.submodule == null) target.dir.exists() else File(target.dir, ".git").exists()
        val selectedBranch = if (target.discoverCurrent && git) {
            client.currentBranch(target.dir).orEmpty()
        } else {
            target.current
        }
        currentCoroutineContext().ensureActive()
        val local = if (target.loadChoices && git) {
            client.listAllBranches(target.dir)
        } else {
            emptyList()
        }
        currentCoroutineContext().ensureActive()
        val remote = discoverRemoteHeads(client, target.submodule, cache, log)
        // The main-repo row keeps its raw (already sorted) local list unchanged; only a
        // submodule row unions local refs with ls-remote heads and re-sorts the union.
        val branches = if (target.submodule == null) local else dedupSortedUnion(local, remote)
        BranchComboLoadResult(selectedBranch, branches)
    } catch (e: CancellationException) {
        throw e
    } catch (e: OperationCancelledException) {
        // A cancelled Git read surfaces as OperationCancelledException (not the JDK type);
        // the enclosing launch only treats a coroutine CancellationException as a cancel, so
        // convert here (carrying the cause) rather than letting a custom exception be
        // recorded as a load failure by the completion handler.
        throw CancellationException("branch discovery cancelled").apply { initCause(e) }
    } catch (e: GitQueryException) {
        if (e.result.failureKind == GitFailureKind.CANCELLED) {
            throw CancellationException("branch discovery cancelled").apply { initCause(e) }
        }
        log.warn("loadBranches failed for ${target.dir.name}", e)
        BranchComboLoadResult(target.current, emptyList(), succeeded = false)
    } catch (e: Exception) {
        log.logFailure("loadBranches failed for ${target.dir.name}", e)
        BranchComboLoadResult(target.current, emptyList(), succeeded = false)
    }
}

/**
 * Resolves a submodule row's remote heads via its registered URL. A cached hit returns
 * without running `git`; on a miss the result is cached. Any non-cancellation failure
 * degrades to an empty list (local branches survive; the row never blanks) and logs a WARN,
 * while cancellation propagates so the caller ends the lifecycle without applying UI.
 */
@Suppress("TooGenericExceptionCaught", "ThrowsCount") // remote-heads failures degrade to local-only; each cancellation type propagates via its own explicit catch
private suspend fun discoverRemoteHeads(
    client: PresetDiscoveryGitClient,
    submodule: SubmoduleSource?,
    cache: RemoteBranchCache?,
    log: AppLogger,
): List<String> {
    if (submodule == null) return emptyList()
    val url = submodule.url ?: return emptyList()
    cache?.get(url)?.let { return it }
    return try {
        client.listRemoteHeads(submodule.gitRoot, url).also { cache?.put(url, it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: OperationCancelledException) {
        throw e
    } catch (e: GitQueryException) {
        if (e.result.failureKind == GitFailureKind.CANCELLED) throw e
        log.warn("ls-remote failed for ${submodule.path}", e)
        emptyList()
    } catch (e: Exception) {
        log.warn("ls-remote failed for ${submodule.path}", e)
        emptyList()
    }
}

/** Deduplicates and sorts the union of local and remote branch names. */
private fun dedupSortedUnion(local: List<String>, remote: List<String>): List<String> =
    (local + remote).distinct().sorted()

internal data class BranchComboLoadResult(
    val selectedBranch: String,
    val branches: List<String>,
    /** False when discovery failed or was superseded; callers may reset retry state. */
    val succeeded: Boolean = true,
)
