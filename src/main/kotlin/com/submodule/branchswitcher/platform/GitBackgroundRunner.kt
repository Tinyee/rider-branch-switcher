package com.submodule.branchswitcher.platform

import com.intellij.openapi.project.Project
import com.submodule.branchswitcher.TaskBridge
import com.submodule.branchswitcher.isOperationCancellation
import com.submodule.branchswitcher.git.GitOperationProvider
import com.submodule.branchswitcher.git.GitOperationSession
import com.submodule.branchswitcher.operation.GitOperationResult
import com.submodule.branchswitcher.operation.GitOperationRunner
import com.submodule.branchswitcher.operation.OperationProgress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Completion value kept distinct from "not completed yet", including for nullable T. */
private data class CompletedValue<T>(val value: T)

/** Combines task completion and cancellation callbacks, preserving a value completed under cancel. */
internal class GitTaskOutcome<T> {
    private val completed = AtomicReference<CompletedValue<T>?>(null)
    private val cancelled = AtomicBoolean(false)

    fun recordCompletion(value: T) {
        completed.set(CompletedValue(value))
    }

    fun recordCancellation() {
        cancelled.set(true)
    }

    fun result(): GitOperationResult<T> {
        val completion = completed.get()
        return when {
            cancelled.get() -> GitOperationResult.Cancelled(completion?.value)
            completion != null -> GitOperationResult.Completed(completion.value)
            else -> GitOperationResult.Cancelled()
        }
    }
}

/**
 * Runs one IntelliJ background task against an isolated Git operation session.
 *
 * This class is the single owner of open, cancel, exception conversion, and
 * close. Callers provide business work only and must not close the session.
 */
class GitBackgroundRunner(
    private val project: Project,
    private val git: GitOperationProvider,
    private val taskRunner: TaskBridge.TaskRunner = TaskBridge.TaskRunner.DEFAULT,
) : GitOperationRunner {
    override fun openOperation(): GitOperationSession = git.openOperation()

    private companion object {
        private val LOG = com.intellij.openapi.diagnostic.Logger.getInstance("SubmoduleBranchSwitcher")
    }

    /**
     * Executes [block] once and closes its Git session on every outcome.
     */
    @Suppress("TooGenericExceptionCaught")
    override suspend fun <T> run(
        title: String,
        block: (OperationProgress, GitOperationSession) -> T,
    ): GitOperationResult<T> {
        val operation = try {
            openOperation()
        } catch (e: RuntimeException) {
            return if (e.isOperationCancellation()) GitOperationResult.Cancelled() else GitOperationResult.Failed(e)
        }
        val outcome = GitTaskOutcome<T>()
        return try {
            TaskBridge.runBackground(
                taskRunner,
                project,
                title,
                true,
                block = { indicator ->
                    outcome.recordCompletion(block(ProgressIndicatorHandle(indicator), operation))
                },
                onCancel = {
                    outcome.recordCancellation()
                    operation.cancel()
                },
                onFinished = null,
            )
            outcome.result()
        } catch (e: RuntimeException) {
            if (e.isOperationCancellation()) {
                outcome.recordCancellation()
                return outcome.result()
            }
            // The block may have completed and recorded its value before the task
            // infrastructure threw (e.g. a rejected background task). Discarding that
            // value as Failed would drop a recorded checkpoint and orphan any stashes
            // the switch already created. Prefer the recorded outcome; only report
            // Failed when no value was ever completed.
            when (val recorded = outcome.result()) {
                is GitOperationResult.Completed -> {
                    // The work finished but the task infrastructure still threw; keep
                    // the completed value (dropping it would orphan stashes) and log the
                    // anomaly so the diagnostic is not a silent blind spot.
                    LOG.warn(
                        "git operation reported a runtime failure after its work completed; " +
                            "using the completed result: ${e.javaClass.simpleName}: ${e.message}",
                    )
                    recorded
                }
                is GitOperationResult.Cancelled ->
                    if (recorded.value != null) {
                        LOG.warn(
                            "git operation reported a runtime failure after its work completed " +
                                "under cancellation; using the completed result: " +
                                "${e.javaClass.simpleName}: ${e.message}",
                        )
                        recorded
                    } else {
                        GitOperationResult.Failed(e)
                    }
                // result() never produces Failed; present only for exhaustiveness.
                is GitOperationResult.Failed -> GitOperationResult.Failed(e)
            }
        } finally {
            // Cancellation stops the process; close releases ownership of the
            // whole session. Both actions remain idempotent and independently required.
            operation.close()
        }
    }
}
