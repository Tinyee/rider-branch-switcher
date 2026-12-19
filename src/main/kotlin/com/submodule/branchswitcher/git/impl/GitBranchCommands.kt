package com.submodule.branchswitcher.git.impl

import com.submodule.branchswitcher.git.GitResult
import com.submodule.branchswitcher.git.HeadAndBranch
import java.io.File

/** Branch creation, deletion, listing, and atomic HEAD/branch discovery commands. */
internal class GitBranchCommands(
    private val executor: GitCommandExecutor,
) {
    fun revParseHead(workDir: File): String? = executor.revParseOptional(workDir, "HEAD")

    fun headAndBranch(workDir: File): HeadAndBranch? {
        // `git status --porcelain=v2 --branch --untracked-files=no` reports both the
        // HEAD SHA and the current branch in one invocation, so the two facts cannot
        // drift apart. --untracked-files=no keeps the output bounded even for
        // pathological untracked trees (only branch header + tracked changes).
        val result = executor.run(
            workDir,
            "--no-optional-locks",
            "status",
            "--porcelain=v2",
            "--branch",
            "--untracked-files=no",
        )
        if (!result.ok) throw executor.readFailure(result)
        val inspection = parsePorcelainV2Status(result.stdout)
        return HeadAndBranch(inspection.head, inspection.currentBranch)
    }

    fun listAllBranches(workDir: File): List<String> {
        val remote = executor.remoteName(workDir)
        val result = executor.run(
            workDir,
            "for-each-ref",
            "--format=%(refname)",
            "refs/heads",
            "refs/remotes/$remote",
        )
        if (!result.ok) throw executor.readFailure(result)
        // %(refname) yields full refs, so the namespace prefix — not a name-based string check —
        // decides the shape: refs/heads/* is a local branch, the exact refs/remotes/<remote>/HEAD
        // is the symbolic default (dropped, it is not a branch), and any other refs/remotes/<remote>/*
        // is a remote-tracking branch. A short ref here would conflate a local branch named
        // origin/<x> with a remote-tracking one and silently drop legal refs whose name merely
        // begins with the remote's HEAD (e.g. HEAD-feature or HEAD/foo).
        return result.stdout.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { ref ->
                when {
                    ref == "refs/remotes/$remote/HEAD" -> null // symbolic default-remote HEAD
                    ref.startsWith("refs/heads/") -> ref.removePrefix("refs/heads/")
                    ref.startsWith("refs/remotes/$remote/") -> ref.removePrefix("refs/remotes/$remote/")
                    else -> null
                }
            }
            .distinct()
            .sorted()
    }

    fun listRemoteHeads(workDir: File, url: String): List<String> {
        val result = executor.run(workDir, "ls-remote", "--heads", url)
        if (!result.ok) throw executor.readFailure(result)
        return parseRemoteHeads(result.stdout)
    }

    fun checkoutNewBranch(workDir: File, branch: String): GitResult =
        executor.runIndexMutation(workDir, "checkout", "-b", branch)

    fun deleteBranch(workDir: File, branch: String): GitResult =
        executor.run(workDir, "branch", "-d", branch)
}

/** Parses `git ls-remote --heads` output lines "<sha>\trefs/heads/<name>" into head names. */
internal fun parseRemoteHeads(stdout: String): List<String> =
    stdout.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { line ->
            val tab = line.indexOf('\t')
            if (tab <= 0) return@mapNotNull null
            val ref = line.substring(tab + 1)
            if (!ref.startsWith("refs/heads/")) null else ref.removePrefix("refs/heads/")
        }
        .distinct()
        .sorted()
        .toList()
