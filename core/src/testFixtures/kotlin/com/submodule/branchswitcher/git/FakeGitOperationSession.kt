package com.submodule.branchswitcher.git

import java.io.File

/**
 * Typed, overridable [GitOperationSession] for tests.
 *
 * Every method is a normal compile-checked override point: tests subclass and override
 * only the behaviour under assertion instead of routing reflection method names.
 * Defaults are inert: reads report no repository state, and write commands report a
 * successful no-op. A test that depends on a particular value must override it, so the
 * dependency is visible to the compiler and the reader.
 */
open class FakeGitOperationSession : GitOperationSession {
    override fun cancel() = Unit

    override fun close() = Unit

    override fun isGitRepo(workDir: File): Boolean = false

    override fun currentBranch(workDir: File): String? = null

    override fun revParseHead(workDir: File): String? = null

    override fun localBranchExists(workDir: File, branch: String): Boolean = false

    override fun remoteBranchExists(workDir: File, branch: String): Boolean = false

    override fun runtimeInfo(workDir: File): GitRuntimeInfo? = null

    override fun repositoryIdentity(workDir: File): RepositoryIdentity? = null

    override fun isDirty(workDir: File): Boolean = false

    override fun dirtyFileCount(workDir: File): Int = 0

    override fun registeredSubmodules(gitRoot: File): List<SubmoduleRegistration> = emptyList()

    override fun listAllBranches(workDir: File): List<String> = emptyList()

    override fun checkoutNewBranch(workDir: File, branch: String): GitResult = ok("checkout -b")

    override fun checkoutExisting(workDir: File, branch: String): GitResult = ok("checkout")

    override fun deleteBranch(workDir: File, branch: String): GitResult = ok("branch -d")

    override fun stash(workDir: File, message: String): GitResult = ok("stash")

    override fun stashPaths(workDir: File, message: String, paths: Collection<String>): GitResult =
        ok("stash paths")

    override fun stashTopOid(workDir: File): String? = null

    override fun stashApply(workDir: File, oid: String): GitResult = ok("stash apply")

    override fun stashDrop(workDir: File, oid: String): GitResult = ok("stash drop")

    override fun fetch(workDir: File): GitResult = ok("fetch")

    override fun resetHard(workDir: File, revision: String): GitResult = ok("reset")

    override fun checkoutFromRemote(workDir: File, branch: String): GitResult = ok("checkout")

    override fun pullFf(workDir: File, branch: String): GitResult = ok("pull")

    override fun submoduleSync(gitRoot: File): GitResult = ok("submodule sync")

    override fun submoduleInitPath(gitRoot: File, path: String): GitResult = ok("submodule init")

    protected fun ok(cmd: String): GitResult = GitResult(cmd, 0, "", "")
}
