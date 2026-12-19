package com.submodule.branchswitcher.git.impl

import com.intellij.openapi.diagnostic.Logger as IdeaLogger
import com.submodule.branchswitcher.git.GitFailureKind
import com.submodule.branchswitcher.git.GitQueryException
import com.submodule.branchswitcher.git.GitResult
import com.submodule.branchswitcher.git.SubmoduleDiscoveryException
import com.submodule.branchswitcher.git.SubmoduleRegistration
import com.submodule.branchswitcher.switch.resolvedIdentity
import java.io.File
import java.io.IOException

/** Recursive `.gitmodules` registration discovery. */
internal class GitSubmoduleCommands(
    private val executor: GitCommandExecutor,
) {
    fun registeredSubmodules(gitRoot: File): List<SubmoduleRegistration> =
        listSubmoduleRegistrations(gitRoot)

    private fun listSubmoduleRegistrations(gitRoot: File): List<SubmoduleRegistration> {
        val result = mutableListOf<SubmoduleRegistration>()
        val visited = HashSet<String>()
        // Strict resolution: an unresolvable project root is a structured discovery
        // failure (never "no submodules"), so the caller can surface the real cause
        // instead of misreporting every target as unregistered. Only path-resolution
        // failures are wrapped; an unexpected runtime error propagates as-is so it is
        // not silently downgraded.
        val rootCanonical = try {
            gitRoot.resolvedIdentity()
        } catch (e: IOException) {
            throw SubmoduleDiscoveryException(
                "cannot resolve project root ${gitRoot.path}; submodule discovery failed",
                e,
            )
        } catch (e: SecurityException) {
            throw SubmoduleDiscoveryException(
                "cannot resolve project root ${gitRoot.path}; submodule discovery failed",
                e,
            )
        }
        visited.add(rootCanonical)
        collectSubmoduleRegistrations(gitRoot, "", result, visited, rootCanonical)
        return result
    }

    private fun collectSubmoduleRegistrations(
        baseDir: File,
        prefix: String,
        result: MutableList<SubmoduleRegistration>,
        visited: MutableSet<String>,
        rootCanonical: String,
        depth: Int = 0,
    ) {
        if (depth > MAX_SUBMODULE_DEPTH) return
        val file = File(baseDir, ".gitmodules")
        if (!file.exists()) return
        val entries = readSubmoduleEntries(baseDir, file)
        for (entry in entries) {
            if (!isSafeSubmodulePath(entry.path)) continue
            val fullPath = if (prefix.isEmpty()) entry.path else "$prefix/${entry.path}"
            val subDir = File(baseDir, entry.path)
            val resolved = try {
                subDir.resolvedIdentity()
            } catch (e: IOException) {
                LOG.warn("Cannot resolve canonical path for submodule $fullPath", e)
                continue
            } catch (e: SecurityException) {
                LOG.warn("Cannot resolve canonical path for submodule $fullPath", e)
                continue
            }
            if (!resolved.startsWith(rootCanonical + File.separator)) continue
            if (!visited.add(resolved)) continue
            result.add(
                SubmoduleRegistration(
                    path = fullPath,
                    sectionName = entry.sectionName,
                    parentPath = prefix.ifEmpty { "." },
                    url = entry.url,
                ),
            )
            collectSubmoduleRegistrations(subDir, fullPath, result, visited, rootCanonical, depth + 1)
        }
    }

    private fun readSubmoduleEntries(baseDir: File, file: File): List<SubmoduleEntry> {
        val result = executor.run(
            baseDir,
            "config",
            "--null",
            "--file",
            file.absolutePath,
            "--get-regexp",
            SUBMODULE_ENTRY_KEY_REGEX,
        )
        if (!result.ok) {
            if (result.exitCode == 1 && result.failureKind == GitFailureKind.GIT_FAILED) return emptyList()
            throw executor.readFailure(result)
        }
        val paths = LinkedHashMap<String, String>()
        val urls = LinkedHashMap<String, String>()
        result.stdout.split('\u0000').forEach { record ->
            if (record.isEmpty()) return@forEach
            val separator = record.indexOf('\n')
            if (separator <= 0) throw GitQueryException(
                GitResult(result.cmd, 1, result.stdout, "invalid null-delimited git config output"),
            )
            val key = record.substring(0, separator)
            val value = record.substring(separator + 1)
            val bare = key.removePrefix(SUBMODULE_KEY_PREFIX)
            when {
                bare.endsWith(SUBMODULE_PATH_SUFFIX) ->
                    paths[bare.removeSuffix(SUBMODULE_PATH_SUFFIX)] = value
                bare.endsWith(SUBMODULE_URL_SUFFIX) ->
                    urls[bare.removeSuffix(SUBMODULE_URL_SUFFIX)] = value
            }
        }
        return paths.map { (sectionName, path) ->
            SubmoduleEntry(sectionName, path, urls[sectionName])
        }
    }

    private fun isSafeSubmodulePath(path: String): Boolean {
        if (path.isEmpty() || path == "." || path == "..") return false
        if (path.startsWith("/") || path.startsWith("\\")) return false
        return path.split("/", "\\").none { it == ".." }
    }

    private data class SubmoduleEntry(
        val sectionName: String,
        val path: String,
        val url: String?,
    )

    private companion object {
        const val MAX_SUBMODULE_DEPTH = 10
        const val SUBMODULE_ENTRY_KEY_REGEX = "^submodule\\..*\\.(path|url)$"
        const val SUBMODULE_KEY_PREFIX = "submodule."
        const val SUBMODULE_PATH_SUFFIX = ".path"
        const val SUBMODULE_URL_SUFFIX = ".url"
        val LOG = IdeaLogger.getInstance("SubmoduleBranchSwitcher")
    }
}
