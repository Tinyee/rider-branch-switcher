package com.submodule.branchswitcher.ui

import com.submodule.branchswitcher.log.AppLogger
import com.submodule.branchswitcher.log.logFailure
import com.submodule.branchswitcher.git.SubmoduleRegistration
import java.nio.file.Path

/**
 * Session-scoped owner of the submodule path→URL source shared by every preset editor.
 *
 * Holds the resolved `.gitmodules` map, the single-flight state machine that loads it once
 * off the EDT, and the session's [RemoteBranchCache]. Editors receive the map through
 * [onResolved] (delivered on the EDT via [scheduleEdt]) and read [urls] for a cold start, so
 * `PresetListManager` no longer hand-rolls resolution state. A transient resolution failure
 * stays retryable (the next [resolve] tries again); a successful map is cached until
 * [invalidate] or [refresh] reports a branch change, or [updateUrls] adopts a fresh list.
 */
internal class SubmoduleRegistry(
    private val branchLoads: BranchLoadCoordinator,
    private val log: AppLogger,
    private val scheduleEdt: (() -> Unit) -> Unit,
) {
    /** Session-scoped cache of `git ls-remote --heads` results shared by every editor. */
    val cache = RemoteBranchCache()

    /**
     * Invoked on the EDT with the current path→URL map whenever the registry has a state
     * worth delivering: after a successful resolve, and on every [resolve] call while already
     * resolved (so an editor created after the first resolution still converges). A failed
     * resolve leaves the previous state (empty or stale) in place and does not fire, so a
     * transient failure is retryable rather than broadcasting a downgrade.
     */
    var onResolved: ((Map<String, String?>) -> Unit)? = null

    /** Resolved path→URL map; empty until the first successful [resolve]. */
    val urls: Map<String, String?>
        get() = synchronized(stateLock) { resolvedUrls }

    private val stateLock = Any()
    /** Bumped by [invalidate] and [updateUrls]; results started under an older value are discarded. */
    private var generation = 0L
    private var resolvedUrls: Map<String, String?> = emptyMap()
    private var resolved = false
    private var resolving = false

    /**
     * Starts resolving the `.gitmodules` path→URL map once. A no-op while a resolution is
     * already in flight; once resolved, a later [resolve] (e.g. for a newly created editor)
     * re-delivers the current map on the EDT so late-joining editors converge, without
     * re-querying. Runs the query through [branchLoads] (background, bounded, cancelled when
     * the Tool Window closes) and delivers the outcome on the EDT; a failure is logged and
     * leaves the registry retryable. A resolution superseded by [invalidate] or [updateUrls]
     * is dropped when it completes.
     */
    fun resolve(root: Path) {
        var snapshot: Map<String, String?>? = null
        var snapshotGeneration = 0L
        var expectedGeneration = 0L
        synchronized(stateLock) {
            if (resolved) {
                snapshot = resolvedUrls
                snapshotGeneration = generation
            } else {
                if (resolving) return
                resolving = true
                expectedGeneration = generation
            }
        }
        val cached = snapshot
        if (cached != null) {
            scheduleEdt { deliver(cached, snapshotGeneration) }
            return
        }
        branchLoads.discover(
            { client -> client.registeredSubmodules(root.toFile()) },
        ) { result ->
            scheduleEdt {
                var accepted: Map<String, String?>? = null
                synchronized(stateLock) {
                    if (generation != expectedGeneration) return@scheduleEdt
                    resolving = false
                    val registrations = result.getOrNull()
                    if (registrations != null) {
                        val urls = registrations.associate { it.path to it.url }
                        accepted = urls
                        resolved = true
                        resolvedUrls = urls
                    }
                }
                val urls = accepted
                if (urls != null) {
                    onResolved?.invoke(urls)
                } else {
                    // Leave resolved=false so a later resolve retries.
                    result.exceptionOrNull()?.let { log.logFailure("cannot discover registered submodules", it) }
                }
            }
        }
    }

    /** Drops the cached mapping so the next [resolve] re-queries; older in-flight results are discarded. */
    fun invalidate() {
        synchronized(stateLock) {
            generation++
            resolving = false
            resolved = false
        }
    }

    /** Re-queries `.gitmodules` after a branch change, keeping old URLs until the new read succeeds. */
    fun refresh(root: Path) {
        invalidate()
        resolve(root)
    }

    /** Adopts a fresh registration list from another discovery (the global branch refresh). */
    fun updateUrls(registrations: List<SubmoduleRegistration>) {
        val urls = registrations.associate { it.path to it.url }
        val updateGeneration: Long
        synchronized(stateLock) {
            generation++
            updateGeneration = generation
            resolved = true
            resolving = false
            resolvedUrls = urls
        }
        scheduleEdt { deliver(urls, updateGeneration) }
    }

    private fun deliver(urls: Map<String, String?>, expectedGeneration: Long) {
        val stillCurrent = synchronized(stateLock) { resolved && generation == expectedGeneration }
        if (stillCurrent) onResolved?.invoke(urls)
    }
}
