package dev.droidcue.app

import android.app.Application
import dev.droidcue.app.agent.RouteBudgetPolicy
import dev.droidcue.app.agent.TaskMemoryCard
import dev.droidcue.app.agent.TaskMemoryPolicy
import dev.droidcue.app.agent.TaskMemoryStore
import dev.droidcue.app.data.AppDatabase
import dev.droidcue.app.data.AppJson
import dev.droidcue.app.data.DbTaskMemoryStore
import dev.droidcue.app.data.TaskRecord
import dev.droidcue.app.data.TaskSource
import dev.droidcue.app.data.TaskStatus
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.task.DataClearBarrier
import dev.droidcue.app.task.EpochWriteOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * P2: task memory cards (previous successful exploration routes + failed branches).
 * Pure matching/hint policy plus SQLite persistence round-trip (cards, usage stats, task tree text).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TaskMemoryPolicyTest {
    private fun sampleSteps(): List<WorkflowStep> = listOf(
        WorkflowStep(type = "launch_app", label = "打开 指尖捕鱼", packageName = "com.example.game"),
        WorkflowStep(type = "tap", label = "点击 我的", packageName = "com.example.game"),
        WorkflowStep(type = "tap", label = "点击 签到", packageName = "com.example.game"),
    )

    private fun sampleCard(now: Long = 1_000_000L, instruction: String = "帮我在指尖捕鱼里签到"): TaskMemoryCard =
        TaskMemoryPolicy.buildCard(
            instruction = instruction,
            packageName = "com.example.game",
            steps = sampleSteps(),
            failedBranches = listOf("com.example.game → 动作「点击 活动」：无变化"),
            treeJson = "{\"rootKey\":\"A\"}",
            treeSummary = "探索树：共访问 3 个界面",
            now = now,
        )

    @Test
    fun normalizeIgnoresCaseWhitespaceAndPunctuation() {
        assertEquals("帮我在指尖捕鱼里签到", TaskMemoryPolicy.normalize("  帮我在指尖捕鱼里签到！ "))
        assertEquals("打开设置", TaskMemoryPolicy.normalize("打开 设置。"))
        assertEquals("helpmesignin", TaskMemoryPolicy.normalize("Help Me Sign In"))
    }

    @Test
    fun matchesExactContainmentAndSimilarityButNotDifferentTasks() {
        val now = 1_000_000L
        val card = sampleCard(now, "帮我在指尖捕鱼里签到")
        assertTrue(TaskMemoryPolicy.matches("帮我在指尖捕鱼里签到", card, now))
        assertTrue(TaskMemoryPolicy.matches("帮我在指尖捕鱼里签到！", card, now)) // punctuation-insensitive
        assertTrue(TaskMemoryPolicy.matches("帮我指尖捕鱼里签到", card, now)) // containment: 指尖捕鱼里签到
        assertTrue(TaskMemoryPolicy.matches("帮我在指尖捕鱼里签个到", card, now)) // bigram similarity >= threshold
        assertFalse(TaskMemoryPolicy.matches("打开设置", card, now))
        assertFalse(TaskMemoryPolicy.matches("帮我", card, now)) // too short
    }

    @Test
    fun expiredCardNeverMatches() {
        val now = 1_000_000L
        val card = sampleCard(now)
        val later = now + TaskMemoryPolicy.TTL_MS + 1
        assertTrue(TaskMemoryPolicy.matches(card.instruction, card, now))
        assertFalse(TaskMemoryPolicy.matches(card.instruction, card, later))
    }

    @Test
    fun bestMatchPrefersExactOverContainmentAndSimilarity() {
        val now = 1_000_000L
        val exact = sampleCard(now, "帮我在指尖捕鱼里签到")
        val longer = sampleCard(now, "帮我在指尖捕鱼里签到并领取奖励")
        val unrelated = sampleCard(now, "打开系统设置")
        val picked = TaskMemoryPolicy.bestMatch("帮我在指尖捕鱼里签到", listOf(longer, unrelated, exact), now)
        assertEquals(exact.id, picked?.id)
        assertNull(TaskMemoryPolicy.bestMatch("打开相册", listOf(exact, unrelated), now))
    }

    @Test
    fun reuseHintContainsStepsFailedBranchesAndUntrustedMarkers() {
        val card = sampleCard()
        val hint = TaskMemoryPolicy.reuseHint(card)
        assertTrue(hint.contains("上次成功路线"))
        assertTrue(hint.contains("不可信参考数据"))
        assertTrue(hint.contains("1. 打开 指尖捕鱼（com.example.game）"))
        assertTrue(hint.contains("2. 点击 我的（com.example.game）"))
        assertTrue(hint.contains("上次走不通"))
        assertTrue(hint.contains("点击 活动"))
        assertTrue(hint.contains(RouteBudgetPolicy.UNTRUSTED_OPEN))
    }

    @Test
    fun buildCardSanitizesBranchesAndSetsExpiry() {
        val now = 5_000L
        val card = TaskMemoryPolicy.buildCard(
            instruction = "  帮我完成签到  ",
            packageName = "com.example.game",
            steps = sampleSteps(),
            failedBranches = listOf("<bad>\nline"),
            treeJson = "{}",
            treeSummary = "树",
            now = now,
        )
        assertEquals("帮我完成签到", card.instruction)
        assertEquals(now + TaskMemoryPolicy.TTL_MS, card.expiresAt)
        assertTrue(card.failedBranches.single().contains("‹bad›"))
        assertFalse(card.failedBranches.single().contains('\n'))
    }

    @Test
    fun databaseStoreRoundTripAndUsageStats() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val db = AppDatabase(context)
        db.clearAllData()
        val store: TaskMemoryStore = DbTaskMemoryStore(db)
        val now = System.currentTimeMillis()
        val card = sampleCard(now, "帮我在指尖捕鱼里签到")
        store.save(card)

        val matched = store.findMatch("帮我 在指尖捕鱼里签到！", now + 10)
        assertNotNull(matched)
        assertEquals(card.steps, matched!!.steps)
        assertEquals(card.treeSummary, matched.treeSummary)

        // Saving the same normalized instruction updates the same row (same id, preserves stats).
        store.markUsed(card.id, now + 20)
        val refreshed = store.findMatch(card.instruction, now + 30)!!
        assertEquals(1, refreshed.useCount)
        assertEquals(now + 20, refreshed.lastUsedAt)
        val updated = TaskMemoryPolicy.buildCard(
            instruction = "帮我在指尖捕鱼里签到",
            packageName = "com.example.game",
            steps = sampleSteps().drop(1),
            failedBranches = emptyList(),
            treeJson = "{}",
            treeSummary = "新树",
            now = now + 40,
        )
        store.save(updated)
        val afterUpdate = store.findMatch(card.instruction, now + 50)!!
        assertEquals(card.id, afterUpdate.id)
        assertEquals(2, afterUpdate.steps.size)
        assertEquals("新树", afterUpdate.treeSummary)
        assertEquals(1, afterUpdate.useCount)
        assertEquals(1, db.listTaskMemories(now + 50).size)

        // Expired cards are hidden from the query and physically pruned.
        assertTrue(db.listTaskMemories(now + TaskMemoryPolicy.TTL_MS + 1_000_000L).isEmpty())
        assertNull(db.getTaskMemory(card.id))

        // Clear-all-data removes memory cards too.
        db.clearAllData()
        assertTrue(db.listTaskMemories(now + 50).isEmpty())
        db.close()
    }

    @Test
    fun taskExploreTreePersistsWithTaskRecord() {
        val context: Application = RuntimeEnvironment.getApplication()
        val db = AppDatabase(context)
        db.clearAllData()
        val now = System.currentTimeMillis()
        val record = TaskRecord(
            id = "t_tree_1",
            source = "app",
            instruction = "帮我在指尖捕鱼里签到",
            status = TaskStatus.SUCCEEDED,
            createdAt = now,
            startedAt = now,
            finishedAt = now,
            resultSummary = "已完成签到",
            handling = "ai",
            exploreTree = "探索树：共访问 3 个界面\n成功路径（起点 → 当前界面）：\n  [0] com.example.game",
        )
        db.saveTask(record)
        val loaded = db.getTask("t_tree_1")
        assertNotNull(loaded)
        assertEquals(record.exploreTree, loaded!!.exploreTree)

        // Failed tasks also persist the exploration tree for record detail display.
        val failed = record.copy(
            id = "t_tree_failed",
            status = TaskStatus.FAILED,
            error = "走不通",
            errorCode = "route_budget_exhausted",
            exploreTree = "探索树：共访问 2 个界面\n失败/无进展分支：\n  · 动作「点击 关闭」失败",
        )
        db.saveTask(failed)
        val loadedFailed = db.getTask("t_tree_failed")
        assertNotNull(loadedFailed)
        assertEquals(failed.exploreTree, loadedFailed!!.exploreTree)
        db.close()
    }

    @Test
    fun onlyManualPhoneAppSourceMayUseTaskMemory() {
        assertTrue(TaskMemoryPolicy.allowsSource(TaskSource.APP))
        assertFalse(TaskMemoryPolicy.allowsSource(TaskSource.MCP))
        assertFalse(TaskMemoryPolicy.allowsSource(TaskSource.WEB))
        assertFalse(TaskMemoryPolicy.allowsSource(TaskSource.VOICE))
        assertFalse(TaskMemoryPolicy.allowsSource(TaskSource.AUTOMATION))
    }

    @Test
    fun matchingRequiresPackageConsistencyAndTightensContainment() {
        val now = 1_000_000L
        val card = sampleCard(now, "帮我在指尖捕鱼里签到")
        assertFalse(TaskMemoryPolicy.matches(card.instruction, card, now, packageName = "com.other.app"))
        assertTrue(TaskMemoryPolicy.matches(card.instruction, card, now, packageName = "com.example.game"))
        assertNull(TaskMemoryPolicy.bestMatch(card.instruction, listOf(card), now, packageName = "com.other.app"))
        assertEquals(
            card.id,
            TaskMemoryPolicy.bestMatch(card.instruction, listOf(card), now, packageName = "com.example.game")?.id,
        )

        // Short instructions may not match via loose containment/prefix similarity.
        val shortCard = sampleCard(now, "打开设置")
        assertTrue(TaskMemoryPolicy.matches("打开设置", shortCard, now))
        assertFalse(TaskMemoryPolicy.matches("打开设置页面", shortCard, now))
        assertFalse(TaskMemoryPolicy.matches("打开设置里面的蓝牙", shortCard, now))
        assertFalse(TaskMemoryPolicy.matches("帮我打开设置", shortCard, now))
        assertFalse(TaskMemoryPolicy.matches("打开", shortCard, now))
    }

    @Test
    fun reuseHintWrapsStepLinesInUntrustedDelimitersAndCleansControlChars() {
        val card = TaskMemoryPolicy.buildCard(
            instruction = "帮我完成签到",
            packageName = "com.example.game",
            steps = listOf(
                WorkflowStep(type = "tap", label = "点击 <确定>\u0007", packageName = "com.example.game"),
            ),
            failedBranches = listOf("分支\u0001文本"),
            treeJson = "{}",
            treeSummary = "树",
            now = 1_000L,
        )
        val hint = TaskMemoryPolicy.reuseHint(card)
        val stepLine = hint.lines().first { it.startsWith(RouteBudgetPolicy.UNTRUSTED_OPEN) }
        assertTrue(stepLine.contains("‹确定›"))
        assertTrue(stepLine.endsWith(RouteBudgetPolicy.UNTRUSTED_CLOSE))
        assertFalse(hint.contains('\u0007'))
        assertFalse(hint.contains('\u0001'))
    }

    @Test
    fun buildCardCompactsTreeJsonWithoutTruncatingIntoInvalidJson() {
        val nodes = (1..120).map { i ->
            RouteBudgetPolicy.NodeRecord(
                key = "k$i",
                label = "界面$i",
                depth = i % 5,
                edges = (1..12).map { e ->
                    RouteBudgetPolicy.EdgeRecord(signature = "sig$e", label = "点击 $e", outcome = "no_change")
                },
            )
        }
        val snapshot = RouteBudgetPolicy.TreeSnapshot(rootKey = "k1", currentNodeKey = "k120", nodes = nodes)
        val raw = AppJson.encodeToString(RouteBudgetPolicy.TreeSnapshot.serializer(), snapshot)
        val card = TaskMemoryPolicy.buildCard(
            instruction = "帮我完成签到",
            packageName = "com.example.game",
            steps = sampleSteps(),
            failedBranches = emptyList(),
            treeJson = raw,
            treeSummary = "树",
            now = 1_000L,
        )
        assertTrue(card.treeJson.isNotBlank())
        assertFalse(card.treeJson.contains("\n"))
        val decoded = AppJson.decodeFromString(RouteBudgetPolicy.TreeSnapshot.serializer(), card.treeJson)
        assertEquals(TaskMemoryPolicy.MAX_TREE_JSON_NODES, decoded.nodes.size)
        assertTrue(decoded.nodes.all { it.edges.size <= TaskMemoryPolicy.MAX_TREE_JSON_EDGES_PER_NODE })

        // Invalid JSON and valid-but-oversized trees become empty, never a truncated invalid prefix.
        assertEquals("", TaskMemoryPolicy.compactTreeJson("{\"nodes\":[1,2"))
        val oversized = RouteBudgetPolicy.TreeSnapshot(
            nodes = listOf(RouteBudgetPolicy.NodeRecord(key = "k", label = "长".repeat(70_000))),
        )
        val oversizedRaw = AppJson.encodeToString(RouteBudgetPolicy.TreeSnapshot.serializer(), oversized)
        assertTrue(oversizedRaw.length > TaskMemoryPolicy.MAX_TREE_JSON_CHARS)
        assertEquals("", TaskMemoryPolicy.compactTreeJson(oversizedRaw))
    }

    @Test
    fun clearAllDataGenerationBlocksStaleMemoryWritesAndTouches() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val db = AppDatabase(context)
        val epoch0 = db.clearAllData()
        val barrier = FakeDataClearBarrier(epoch0)
        val store = DbTaskMemoryStore(db)
        store.attachBarrier(barrier)
        val now = System.currentTimeMillis()
        val oldCard = sampleCard(now, "帮我在指尖捕鱼里签到")
        store.save(oldCard, dataEpoch = epoch0)
        assertNotNull(store.findMatch(oldCard.instruction, now + 1))

        // Clear-all-data commits a new generation while the old task still holds epoch0.
        val epoch1 = db.clearAllData()
        barrier.epoch = epoch1
        val staleCard = sampleCard(now + 2, "帮我在指尖捕鱼里签到")
        store.save(staleCard, dataEpoch = epoch0)
        assertTrue("old-generation card must not resurrect after clear", db.listTaskMemories(now + 3).isEmpty())

        // Current-generation writes still work; old-generation markUsed is ignored.
        store.save(staleCard, dataEpoch = epoch1)
        val saved = store.findMatch(staleCard.instruction, now + 4)
        assertNotNull(saved)
        store.markUsed(saved!!.id, now + 5, dataEpoch = epoch0)
        assertEquals(0, store.findMatch(saved.instruction, now + 6)!!.useCount)
        store.markUsed(saved.id, now + 7, dataEpoch = epoch1)
        assertEquals(1, store.findMatch(saved.instruction, now + 8)!!.useCount)
        db.close()
    }

    private class FakeDataClearBarrier(@Volatile var epoch: Long) : DataClearBarrier {
        override fun currentDataEpoch(): Long = epoch

        override fun <T> withDataEpoch(epoch: Long, block: () -> T): T? = synchronized(this) {
            if (epoch != this.epoch) null else block()
        }

        override fun writeWorkflowEpoch(epoch: Long, block: () -> Unit): EpochWriteOutcome = synchronized(this) {
            if (epoch != this.epoch) {
                EpochWriteOutcome.STALE
            } else {
                block()
                EpochWriteOutcome.WRITTEN
            }
        }

        override fun <T> withCurrentDataEpoch(block: (Long) -> T): T = synchronized(this) { block(epoch) }
    }
}
