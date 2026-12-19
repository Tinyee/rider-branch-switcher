package com.submodule.branchswitcher.workflow

import com.submodule.branchswitcher.git.FakeGitOperationSession
import com.submodule.branchswitcher.git.GitOperationProvider
import com.submodule.branchswitcher.git.GitOperationSession
import com.submodule.branchswitcher.git.GitResult
import com.submodule.branchswitcher.git.IndexLockBlockedException
import com.submodule.branchswitcher.git.RepositoryIdentity
import com.submodule.branchswitcher.git.SubmoduleRegistration
import com.submodule.branchswitcher.log.createStringAppender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SingleRepositorySwitcherTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `busy result does not open a Git operation`() = runBlocking {
        val git = RecordingGit()
        val switcher = switcher(git, tryAcquireWrite = { null })

        var callbackInvoked = false
        val job = switcher.start(
            this,
            temp.newFolder("root").toPath(),
            "module",
            "dev",
            "Switching",
        ) { callbackInvoked = true }

        assertNull(job)
        assertFalse(callbackInvoked)
        assertEquals(0, git.openCount)
    }

    @Test
    fun `skip checks preserve not initialized dirty and current branch precedence`() = runBlocking {
        val root = temp.newFolder("root")
        val git = RecordingGit()
        var leaseCloseCount = 0
        val switcher = switcher(
            git,
            tryAcquireWrite = { countingLease { leaseCloseCount++ } },
        )

        val missing = runSwitch(switcher, root.toPath(), "module", "dev")
        root.resolve("module").mkdirs()
        git.dirty = true
        val dirty = runSwitch(switcher, root.toPath(), "module", "dev")
        git.dirty = false
        git.branch = "dev"
        val current = runSwitch(switcher, root.toPath(), "module", "dev")

        assertEquals(
            SingleRepositorySwitchResult.Skipped(SingleRepositorySkipReason.NOT_INITIALIZED),
            missing,
        )
        assertEquals(SingleRepositorySwitchResult.Skipped(SingleRepositorySkipReason.DIRTY), dirty)
        assertEquals(
            SingleRepositorySwitchResult.Skipped(SingleRepositorySkipReason.ALREADY_ON_TARGET),
            current,
        )
        assertEquals(3, leaseCloseCount)
    }

    @Test
    fun `local branch is preferred and checkout result is returned`() = runBlocking {
        val root = temp.newFolder("root")
        root.resolve("module").mkdirs()
        val git = RecordingGit().apply {
            localBranchExists = true
            remoteBranchExists = true
        }
        val logs = mutableListOf<String>()
        val switcher = switcher(git, logs = logs)

        val result = runSwitch(switcher, root.toPath(), "module", "dev")

        assertTrue(result is SingleRepositorySwitchResult.Success)
        assertEquals(1, git.checkoutExistingCount)
        assertEquals(0, git.checkoutRemoteCount)
        val operationId = Regex("\\[single-switch-[0-9a-f]{8}]").find(logs.first())?.value
        assertTrue(operationId != null)
        assertTrue(logs.any { it.startsWith("$operationId operation started: root=") })
        assertTrue(logs.any { it.startsWith("$operationId operation finished: status=success") })
    }

    @Test
    fun `obsolete or unassociated retained worktree is never switched`() = runBlocking {
        val root = temp.newFolder("root")
        root.resolve("module").mkdirs()
        val git = RecordingGit().apply {
            registeredPaths = emptySet()
            localBranchExists = true
        }

        val unregistered = runSwitch(switcher(git), root.toPath(), "module", "dev")
        git.registeredPaths = setOf("module")
        git.identity = RepositoryIdentity("standalone", null)
        val unassociated = runSwitch(switcher(git), root.toPath(), "module", "dev")

        assertEquals(
            SingleRepositorySwitchResult.Skipped(SingleRepositorySkipReason.NOT_REGISTERED),
            unregistered,
        )
        assertEquals(
            SingleRepositorySwitchResult.Skipped(SingleRepositorySkipReason.UNASSOCIATED),
            unassociated,
        )
        assertEquals(0, git.checkoutExistingCount)
        assertEquals(0, git.checkoutRemoteCount)
    }

    @Test
    fun `missing branch and failed checkout remain Git failures`() = runBlocking {
        val root = temp.newFolder("root")
        root.resolve("module").mkdirs()
        val git = RecordingGit()
        val switcher = switcher(git)

        val missing = runSwitch(switcher, root.toPath(), "module", "dev")
        git.localBranchExists = true
        git.checkoutResult = GitResult("checkout", 1, "", "failed")
        val failed = runSwitch(switcher, root.toPath(), "module", "dev")

        assertTrue(missing is SingleRepositorySwitchResult.GitFailure)
        assertEquals(
            "branch dev not found (local and remote both missing)",
            (missing as SingleRepositorySwitchResult.GitFailure).result.stderr,
        )
        assertTrue(failed is SingleRepositorySwitchResult.GitFailure)
        assertEquals("failed", (failed as SingleRepositorySwitchResult.GitFailure).result.stderr)
    }

    @Test
    fun `stale index lock blocks checkout with an actionable failure`() = runBlocking {
        val root = temp.newFolder("root")
        root.resolve("module").mkdirs()
        val git = RecordingGit().apply {
            localBranchExists = true
            indexLockPath = "/repo/.git/index.lock"
        }
        val logs = mutableListOf<String>()
        val switcher = switcher(git, logs = logs)

        val result = runSwitch(switcher, root.toPath(), "module", "dev")

        assertEquals(SingleRepositorySwitchResult.LockBlocked("/repo/.git/index.lock"), result)
        assertEquals(0, git.checkoutExistingCount)
        assertEquals(0, git.checkoutRemoteCount)
        assertTrue(logs.any { it.contains("stale index.lock blocks checkout") })
    }

    @Test
    fun `lock appearing after the gate check still blocks the checkout`() = runBlocking {
        val root = temp.newFolder("root")
        root.resolve("module").mkdirs()
        val git = RecordingGit().apply {
            localBranchExists = true
            indexLockPath = "/repo/.git/index.lock"
            lockAppearsAfterGate = true
        }
        val logs = mutableListOf<String>()
        val switcher = switcher(git, logs = logs)

        val result = runSwitch(switcher, root.toPath(), "module", "dev")

        assertEquals(SingleRepositorySwitchResult.LockBlocked("/repo/.git/index.lock"), result)
        assertEquals(0, git.checkoutExistingCount)
        assertEquals(0, git.checkoutRemoteCount)
        assertTrue(logs.any { it.contains("stale index.lock blocks checkout") })
    }

    @Test
    fun `cancellation and invalid path close their write leases`() = runBlocking {
        val root = temp.newFolder("root")
        root.resolve("module").mkdirs()
        val git = RecordingGit()
        var leaseCloseCount = 0
        val cancelled = runSwitch(switcher(
            git,
            tryAcquireWrite = { countingLease { leaseCloseCount++ } },
            completion = TestOperationCompletion.CANCEL_BEFORE,
        ), root.toPath(), "module", "dev")
        val invalid = runSwitch(switcher(
            git,
            tryAcquireWrite = { countingLease { leaseCloseCount++ } },
        ), root.toPath(), "../escape", "dev")

        assertEquals(SingleRepositorySwitchResult.Cancelled, cancelled)
        assertTrue(invalid is SingleRepositorySwitchResult.Unexpected)
        assertEquals(2, leaseCloseCount)
    }

    @Test
    fun `result callback runs after the write lease is released`() = runBlocking {
        val root = temp.newFolder("root")
        root.resolve("module").mkdirs()
        val git = RecordingGit().apply { localBranchExists = true }
        var leaseHeld = true
        val callbackObservedReleasedLease = CompletableDeferred<Boolean>()
        val switcher = switcher(
            git,
            tryAcquireWrite = { countingLease { leaseHeld = false } },
        )

        check(
            switcher.start(this, root.toPath(), "module", "dev", "Switching") {
                callbackObservedReleasedLease.complete(!leaseHeld)
            } != null,
        )

        assertTrue(callbackObservedReleasedLease.await())
    }

    @Test
    fun `unexpected failure in the result callback is observed on the job`() = runBlocking {
        val root = temp.newFolder("root")
        root.resolve("module").mkdirs()
        val git = RecordingGit().apply { localBranchExists = true }
        val logs = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val switcher = switcher(git, logs = logs)

        val job = switcher.start(scope, root.toPath(), "module", "dev", "Switching") { error("callback boom") }
        assertNotNull(job)

        withTimeout(5_000) {
            while (logs.none { it.contains("single-repository switch failed") }) delay(10)
        }
    }

    private suspend fun CoroutineScope.runSwitch(
        switcher: SingleRepositorySwitcher,
        root: java.nio.file.Path,
        path: String,
        target: String,
    ): SingleRepositorySwitchResult {
        val result = CompletableDeferred<SingleRepositorySwitchResult>()
        check(switcher.start(this, root, path, target, "Switching") { result.complete(it.result) } != null)
        return result.await()
    }

    private fun switcher(
        git: RecordingGit,
        tryAcquireWrite: () -> AutoCloseable? = { countingLease {} },
        completion: TestOperationCompletion = TestOperationCompletion.COMPLETE,
        logs: MutableList<String>? = null,
    ) = SingleRepositorySwitcher(
        operations = TestGitOperationRunner(git.provider, completion),
        tryAcquireWrite = tryAcquireWrite,
        log = createStringAppender { message -> logs?.add(message) },
    )

    private fun countingLease(onClose: () -> Unit) = AutoCloseable(onClose)

    private class RecordingGit {
        var dirty = false
        var branch = "main"
        var localBranchExists = false
        var remoteBranchExists = false
        var checkoutResult = GitResult("checkout", 0, "", "")
        var registeredPaths: Set<String>? = null
        var identity: RepositoryIdentity? = null
        var indexLockPath: String? = null
        var lockAppearsAfterGate = false
        private var lockQueries = 0
        var openCount = 0
        var checkoutExistingCount = 0
        var checkoutRemoteCount = 0

        val provider = object : GitOperationProvider {
            override fun openOperation(): GitOperationSession {
                openCount++
                return newOperation()
            }
        }

        private fun newOperation(): GitOperationSession {
            return object : FakeGitOperationSession() {
                // Simulates the git-layer index-mutation funnel: the pre-mutation check lets
                // the first query pass (lockAppearsAfterGate), the funnel's immediate re-check
                // before the write sees the lock and throws.
                fun currentLock(): String? {
                    lockQueries++
                    return when {
                        !lockAppearsAfterGate -> indexLockPath
                        lockQueries == 1 -> null
                        else -> indexLockPath
                    }
                }

                override fun close() = Unit

                override fun cancel() = Unit

                override fun registeredSubmodules(gitRoot: java.io.File): List<SubmoduleRegistration> =
                    (registeredPaths ?: setOf("module")).map { path ->
                        SubmoduleRegistration(path, path.substringAfterLast('/'), ".")
                    }

                override fun repositoryIdentity(workDir: java.io.File): RepositoryIdentity =
                    identity ?: defaultIdentity(workDir)

                override fun isGitRepo(workDir: java.io.File): Boolean = true

                override fun isDirty(workDir: java.io.File): Boolean = dirty

                override fun currentBranch(workDir: java.io.File): String = branch

                override fun indexLockFile(workDir: java.io.File): String? = currentLock()

                override fun localBranchExists(workDir: java.io.File, branch: String): Boolean = localBranchExists

                override fun remoteBranchExists(workDir: java.io.File, branch: String): Boolean = remoteBranchExists

                override fun checkoutExisting(workDir: java.io.File, branch: String): GitResult {
                    currentLock()?.let { throw IndexLockBlockedException(workDir, it) }
                    checkoutExistingCount++
                    return checkoutResult
                }

                override fun checkoutFromRemote(workDir: java.io.File, branch: String): GitResult {
                    currentLock()?.let { throw IndexLockBlockedException(workDir, it) }
                    checkoutRemoteCount++
                    return checkoutResult
                }
            }
        }

        private fun defaultIdentity(workDir: java.io.File): RepositoryIdentity =
            if (workDir.name == "module") {
                RepositoryIdentity(
                    workDir.parentFile.resolve(".git/modules/module").canonicalPath,
                    workDir.parentFile.canonicalPath,
                )
            } else {
                RepositoryIdentity(workDir.resolve(".git").canonicalPath, null)
            }
    }

}
