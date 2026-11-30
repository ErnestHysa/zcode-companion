package com.zcode.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.zcode.android.data.db.ZcodeDatabase
import com.zcode.android.data.repo.TaskRepositoryImpl
import com.zcode.android.domain.ids.EndpointId
import com.zcode.android.domain.ids.WorkspaceIdentityKey
import com.zcode.android.domain.model.Task
import com.zcode.android.domain.model.TaskStatus
import org.robolectric.RobolectricTestRunner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * F-VC54-E (found by reading during the 2026-11-29 pairing investigation):
 * `pruneWorkspacesExcept` (the F-P38-A ghost-key sweep) issued ONE
 * `DELETE … WHERE workspaceKey NOT IN (:keepKeys)` — SQLite binds ONE variable per
 * key, and the classic default cap is 999. A desktop serving >999 workspace keys
 * made every bootstrap throw (SQLiteException "too many variables") — the whole
 * bootstrap failed. Contract: the prune is CHUNKED and stays exact at any size
 * (this pin drives 1,100 stored keys vs a 2-key keep set — far over the cap —
 * and asserts exactly the 2 kept rows survive and the other 1,098 die).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class Pass0Vc54PruneChunkingTest {

    private lateinit var db: ZcodeDatabase
    private lateinit var tasks: TaskRepositoryImpl
    private val endpoint = EndpointId("ep-chunk")

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            ZcodeDatabase::class.java,
        ).allowMainThreadQueries().build()
        tasks = TaskRepositoryImpl(db)
    }

    @After
    fun tearDown() = db.close()

    private fun task(id: String, key: WorkspaceIdentityKey) = Task(
        taskId = id,
        title = "Task $id",
        status = TaskStatus.IDLE,
        workspace = key,
        createdAtMs = 1,
        updatedAtMs = System.currentTimeMillis(),
    )

    @Test
    fun `F-VC54-E - the prune is exact with 1100 stored keys vs a 2-key keep set`() = runBlocking {
        val keepA = WorkspaceIdentityKey("keep-a")
        val keepB = WorkspaceIdentityKey("keep-b")
        val total = 1_100
        val keepIds = setOf("t-keep-a-1", "t-keep-b-1")
        // 1,100 distinct workspace keys: keep-a/keep-b + 1,098 dead ones, one row each.
        for (i in 0 until total - 2) {
            val dead = WorkspaceIdentityKey("dead-ws-$i")
            tasks.replaceAll(endpoint, dead, listOf(task("t-dead-$i", dead)), etag = null, atMs = 1)
        }
        tasks.replaceAll(endpoint, keepA, listOf(task("t-keep-a-1", keepA)), etag = null, atMs = 2)
        tasks.replaceAll(endpoint, keepB, listOf(task("t-keep-b-1", keepB)), etag = null, atMs = 2)

        val dropped = tasks.pruneWorkspacesExcept(endpoint, setOf(keepA.raw, keepB.raw))

        assertTrue(
            "the prune must delete ALL dead keys ($dropped dropped; expected >= ${total - 2})",
            dropped >= total - 2,
        )
        val survivors = tasks.observeAllTasks(endpoint).first()
        assertEquals(
            "exactly the 2 kept rows survive",
            2,
            survivors.size,
        )
        assertTrue(
            "the kept keys' rows are the kept ones",
            survivors.all { it.taskId in keepIds },
        )
    }
}
