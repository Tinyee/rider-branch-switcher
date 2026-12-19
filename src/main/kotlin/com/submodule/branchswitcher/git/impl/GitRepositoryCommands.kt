package com.submodule.branchswitcher.git.impl

import com.submodule.branchswitcher.git.GitRepositoryInspection
import com.submodule.branchswitcher.git.GitRuntimeInfo
import com.submodule.branchswitcher.git.RepositoryIdentity
import java.io.File

/** Read-only repository inspection, status, identity, and preflight queries. */
internal class GitRepositoryCommands(
    private val executor: GitCommandExecutor,
) {
    fun currentBranch(workDir: File): String? {
        val result = executor.run(workDir, "symbolic-ref", "--short", "-q", "HEAD")
        return when {
            result.ok -> result.stdout.trim().ifEmpty { null }
            result.exitCode == 1 -> null
            else -> throw executor.readFailure(result)
        }
    }

    fun isGitRepo(workDir: File): Boolean {
        if (!workDir.isDirectory) return false
        val result = executor.run(workDir, "rev-parse", "--show-toplevel")
        if (!result.ok) {
            if (!executor.isNotGitRepoResult(workDir, result)) throw executor.readFailure(result)
            return false
        }
        if (result.stdout.isBlank()) throw executor.readFailure(result)
        val topLevel = runCatching { File(result.stdout).canonicalFile }.getOrNull() ?: return false
        val requested = runCatching { workDir.canonicalFile }.getOrNull() ?: return false
        return topLevel == requested
    }

    fun repositoryIdentity(workDir: File): RepositoryIdentity? {
        if (!workDir.isDirectory) return null
        val result = executor.run(workDir, "rev-parse", "--absolute-git-dir", "--show-superproject-working-tree")
        if (!result.ok) {
            if (!executor.isNotGitRepoResult(workDir, result)) throw executor.readFailure(result)
            return null
        }
        val lines = result.stdout.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val gitDirectory = lines.firstOrNull()?.let { path ->
            runCatching { File(path).canonicalPath }.getOrElse { File(path).absolutePath }
        } ?: throw executor.readFailure(result)
        val superprojectRoot = lines.getOrNull(1)?.let { path ->
            runCatching { File(path).canonicalPath }.getOrElse { File(path).absolutePath }
        }
        return RepositoryIdentity(gitDirectory, superprojectRoot)
    }

    fun runtimeInfo(workDir: File): GitRuntimeInfo {
        val result = executor.run(workDir, "--version")
        if (!result.ok) throw executor.readFailure(result)
        return GitRuntimeInfo(
            version = result.stdout.trim().ifEmpty { "unknown" },
            timeoutSeconds = executor.effectiveTimeoutSeconds,
        )
    }

    fun isDirty(workDir: File): Boolean {
        val result = executor.run(workDir, "--no-optional-locks", "status", "--porcelain")
        if (!result.ok) throw executor.readFailure(result)
        return result.stdout.isNotBlank()
    }

    fun dirtyFileCount(workDir: File): Int {
        val result = executor.run(workDir, "--no-optional-locks", "status", "--porcelain")
        if (!result.ok) throw executor.readFailure(result)
        return result.stdout.lines().count { it.isNotBlank() }
    }

    fun isSubmoduleOnlyDirty(workDir: File): Boolean {
        val result = executor.run(
            workDir,
            "--no-optional-locks",
            "status",
            "--porcelain=v2",
            "--untracked-files=normal",
        )
        if (!result.ok) throw executor.readFailure(result)
        return isSubmoduleOnlyPorcelainStatus(result.stdout)
    }

    fun inspectRepositoryState(workDir: File): GitRepositoryInspection {
        if (!hasRepositoryMarker(workDir)) return missingRepositoryInspection()
        return inspectStatus(workDir)
    }

    fun inspectPreflight(
        workDir: File,
        targetBranches: Set<String>,
    ): GitRepositoryInspection {
        if (!hasRepositoryMarker(workDir)) return missingRepositoryInspection()
        val status = inspectStatus(workDir)
        if (targetBranches.isEmpty()) return status

        val remote = executor.remoteName(workDir)
        val result = executor.run(
            workDir,
            listOf("for-each-ref", "--format=%(refname)") + targetBranches.flatMap { branch ->
                listOf("refs/heads/$branch", "refs/remotes/$remote/$branch")
            },
        )
        if (!result.ok) throw executor.readFailure(result)
        val refs = result.stdout.lineSequence().map(String::trim).filter(String::isNotEmpty).toSet()
        return status.copy(
            localBranches = targetBranches.filterTo(linkedSetOf()) { "refs/heads/$it" in refs },
            remoteBranches = targetBranches.filterTo(linkedSetOf()) { "refs/remotes/$remote/$it" in refs },
        )
    }

    private fun inspectStatus(workDir: File): GitRepositoryInspection {
        val result = executor.run(
            workDir,
            "--no-optional-locks",
            "status",
            "--porcelain=v2",
            "--branch",
            "--untracked-files=normal",
        )
        if (!result.ok) throw executor.readFailure(result)
        return parsePorcelainV2Status(result.stdout)
    }

    private fun hasRepositoryMarker(workDir: File): Boolean =
        workDir.isDirectory && File(workDir, ".git").exists()

    private fun missingRepositoryInspection(): GitRepositoryInspection =
        GitRepositoryInspection(
            isGitRepository = false,
            currentBranch = null,
            head = null,
            dirtyFileCount = -1,
        )
}
