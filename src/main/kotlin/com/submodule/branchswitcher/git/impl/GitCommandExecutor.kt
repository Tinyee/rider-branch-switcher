package com.submodule.branchswitcher.git.impl

import com.submodule.branchswitcher.git.GitFailureKind
import com.submodule.branchswitcher.git.GitQueryException
import com.submodule.branchswitcher.git.GitResult
import com.submodule.branchswitcher.git.IndexLockBlockedException
import com.submodule.branchswitcher.switch.OperationCancelledException
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

fun selectRemoteName(remotes: List<String>): String = when {
    remotes.isEmpty() -> "origin"
    "origin" in remotes -> "origin"
    else -> remotes.first()
}

/**
 * Runs Git commands for one cancellation scope and owns the write-safety primitives shared
 * by the capability groups behind [GitCommandClient]: process invocation, read-failure
 * classification, the immediate pre-mutation `index.lock` re-check, and the per-session
 * remote-name cache.
 */
internal class GitCommandExecutor(
    private val processRunner: GitProcessRunner,
    private val remoteCache: ConcurrentHashMap<String, String>,
    private val cancellation: AtomicBoolean,
) {
    val effectiveTimeoutSeconds: Int get() = processRunner.effectiveTimeoutSeconds

    fun cancel() {
        cancellation.set(true)
    }

    fun close() {
        cancellation.set(true)
    }

    fun run(workDir: File, vararg args: String): GitResult =
        processRunner.run(workDir, cancellation, args.asList())

    fun run(workDir: File, args: List<String>): GitResult =
        processRunner.run(workDir, cancellation, args)

    /**
     * Runs a command that mutates the index/worktree (Spec 2 index gate), re-checking for a
     * stale `index.lock` immediately before the write so a lock appearing since the last
     * check surfaces as [IndexLockBlockedException] instead of a mystery git failure. Reads
     * and ref-only writes go through [run] and stay ungated.
     */
    fun runIndexMutation(workDir: File, vararg args: String): GitResult {
        val lock = indexLockFile(workDir)
        if (lock != null) throw IndexLockBlockedException(workDir, lock)
        return run(workDir, *args)
    }

    fun runIndexMutation(workDir: File, args: List<String>): GitResult {
        val lock = indexLockFile(workDir)
        if (lock != null) throw IndexLockBlockedException(workDir, lock)
        return run(workDir, args)
    }

    /**
     * Converts a failed read into the exception to throw. A cancelled/interrupted git read is
     * a user cancel and surfaces as [OperationCancelledException]; every other read failure
     * stays a [GitQueryException]. Timeout is termination but NOT a user cancel, so it stays
     * a query failure. Write commands never pass through here: they return a structured
     * [GitResult] so the business layer can record a ghost stash or partial checkout first.
     */
    fun readFailure(result: GitResult): RuntimeException =
        if (result.failureKind == GitFailureKind.CANCELLED ||
            result.failureKind == GitFailureKind.INTERRUPTED
        ) {
            OperationCancelledException("git read cancelled: ${result.diagnostic()}")
        } else {
            GitQueryException(result)
        }

    fun remoteName(workDir: File): String {
        val key = workDir.absolutePath
        return remoteCache[key] ?: run {
            val result = run(workDir, "remote")
            if (!result.ok) throw readFailure(result)
            val remotes = result.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val name = selectRemoteName(remotes)
            remoteCache[key] = name
            name
        }
    }

    /**
     * Reads a git revision that may legitimately not exist (an empty stash ref, or HEAD
     * in a freshly initialized repository). A plain git failure is the normal negative
     * and maps to null; any other failure kind is a genuine query failure.
     */
    fun revParseOptional(workDir: File, vararg args: String): String? {
        val result = run(workDir, "rev-parse", *args)
        if (!result.ok && result.failureKind != GitFailureKind.GIT_FAILED) throw readFailure(result)
        return if (result.ok) result.stdout.trim().ifEmpty { null } else null
    }

    fun indexLockFile(workDir: File): String? {
        directGitDirectory(workDir)?.let { gitDirectory ->
            val lock = File(gitDirectory, "index.lock")
            return runCatching { lock.canonicalPath }.getOrElse { lock.path }
                .takeIf { lock.exists() }
        }
        val result = run(workDir, "rev-parse", "--git-path", "index.lock")
        if (!result.ok) {
            if (result.failureKind != GitFailureKind.GIT_FAILED) throw readFailure(result)
            return null
        }
        val path = result.stdout.trim()
        if (path.isEmpty()) return null
        val lock = runCatching { File(workDir, path).canonicalFile }.getOrNull()
            ?: File(workDir, path)
        return lock.path.takeIf { it.isNotEmpty() && lock.exists() }
    }

    /**
     * True when a failed `rev-parse` is the normal "not a git repository" negative rather
     * than a genuine query failure. A repository with a `.git` marker, or any failure kind
     * other than a plain git failure, must surface as an exception.
     */
    fun isNotGitRepoResult(workDir: File, result: GitResult): Boolean =
        result.failureKind == GitFailureKind.GIT_FAILED && !File(workDir, ".git").exists()

    private fun directGitDirectory(workDir: File): File? {
        val dotGit = File(workDir, ".git")
        if (dotGit.isDirectory) return dotGit
        if (!dotGit.isFile) return null
        // A worktree's `.git` is a single `gitdir: <path>` line; anything else is not
        // resolvable, so fall through to null instead of treating the line as a path.
        val rawPath = runCatching {
            dotGit.useLines { lines ->
                lines.firstOrNull()?.trim()
                    ?.takeIf { it.startsWith("gitdir: ") }
                    ?.removePrefix("gitdir: ")?.trim()
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            val path = File(rawPath)
            (if (path.isAbsolute) path else File(workDir, rawPath)).canonicalFile
        }.getOrNull()
    }
}
