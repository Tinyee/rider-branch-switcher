package com.submodule.branchswitcher.ui

/** Session-scoped cache of `git ls-remote --heads` results, keyed by repository URL. */
internal class RemoteBranchCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
) {
    private data class Entry(val names: List<String>, val storedAt: Long)

    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    fun get(url: String): List<String>? {
        val entry = entries[url] ?: return null
        val age = System.currentTimeMillis() - entry.storedAt
        if (age >= ttlMillis) {
            // Remove only the entry we judged stale: a concurrent put may already have
            // replaced it with a fresh value that must survive this read.
            entries.remove(url, entry)
            return null
        }
        return entry.names
    }

    fun put(url: String, names: List<String>) {
        entries[url] = Entry(names, System.currentTimeMillis())
    }

    fun invalidate(url: String) {
        entries.remove(url)
    }

    companion object {
        const val DEFAULT_TTL_MILLIS = 5 * 60 * 1000L
    }
}
