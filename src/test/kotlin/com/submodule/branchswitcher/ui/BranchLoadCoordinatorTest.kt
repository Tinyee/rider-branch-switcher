package com.submodule.branchswitcher.ui

import com.submodule.branchswitcher.git.FakeGitOperationSession
import com.submodule.branchswitcher.git.GitOperationSession
import com.submodule.branchswitcher.git.GitResult
import com.submodule.branchswitcher.git.SubmoduleRegistration
import com.submodule.branchswitcher.git.impl.GIT_PROCESS_BACKGROUND_BUDGET
import com.submodule.branchswitcher.log.createStringAppender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BranchLoadCoordinatorTest {

    // Windows CI runners can be slow to schedule the shared IO dispatcher, so a
    // trivially-synchronous load may take longer than a tight 5s latch. Keep a
    // generous window; a healthy load still completes in milliseconds.
    private val loadCompletionTimeoutSeconds = 30L

    @Test
    fun `close cancels an in-flight load's git session`() {
        val firstStarted = CountDownLatch(1)
        val firstCancelled = AtomicBoolean(false)
        val coordinator = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined), maxConcurrentLoads = 1) {
            branchOperation(onCancel = { firstCancelled.set(true) }, load = { emptyList() })
        }

        // The load blocks until close() cancels the session; the coroutine job is then
        // cancelled too, so the block never needs to throw to unwind.
        coordinator.discover(
            block = {
                firstStarted.countDown()
                while (!firstCancelled.get()) Thread.sleep(10)
            },
            onResult = { },
        )
        assertTrue("load should start", firstStarted.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS))

        coordinator.close()

        // close() cancels the coroutine job; the Git session cancellation is what
        // actually interrupts the blocking git command, so both must be exercised.
        assertTrue("close must cancel the active git session", firstCancelled.get())
    }

    @Test
    fun `close cancels a pending load still waiting for a permit`() {
        val firstStarted = CountDownLatch(1)
        val firstCancelled = AtomicBoolean(false)
        val coordinator = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined), maxConcurrentLoads = 1) {
            branchOperation(onCancel = { firstCancelled.set(true) }, load = { emptyList() })
        }

        coordinator.launch {
            firstStarted.countDown()
            while (!firstCancelled.get()) Thread.sleep(10)
        }
        assertTrue("first load should start", firstStarted.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS))

        // Second load never opens a session: it is queued behind the only permit.
        val pending = coordinator.launch { }
        assertTrue("second load should wait on the permit", pending.isActive)

        coordinator.close()

        assertFalse("pending load must be cancelled by close", pending.isActive)
        assertTrue("first load's session must be cancelled", firstCancelled.get())
    }

    @Test
    fun `refreshRemoteSubmodules splits succeeded and failed paths and continues past failures`() {
        val root = Files.createTempDirectory("coord-refresh")
        Files.createDirectories(root.resolve("SubGood").resolve(".git"))
        Files.createDirectories(root.resolve("SubBad").resolve(".git"))
        Files.createDirectories(root.resolve("SubUninit")) // no .git -> uninitialized

        val fetchedDirs = mutableListOf<String>()
        val listedUrls = mutableListOf<String>()
        val finished = CountDownLatch(1)
        var outcome: SubmoduleRefreshOutcome? = null
        val coordinator = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined), maxConcurrentLoads = 1) {
            refreshOperation(
                fetchByDir = { dir ->
                    fetchedDirs += dir
                    if (dir == "SubBad") GitResult("fetch", 1, "", "offline") else GitResult("fetch", 0, "", "")
                },
                remoteHeadsByUrl = { url ->
                    listedUrls += url
                    if (url == "https://example.com/SubBad.git") error("remote unavailable") else listOf("remote-$url")
                },
                branchesByDir = { dir ->
                    if (dir == "SubBad") error("local unavailable") else listOf("local-$dir")
                },
            )
        }
        val registrations = listOf(
            SubmoduleRegistration("SubGood", "s1", "", "https://example.com/SubGood.git"),
            SubmoduleRegistration("SubBad", "s2", "", "https://example.com/SubBad.git"),
            SubmoduleRegistration("SubUninit", "s3", "", "https://example.com/SubUninit.git"),
        )

        coordinator.refreshRemoteSubmodules(
            root.toFile(),
            registrations,
            RemoteBranchCache(),
            createStringAppender {},
        ) { result ->
            outcome = result.getOrNull()
            finished.countDown()
        }

        assertTrue("refresh should finish", finished.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS))
        val o = requireNotNull(outcome)
        assertEquals(setOf("SubGood", "SubUninit"), o.succeeded.keys)
        assertEquals(listOf("SubBad"), o.failedPaths)
        assertTrue("uninitialized submodule must skip fetch", "SubUninit" !in fetchedDirs)
        assertTrue("uninitialized submodule must still ls-remote", "https://example.com/SubUninit.git" in listedUrls)
        // SubUninit runs after the failing SubBad, so its ls-remote proves continue-on-failure.
    }

    @Test
    fun `refreshRemoteSubmodules probes submodules concurrently within the load budget`() {
        val root = Files.createTempDirectory("coord-refresh-concurrent")
        val paths = listOf("SubA", "SubB", "SubC")
        paths.forEach { Files.createDirectories(root.resolve(it).resolve(".git")) }
        val activeFetch = AtomicInteger(0)
        val maxActiveFetch = AtomicInteger(0)
        val twoActive = CountDownLatch(1)
        val overlapFailed = AtomicBoolean(false)
        val finished = CountDownLatch(1)
        var outcome: SubmoduleRefreshOutcome? = null
        val coordinator = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined)) {
            refreshOperation(
                fetchByDir = {
                    val active = activeFetch.incrementAndGet()
                    maxActiveFetch.accumulateAndGet(active, ::maxOf)
                    if (active == 2) twoActive.countDown()
                    if (!twoActive.await(5, TimeUnit.SECONDS)) overlapFailed.set(true)
                    activeFetch.decrementAndGet()
                    GitResult("fetch", 0, "", "")
                },
                branchesByDir = { dir -> listOf("branch-$dir") },
            )
        }
        val registrations = paths.mapIndexed { index, path ->
            SubmoduleRegistration(path, "s$index", "", null)
        }

        coordinator.refreshRemoteSubmodules(
            root.toFile(),
            registrations,
            RemoteBranchCache(),
            createStringAppender {},
        ) { result ->
            outcome = result.getOrNull()
            finished.countDown()
        }

        assertTrue("refresh should finish", finished.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS))
        assertFalse("refresh must not wait for one submodule fetch before starting another", overlapFailed.get())
        assertTrue("at least two fetches must overlap", maxActiveFetch.get() >= 2)
        assertTrue(
            "refresh must stay within the background process budget",
            maxActiveFetch.get() <= GIT_PROCESS_BACKGROUND_BUDGET,
        )
        assertEquals(paths, requireNotNull(outcome).succeeded.keys.toList())
    }

    @Test
    fun `parallel refresh preserves registration order when completion order is reversed`() {
        val root = Files.createTempDirectory("coord-refresh-order")
        listOf("SubA", "SubB").forEach { Files.createDirectories(root.resolve(it).resolve(".git")) }
        val subBFinished = CountDownLatch(1)
        val finished = CountDownLatch(1)
        var outcome: SubmoduleRefreshOutcome? = null
        val coordinator = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined)) {
            refreshOperation(
                branchesByDir = { dir ->
                    if (dir == "SubA") {
                        if (!subBFinished.await(5, TimeUnit.SECONDS)) {
                            error("SubB should finish before SubA")
                        }
                        listOf("branch-a")
                    } else {
                        subBFinished.countDown()
                        listOf("branch-b")
                    }
                },
            )
        }

        coordinator.refreshRemoteSubmodules(
            root.toFile(),
            listOf(
                SubmoduleRegistration("SubA", "sa", "", null),
                SubmoduleRegistration("SubB", "sb", "", null),
            ),
            RemoteBranchCache(),
            createStringAppender {},
        ) { result ->
            outcome = result.getOrNull()
            finished.countDown()
        }

        assertTrue("refresh should finish", finished.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS))
        val succeeded = requireNotNull(outcome).succeeded
        assertEquals(listOf("SubA", "SubB"), succeeded.keys.toList())
        assertEquals(listOf("branch-a"), succeeded["SubA"])
        assertEquals(listOf("branch-b"), succeeded["SubB"])
    }

    @Test
    fun `parallel refresh isolates one failing submodule`() {
        val root = Files.createTempDirectory("coord-refresh-isolation")
        val paths = listOf("SubGoodA", "SubBad", "SubGoodB")
        paths.forEach { Files.createDirectories(root.resolve(it).resolve(".git")) }
        val finished = CountDownLatch(1)
        var outcome: SubmoduleRefreshOutcome? = null
        val coordinator = BranchLoadCoordinator(CoroutineScope(Dispatchers.Unconfined)) {
            refreshOperation(
                fetchByDir = { dir ->
                    if (dir == "SubBad") GitResult("fetch", 1, "", "offline") else GitResult("fetch", 0, "", "")
                },
                branchesByDir = { dir ->
                    if (dir == "SubBad") error("local unavailable") else listOf("branch-$dir")
                },
            )
        }

        coordinator.refreshRemoteSubmodules(
            root.toFile(),
            paths.mapIndexed { index, path -> SubmoduleRegistration(path, "s$index", "", null) },
            RemoteBranchCache(),
            createStringAppender {},
        ) { result ->
            outcome = result.getOrNull()
            finished.countDown()
        }

        assertTrue("refresh should finish", finished.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS))
        val result = requireNotNull(outcome)
        assertEquals(listOf("SubGoodA", "SubGoodB"), result.succeeded.keys.toList())
        assertEquals(listOf("SubBad"), result.failedPaths)
    }

    @Test
    fun `close cancels in-flight parallel refresh fetches`() {
        val root = Files.createTempDirectory("coord-refresh-cancel")
        val paths = listOf("SubA", "SubB")
        paths.forEach { Files.createDirectories(root.resolve(it).resolve(".git")) }
        val started = CountDownLatch(paths.size)
        val exited = CountDownLatch(paths.size)
        val cancelled = AtomicBoolean(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = BranchLoadCoordinator(scope) {
            refreshOperation(
                onCancel = { cancelled.set(true) },
                fetchByDir = {
                    started.countDown()
                    try {
                        while (!cancelled.get()) Thread.sleep(10)
                        GitResult("fetch", -1, "", "cancelled")
                    } finally {
                        exited.countDown()
                    }
                },
            )
        }
        try {
            coordinator.refreshRemoteSubmodules(
                root.toFile(),
                paths.mapIndexed { index, path -> SubmoduleRegistration(path, "s$index", "", null) },
                RemoteBranchCache(),
                createStringAppender {},
            ) { }
            assertTrue(
                "both submodule fetches should start",
                started.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS),
            )

            coordinator.close()

            assertTrue("close must cancel the shared refresh session", cancelled.get())
            assertTrue("in-flight fetches must exit", exited.await(loadCompletionTimeoutSeconds, TimeUnit.SECONDS))
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    /** Typed Git session routing `cancel` to a callback. */
    private fun branchOperation(
        onCancel: () -> Unit = {},
        load: () -> List<String>,
    ): GitOperationSession =
        object : FakeGitOperationSession() {
            override fun listAllBranches(workDir: File): List<String> = load()

            override fun cancel() = onCancel()

            override fun close() = Unit
        }

    /** Typed Git session routing refresh queries (`fetch`/`listRemoteHeads`/`listAllBranches`) by dir/url. */
    private fun refreshOperation(
        onCancel: () -> Unit = {},
        fetchByDir: (String) -> GitResult = { GitResult("fetch", 0, "", "") },
        remoteHeadsByUrl: (String) -> List<String> = { emptyList() },
        branchesByDir: (String) -> List<String> = { emptyList() },
    ): GitOperationSession =
        object : FakeGitOperationSession() {
            override fun fetch(workDir: File): GitResult = fetchByDir(workDir.name)

            override fun listRemoteHeads(workDir: File, url: String): List<String> = remoteHeadsByUrl(url)

            override fun listAllBranches(workDir: File): List<String> = branchesByDir(workDir.name)

            override fun cancel() = onCancel()

            override fun close() = Unit
        }
}
