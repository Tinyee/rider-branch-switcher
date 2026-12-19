package com.submodule.branchswitcher.switch

import com.submodule.branchswitcher.git.GitClient
import com.submodule.branchswitcher.git.GitResult
import com.submodule.branchswitcher.log.createStringAppender
import com.submodule.branchswitcher.model.DirtyAction
import com.submodule.branchswitcher.model.Preset
import com.submodule.branchswitcher.model.SwitchOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SwitchIndeterminateWriteTest : SwitchExecutorTestBase() {

    private fun context(
        git: GitClient = fakeGit,
        options: SwitchOptions = SwitchOptions(DirtyAction.Stash, pull = false, fetchFirst = false),
        preset: Preset = Preset("test", "dev"),
    ): SwitchContext = SwitchContext(
        projectRoot,
        preset,
        options,
        git,
        createStringAppender { log += it },
        operationId = "test-op",
    )

    @Test
    fun `timed out checkout is an indeterminate write that requires recovery`() {
        val timedOutGit = object : GitClient by fakeGit {
            override fun checkoutExisting(workDir: File, branch: String): GitResult =
                GitResult("checkout", -1, "", "timeout after 30s")
        }

        val execution = CheckoutStep().execute(context(git = timedOutGit), SwitchState())

        val result = execution.result as StepResult.Indeterminate
        assertFalse("a timeout is not a user cancellation", result.cancelled)
        assertEquals(OperationIssueCode.CHECKOUT_FAILED, result.issues.single().code)
        assertFalse(execution.state.checkoutSucceeded("."))
    }

    @Test
    fun `cancelled checkout is an indeterminate cancellation for recovery`() {
        val cancelledGit = object : GitClient by fakeGit {
            override fun checkoutExisting(workDir: File, branch: String): GitResult =
                GitResult("checkout", -1, "", "cancelled")
        }

        val result = CheckoutStep().execute(context(git = cancelledGit), SwitchState())
            .result as StepResult.Indeterminate

        assertTrue("a cancelled checkout must retain cancellation semantics", result.cancelled)
    }

    @Test
    fun `pull timeout is indeterminate instead of a normal partial failure`() {
        val timedOutGit = object : GitClient by fakeGit {
            override fun currentBranch(workDir: File): String? = "dev"
            override fun pullFf(workDir: File, branch: String): GitResult =
                GitResult("pull", -1, "", "timeout after 30s")
        }
        val options = SwitchOptions(DirtyAction.Stash, pull = true)
        val state = SwitchState().withSuccessfulCheckout(".")

        val result = PullStep().execute(context(timedOutGit, options), state)
            .result as StepResult.Indeterminate

        assertFalse(result.cancelled)
        assertEquals(OperationIssueCode.PULL_FAILED, result.issues.single().code)
    }

    @Test
    fun `timed out submodule pull is indeterminate and retains its WIP stash`() {
        projectRoot.resolve("SubA").toFile().mkdirs()
        var pullCalls = 0
        val timedOutGit = object : GitClient by fakeGit {
            override fun isGitRepo(workDir: File): Boolean = true
            override fun pullFf(workDir: File, branch: String): GitResult {
                pullCalls++
                return GitResult("pull", -1, "", "timeout after 30s")
            }
        }
        val options = SwitchOptions(DirtyAction.Stash, pull = true)
        val preset = Preset("test", "dev", mapOf("SubA" to "dev"))
        val state = SwitchState()
            .withSuccessfulCheckout(".")
            .withTrackedStash(
                "SubA",
                StashPurpose.WIP_RESTORE_AFTER_SWITCH,
                "before -> dev",
                "stash-oid",
            )

        val execution = SubmoduleTreeStep().execute(context(timedOutGit, options, preset), state)

        val result = execution.result as StepResult.Indeterminate
        assertFalse("a submodule pull timeout is not a user cancellation", result.cancelled)
        assertEquals(listOf("SubA" to OperationIssueCode.PULL_FAILED), result.issues.map { it.repositoryPath to it.code })
        assertEquals(1, pullCalls)
        assertEquals(listOf("SubA"), execution.state.stashesSnapshot().map { it.repositoryPath })
        assertFalse(execution.state.stashesSnapshot().single().restoreAttempted)
    }
}
