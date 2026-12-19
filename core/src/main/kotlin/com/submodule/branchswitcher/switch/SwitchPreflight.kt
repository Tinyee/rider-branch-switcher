package com.submodule.branchswitcher.switch

import com.submodule.branchswitcher.git.SwitchPreflightGitClient
import com.submodule.branchswitcher.git.GitRepositoryInspection
import com.submodule.branchswitcher.model.PreflightRow
import com.submodule.branchswitcher.model.Preset
import com.submodule.branchswitcher.model.RepoTarget
import java.io.File
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pre-switch inspection: probes all repos in a preset and returns a [PreflightRow] per target.
 * Pure-JVM: no IntelliJ Platform dependencies. Cancellation via [OperationControl],
 * progress display via [onProgress] callback, error labels via [probeErrorSuffix].
 *
 * Repository probes are independent reads, so they run on a bounded worker pool while
 * returned rows keep the preset's target order. Callbacks run on the calling thread in
 * probe completion order. The Git process pool still enforces its own global concurrency
 * cap; [maxConcurrency] bounds how many probes this inspection has in flight at once.
 */
class SwitchPreflight(
    private val git: SwitchPreflightGitClient,
    private val probeErrorSuffix: String = "[probe error]",
    private val maxConcurrency: Int = DEFAULT_PREFLIGHT_CONCURRENCY,
    private val onProbeFailure: (path: String, error: Exception) -> Unit = { _, _ -> },
) {
    private data class ProbeOutcome(
        val row: PreflightRow,
        val error: Exception? = null,
    )

    private data class IndexedOutcome(
        val index: Int,
        val targetPath: String,
        val outcome: ProbeOutcome,
    )

    /**
     * Iterates all targets in [preset], probing each for current branch, dirty status,
     * and whether the target branch exists locally or on origin. Returns rows in target
     * order regardless of probe completion order. [onProgress] and [onProbeFailure] run
     * on the calling thread in probe completion order; progress receives the number of
     * probes completed so far.
     */
    fun probe(
        projectRoot: Path,
        preset: Preset,
        operationControl: OperationControl? = null,
        onProgress: ((index: Int, total: Int, label: String) -> Unit)? = null,
    ): List<PreflightRow> {
        val targets = preset.targets()
        if (targets.isEmpty()) return emptyList()
        val parallelism = maxConcurrency.coerceAtLeast(1).coerceAtMost(targets.size)
        return if (parallelism == 1) {
            probeSequential(projectRoot, targets, operationControl, onProgress)
        } else {
            probeParallel(projectRoot, targets, operationControl, onProgress, parallelism)
        }
    }

    private fun probeSequential(
        projectRoot: Path,
        targets: List<RepoTarget>,
        operationControl: OperationControl?,
        onProgress: ((index: Int, total: Int, label: String) -> Unit)?,
    ): List<PreflightRow> {
        val total = targets.size
        return targets.mapIndexed { index, target ->
            operationControl?.checkCancelled()
            onProgress?.invoke(index, total, displayLabel(projectRoot, target.path))
            val outcome = probeOne(projectRoot, target)
            outcome.error?.let { onProbeFailure(target.path, it) }
            outcome.row
        }
    }

    private fun probeParallel(
        projectRoot: Path,
        targets: List<RepoTarget>,
        operationControl: OperationControl?,
        onProgress: ((index: Int, total: Int, label: String) -> Unit)?,
        parallelism: Int,
    ): List<PreflightRow> {
        val total = targets.size
        val rows = arrayOfNulls<PreflightRow>(total)
        val executor = Executors.newFixedThreadPool(parallelism) { runnable ->
            Thread(runnable, "branch-switcher-preflight-${THREAD_NUMBER.incrementAndGet()}").apply {
                isDaemon = true
            }
        }
        val completion = ExecutorCompletionService<IndexedOutcome>(executor)
        val futures = ArrayList<Future<*>>(total)
        try {
            targets.forEachIndexed { index, target ->
                futures += completion.submit {
                    operationControl?.checkCancelled()
                    val outcome = probeOne(projectRoot, target)
                    IndexedOutcome(index, target.path, outcome)
                }
            }
            var completed = 0
            while (completed < total) {
                val future = awaitNextCompletion(completion, operationControl)
                val result = try {
                    future.get()
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw OperationCancelledException("preflight interrupted", error)
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                }
                result.outcome.error?.let { onProbeFailure(result.targetPath, it) }
                rows[result.index] = result.outcome.row
                onProgress?.invoke(completed, total, displayLabel(projectRoot, result.targetPath))
                completed++
            }
            return rows.map { it ?: error("missing preflight row") }
        } finally {
            futures.forEach { it.cancel(true) }
            executor.shutdownNow()
        }
    }

    private fun awaitNextCompletion(
        completion: ExecutorCompletionService<IndexedOutcome>,
        operationControl: OperationControl?,
    ): Future<IndexedOutcome> {
        while (true) {
            try {
                operationControl?.checkCancelled()
                val future = if (operationControl == null) {
                    completion.take()
                } else {
                    completion.poll(CANCELLATION_POLL_MILLIS, TimeUnit.MILLISECONDS)
                }
                if (future != null) return future
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw OperationCancelledException("preflight interrupted", error)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // safety probe: isolate per-repo git failures
    private fun probeOne(projectRoot: Path, target: RepoTarget): ProbeOutcome {
        val dir = resolveGitDir(projectRoot, target.path)
        val label = if (target.path == ".") projectRoot.fileName.toString() else shortLabel(target.path)
        if (!dir.exists()) return ProbeOutcome(notGitRepoRow(label, target))
        return try {
            // One inspection code path: an implementation with a single-invocation read
            // (one status + one ref query) avoids a second process per target.
            val inspection = git.inspectPreflight(dir, setOf(target.branch))
            if (!inspection.isGitRepository) {
                return ProbeOutcome(notGitRepoRow(label, target))
            }
            val row = PreflightRow(
                label = label,
                path = target.path,
                target = target.branch,
                exists = true,
                current = inspection.currentBranch,
                dirtyCount = inspection.dirtyFileCount,
                hasLocal = inspection.localBranches.contains(target.branch),
                hasRemote = inspection.remoteBranches.contains(target.branch),
            )
            // Only a repo being switched can collide, and a missing branch never reaches a
            // checkout, so both gates keep the extra queries off the common (clean/on-target)
            // preflight path. A zero dirty count proves there are no untracked files either
            // (status runs with --untracked-files=normal), so clean repos need no collision
            // query at all.
            if (needsCollisionProbe(row, inspection)) {
                ProbeOutcome(row.copy(untrackedCollisions = computeCollisions(dir, target.branch)))
            } else {
                ProbeOutcome(row)
            }
        } catch (e: OperationCancelledException) {
            // A cancelled probe is a user cancel: it must abort the preflight, not degrade
            // to a fail-closed warning row.
            throw e
        } catch (e: Exception) {
            // Fail closed per repo: one flaky git command must not abort the whole preflight.
            // All flags default to blocking/unknown so the user sees this repo as a warning.
            ProbeOutcome(probeErrorRow(label, target, e), e)
        }
    }

    private fun needsCollisionProbe(
        row: PreflightRow,
        inspection: GitRepositoryInspection,
    ): Boolean {
        if (!row.needsSwitch) return false
        if (!row.hasLocal && !row.hasRemote) return false
        return inspection.dirtyFileCount > 0
    }

    /** Untracked ∩ target-branch-tracked = files git checkout would refuse to overwrite. */
    private fun computeCollisions(dir: File, branch: String): Set<String> {
        val untracked = git.untrackedFiles(dir)
        if (untracked.isEmpty()) return emptySet()
        return git.targetBranchMatches(dir, branch, untracked).toSet()
    }

    /** Row for a target that is missing or is not a git repository: absent, every state flag unknown. */
    private fun notGitRepoRow(label: String, target: RepoTarget) = PreflightRow(
        label = label,
        path = target.path,
        target = target.branch,
        exists = false,
        current = null,
        dirtyCount = -1,
        hasLocal = false,
        hasRemote = false,
    )

    /** Fail-closed row for a repo whose probe errored: exists, but every state flag stays unknown. */
    private fun probeErrorRow(label: String, target: RepoTarget, error: Exception) = PreflightRow(
        label = "$label $probeErrorSuffix",
        path = target.path,
        target = target.branch,
        exists = true,
        current = null,
        dirtyCount = -1,
        hasLocal = false,
        hasRemote = false,
        probeError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".take(300),
    )

    private companion object {
        const val DEFAULT_PREFLIGHT_CONCURRENCY = 3
        const val CANCELLATION_POLL_MILLIS = 100L
        val THREAD_NUMBER = AtomicInteger(0)
    }
}

/** Returns the last path segment, stripping trailing `~`. Used for display labels. */
fun shortLabel(path: String): String =
    path.substringAfterLast('/').removeSuffix("~")
