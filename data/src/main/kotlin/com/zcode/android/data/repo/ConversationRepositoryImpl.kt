package com.zcode.android.data.repo

import androidx.room.withTransaction
import com.zcode.android.data.db.ConversationRowEntity
import com.zcode.android.data.db.ConversationSessionMetaEntity
import com.zcode.android.data.db.ZcodeDatabase
import com.zcode.android.domain.ids.SessionId
import com.zcode.android.domain.model.ConversationRow
import com.zcode.android.domain.model.RowDecodeException
import com.zcode.android.domain.repo.ConversationCacheBounds
import com.zcode.android.domain.repo.ConversationRepository
import com.zcode.android.domain.repo.ConversationStoreOp
import com.zcode.android.domain.repo.StoreApplyResult
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Conversation page-cache repository (§17.3 row 2) — the PERSISTENT store behind the
 * Phase 5 projection reducers. Store-level rules implemented here (§15.5/§19.4):
 *  - snapshots REPLACE atomically (all rows for the session in one transaction);
 *  - ANY other op whose logEpoch ≠ cached epoch is REJECTED with zero mutation
 *    (never merge ambiguous state — §15-S9/S10; the caller escalates to resync);
 *  - per-session row bound enforced on every write (§17.3 "≤ 2 × render window +
 *    1 page"; INV-5), evicting the OLDEST cached rows beyond the newest bound;
 *  - decode faults on cached rows are dropped + COUNTED (INV-8), never crash reads.
 */
class ConversationRepositoryImpl(
    private val db: ZcodeDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) : ConversationRepository {

    private val dao = db.conversationDao()
    private val jsonParser = Json
    private val droppedDecodeCounter = AtomicLong(0)

    /** INV-8 observability: cached rows that failed tolerant decode (diagnostics). */
    val droppedDecodeCount: Long get() = droppedDecodeCounter.get()

    override fun observeRows(sessionId: SessionId): Flow<List<ConversationRow>> =
        dao.observeRows(sessionId.raw).map { rows -> rows.mapNotNull { it.toDomain() } }

    override fun observeEpoch(sessionId: SessionId): Flow<String?> = dao.observeEpochInternal(sessionId.raw)

    override suspend fun currentEpoch(sessionId: SessionId): String? = dao.meta(sessionId.raw)?.logEpoch

    override suspend fun apply(op: ConversationStoreOp): StoreApplyResult = when (op) {
        is ConversationStoreOp.SnapshotArrived -> applySnapshot(op)
        is ConversationStoreOp.PageFetched -> applyPage(op)
        is ConversationStoreOp.RowUpserted -> applyGuarded(op) { rows ->
            dao.insertRows(rows.map { it.toEntity(op) })
        }
        is ConversationStoreOp.RowRemoved -> applyGuardedUnit(op) {
            dao.deleteFromRow(op.sessionId.raw, op.fromRowId)
            true
        }
        is ConversationStoreOp.RowTextAppended -> applyGuardedUnit(op) {
            dao.appendText(op.sessionId.raw, op.rowId) { currentJson ->
                appendTextToJson(currentJson, op.append, op.path)
            }
        }
    }

    private suspend fun applySnapshot(op: ConversationStoreOp.SnapshotArrived): StoreApplyResult {
        val previous = dao.meta(op.sessionId.raw)?.logEpoch
        db.withTransaction {
            dao.deleteAllRows(op.sessionId.raw)
            dao.putMeta(ConversationSessionMetaEntity(op.sessionId.raw, op.logEpoch, clock()))
            dao.insertRows(op.rows.map { it.toEntity(op) })
            enforceBound(op.sessionId.raw)
        }
        return StoreApplyResult.Replaced(previous)
    }

    /**
     * FIELD-KILLER #12 (2026-09-30, vc17 field — the last history blocker): history
     * pages are a STATELESS, rowId-keyed read-model merge. The desktop's own schema
     * says so (transport.ts: "无 index 语义：全序 = rowId 升序；客户端按 rowId 键控合并")
     * — and its `atLogEpoch` ROTATES ROUTINELY (field: storeEpoch=muoigucv-311q8zta vs
     * pageEpoch=muoj84cf-hyqqz4x6 ten seconds later, on a live untouched conversation),
     * so the former epoch gate discarded EVERY page → "changed on desktop" → history
     * dead-ended. Merge by rowId, epoch-agnostic; the meta epoch (governing the LIVE
     * delta/subscription pipeline, §15-S9) is adopted when fresh and left alone
     * otherwise.
     */
    private suspend fun applyPage(op: ConversationStoreOp.PageFetched): StoreApplyResult {
        val current = dao.meta(op.sessionId.raw)
        db.withTransaction {
            if (current == null) {
                dao.putMeta(ConversationSessionMetaEntity(op.sessionId.raw, op.logEpoch, clock()))
            }
            dao.insertRows(op.rows.map { it.toEntity(op) })
            // F-37-D (vc52 Phase 10): NO enforceBound here — the page just fetched is
            // the OLDEST thing in the store, so "keep the newest cap" deleted it in the
            // same transaction (insert 50 into a full 320-row store → evict the 50
            // oldest = exactly the fetched page; load-earlier was a self-evicting
            // no-op). The bound contract for a user-driven backward page is
            // [page ∪ newest cap]: the fetched range survives contiguously (two pages
            // of paging stay gap-free), the §17.3 cap keeps governing the LIVE tail —
            // every other op path (snapshot/delta) still evicts to cap, so a paging
            // session is re-bounded by the next snapshot and stream churn keeps the
            // tail honest. The store between pages is therefore cap + fetched pages,
            // contiguous by construction (pages land strictly-older adjacent).
        }
        return StoreApplyResult.Applied
    }

    /** Epoch-guarded ops carrying rows: adopt epoch when the session is fresh. */
    private suspend fun applyGuarded(
        op: ConversationStoreOp,
        write: suspend (rows: List<ConversationRow>) -> Unit,
    ): StoreApplyResult {
        val current = dao.meta(op.sessionId.raw)
        if (current != null && current.logEpoch != op.logEpoch) {
            return StoreApplyResult.EpochRejected(current.logEpoch)
        }
        val rows = op.rowsList()
        db.withTransaction {
            if (current == null) {
                dao.putMeta(ConversationSessionMetaEntity(op.sessionId.raw, op.logEpoch, clock()))
            }
            write(rows)
            enforceBound(op.sessionId.raw)
        }
        return StoreApplyResult.Applied
    }

    private suspend fun applyGuardedUnit(
        op: ConversationStoreOp,
        write: suspend () -> Boolean,
    ): StoreApplyResult {
        val current = dao.meta(op.sessionId.raw)
        if (current != null && current.logEpoch != op.logEpoch) {
            return StoreApplyResult.EpochRejected(current.logEpoch)
        }
        return db.withTransaction {
            if (current == null) {
                dao.putMeta(ConversationSessionMetaEntity(op.sessionId.raw, op.logEpoch, clock()))
            }
            if (write()) StoreApplyResult.Applied else StoreApplyResult.Dropped
        }
    }

    /** §17.3 bound: keep the newest [ConversationCacheBounds.MAX_CACHED_ROWS_PER_SESSION]. */
    private suspend fun enforceBound(sessionId: String) {
        val victims = dao.rowIdsBeyondCap(sessionId, ConversationCacheBounds.MAX_CACHED_ROWS_PER_SESSION)
        if (victims.isNotEmpty()) dao.deleteRowIds(sessionId, victims)
    }

    override suspend fun cachedRowCount(sessionId: SessionId): Int = dao.countRows(sessionId.raw)

    override suspend fun minCachedRowId(sessionId: SessionId): Long? = dao.minRowId(sessionId.raw)

    override suspend fun maxCachedRowId(sessionId: SessionId): Long? = dao.maxRowId(sessionId.raw)

    // ------------------------------------------------------------------ mapping

    private fun ConversationRowEntity.toDomain(): ConversationRow? = try {
        val obj = jsonParser.parseToJsonElement(this.json)
        ConversationRow.Decoder.decode(obj as? JsonObject ?: return null.also { droppedDecodeCounter.incrementAndGet() })
    } catch (e: Exception) {
        // corrupted cached row (bad JSON or known-kind schema violation): dropped +
        // COUNTED, never crashes the read (INV-8/§39.3 — safe reject; resync is the cure)
        droppedDecodeCounter.incrementAndGet()
        null
    }

    private fun ConversationRow.toEntity(op: ConversationStoreOp): ConversationRowEntity = ConversationRowEntity(
        sessionId = op.sessionId.raw,
        rowId = rowId,
        turnId = turnId,
        kind = kind,
        json = raw.toString(),
        createdAtSeq = createdAtSeq,
    )

    private fun ConversationStoreOp.rowsList(): List<ConversationRow> = when (this) {
        is ConversationStoreOp.PageFetched -> rows
        is ConversationStoreOp.RowUpserted -> listOf(row)
        else -> emptyList()
    }

    /**
     * F-VC58-A: path-aware `row.delta` append matching Desktop 3.18.1 `Vye` (`appendToRow`):
     * `"text"` → `text`, `"inputText"` → `inputText`, `"output.text"` → `output.text`,
     * `"summaryText"` → `summaryText`. Unrecognized paths are safe no-ops and never corrupt `text`.
     */
    private fun appendTextToJson(currentJson: String, append: String, path: String = "text"): String {
        val obj = runCatching { jsonParser.parseToJsonElement(currentJson) as? JsonObject }.getOrNull()
            ?: return currentJson
        val patched = when (path) {
            "text", "inputText", "summaryText" -> {
                val existing = (obj[path] as? JsonPrimitive)?.content ?: return currentJson
                JsonObject(obj.toMap() + (path to JsonPrimitive(existing + append)))
            }
            "output.text" -> {
                val outputObj = obj["output"] as? JsonObject ?: return currentJson
                val existing = (outputObj["text"] as? JsonPrimitive)?.content ?: return currentJson
                val patchedOut = JsonObject(outputObj.toMap() + ("text" to JsonPrimitive(existing + append)))
                JsonObject(obj.toMap() + ("output" to patchedOut))
            }
            else -> return currentJson
        }
        return patched.toString()
    }
}
