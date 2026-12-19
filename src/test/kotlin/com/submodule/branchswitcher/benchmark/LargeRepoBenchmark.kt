package com.submodule.branchswitcher.benchmark

import com.submodule.branchswitcher.git.impl.GitOps
import com.submodule.branchswitcher.git.impl.GIT_PROCESS_BACKGROUND_BUDGET
import com.submodule.branchswitcher.log.createStringAppender
import com.submodule.branchswitcher.model.DirtyAction
import com.submodule.branchswitcher.model.Preset
import com.submodule.branchswitcher.model.ResolvedSwitchRequest
import com.submodule.branchswitcher.model.SwitchOptions
import com.submodule.branchswitcher.switch.SwitchExecutor
import com.submodule.branchswitcher.switch.SwitchExecutionStatus
import com.submodule.branchswitcher.switch.SwitchPreflight
import com.submodule.branchswitcher.ui.BranchLoadCoordinator
import com.submodule.branchswitcher.ui.RemoteBranchCache
import com.submodule.branchswitcher.ui.SubmoduleRefreshOutcome
import com.submodule.branchswitcher.workflow.RepositoryStateDetector
import com.submodule.branchswitcher.workflow.RepositoryStateRefreshCoordinator
import com.submodule.branchswitcher.workflow.RepositoryStateSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manual wall-clock benchmark against real Git processes.
 *
 * Creates one main repository plus [BenchmarkOptions.repos] real registered
 * submodules backed by a local bare remote, then times production workflows:
 * - `preflight`: SwitchPreflight over every target while switching main -> dev
 * - `state-refresh`: RepositoryStateRefreshCoordinator over every target
 * - `refresh-all`: BranchLoadCoordinator.refreshRemoteSubmodules over every submodule
 * - `switch`: SwitchExecutor full pipeline switching every target main -> dev
 *
 * There are no timing assertions. Results are printed for local comparison and
 * the task is intentionally absent from `test` and `releaseCheck`.
 */
private class BenchmarkHarness(private val options: BenchmarkOptions) : AutoCloseable {
    private val workspace: Path = Files.createTempDirectory("branch-switcher-benchmark-")
    private val superproject: Path = workspace.resolve("super")
    private val submodulePaths: List<String> = (1..options.repos).map { "sub-$it" }
    private val registrations = submodulePaths.map { path ->
        com.submodule.branchswitcher.git.SubmoduleRegistration(
            path = path,
            sectionName = path,
            parentPath = "",
            url = workspace.resolve("remote.git").toAbsolutePath().toString(),
        )
    }
    private val preset = Preset(
        name = "benchmark",
        main = "dev",
        submodules = submodulePaths.associateWith { "dev" },
    )
    private val starts = AtomicInteger()
    private val git = GitOps(timeoutSeconds = 60) { builder ->
        starts.incrementAndGet()
        builder.start()
    }
    private val log = createStringAppender { }

    init {
        createWorkspace()
    }

    fun run() {
        println("=== Large-repo benchmark ===")
        println("submodules=${options.repos}, targets=${options.repos + 1}, " +
            "warmup=${options.warmup}, timedRuns=${options.runs}")
        println("git=${gitOutput(File("."), "--version")}, cpus=${Runtime.getRuntime().availableProcessors()}")
        println()
        println(
            String.format(
                Locale.ROOT,
                "%-14s %10s %10s %10s %10s",
                "scenario",
                "median",
                "min",
                "max",
                "git-starts",
            ),
        )

        measure("preflight", ::preflight)
        measure("state-refresh", ::stateRefresh)
        measure("refresh-all", ::refreshAll)
        measure("switch", ::switchAll)
    }

    private fun measure(name: String, body: () -> Unit) {
        repeat(options.warmup) {
            body()
        }
        val elapsedMillis = mutableListOf<Long>()
        val processStarts = mutableListOf<Int>()
        repeat(options.runs) {
            starts.set(0)
            val start = System.nanoTime()
            body()
            elapsedMillis += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            processStarts += starts.get()
        }
        val sorted = elapsedMillis.sorted()
        val median = sorted[sorted.size / 2]
        val startsSummary = processStarts.distinct().let { distinct ->
            if (distinct.size == 1) distinct.single().toString()
            else "${distinct.min()}..${distinct.max()}"
        }
        println(
            String.format(
                Locale.ROOT,
                "%-14s %8dms %8dms %8dms %10s",
                name,
                median,
                sorted.first(),
                sorted.last(),
                startsSummary,
            ),
        )
    }

    private fun preflight() {
        val operation = git.openOperation()
        val rows = try {
            SwitchPreflight(operation).probe(superproject, preset)
        } finally {
            operation.close()
        }
        check(rows.size == options.repos + 1) { "preflight returned ${rows.size} rows" }
        rows.forEach { row ->
            check(row.exists && row.probeError == null) { "preflight failed for ${row.path}: ${row.probeError}" }
            check(row.target == "dev") { "unexpected target for ${row.path}: ${row.target}" }
        }
    }

    private fun stateRefresh() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = RepositoryStateRefreshCoordinator(
            scope = scope,
            openOperation = { git.openOperation() },
            detector = RepositoryStateDetector(log),
            log = log,
            deliver = { it() },
            gitProcessBudget = GIT_PROCESS_BACKGROUND_BUDGET,
        )
        try {
            val finished = CountDownLatch(1)
            var snapshot: RepositoryStateSnapshot? = null
            val paths = listOf(".") + submodulePaths
            coordinator.refresh(superproject, paths) {
                snapshot = it
                finished.countDown()
            }
            check(finished.await(120, TimeUnit.SECONDS)) { "state refresh timed out" }
            val result = requireNotNull(snapshot)
            check(result.branches.size == paths.size) { "state refresh missed repositories" }
            result.branches.values.forEach { branch ->
                check(branch == "main") { "state refresh saw branch $branch, expected main" }
            }
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    private fun refreshAll() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = BranchLoadCoordinator(scope, openOperation = { git.openOperation() })
        try {
            val finished = CountDownLatch(1)
            var outcome: Result<SubmoduleRefreshOutcome>? = null
            coordinator.refreshRemoteSubmodules(
                superproject.toFile(),
                registrations,
                RemoteBranchCache(),
                log,
            ) { result ->
                outcome = result
                finished.countDown()
            }
            check(finished.await(120, TimeUnit.SECONDS)) { "refresh-all timed out" }
            val result = requireNotNull(outcome).getOrThrow()
            check(result.succeeded.size == options.repos) {
                "refresh-all succeeded=${result.succeeded.size}, failed=${result.failedPaths}"
            }
            check(result.succeeded.values.all { "dev" in it }) { "refresh-all missed dev branch" }
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    private fun switchAll() {
        resetToMain()
        val result = SwitchExecutor(
            projectRoot = superproject,
            log = log,
            git = git,
        ).execute(
            ResolvedSwitchRequest.from(
                preset,
                SwitchOptions(DirtyAction.Stash, pull = false, fetchFirst = true),
            ),
        )
        check(result.status == SwitchExecutionStatus.SUCCESS) {
            "switch failed: status=${result.status}, issues=${result.issues.map { "${it.repositoryPath}:${it.code}:${it.diagnostic}" }}"
        }
        check(branchOf(superproject) == "dev") { "main repository did not switch to dev" }
        submodulePaths.forEach { path ->
            check(branchOf(superproject.resolve(path)) == "dev") { "$path did not switch to dev" }
        }
    }

    private fun resetToMain() {
        gitOk(superproject.toFile(), "checkout", "--quiet", "main")
        submodulePaths.forEach { path ->
            gitOk(superproject.resolve(path).toFile(), "checkout", "--quiet", "main")
        }
    }

    private fun createWorkspace() {
        Files.createDirectories(superproject)
        val remote = workspace.resolve("remote.git").toFile()
        val seed = workspace.resolve("seed").toFile()
        remote.mkdirs()
        gitOk(remote, "init", "--bare", "--quiet")

        seed.mkdirs()
        gitOk(seed, "init", "--quiet")
        gitOk(seed, "config", "user.email", "benchmark@example.com")
        gitOk(seed, "config", "user.name", "Benchmark")
        gitOk(seed, "config", "core.autocrlf", "false")
        gitOk(seed, "checkout", "--quiet", "-b", "main")
        File(seed, "README.md").writeText("# benchmark\n")
        gitOk(seed, "add", "README.md")
        gitOk(seed, "commit", "--quiet", "-m", "initial")
        gitOk(seed, "branch", "dev")
        gitOk(seed, "remote", "add", "origin", remote.absolutePath)
        gitOk(seed, "push", "--quiet", "origin", "main", "dev")

        gitOk(File("."), "clone", "--quiet", "--branch", "main", remote.absolutePath, superproject.toString())
        gitOk(superproject.toFile(), "config", "user.email", "benchmark@example.com")
        gitOk(superproject.toFile(), "config", "user.name", "Benchmark")
        gitOk(superproject.toFile(), "config", "core.autocrlf", "false")
        submodulePaths.forEach { path ->
            gitOk(
                superproject.toFile(),
                "-c", "protocol.file.allow=always",
                "submodule", "add", "--quiet", "--branch", "main", remote.absolutePath, path,
            )
        }
        gitOk(superproject.toFile(), "commit", "--quiet", "-m", "register submodules")
        // Create dev up front so warmup and timed switch runs take the same local-branch
        // checkout path instead of the first run creating tracking branches.
        submodulePaths.forEach { path ->
            gitOk(superproject.resolve(path).toFile(), "branch", "dev")
        }
        // Both branches must carry the same registered topology: switching main or a
        // submodule to dev must not drop .gitmodules from the benchmark fixture.
        gitOk(superproject.toFile(), "push", "--quiet", "origin", "main")
        gitOk(superproject.toFile(), "branch", "dev")
        gitOk(superproject.toFile(), "push", "--quiet", "origin", "dev")
        gitOk(superproject.toFile(), "fetch", "--quiet", "origin")
    }

    private fun branchOf(directory: Path): String =
        gitOutput(directory.toFile(), "branch", "--show-current")

    private fun gitOk(directory: File, vararg args: String): String {
        val result = runGit(directory, *args)
        check(result.first == 0) {
            "git ${args.joinToString(" ")} failed in ${directory.absolutePath} (${result.first}): ${result.second}"
        }
        return result.second
    }

    private fun gitOutput(directory: File, vararg args: String): String =
        runGit(directory, *args).also { result ->
            check(result.first == 0) { "git ${args.joinToString(" ")} failed: ${result.second}" }
        }.second

    private fun runGit(directory: File, vararg args: String): Pair<Int, String> {
        val process = ProcessBuilder(listOf("git") + args)
            .directory(directory)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        return process.waitFor() to output
    }

    override fun close() {
        runCatching { workspace.toFile().deleteRecursively() }
    }

}

class LargeRepoBenchmark {
    @Test
    fun runBenchmark() {
        assumeTrue(
            "Manual benchmark is opt-in: run ./gradlew benchmark",
            System.getProperty("benchmarkEnabled") == "true",
        )
        BenchmarkHarness(
            BenchmarkOptions(
                repos = intProperty("benchmarkRepos", default = 20, minimum = 1),
                runs = intProperty("benchmarkRuns", default = 3, minimum = 1),
                warmup = intProperty("benchmarkWarmup", default = 1, minimum = 0),
            ),
        ).use { it.run() }
    }
}

data class BenchmarkOptions(
    val repos: Int = 20,
    val runs: Int = 3,
    val warmup: Int = 1,
) {
    init {
        require(repos > 0) { "repos must be positive" }
        require(runs > 0) { "runs must be positive" }
        require(warmup >= 0) { "warmup must not be negative" }
    }
}

private fun intProperty(name: String, default: Int, minimum: Int): Int {
    val raw = System.getProperty(name) ?: return default
    val value = raw.toIntOrNull() ?: error("$name must be an integer, got '$raw'")
    require(value >= minimum) { "$name must be >= $minimum, got $value" }
    return value
}
