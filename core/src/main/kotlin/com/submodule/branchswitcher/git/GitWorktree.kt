package com.submodule.branchswitcher.git

import java.io.File

/**
 * Resolves a worktree's Git metadata directory: `.git` itself for a normal checkout,
 * or the `gitdir: <path>` target when `.git` is a worktree pointer file. Returns null
 * when neither exists or a pointer file is unreadable or malformed, so callers can
 * fall back to Git (or report the unresolved root).
 */
fun resolveGitDirectory(workDir: File): File? {
    val dotGit = File(workDir, ".git")
    if (dotGit.isDirectory) return dotGit
    if (!dotGit.isFile) return null
    val rawPath = runCatching {
        dotGit.useLines { lines ->
            lines.firstOrNull()?.trim()
                ?.takeIf { it.startsWith("gitdir: ") }
                ?.removePrefix("gitdir: ")?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
    }.getOrNull() ?: return null
    val path = File(rawPath)
    return if (path.isAbsolute) path else File(workDir, rawPath)
}
