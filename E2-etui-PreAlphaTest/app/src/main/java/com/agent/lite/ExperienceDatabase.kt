// GPT-6.3 ASTRA [EXPERIENCE] BEGIN
// Purpose: ExperienceDatabase
package com.agent.lite

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.e2core.experience.api.ExperienceStore
import com.e2core.experience.model.*

internal class ExperienceDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext,"agent_experience.db",null,3), ExperienceStore {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE samples(event TEXT PRIMARY KEY, path TEXT, intent TEXT,
            pkg TEXT, version INTEGER, state TEXT, tools TEXT, success INTEGER, ms INTEGER, stamp INTEGER)""")
        onUpgrade(db,1,3)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("CREATE INDEX IF NOT EXISTS by_time ON samples(stamp)")
        if (oldVersion < 3) db.execSQL("CREATE INDEX IF NOT EXISTS by_lookup ON samples(intent, pkg)")
    }
    private fun write(block: SQLiteDatabase.() -> Unit) = with(writableDatabase) {
        beginTransaction()
        try {
            block()
            setTransactionSuccessful()
        } finally {
            endTransaction()
        }
    }
    override fun insertOnce(row: Observation, policy: RetentionPolicy) = write {
        execSQL("INSERT OR IGNORE INTO samples VALUES (?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(row.eventId,row.experienceId,row.intent.name,row.packageHash,row.version,
                row.stateFingerprint,row.toolSequence.joinToString(","),if (row.success) 1 else 0,
                row.latencyMs,row.verifiedAt))
        trim(policy)
    }
    private fun SQLiteDatabase.trim(policy: RetentionPolicy) {
        execSQL("DELETE FROM samples WHERE stamp < ?",arrayOf(policy.since))
        execSQL("""DELETE FROM samples WHERE rowid IN
            (SELECT rowid FROM samples ORDER BY stamp DESC,rowid DESC LIMIT -1 OFFSET ?)""",arrayOf(policy.capacity))
    }
    private fun readCursor(c: android.database.Cursor): List<Observation> = buildList {
        while (c.moveToNext()) {
            val intent = runCatching { IntentType.valueOf(c.getString(2)) }.getOrNull() ?: continue
            val tools = c.getString(6).orEmpty().split(",").filter { it.isNotBlank() }
            add(Observation(c.getString(0),c.getString(1),intent,c.getString(3),c.getLong(4),
                c.getString(5),tools,c.getInt(7)==1,c.getLong(8),c.getLong(9)))
        }
    }
    override fun rows() = readableDatabase.rawQuery("SELECT * FROM samples",null).use(::readCursor)
    override fun query(intent: IntentType, packageHash: String) =
        readableDatabase.rawQuery("SELECT * FROM samples WHERE intent=? AND pkg=?",
            arrayOf(intent.name, packageHash)).use(::readCursor)
    override fun delete(id: String) = write { delete("samples","path=?",arrayOf(id)) }
    override fun prune(policy: RetentionPolicy) = write { trim(policy) }
    override fun clear() = write { delete("samples",null,null) }

    companion object {
        @Volatile private var shared: ExperienceDatabase? = null
        fun get(context: Context) = shared ?: synchronized(this) {
            shared ?: ExperienceDatabase(context).also { shared = it }
        }
    }
}
// GPT-6.3 ASTRA [EXPERIENCE] END
