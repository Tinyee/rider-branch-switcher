package com.submodule.branchswitcher.switch

import com.submodule.branchswitcher.git.GitFailureKind
import com.submodule.branchswitcher.git.GitResult
import com.submodule.branchswitcher.git.isIndeterminateWrite
import com.submodule.branchswitcher.model.RepoTarget
import java.io.File

/** Selects a local or remote branch and records the completed checkout. */
internal object BranchCheckout {
    data class Result(
        val state: SwitchState,
        val succeeded: Boolean,
        val issues: List<OperationIssue> = emptyList(),
        /** Set only when a checkout command ran and failed, so retry/recovery can classify it. */
        val checkoutFailure: GitResult? = null,
    ) {
        /** Failure kind when checkout was terminated after Git started and may have changed the repo. */
        val terminatedWrite: GitFailureKind?
            get() = checkoutFailure?.failureKind?.takeIf { it.isIndeterminateWrite }
    }

    fun execute(
        context: SwitchContext,
        target: RepoTarget,
        directory: File,
        state: SwitchState,
    ): Result {
        val first = executeOnce(context, target, directory, state)
        val failure = first.checkoutFailure
        if (first.succeeded || failure == null || failure.failureKind != GitFailureKind.GIT_FAILED) {
            return first
        }
        val approved = context.approvedCollisionDiscards[target.path].orEmpty()
        if (approved.isEmpty()) return first
        // A collision file may regenerate between the pre-stash step and the checkout (e.g.
        // Unity re-emits a .meta). Only a path that is STILL an untracked collision warrants
        // isolating it (round+1) and retrying once.
        val stillColliding = approvedCollisionPaths(context, target, directory)
        if (stillColliding.isEmpty()) return first
        context.log.warn("[retry] untracked collision, isolating approved files - ${directory.path}")
        return when (val stash = stashApprovedCollisions(
            context, target, directory, first.state, OperationStage.CHECKOUT,
        )) {
            is ApprovedStashOutcome.Blocked -> {
                // The regenerated collision could not be isolated, so a second checkout would
                // fail identically; report the isolation failure instead of discarding the
                // first checkout's diagnostic in a doomed retry.
                context.log.warn("[retry] ${target.path}: ${stash.issue.diagnostic}")
                first.copy(issues = first.issues + stash.issue)
            }
            is ApprovedStashOutcome.Proceed ->
                executeOnce(context, target, directory, stash.state)
        }
    }

    private fun executeOnce(
        context: SwitchContext,
        target: RepoTarget,
        directory: File,
        state: SwitchState,
    ): Result {
        val outcome = RepositoryCheckout(context.git, context.log).checkout(directory, target.branch)
        when (outcome) {
            is RepositoryCheckoutOutcome.BranchMissing ->
                // A missing target branch must not leave a stash created earlier in the
                // switch hidden from the user: returning a failed checkout keeps state
                // unchanged, so the stash stays tracked. SwitchExecutor restores it at
                // the end of a partial pipeline, or SwitchRunner's recovery applies it
                // after rolling the repositories back.
                return branchMissingFailure(context, target, directory, state)
            is RepositoryCheckoutOutcome.AlreadyOnTarget ->
                context.log.info("already on '${target.branch}', skipping checkout")
            is RepositoryCheckoutOutcome.CheckedOut -> if (!outcome.result.ok) {
                context.log.warn("[fail] checkout - ${directory.path}: ${outcome.result.diagnostic()}")
                return Result(
                    state,
                    succeeded = false,
                    issues = listOf(
                        OperationIssue(
                            stage = OperationStage.CHECKOUT,
                            code = OperationIssueCode.CHECKOUT_FAILED,
                            repositoryPath = target.path,
                            diagnostic = outcome.result.diagnostic(),
                        ),
                    ),
                    checkoutFailure = outcome.result,
                )
            }
        }
        context.log.info("checkout ok")
        return Result(
            state = state.withSuccessfulCheckout(target.path),
            succeeded = true,
        )
    }

    /** Records the structured failure for a target whose branch exists neither locally nor on origin. */
    private fun branchMissingFailure(
        context: SwitchContext,
        target: RepoTarget,
        directory: File,
        state: SwitchState,
    ): Result {
        context.log.warn("[fail] branch '${target.branch}' not found locally or on origin - ${directory.path}")
        return Result(state, succeeded = false, issues = listOf(branchMissingIssue(target.path)))
    }

    private fun branchMissingIssue(path: String) = OperationIssue(
        stage = OperationStage.CHECKOUT,
        code = OperationIssueCode.BRANCH_NOT_FOUND,
        repositoryPath = path,
    )
}
