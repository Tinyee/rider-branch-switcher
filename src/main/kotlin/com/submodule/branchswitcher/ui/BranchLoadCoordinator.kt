package com.submodule.branchswitcher.ui

import com.submodule.branchswitcher.git.GitOperationSession
import com.submodule.branchswitcher.git.GitWorkflowClient
import com.submodule.branchswitcher.git.PresetDiscoveryGitClient
import com.submodule.branchswitcher.git.SubmoduleRegistration
import com.submodule.branchswitcher.git.impl.GIT_PROCESS_BACKGROUND_BUDGET
import com.submodule.branchswitcher.log.AppLogger
import com.submodule.branchswitcher.operation.SessionCancelGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Cancels both the coroutine and the Git process owned by one branch discovery. */
internal class BranchLoadHandle(
    private val job: Job,
    private val cancelOperation: () -> Unit,
) {
    val isActive: Boolean get() = job.isActive

    fun cancel() {
        cancelOperation()
        job.cancel()
    }

    fun invokeOnCompletion(handler: (Throwable?) -> Unit) {
        job.invokeOnCompletion(handler)
    }
}

/**
 * Limits concurrent branch discovery across every preset editor in one Tool Window.
 *
 * Branch discovery starts Git processes and drains their output, so expanding a
 * large preset must not create one active process per submodule.
 */
internal class BranchLoadCoordinator(
    private val scope: CoroutineScope,
    private val maxConcurrentLoads: Int = GIT_PROCESS_BACKGROUND_BUDGET,
    private val openOperation: () -> GitOperationSession,
) {
    private val permits = Semaphore(maxConcurrentLoads.coerceAtLeast(1))
    private val activeLoads = ConcurrentLinkedQueue<BranchLoadHandle>()
    private val closed = AtomicBoolean(false)

    fun launch(block: suspend (PresetDiscoveryGitClient) -> Unit): BranchLoadHandle =
        launchInternal { operation -> block(operation) }

    /**
     * Runs one write-capable discovery (e.g. a refresh that fetches) under the same
     * concurrency limit and session lifecycle as [launch], exposing the full
     * [GitWorkflowClient] so callers need no unchecked cast to reach [SwitchGitClient].
     */
    fun launchWorkflow(block: suspend (GitWorkflowClient) -> Unit): BranchLoadHandle =
        launchInternal { operation -> block(operation) }

    /**
     * Runs one read-only discovery query in the background and delivers its result
     * to [onResult]. Shares the same concurrency limit and close-cancellation as
     * branch loads, so a discovery started from an action handler never blocks the
     * EDT and is cancelled when the Tool Window closes.
     */
    @Suppress("TooGenericExceptionCaught") // every probe failure is delivered to the UI callback, never lost
    fun <T> discover(
        block: (PresetDiscoveryGitClient) -> T,
        onResult: (Result<T>) -> Unit,
    ): BranchLoadHandle = launchInternal { operation ->
        try {
            val value = block(operation)
            if (!closed.get()) onResult(Result.success(value))
        } catch (error: CancellationException) {
            // A cancelled discovery is normal coroutine cancellation, not a
            // query failure: deliver nothing and unwind (mirrors launch()).
            throw error
        } catch (error: Exception) {
            if (!closed.get()) onResult(Result.failure(error))
            // JVM Errors (e.g. OutOfMemoryError) are deliberately not caught: they must
            // propagate to the coroutine machinery instead of being delivered as a query failure.
        }
    }

    /**
     * Refreshes every registered submodule in one operation: fetch when checked out, then
     * always re-list fresh `ls-remote` heads (cache invalidated first) and union them with
     * the local branches. Submodules are independent, so up to the coordinator's concurrency
     * limit refresh in parallel using the same shared permits as every other branch load;
     * the outcome still preserves registration order. [onResult] is invoked on the
     * coordinator's background dispatcher with the split outcome; a submodule that lists
     * no branches (neither local nor remote) lands in
     * [SubmoduleRefreshOutcome.failedPaths]. Cancellation propagates.
     */
    @Suppress("TooGenericExceptionCaught") // a non-ok submodule refresh is reported as a result, never thrown
    fun refreshRemoteSubmodules(
        root: File,
        registrations: List<SubmoduleRegistration>,
        cache: RemoteBranchCache,
        log: AppLogger,
        onResult: (Result<SubmoduleRefreshOutcome>) -> Unit,
    ): BranchLoadHandle = launchInternal(holdPermit = false) { operation ->
        try {
            val results = arrayOfNulls<List<String>?>(registrations.size)
            coroutineScope {
                registrations.mapIndexed { index, registration ->
                    async {
                        // Each submodule takes a shared coordinator permit, so a refresh
                        // sweep never exceeds the same load budget as ordinary row loads.
                        permits.withPermit {
                            currentCoroutineContext().ensureActive()
                            results[index] = refreshSubmoduleUnion(
                                operation,
                                File(root, registration.path),
                                SubmoduleSource(root, registration.path, registration.url),
                                cache,
                                log,
                                // A single failure in the sweep must not abort the remaining submodules.
                                continueOnFetchFailure = true,
                                // A cancelled Git read stays a failure result for the sweep so the
                                // caller's in-flight flag is always released by onResult.
                                normalizeCancellation = false,
                            )
                        }
                    }
                }.awaitAll()
            }
            val succeeded = linkedMapOf<String, List<String>>()
            val failedPaths = mutableListOf<String>()
            registrations.forEachIndexed { index, registration ->
                val branches = results[index]
                if (branches == null) failedPaths += registration.path else succeeded[registration.path] = branches
            }
            if (!closed.get()) onResult(Result.success(SubmoduleRefreshOutcome(succeeded, failedPaths)))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (!closed.get()) onResult(Result.failure(error))
        }
    }

    /**
     * Runs one discovery under the shared concurrency limit, attached to a fresh
     * Git operation session that is cancelled when the Tool Window closes. The block
     * executes on the IO dispatcher; a closed coordinator skips execution entirely.
     */
    private fun launchInternal(
        holdPermit: Boolean = true,
        block: suspend (GitWorkflowClient) -> Unit,
    ): BranchLoadHandle {
        val state = SessionCancelGuard()
        val job = scope.launch {
            if (holdPermit) {
                permits.withPermit { runOperation(state, block) }
            } else {
                runOperation(state, block)
            }
        }
        val handle = BranchLoadHandle(job, state::cancel)
        activeLoads.add(handle)
        job.invokeOnCompletion { activeLoads.remove(handle) }
        return handle
    }

    private suspend fun runOperation(
        state: SessionCancelGuard,
        block: suspend (GitWorkflowClient) -> Unit,
    ) {
        if (closed.get()) return
        val operation = openOperation()
        state.attach(operation)
        try {
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.IO) { block(operation) }
        } finally {
            state.detach(operation)
            operation.close()
        }
    }

    /**
     * Cancels every pending and in-flight discovery when the owning Tool Window
     * closes. Without this, branch probes keep running on the project scope and
     * keep their Git processes (and the disposed editor UI) alive until they finish.
     */
    fun close() {
        closed.set(true)
        activeLoads.forEach(BranchLoadHandle::cancel)
        activeLoads.clear()
    }
}

/** Outcome of a sequential refresh pass over several registered submodules. */
internal data class SubmoduleRefreshOutcome(
    /** path → deduplicated union of local and `ls-remote` branch names. */
    val succeeded: Map<String, List<String>>,
    /** paths whose refresh listed no branches (neither local nor remote). */
    val failedPaths: List<String>,
)
