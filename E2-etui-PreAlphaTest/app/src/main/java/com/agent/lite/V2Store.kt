package com.agent.lite

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.util.concurrent.atomic.AtomicInteger

internal class V2Store(context: Context) {
    private val storage = AppStorage.getShared(context)

    companion object {
        private val writeCounter = AtomicInteger(0)
        private const val RETENTION_MS = 30L * 86_400_000L
        private const val MAX_EPHEMERAL_ROWS_PER_KIND = 600

        fun install(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE IF NOT EXISTS v2_records(
                task_id INTEGER NOT NULL, kind TEXT NOT NULL, entry TEXT NOT NULL,
                payload TEXT NOT NULL, updated INTEGER NOT NULL,
                PRIMARY KEY(task_id,kind,entry))"""
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_v2_age ON v2_records(kind,updated)")
        }
    }

    fun report(task: Long, run: String, status: String) {
        val db = storage.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            put("report", task, "run", run)
            put("report", task, "final", status)
            pruneInternal(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun put(kind: String, taskId: Long, key: String, value: String) {
        val db = storage.writableDatabase
        db.execSQL(
            "INSERT OR REPLACE INTO v2_records VALUES(?,?,?,?,?)",
            arrayOf<Any>(taskId, kind, key, value, System.currentTimeMillis())
        )
        if (writeCounter.incrementAndGet() % 64 == 0) {
            runCatching { pruneInternal(db) }
        }
    }

    fun prune(now: Long = System.currentTimeMillis()) {
        pruneInternal(storage.writableDatabase, now)
    }

    private fun pruneInternal(db: SQLiteDatabase, now: Long = System.currentTimeMillis()) {
        val cutoff = now - RETENTION_MS
        for (ephemeralKind in listOf("evidence", "recovery", "subtasks")) {
            db.execSQL(
                "DELETE FROM v2_records WHERE kind = ? AND updated < ?",
                arrayOf<Any>(ephemeralKind, cutoff)
            )
            db.execSQL(
                """DELETE FROM v2_records WHERE kind = ? AND rowid IN (
                    SELECT rowid FROM v2_records WHERE kind = ?
                    ORDER BY updated DESC, rowid DESC LIMIT -1 OFFSET ?
                )""",
                arrayOf<Any>(ephemeralKind, ephemeralKind, MAX_EPHEMERAL_ROWS_PER_KIND)
            )
        }
    }

    fun get(kind: String, taskId: Long, key: String): String? = storage.readableDatabase.rawQuery(
        "SELECT payload FROM v2_records WHERE task_id=? AND kind=? AND entry=?",
        arrayOf(taskId.toString(), kind, key)
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    fun list(kind: String, taskId: Long): Map<String, String> = buildMap {
        storage.readableDatabase.rawQuery(
            "SELECT entry,payload FROM v2_records WHERE task_id=? AND kind=? ORDER BY updated",
            arrayOf(taskId.toString(), kind)
        ).use { while (it.moveToNext()) put(it.getString(0), it.getString(1)) }
    }
}
