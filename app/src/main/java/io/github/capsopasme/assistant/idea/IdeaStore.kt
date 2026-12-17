package io.github.capsopasme.assistant.idea

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Spoken ideas: text and time, nothing else. Kept apart from the memory ([io.github.capsopasme
 * .assistant.memory.MemoryStore]) on purpose — that one is sent to the model with questions, these
 * never leave the phone. App-private SQLite, excluded from backups. No limit: they are the user's
 * notes, nothing is dropped behind their back. Call off the main thread.
 */
class IdeaStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "ideas.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE idea (id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT NOT NULL, created INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    @Synchronized fun add(text: String, created: Long = System.currentTimeMillis()) {
        val v = ContentValues().apply { put("text", text); put("created", created) }
        writableDatabase.insertOrThrow("idea", null, v)
    }

    /** newest first */
    @Synchronized fun all(): List<Idea> = readableDatabase.rawQuery(
        "SELECT id, text, created FROM idea ORDER BY created DESC, id DESC", null,
    ).use { c ->
        buildList { while (c.moveToNext()) add(Idea(c.getLong(0), c.getString(1), c.getLong(2))) }
    }

    @Synchronized fun delete(id: Long) {
        writableDatabase.delete("idea", "id = ?", arrayOf(id.toString()))
    }

    @Synchronized fun clear() {
        writableDatabase.delete("idea", null, null)
    }

    @Synchronized fun count(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM idea", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    companion object {
        @Volatile private var instance: IdeaStore? = null
        fun get(context: Context): IdeaStore = instance ?: synchronized(this) {
            instance ?: IdeaStore(context).also { instance = it }
        }
    }
}
