package com.submodule.branchswitcher.git.impl

import com.submodule.branchswitcher.git.GitResult
import java.io.File

/** Stash, fetch, checkout, pull, and structural-collision commands for the switch pipeline. */
internal class GitSwitchCommands(
    private val executor: GitCommandExecutor,
) {
    fun stash(workDir: File, message: String): GitResult =
        executor.runIndexMutation(workDir, "stash", "push", "-u", "-m", message)

    fun stashPaths(workDir: File, message: String, paths: Collection<String>): GitResult {
        if (paths.isEmpty()) return GitResult("stash paths", 0, "", "")
        return executor.runIndexMutation(workDir, listOf("stash", "push", "-u", "-m", message, "--") + paths)
    }

    fun fetch(workDir: File): GitResult = executor.run(workDir, "fetch", "--prune")

    fun localBranchExists(workDir: File, branch: String): Boolean {
        val result = executor.run(workDir, "show-ref", "--verify", "--quiet", "refs/heads/$branch")
        return when {
            result.ok -> true
            result.exitCode == 1 -> false
            else -> throw executor.readFailure(result)
        }
    }

    fun remoteBranchExists(workDir: File, branch: String): Boolean {
        val result = executor.run(
            workDir,
            "show-ref",
            "--verify",
            "--quiet",
            "refs/remotes/${executor.remoteName(workDir)}/$branch",
        )
        return when {
            result.ok -> true
            result.exitCode == 1 -> false
            else -> throw executor.readFailure(result)
        }
    }

    fun untrackedFiles(workDir: File): List<String> {
        val result = executor.run(
            workDir,
            "--no-optional-locks",
            "ls-files",
            "-z",
            "--others",
            "--exclude-standard",
        )
        if (!result.ok) throw executor.readFailure(result)
        // NUL-delimited raw paths (`-z` disables C-style quoting), so a file whose name
        // contains a tab, newline, or quote arrives whole — not as a quoted escape that a
        // later ls-tree pathspec could never match. Paths must not be trimmed: a file
        // literally named " leading.txt" keeps its leading space.
        return result.stdout.split('\u0000').filter { it.isNotEmpty() }
    }

    fun targetBranchMatches(workDir: File, branch: String, paths: List<String>): List<String> {
        if (paths.isEmpty()) return emptyList()
        // Match BranchCheckout's selection: a local branch wins, else the remote-tracking ref.
        val ref = if (localBranchExists(workDir, branch)) branch else "${executor.remoteName(workDir)}/$branch"
        return structuralCollisions(workDir, ref, paths)
    }

    fun headStructuralCollisions(workDir: File, paths: List<String>): List<String> {
        if (paths.isEmpty()) return emptyList()
        return structuralCollisions(workDir, "HEAD", paths)
    }

    /**
     * Returns the input [paths] that structurally collide with [treeish]'s tree: a path that
     * is itself tracked (a file, or a directory the checkout needs to create), or whose
     * tracked ancestor is a file. Bounded: the query names the input paths AND their
     * ancestors as NON-recursive pathspecs, so it returns at most one entry per pathspec
     * regardless of repository size — never the whole tree (which could exceed the process
     * stdout limit). Git always lists a blob pathspec even when a deeper pathspec descends
     * into it, so a tracked-file ancestor is never missed; a tree ancestor may be elided,
     * which is harmless (a tracked directory ancestor is not a collision).
     */
    private fun structuralCollisions(workDir: File, treeish: String, paths: List<String>): List<String> {
        if (paths.isEmpty()) return emptyList()
        val pathSpecs = paths.flatMap { path -> ancestorPaths(path) + path }
        val typed = pathSpecs.chunked(PATHSPEC_CHUNK_SIZE).flatMap { chunk ->
            // `-z` disables C-style quoting so a pathspec whose name contains a tab/newline
            // matches the real entry, and the returned path is raw (identical to the input
            // that untrackedFiles produced, also under -z).
            val result = executor.run(workDir, listOf("ls-tree", "-z", treeish, "--") + chunk)
            if (!result.ok) throw executor.readFailure(result)
            parseLsTreeEntries(result.stdout)
        }
        val byPath = typed.associateBy { it.path }
        val colliding = mutableSetOf<String>()
        for (path in paths) {
            // Exact (a tracked file) or descendant (a tracked directory): the entry at the
            // path exists. Input paths are untracked FILES on disk, so they never nest under
            // each other and git returns the tree entry of any tracked-directory input.
            if (path in byPath) colliding += path
            // A tracked FILE that is a prefix of the path blocks it: checkout needs the file
            // where the worktree has a directory.
            if (ancestorPaths(path).any { it in byPath && byPath.getValue(it).type == LS_TREE_TYPE_BLOB }) {
                colliding += path
            }
        }
        return paths.filter { it in colliding }
    }

    private fun ancestorPaths(path: String): List<String> {
        val ancestors = mutableListOf<String>()
        var prefix = parentPath(path)
        while (prefix != null) {
            ancestors += prefix
            prefix = parentPath(prefix)
        }
        return ancestors
    }

    private fun parentPath(path: String): String? {
        val slash = path.lastIndexOf('/')
        return if (slash < 0) null else path.substring(0, slash)
    }

    private data class LsTreeEntry(val type: String, val path: String)

    /**
     * Parses `git ls-tree -z` entries: `<mode> <type> <sha>\t<path>`, NUL-terminated. The
     * path is raw (unquoted), so it may itself contain tabs — the meta/path separator is the
     * FIRST tab, everything after it is the path verbatim.
     */
    private fun parseLsTreeEntries(stdout: String): List<LsTreeEntry> =
        stdout.split('\u0000')
            .filter { it.isNotEmpty() }
            .mapNotNull { entry ->
                val tab = entry.indexOf('\t')
                if (tab < 0) return@mapNotNull null
                val meta = entry.substring(0, tab).split(' ')
                if (meta.size < 2) return@mapNotNull null
                LsTreeEntry(meta[1], entry.substring(tab + 1))
            }
            .toList()

    fun checkoutExisting(workDir: File, branch: String): GitResult =
        executor.runIndexMutation(workDir, "checkout", branch)

    fun resetHard(workDir: File, revision: String): GitResult =
        executor.runIndexMutation(workDir, "reset", "--hard", revision)

    fun checkoutFromRemote(workDir: File, branch: String): GitResult =
        executor.runIndexMutation(workDir, "checkout", "-b", branch, "${executor.remoteName(workDir)}/$branch")

    fun pullFf(workDir: File, branch: String): GitResult =
        executor.runIndexMutation(workDir, "pull", "--ff-only", executor.remoteName(workDir), branch)

    fun submoduleSync(gitRoot: File): GitResult =
        executor.run(gitRoot, "submodule", "sync", "--recursive")

    fun submoduleInitPath(gitRoot: File, path: String): GitResult =
        executor.runIndexMutation(gitRoot, "submodule", "update", "--init", "--recursive", "--", path)

    private companion object {
        /** Bounds `ls-tree` pathspec lists so exec arg size stays well under ARG_MAX. */
        const val PATHSPEC_CHUNK_SIZE = 400
        const val LS_TREE_TYPE_BLOB = "blob"
    }
}
