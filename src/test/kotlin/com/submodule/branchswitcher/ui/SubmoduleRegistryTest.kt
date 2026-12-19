package com.submodule.branchswitcher.ui

import com.submodule.branchswitcher.git.FakeGitOperationSession
import com.submodule.branchswitcher.git.GitOperationSession
import com.submodule.branchswitcher.git.SubmoduleRegistration
import com.submodule.branchswitcher.log.createStringAppender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SubmoduleRegistryTest {

    // Windows CI runners can be slow to schedule the shared IO dispatcher, so keep a
    // generous window; a healthy resolution still completes in milliseconds.
    private val loadCompletionTimeoutSeconds = 30L

    @Test
    fun `resolve is single-flight, broadcasts once, and is a no-op after success`() {
        val root = Paths.get(".")
        val queries = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val broadcasts = CopyOnWriteArrayList<Map<String, String?>>()
        val registry = SubmoduleRegistry(
            branchLoads = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined)) {
                session {
                    queries.incrementAndGet()
                    started.countDown()
                    release.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS)
                    registrations(mapOf("SubA" to "https://example.com/a.git", "SubB" to null))
                }
            },
            log = createStringAppender {},
            scheduleEdt = { it() },
        )
        registry.onResolved = { broadcasts += it }

        registry.resolve(root)
        assertTrue("first resolve must start its query", started.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS))
        // Second resolve while the first is still in flight must not start another query.
        registry.resolve(root)

        release.countDown()
        awaitUntil { broadcasts.size == 1 }

        assertEquals("the second resolve must not re-query", 1, queries.get())
        val snapshot = broadcasts.single()
        assertEquals(
            mapOf("SubA" to "https://example.com/a.git", "SubB" to null),
            snapshot,
        )
        assertEquals(
            mapOf("SubA" to "https://example.com/a.git", "SubB" to null),
            registry.urls,
        )

        // A resolve after success re-delivers the current map so an editor created after the
        // first resolution converges (no extra query, but a fresh broadcast).
        registry.resolve(root)
        assertEquals(1, queries.get())
        awaitUntil { broadcasts.size == 2 }
        assertEquals(
            mapOf("SubA" to "https://example.com/a.git", "SubB" to null),
            broadcasts[1],
        )
    }

    @Test
    fun `resolve after success re-delivers the map so a late editor converges`() {
        // An editor created after the first resolution (e.g. a tool-window reload) must see
        // the URL map. Before the fix, resolve() was a silent no-op once resolved, and the
        // cold-start read in addEditor could race the broadcast and leave the new editor
        // with an empty map forever.
        val root = Paths.get(".")
        val queries = AtomicInteger(0)
        val broadcasts = CopyOnWriteArrayList<Map<String, String?>>()
        val expected = mapOf("SubA" to "https://example.com/a.git")
        val registry = SubmoduleRegistry(
            branchLoads = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined)) {
                session {
                    queries.incrementAndGet()
                    registrations(expected)
                }
            },
            log = createStringAppender {},
            scheduleEdt = { it() },
        )
        registry.onResolved = { broadcasts += it }

        registry.resolve(root)
        awaitUntil { broadcasts.size == 1 }

        // The "new editor" calls resolve again: no re-query, but the current map is delivered.
        registry.resolve(root)
        awaitUntil { broadcasts.size == 2 }

        assertEquals("no re-query after success", 1, queries.get())
        assertEquals(expected, broadcasts.last())
    }

    @Test
    fun `failed resolve stays retryable and never broadcasts`() {
        val root = Paths.get(".")
        val queries = AtomicInteger(0)
        var broadcast: Map<String, String?>? = null
        val completions = AtomicInteger(0)
        val registry = SubmoduleRegistry(
            branchLoads = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined)) {
                session {
                    if (queries.getAndIncrement() == 0) error("cannot read .gitmodules")
                    registrations(mapOf("SubA" to "https://example.com/a.git"))
                }
            },
            log = createStringAppender {},
            scheduleEdt = { it(); completions.incrementAndGet() },
        )
        registry.onResolved = { broadcast = it }

        registry.resolve(root)
        awaitUntil { completions.get() >= 1 }
        assertEquals(1, queries.get())
        assertNull("a failed resolve must not broadcast", broadcast)
        assertEquals("a failed resolve must not set urls", emptyMap<String, String?>(), registry.urls)

        registry.resolve(root)
        awaitUntil { completions.get() >= 2 }
        assertEquals("the retry must re-query", 2, queries.get())
        assertEquals(mapOf("SubA" to "https://example.com/a.git"), broadcast)
    }

    @Test
    fun `refresh re-queries and broadcasts changed module urls`() {
        val root = Paths.get(".")
        val versions = listOf(
            mapOf("SubA" to "https://example.com/old.git"),
            mapOf("SubA" to "https://example.com/new.git"),
        )
        val queries = AtomicInteger(0)
        val broadcasts = CopyOnWriteArrayList<Map<String, String?>>()
        val registry = SubmoduleRegistry(
            branchLoads = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined)) {
                session {
                    registrations(versions[queries.getAndIncrement()])
                }
            },
            log = createStringAppender {},
            scheduleEdt = { it() },
        )
        registry.onResolved = { broadcasts += it }

        registry.resolve(root)
        awaitUntil { broadcasts.size == 1 }
        assertEquals("https://example.com/old.git", registry.urls["SubA"])

        registry.refresh(root)

        awaitUntil { broadcasts.size == 2 }
        assertEquals("refresh must issue a new .gitmodules query", 2, queries.get())
        assertEquals("https://example.com/new.git", broadcasts.last()["SubA"])
        assertEquals("https://example.com/new.git", registry.urls["SubA"])
    }

    @Test
    fun `update urls replaces the cache and discards a superseded in-flight resolution`() {
        val root = Paths.get(".")
        val queries = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val scheduledCallbacks = AtomicInteger(0)
        val broadcasts = CopyOnWriteArrayList<Map<String, String?>>()
        val registry = SubmoduleRegistry(
            branchLoads = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined)) {
                session {
                    if (queries.getAndIncrement() == 0) {
                        firstStarted.countDown()
                        releaseFirst.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS)
                        registrations(mapOf("SubA" to "https://example.com/stale.git"))
                    } else {
                        registrations(mapOf("SubA" to "https://example.com/fresh.git"))
                    }
                }
            },
            log = createStringAppender {},
            scheduleEdt = {
                scheduledCallbacks.incrementAndGet()
                it()
            },
        )
        registry.onResolved = { broadcasts += it }

        registry.resolve(root)
        assertTrue("first resolution must start", firstStarted.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS))
        val fresh = listOf(SubmoduleRegistration("SubA", "SubA", ".", "https://example.com/fresh.git"))
        registry.updateUrls(fresh)
        releaseFirst.countDown()
        awaitUntil { scheduledCallbacks.get() >= 2 }

        assertEquals(mapOf("SubA" to "https://example.com/fresh.git"), registry.urls)
        assertEquals("the superseded read must not broadcast late", listOf(registry.urls), broadcasts.toList())
    }

    private fun registrations(urls: Map<String, String?>): List<SubmoduleRegistration> =
        urls.map { (path, url) -> SubmoduleRegistration(path, sectionName = path, parentPath = "", url = url) }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(loadCompletionTimeoutSeconds)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue("condition not met within ${loadCompletionTimeoutSeconds}s", condition())
    }

    /** Typed Git session answering `registeredSubmodules`. */
    private fun session(registered: () -> List<SubmoduleRegistration>): GitOperationSession =
        object : FakeGitOperationSession() {
            override fun registeredSubmodules(gitRoot: java.io.File): List<SubmoduleRegistration> = registered()
        }
}
