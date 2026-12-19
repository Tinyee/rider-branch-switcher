package com.submodule.branchswitcher.git.impl

import com.submodule.branchswitcher.git.GitOperationSession
import com.submodule.branchswitcher.git.GitRepositoryInspection
import com.submodule.branchswitcher.git.GitResult
import com.submodule.branchswitcher.git.GitRuntimeInfo
import com.submodule.branchswitcher.git.HeadAndBranch
import com.submodule.branchswitcher.git.RepositoryIdentity
import com.submodule.branchswitcher.git.SubmoduleRegistration
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Implements Git workflow commands for one cancellation scope.
 *
 * This class is the capability facade only: it composes the package-private command groups
 * (inspection, switch, stash, submodule, branch) over one [GitCommandExecutor] and delegates
 * every [GitOperationSession] method to them. Keeping the groups separate puts the
 * command-specific rules in smaller, focused units while the public session contract stays
 * unchanged.
 */
internal class GitCommandClient(
    processRunner: GitProcessRunner,
    remoteCache: ConcurrentHashMap<String, String>,
    /**
     * Cancellation flag. Direct calls share one flag (GitOps's cancellation scope);
     * operation sessions get an isolated flag so [cancel]/[close] affect only them.
     */
    cancellation: AtomicBoolean = AtomicBoolean(false),
) : GitOperationSession {
    private val executor = GitCommandExecutor(processRunner, remoteCache, cancellation)
    private val repository = GitRepositoryCommands(executor)
    private val switching = GitSwitchCommands(executor)
    private val stashes = GitStashCommands(executor)
    private val submodules = GitSubmoduleCommands(executor)
    private val branches = GitBranchCommands(executor)

    /**
     * Cancels this session's commands (idempotent). The session's command scope is
     * this client's only resource, so [close] is deliberately identical to [cancel] —
     * both set the flag; there is no separate process ownership to release. The
     * [GitOperationSession] contract treats cancel and close as independent because
     * other implementations hold ownership beyond the cancellation flag.
     */
    override fun cancel() = executor.cancel()

    override fun close() = executor.close()

    override fun isGitRepo(workDir: File): Boolean = repository.isGitRepo(workDir)

    override fun currentBranch(workDir: File): String? = repository.currentBranch(workDir)

    override fun revParseHead(workDir: File): String? = branches.revParseHead(workDir)

    override fun localBranchExists(workDir: File, branch: String): Boolean =
        switching.localBranchExists(workDir, branch)

    override fun remoteBranchExists(workDir: File, branch: String): Boolean =
        switching.remoteBranchExists(workDir, branch)

    override fun headAndBranch(workDir: File): HeadAndBranch? = branches.headAndBranch(workDir)

    override fun repositoryIdentity(workDir: File): RepositoryIdentity? =
        repository.repositoryIdentity(workDir)

    override fun runtimeInfo(workDir: File): GitRuntimeInfo = repository.runtimeInfo(workDir)

    override fun indexLockFile(workDir: File): String? = executor.indexLockFile(workDir)

    override fun isDirty(workDir: File): Boolean = repository.isDirty(workDir)

    override fun isSubmoduleOnlyDirty(workDir: File): Boolean =
        repository.isSubmoduleOnlyDirty(workDir)

    override fun dirtyFileCount(workDir: File): Int = repository.dirtyFileCount(workDir)

    override fun registeredSubmodules(gitRoot: File): List<SubmoduleRegistration> =
        submodules.registeredSubmodules(gitRoot)

    override fun listAllBranches(workDir: File): List<String> = branches.listAllBranches(workDir)

    override fun listRemoteHeads(workDir: File, url: String): List<String> =
        branches.listRemoteHeads(workDir, url)

    override fun untrackedFiles(workDir: File): List<String> = switching.untrackedFiles(workDir)

    override fun targetBranchMatches(workDir: File, branch: String, paths: List<String>): List<String> =
        switching.targetBranchMatches(workDir, branch, paths)

    override fun headStructuralCollisions(workDir: File, paths: List<String>): List<String> =
        switching.headStructuralCollisions(workDir, paths)

    override fun inspectRepositoryState(workDir: File): GitRepositoryInspection =
        repository.inspectRepositoryState(workDir)

    override fun inspectPreflight(
        workDir: File,
        targetBranches: Set<String>,
    ): GitRepositoryInspection = repository.inspectPreflight(workDir, targetBranches)

    override fun stash(workDir: File, message: String): GitResult = switching.stash(workDir, message)

    override fun stashPaths(workDir: File, message: String, paths: Collection<String>): GitResult =
        switching.stashPaths(workDir, message, paths)

    override fun stashTopOid(workDir: File): String? = stashes.stashTopOid(workDir)

    override fun stashOidByMessage(workDir: File, messagePrefix: String): String? =
        stashes.stashOidByMessage(workDir, messagePrefix)

    override fun stashApply(workDir: File, oid: String): GitResult = stashes.stashApply(workDir, oid)

    override fun stashDrop(workDir: File, oid: String): GitResult = stashes.stashDrop(workDir, oid)

    override fun fetch(workDir: File): GitResult = switching.fetch(workDir)

    override fun checkoutExisting(workDir: File, branch: String): GitResult =
        switching.checkoutExisting(workDir, branch)

    override fun resetHard(workDir: File, revision: String): GitResult =
        switching.resetHard(workDir, revision)

    override fun checkoutFromRemote(workDir: File, branch: String): GitResult =
        switching.checkoutFromRemote(workDir, branch)

    override fun pullFf(workDir: File, branch: String): GitResult = switching.pullFf(workDir, branch)

    override fun submoduleSync(gitRoot: File): GitResult = switching.submoduleSync(gitRoot)

    override fun submoduleInitPath(gitRoot: File, path: String): GitResult =
        switching.submoduleInitPath(gitRoot, path)

    override fun checkoutNewBranch(workDir: File, branch: String): GitResult =
        branches.checkoutNewBranch(workDir, branch)

    override fun deleteBranch(workDir: File, branch: String): GitResult =
        branches.deleteBranch(workDir, branch)
}
