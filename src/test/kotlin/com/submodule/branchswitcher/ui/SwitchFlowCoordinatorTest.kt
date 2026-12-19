package com.submodule.branchswitcher.ui

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.submodule.branchswitcher.Bundle
import com.submodule.branchswitcher.git.FakeGitOperationSession
import com.submodule.branchswitcher.git.GitOperationSession
import com.submodule.branchswitcher.log.createStringAppender
import com.submodule.branchswitcher.log.newOperationContext
import com.submodule.branchswitcher.model.PreflightRow
import com.submodule.branchswitcher.model.Preset
import com.submodule.branchswitcher.operation.GitOperationResult
import com.submodule.branchswitcher.operation.GitOperationRunner
import com.submodule.branchswitcher.operation.OperationProgress
import com.submodule.branchswitcher.service.BranchSwitcherService
import com.submodule.branchswitcher.switch.CheckpointEntry
import com.submodule.branchswitcher.switch.OperationIssue
import com.submodule.branchswitcher.switch.SwitchExecutionResult
import com.submodule.branchswitcher.switch.SwitchExecutionStatus
import com.submodule.branchswitcher.switch.SwitchRecoveryOutcome
import com.submodule.branchswitcher.switch.SwitchState
import com.submodule.branchswitcher.workflow.TestOperationProgress
import com.submodule.branchswitcher.workflow.WriteOperationLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end decisions of the shared UI write path through a real project fixture.
 *
 * Preflight, preview confirmation, operation execution, VCS refresh, and UI delivery are
 * injected so the tests exercise the coordinator's own ordering: when the busy state is
 * claimed, what happens on lease rejection, when completion cleanup runs, and that a manual
 * rollback receives the execution result the failure notification captured.
 */
class SwitchFlowCoordinatorTest : BasePlatformTestCase() {

    fun testAcceptedSwitchClaimsBusyBeforeWorkAndReleasesOnCompletion() {
        val service = project.service<BranchSwitcherService>()
        val sink = RecordingSink()
        val gate = CountDownLatch(1)
        val runner = ScriptedOperationRunner(
            firstResult = successExecution(),
            gates = mapOf(0 to gate),
        )
        val busy = CopyOnWriteArrayList<Boolean>()
        val success = AtomicInteger()
        val finished = CountDownLatch(1)
        val preset = Preset(name = "Test", main = "main", submodules = emptyMap())
        val coordinator = newCoordinator(sink, runner)

        coordinator.runSwitchFlow(
            root = rootPath(),
            preset = preset,
            log = createStringAppender {},
            operationContext = newOperationContext("switch"),
            onSwitchStart = { busy += true },
            onSuccess = { success.incrementAndGet() },
            onFinished = {
                busy += false
                finished.countDown()
            },
        )

        awaitUntil("accepted switch must claim busy before starting work") { busy.toList() == listOf(true) }
        gate.countDown()
        assertTrue("switch should finish after its operation is released", finished.await(10, TimeUnit.SECONDS))
        assertEquals(listOf(true, false), busy.toList())
        assertEquals(1, success.get())
        assertEquals(listOf("Test" to preset.id), sink.history.toList())
        assertTrue(
            "success notification expected, got ${sink.infos}",
            sink.infos.any { it.title == Bundle.msg("switch.complete") },
        )
        assertLeaseReleased(service)
    }

    fun testRejectedSwitchDoesNotClaimBusyOrRunItsOperation() {
        val service = project.service<BranchSwitcherService>()
        val sink = RecordingSink()
        val runner = ScriptedOperationRunner(firstResult = successExecution())
        val busy = CopyOnWriteArrayList<Boolean>()
        val success = AtomicInteger()
        val coordinator = newCoordinator(sink, runner)
        val heldLease = service.tryAcquireWrite()
        assertNotNull("the test needs the write gate held to force a rejection", heldLease)

        try {
            coordinator.runSwitchFlow(
                root = rootPath(),
                preset = Preset(name = "Test", main = "main", submodules = emptyMap()),
                log = createStringAppender {},
                operationContext = newOperationContext("switch"),
                onSwitchStart = { busy += true },
                onSuccess = { success.incrementAndGet() },
                onFinished = { busy += false },
            )
            awaitUntil("the busy rejection notification should be delivered") { sink.warnings.isNotEmpty() }

            assertTrue(
                "the busy rejection should use the shared write-busy notice, got ${sink.warnings}",
                sink.warnings.any { it.title == Bundle.msg("notify.write.busy") },
            )
            assertTrue("a rejected switch must not claim busy state", busy.isEmpty())
            assertEquals("a rejected switch must not report success", 0, success.get())
            assertEquals("a rejected switch must never start its operation", 0, runner.callCount.get())
        } finally {
            heldLease?.close()
        }
    }

    fun testSwitchOperationFailureRunsCompletionCleanupOnceAndReleasesBusy() {
        val service = project.service<BranchSwitcherService>()
        val sink = RecordingSink()
        val gate = CountDownLatch(1)
        val runner = ScriptedOperationRunner(
            firstFailure = IllegalStateException("boom"),
            gates = mapOf(0 to gate),
        )
        val busy = CopyOnWriteArrayList<Boolean>()
        val finishCount = AtomicInteger()
        val finished = CountDownLatch(1)
        val logs = CopyOnWriteArrayList<String>()
        val coordinator = newCoordinator(sink, runner)

        coordinator.runSwitchFlow(
            root = rootPath(),
            preset = Preset(name = "Test", main = "main", submodules = emptyMap()),
            log = createStringAppender { logs += it },
            operationContext = newOperationContext("switch"),
            onSwitchStart = { busy += true },
            onFinished = {
                busy += false
                finishCount.incrementAndGet()
                finished.countDown()
            },
        )

        awaitUntil("accepted switch must claim busy before its operation starts") { busy.toList() == listOf(true) }
        gate.countDown()
        assertTrue("a failed switch operation must still schedule completion cleanup", finished.await(10, TimeUnit.SECONDS))
        awaitUntil("flush completion effects") { finishCount.get() == 1 && busy.toList() == listOf(true, false) }
        assertEquals(1, finishCount.get())
        assertTrue(
            "the failed job should be reported under the completion boundary, got $logs",
            logs.any { it.contains("switch completion failed") },
        )
        assertTrue("a failed switch must not claim a successful result", sink.infos.isEmpty())
        assertLeaseReleased(service)
    }

    fun testManualRollbackReceivesTheCapturedExecutionAndClaimsThenReleasesBusy() {
        val service = project.service<BranchSwitcherService>()
        val sink = RecordingSink()
        val initialGate = CountDownLatch(1)
        val rollbackGate = CountDownLatch(1)
        val runner = ScriptedOperationRunner(
            firstResult = failedExecution(),
            gates = mapOf(0 to initialGate, 2 to rollbackGate),
        )
        val busy = CopyOnWriteArrayList<Boolean>()
        val initialFinished = CountDownLatch(1)
        val branchChanged = AtomicInteger()
        val coordinator = newCoordinator(sink, runner, onRollbackInProgress = { busy += it })
        Files.createDirectories(rootPath().resolve("SubA"))

        coordinator.runSwitchFlow(
            root = rootPath(),
            preset = Preset(name = "Test", main = "main", submodules = mapOf("SubA" to "dev")),
            log = createStringAppender {},
            operationContext = newOperationContext("switch"),
            onSwitchStart = { busy += true },
            onSuccess = { branchChanged.incrementAndGet() },
            onFinished = {
                busy += false
                initialFinished.countDown()
            },
        )

        awaitUntil("failed switch must claim busy while its operation is gated") { busy.toList() == listOf(true) }
        initialGate.countDown()
        assertTrue("failed switch should reach its rollback offer", initialFinished.await(10, TimeUnit.SECONDS))
        awaitUntil("failed switch should offer one rollback action") { sink.rollbacks.size == 1 }
        assertEquals(listOf(true, false), busy.toList())
        val rollback = sink.rollbacks.single()
        busy.clear()

        rollback.onRollback()

        awaitUntil("manual rollback must claim busy after acquiring the write lease") {
            busy.toList() == listOf(true)
        }
        rollbackGate.countDown()
        awaitUntil("manual rollback must present its failure") { sink.errors.isNotEmpty() }
        awaitUntil("manual rollback must release busy after completion") {
            busy.toList() == listOf(true, false)
        }
        awaitUntil("a completed rollback must publish the restored branch state") {
            branchChanged.get() == 1
        }

        val outcomes = runner.executedResults.filterIsInstance<SwitchRecoveryOutcome>()
        assertEquals(
            "both automatic and manual recovery must receive the checkpointed SubA execution",
            listOf(listOf("SubA"), listOf("SubA")),
            outcomes.map { outcome -> outcome.issues.map(OperationIssue::repositoryPath) },
        )
        assertEquals(Bundle.msg("rollback.failed"), sink.errors.single().title)
        assertLeaseReleased(service)
    }

    fun testRejectedManualRollbackDoesNotClaimOrClearBusy() {
        val service = project.service<BranchSwitcherService>()
        val sink = RecordingSink()
        val initialGate = CountDownLatch(1)
        val runner = ScriptedOperationRunner(
            firstResult = failedExecution(),
            gates = mapOf(0 to initialGate),
        )
        val busy = CopyOnWriteArrayList<Boolean>()
        val initialFinished = CountDownLatch(1)
        val coordinator = newCoordinator(sink, runner, onRollbackInProgress = { busy += it })
        Files.createDirectories(rootPath().resolve("SubA"))

        coordinator.runSwitchFlow(
            root = rootPath(),
            preset = Preset(name = "Test", main = "main", submodules = mapOf("SubA" to "dev")),
            log = createStringAppender {},
            operationContext = newOperationContext("switch"),
            onSwitchStart = { busy += true },
            onFinished = {
                busy += false
                initialFinished.countDown()
            },
        )

        initialGate.countDown()
        assertTrue("failed switch should reach its rollback offer", initialFinished.await(10, TimeUnit.SECONDS))
        awaitUntil("failed switch should offer one rollback action") { sink.rollbacks.size == 1 }
        busy.clear()
        val heldLease = service.tryAcquireWrite()
        assertNotNull("the test needs the write gate held to force a rollback rejection", heldLease)

        try {
            sink.rollbacks.single().onRollback()
            awaitUntil("rejected rollback should report the busy notice") { sink.warnings.isNotEmpty() }

            assertTrue(
                "the rejected rollback should use the shared write-busy notice, got ${sink.warnings}",
                sink.warnings.any { it.title == Bundle.msg("notify.write.busy") },
            )
            assertTrue("a rejected rollback must not claim or clear busy, got $busy", busy.isEmpty())
            assertTrue("a rejected rollback must not present a rollback result", sink.errors.isEmpty())
            assertEquals("rejected rollback must not start a third operation", 2, runner.callCount.get())
        } finally {
            heldLease?.close()
        }
    }

    private fun newCoordinator(
        sink: RecordingSink,
        runner: GitOperationRunner,
        onRollbackInProgress: ((Boolean) -> Unit)? = null,
    ): SwitchFlowCoordinator {
        val service = project.service<BranchSwitcherService>()
        return SwitchFlowCoordinator(
            project = project,
            service = service,
            writeOperations = WriteOperationLauncher(
                scope = service.scope,
                tryAcquireWrite = service::tryAcquireWrite,
                dispatcher = Dispatchers.Unconfined,
            ),
            onRollbackInProgress = onRollbackInProgress,
            resultPresenter = SwitchResultPresenter(sink),
            probe = { _, _, _, _ -> listOf(readyRow()) },
            choosePreview = { _, _ ->
                ConfirmedSwitchPreview(onlyMetaDiscard = false, autoMetaDiscard = false)
            },
            operationRunnerFactory = { runner },
            scheduleUi = { it() },
            refreshVcs = { _, _, _, onUi -> onUi() },
        )
    }

    private fun rootPath(): Path = Path.of(requireNotNull(project.basePath))

    private fun readyRow(): PreflightRow = PreflightRow(
        label = "Test",
        path = ".",
        target = "main",
        exists = true,
        current = "main",
        dirtyCount = 0,
        hasLocal = true,
        hasRemote = false,
    )

    private fun successExecution(): SwitchExecutionResult = SwitchExecutionResult(
        status = SwitchExecutionStatus.SUCCESS,
        checkpoint = mapOf("." to CheckpointEntry(sha = "abc123", branch = "main")),
        state = SwitchState(),
    )

    private fun failedExecution(): SwitchExecutionResult = SwitchExecutionResult(
        status = SwitchExecutionStatus.FAILED,
        checkpoint = mapOf("SubA" to CheckpointEntry(sha = "abc123", branch = "dev")),
        state = SwitchState(),
    )

    private fun assertLeaseReleased(service: BranchSwitcherService) {
        val lease = service.tryAcquireWrite()
        assertNotNull("write lease should be free after completion", lease)
        lease?.close()
    }

    private fun awaitUntil(message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(message, condition())
    }
}

private data class RecordedNotice(val title: String, val content: String, val operationId: String)

private data class RecordedRollback(
    val title: String,
    val content: String,
    val onRollback: () -> Unit,
    val operationId: String,
)

/** Records every presenter delivery; no notification manager or UI is involved. */
private class RecordingSink : SwitchResultSink {
    override var currentWriteHolder: String? = null
    val infos = CopyOnWriteArrayList<RecordedNotice>()
    val warnings = CopyOnWriteArrayList<RecordedNotice>()
    val errors = CopyOnWriteArrayList<RecordedNotice>()
    val rollbacks = CopyOnWriteArrayList<RecordedRollback>()
    val history = CopyOnWriteArrayList<Pair<String, String>>()

    override fun info(title: String, content: String, operationId: String) {
        infos += RecordedNotice(title, content, operationId)
    }

    override fun warn(title: String, content: String, operationId: String) {
        warnings += RecordedNotice(title, content, operationId)
    }

    override fun error(title: String, content: String, operationId: String) {
        errors += RecordedNotice(title, content, operationId)
    }

    override fun rollbackAction(
        title: String,
        content: String,
        onRollback: () -> Unit,
        operationId: String,
    ) {
        rollbacks += RecordedRollback(title, content, onRollback, operationId)
    }

    override fun recordHistory(presetName: String, presetId: String) {
        history += presetName to presetId
    }
}

/**
 * Deterministic operation boundary: the first call returns a canned switch result (or
 * fails), later calls execute the real recovery body against an inert typed Git session.
 * Gates let a test hold work in flight until it has observed the caller's busy claim.
 */
private class ScriptedOperationRunner(
    private val firstResult: SwitchExecutionResult? = null,
    private val firstFailure: RuntimeException? = null,
    private val gates: Map<Int, CountDownLatch> = emptyMap(),
) : GitOperationRunner {
    val callCount = AtomicInteger()
    val executedResults = CopyOnWriteArrayList<Any?>()

    override suspend fun <T> run(
        title: String,
        block: (OperationProgress, GitOperationSession) -> T,
    ): GitOperationResult<T> = withContext(Dispatchers.IO) {
        val index = callCount.getAndIncrement()
        assertTrue("test gate $index was not released", gates[index]?.await(10, TimeUnit.SECONDS) ?: true)
        if (index == 0) {
            firstFailure?.let { throw it }
            @Suppress("UNCHECKED_CAST")
            GitOperationResult.Completed(requireNotNull(firstResult) as T)
        } else {
            val value = block(TestOperationProgress(), FakeGitOperationSession())
            executedResults += value
            GitOperationResult.Completed(value)
        }
    }

    override fun openOperation(): GitOperationSession = FakeGitOperationSession()

    private fun assertTrue(message: String, condition: Boolean) {
        if (!condition) throw AssertionError(message)
    }
}
