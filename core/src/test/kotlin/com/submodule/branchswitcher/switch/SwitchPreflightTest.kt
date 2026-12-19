package com.submodule.branchswitcher.switch

import com.submodule.branchswitcher.git.GitClient
import com.submodule.branchswitcher.git.GitRepositoryInspection
import com.submodule.branchswitcher.git.GitResult
import com.submodule.branchswitcher.git.RepositoryIdentity
import com.submodule.branchswitcher.git.SubmoduleRegistration
import com.submodule.branchswitcher.git.inspectPreflightFallback
import com.submodule.branchswitcher.model.Preset
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger

class SwitchPreflightTest {

    private val fakeGit = object : GitClient {
        override fun currentBranch(workDir: File): String? = "main"
        override fun isDirty(workDir: File): Boolean = false
        override fun dirtyFileCount(workDir: File): Int = 0
        override fun stash(workDir: File, message: String): GitResult = GitResult("stash", 0, "", "")
        override fun stashTopOid(workDir: File): String = "stash-oid"
        override fun stashApply(workDir: File, oid: String): GitResult = GitResult("pop", 0, "", "")
        override fun fetch(workDir: File): GitResult = GitResult("fetch", 0, "", "")
        override fun localBranchExists(workDir: File, branch: String): Boolean = branch in listOf("main", "dev")
        override fun remoteBranchExists(workDir: File, branch: String): Boolean = branch != "local-only"
        override fun checkoutExisting(workDir: File, branch: String): GitResult = GitResult("checkout", 0, "", "")
        override fun checkoutFromRemote(workDir: File, branch: String): GitResult = GitResult("checkout", 0, "", "")
        override fun checkoutNewBranch(workDir: File, branch: String): GitResult = GitResult("checkout", 0, "", "")
        override fun deleteBranch(workDir: File, branch: String): GitResult = GitResult("branch", 0, "", "")
        override fun pullFf(workDir: File, branch: String): GitResult = GitResult("pull", 0, "", "")
        override fun submoduleSync(gitRoot: File): GitResult = GitResult("sync", 0, "", "")
        override fun submoduleInitPath(gitRoot: File, path: String): GitResult = GitResult("init", 0, "", "")
        override fun listSubmodulePaths(gitRoot: File): List<String> = listOf("SubA", "SubB")
        override fun listAllBranches(workDir: File): List<String> = listOf("main", "dev", "feature-x")
        override fun revParseHead(workDir: File): String? = "abc123"
        override fun repositoryIdentity(workDir: File): RepositoryIdentity =
            RepositoryIdentity(File(workDir, ".git").absolutePath, null)
        override fun registeredSubmodules(gitRoot: File): List<SubmoduleRegistration> =
            listSubmodulePaths(gitRoot).map { SubmoduleRegistration(it, it, ".") }
        override fun resetHard(workDir: File, revision: String) = GitResult("reset", 0, "", "")
        override fun cancel() = Unit
    }

    private val projectRoot: Path = Files.createTempDirectory("test-preflight")

    @Before
    fun setup() {
        initGitRepo(projectRoot.toFile())
        initGitRepo(projectRoot.resolve("SubA").toFile())
        initGitRepo(projectRoot.resolve("SubB").toFile())
    }

    private fun initGitRepo(dir: File) {
        dir.mkdirs()
        val proc = ProcessBuilder("git", "init")
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("git init should succeed in ${dir.absolutePath}: $out", 0, proc.waitFor())
    }

    @Test
    fun `probe returns correct count for preset with submodules`() {
        val preflight = SwitchPreflight(fakeGit)
        val preset = Preset("test", "dev", mapOf("SubA" to "dev", "SubB" to "feature-x"))
        val rows = preflight.probe(projectRoot, preset)
        assertEquals(3, rows.size)
        assertEquals(".", rows[0].path)
        assertEquals("SubA", rows[1].path)
        assertEquals("SubB", rows[2].path)
        assertEquals(projectRoot.fileName.toString(), rows[0].label)
        assertTrue("Main repo should be marked as main", rows[0].isMain)
        assertTrue(rows[0].needsSwitch)
    }

    @Test
    fun `probe detects missing directory`() {
        val preflight = SwitchPreflight(fakeGit)
        val preset = Preset("test", "dev", mapOf("Ghost" to "dev"))
        val rows = preflight.probe(projectRoot, preset)
        val ghost = rows.find { it.path == "Ghost" }
        assertNotNull("Ghost submodule should be in rows", ghost)
        assertFalse("Ghost should not exist", ghost!!.exists)
        assertEquals(-1, ghost.dirtyCount)
    }

    @Test
    fun `probe detects dirty repos`() {
        val dirtyGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun dirtyFileCount(workDir: File): Int = 3
        }
        val preflight = SwitchPreflight(dirtyGit)
        val preset = Preset("test", "main")
        val rows = preflight.probe(projectRoot, preset)
        assertEquals(3, rows[0].dirtyCount)
    }

    @Test
    fun `probe detects local-only branch`() {
        val localGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun localBranchExists(workDir: File, branch: String): Boolean = true
            override fun remoteBranchExists(workDir: File, branch: String): Boolean = false
        }
        val preflight = SwitchPreflight(localGit)
        val preset = Preset("test", "local-only")
        val rows = preflight.probe(projectRoot, preset)
        assertTrue("Should have local branch", rows[0].hasLocal)
        assertFalse("Should not have remote branch", rows[0].hasRemote)
        assertFalse("Should not be branchMissing", rows[0].branchMissing)
    }

    @Test
    fun `probe detects missing branch`() {
        val missingGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun localBranchExists(workDir: File, branch: String): Boolean = false
            override fun remoteBranchExists(workDir: File, branch: String): Boolean = false
        }
        val preflight = SwitchPreflight(missingGit)
        val preset = Preset("test", "no-branch")
        val rows = preflight.probe(projectRoot, preset)
        assertTrue("Should be branchMissing", rows[0].branchMissing)
    }

    @Test
    fun `probe needsSwitch is false when already on target`() {
        val preflight = SwitchPreflight(fakeGit)
        val preset = Preset("test", "main")  // target is main, current is main
        val rows = preflight.probe(projectRoot, preset)
        assertFalse("needsSwitch should be false", rows[0].needsSwitch)
    }

    @Test
    fun `probe converts ordinary git exception to fail-closed row`() {
        val throwingGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun dirtyFileCount(workDir: File): Int = throw java.io.IOException("git failed")
        }
        val failures = mutableListOf<Pair<String, Exception>>()
        val preflight = SwitchPreflight(throwingGit, onProbeFailure = { path, error ->
            failures += path to error
        })
        val preset = Preset("test", "main")
        val rows = preflight.probe(projectRoot, preset)
        assertEquals(1, rows.size)
        assertTrue("row should exist", rows[0].exists)
        assertEquals(-1, rows[0].dirtyCount)
        assertFalse(rows[0].hasLocal)
        assertFalse("probe error is unknown state, not a missing branch", rows[0].branchMissing)
        assertEquals("IOException: git failed", rows[0].probeError)
        assertEquals(listOf("."), failures.map { it.first })
        assertTrue(failures.single().second is java.io.IOException)
    }

    @Test
    fun `repository probe failure is not reported as a missing directory`() {
        val throwingGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                throw java.io.IOException("cannot inspect repo")
        }

        val row = SwitchPreflight(throwingGit).probe(projectRoot, Preset("test", "main")).single()

        assertTrue(row.exists)
        assertEquals("IOException: cannot inspect repo", row.probeError)
    }

    @Test
    fun `probe caps diagnostic text when git exception message is long`() {
        val throwingGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun dirtyFileCount(workDir: File): Int =
                throw IllegalStateException("x".repeat(400))
        }

        val rows = SwitchPreflight(throwingGit).probe(projectRoot, Preset("test", "main"))

        assertEquals(300, rows.single().probeError!!.length)
        assertTrue(rows.single().probeError!!.startsWith("IllegalStateException: "))
    }

    @Test
    fun `probe computes untracked collisions for a repo being switched`() {
        val collisionGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun dirtyFileCount(workDir: File): Int = 1
            override fun untrackedFiles(workDir: File): List<String> = listOf("Assets/Foo.meta", "src/dirty.kt")
            override fun targetBranchMatches(workDir: File, branch: String, paths: List<String>): List<String> =
                listOf("Assets/Foo.meta") // only the meta is tracked on the target branch
        }
        val rows = SwitchPreflight(collisionGit).probe(projectRoot, Preset("test", "dev"))
        assertEquals(setOf("Assets/Foo.meta"), rows.single().untrackedCollisions)
    }

    @Test
    fun `clean repo skips untracked collision query`() {
        val untrackedCalls = AtomicInteger(0)
        val cleanGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun untrackedFiles(workDir: File): List<String> {
                untrackedCalls.incrementAndGet()
                return listOf("Assets/Foo.meta")
            }
        }

        val rows = SwitchPreflight(cleanGit).probe(projectRoot, Preset("test", "dev"))

        assertTrue(rows.single().needsSwitch)
        assertEquals(emptySet<String>(), rows.single().untrackedCollisions)
        assertEquals(0, untrackedCalls.get())
    }

    @Test
    fun `no untracked files skips the target-branch query`() {
        val matches = AtomicInteger(0)
        val collisionGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun dirtyFileCount(workDir: File): Int = 1
            override fun untrackedFiles(workDir: File): List<String> = emptyList()
            override fun targetBranchMatches(workDir: File, branch: String, paths: List<String>): List<String> {
                matches.incrementAndGet()
                return emptyList()
            }
        }
        val rows = SwitchPreflight(collisionGit).probe(projectRoot, Preset("test", "dev"))
        assertEquals(emptySet<String>(), rows.single().untrackedCollisions)
        assertEquals(0, matches.get())
    }

    @Test
    fun `already-on-target repo does not run the collision query`() {
        val matches = AtomicInteger(0)
        val collisionGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun dirtyFileCount(workDir: File): Int = 1
            override fun untrackedFiles(workDir: File): List<String> = listOf("Assets/Foo.meta")
            override fun targetBranchMatches(workDir: File, branch: String, paths: List<String>): List<String> {
                matches.incrementAndGet()
                return emptyList()
            }
        }
        // target main == current main → needsSwitch false
        val rows = SwitchPreflight(collisionGit).probe(projectRoot, Preset("test", "main"))
        assertEquals(emptySet<String>(), rows.single().untrackedCollisions)
        assertEquals(0, matches.get())
    }

    @Test
    fun `missing branch does not run the collision query`() {
        val matches = AtomicInteger(0)
        val collisionGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun dirtyFileCount(workDir: File): Int = 1
            override fun localBranchExists(workDir: File, branch: String): Boolean = false
            override fun remoteBranchExists(workDir: File, branch: String): Boolean = false
            override fun untrackedFiles(workDir: File): List<String> = listOf("Assets/Foo.meta")
            override fun targetBranchMatches(workDir: File, branch: String, paths: List<String>): List<String> {
                matches.incrementAndGet()
                return emptyList()
            }
        }
        val rows = SwitchPreflight(collisionGit).probe(projectRoot, Preset("test", "no-branch"))
        assertEquals(emptySet<String>(), rows.single().untrackedCollisions)
        assertEquals(0, matches.get())
    }

    @Test
    fun `collision query failure degrades the row to fail-closed`() {
        val failingGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun dirtyFileCount(workDir: File): Int = 1
            override fun untrackedFiles(workDir: File): List<String> = listOf("Assets/Foo.meta")
            override fun targetBranchMatches(workDir: File, branch: String, paths: List<String>): List<String> =
                throw java.io.IOException("ls-tree failed")
        }
        val rows = SwitchPreflight(failingGit).probe(projectRoot, Preset("test", "dev"))
        assertEquals(-1, rows.single().dirtyCount)
        assertTrue(rows.single().probeError!!.startsWith("IOException: ls-tree failed"))
    }

    @Test(expected = OperationCancelledException::class)
    fun `probe rethrows cancellation instead of converting to row`() {
        // A cancelled read surfaces as OperationCancelledException (the git read boundary
        // converts it); it must abort the preflight, not degrade to a fail-closed row.
        val cancelledGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection =
                inspectPreflightFallback(workDir, targetBranches)

            override fun currentBranch(workDir: File): String? =
                throw OperationCancelledException("cancelled")
        }
        val preflight = SwitchPreflight(cancelledGit)
        preflight.probe(projectRoot, Preset("test", "main"))
    }

    @Test
    fun `probes independent repositories concurrently`() {
        val started = AtomicInteger(0)
        val bothStarted = CountDownLatch(1)
        val blockingGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection {
                if (started.incrementAndGet() == 2) bothStarted.countDown()
                if (!bothStarted.await(5, TimeUnit.SECONDS)) {
                    throw AssertionError("probes must overlap")
                }
                return GitRepositoryInspection(
                    isGitRepository = true,
                    currentBranch = "dev",
                    head = "abc123",
                    dirtyFileCount = 0,
                )
            }
        }

        val rows = SwitchPreflight(blockingGit).probe(
            projectRoot,
            Preset("test", "dev", mapOf("SubA" to "dev")),
        )

        assertEquals(listOf(".", "SubA"), rows.map { it.path })
        assertEquals(2, started.get())
    }

    @Test
    fun `probe keeps rows in target order while progress follows completion order`() {
        File(projectRoot.toFile(), "a").mkdirs()
        File(projectRoot.toFile(), "b").mkdirs()
        val firstProgress = CountDownLatch(1)
        val secondProgress = CountDownLatch(1)
        val orderedGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection {
                when (workDir.name) {
                    "b" -> Unit
                    "a" -> {
                        if (!firstProgress.await(5, TimeUnit.SECONDS)) {
                            throw AssertionError("b should be reported before a completes")
                        }
                    }
                    else -> {
                        if (!secondProgress.await(5, TimeUnit.SECONDS)) {
                            throw AssertionError("a should be reported before the main repository completes")
                        }
                    }
                }
                return GitRepositoryInspection(
                    isGitRepository = true,
                    currentBranch = "main",
                    head = "abc123",
                    dirtyFileCount = 0,
                )
            }
        }
        val progress = mutableListOf<Triple<Int, Int, String>>()

        val rows = SwitchPreflight(orderedGit).probe(
            projectRoot,
            Preset("test", "dev", linkedMapOf("a" to "dev", "b" to "dev")),
            onProgress = { index, total, label ->
                progress += Triple(index, total, label)
                if (progress.size == 1) firstProgress.countDown()
                if (progress.size == 2) secondProgress.countDown()
            },
        )

        assertEquals(listOf(".", "a", "b"), rows.map { it.path })
        assertEquals(listOf(0, 1, 2), progress.map { it.first })
        assertTrue(progress.all { it.second == 3 })
        assertEquals(listOf("b", "a", projectRoot.fileName.toString()), progress.map { it.third })
    }

    @Test
    fun `probe honors configured concurrency limit`() {
        val submodules = (1..5).associate { index ->
            File(projectRoot.toFile(), "sub-$index").mkdirs()
            "sub-$index" to "dev"
        }
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val twoActive = CountDownLatch(1)
        val boundedGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection {
                val current = active.incrementAndGet()
                maxActive.accumulateAndGet(current, ::maxOf)
                if (current == 2) twoActive.countDown()
                try {
                    assertTrue("two probes should overlap", twoActive.await(5, TimeUnit.SECONDS))
                    Thread.sleep(20)
                    return GitRepositoryInspection(
                        isGitRepository = true,
                        currentBranch = "dev",
                        head = "abc123",
                        dirtyFileCount = 0,
                    )
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        val rows = SwitchPreflight(boundedGit, maxConcurrency = 2).probe(
            projectRoot,
            Preset("test", "dev", submodules),
        )

        assertEquals(1 + submodules.size, rows.size)
        assertEquals(2, maxActive.get())
    }

    @Test
    fun `ordinary probe failure in parallel keeps other rows`() {
        File(projectRoot.toFile(), "bad").mkdirs()
        File(projectRoot.toFile(), "good").mkdirs()
        val failureThread = AtomicReference<Thread?>()
        val failedPaths = mutableListOf<String>()
        val mixedGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection {
                if (workDir.name == "bad") throw java.io.IOException("bad probe")
                return GitRepositoryInspection(
                    isGitRepository = true,
                    currentBranch = "dev",
                    head = "abc123",
                    dirtyFileCount = 0,
                )
            }
        }

        val rows = SwitchPreflight(
            mixedGit,
            onProbeFailure = { path, _ ->
                failedPaths += path
                failureThread.set(Thread.currentThread())
            },
        ).probe(projectRoot, Preset("test", "dev", mapOf("bad" to "dev", "good" to "dev")))

        assertEquals(listOf(".", "bad", "good"), rows.map { it.path })
        assertEquals(listOf("bad"), failedPaths)
        assertEquals(Thread.currentThread(), failureThread.get())
        assertTrue(rows[1].probeError!!.contains("bad probe"))
        assertEquals(null, rows[2].probeError)
    }

    @Test
    fun `operation cancellation aborts and interrupts in-flight probes`() {
        File(projectRoot.toFile(), "a").mkdirs()
        val started = CountDownLatch(2)
        val interrupted = CountDownLatch(2)
        val blockingGit = object : GitClient by fakeGit {
            override fun inspectPreflight(workDir: File, targetBranches: Set<String>): GitRepositoryInspection {
                started.countDown()
                try {
                    while (true) Thread.sleep(10)
                } catch (error: InterruptedException) {
                    interrupted.countDown()
                    throw OperationCancelledException("probe cancelled", error)
                }
            }
        }
        val control = object : OperationControl {
            @Volatile var cancelled = false
            override fun checkCancelled() {
                if (cancelled) throw OperationCancelledException("operation cancelled")
            }
            override val isCanceled: Boolean get() = cancelled
        }
        val failure = AtomicReference<Throwable?>()
        val caller = Thread {
            try {
                SwitchPreflight(blockingGit).probe(
                    projectRoot,
                    Preset("test", "dev", mapOf("a" to "dev")),
                    control,
                )
            } catch (error: Throwable) {
                failure.set(error)
            }
        }.apply { isDaemon = true }
        caller.start()
        try {
            assertTrue("probes should start", started.await(5, TimeUnit.SECONDS))
            control.cancelled = true
            caller.join(5_000)

            assertFalse("probe must return promptly after cancellation", caller.isAlive)
            assertTrue(failure.get() is OperationCancelledException)
            assertTrue("in-flight workers must be interrupted", interrupted.await(5, TimeUnit.SECONDS))
        } finally {
            control.cancelled = true
            caller.interrupt()
            caller.join(5_000)
        }
    }
}
