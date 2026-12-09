package io.github.capsopasme.assistant.chat

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.capsopasme.assistant.memory.Memory

/** One stored conversation: its first question as the title, newest activity in [updated]. */
data class ChatSession(
    val id: Long,
    val title: String,
    val provider: String,
    val model: String,
    val created: Long,
    val updated: Long,
    val rounds: Int,
) {
    /** "今天 18:30" / "昨天 08:05" / "11月28日 18:30" */
    fun whenText(): String = Memory(0, "", "", updated).whenText()
}

data class ChatMessage(val id: Long, val role: String, val text: String, val error: Boolean)

/**
 * The conversations with the model, for reading back and continuing later (chat history). Only
 * what went to the model is kept, as the panel showed it: the question, the answer and what the
 * tools did; a short note for files shared or the screen looked at, never their content (no
 * screenshots, no document text). Local commands ("打开蓝牙") are not stored.
 *
 * App-private SQLite (excluded from backups), WAL; one transaction per finished round, nothing
 * written while a request runs, and old conversations pruned in the same transaction (no
 * scheduled job). Call off the main thread.
 */
class ChatHistoryStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "chat.db", null, 1) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    /** one message of a round to store */
    class Row(val role: String, val text: String, val stamp: String? = null, val error: Boolean = false)

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE sessions (id INTEGER PRIMARY KEY, title TEXT NOT NULL, provider TEXT NOT NULL, " +
                "model TEXT NOT NULL, created INTEGER NOT NULL, updated INTEGER NOT NULL, rounds INTEGER NOT NULL DEFAULT 0)",
        )
        db.execSQL("CREATE INDEX sessions_updated ON sessions(updated)")
        // stamp: the question as the model got it (with its ［time］), to continue the conversation
        db.execSQL(
            "CREATE TABLE messages (id INTEGER PRIMARY KEY, " +
                "session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, role TEXT NOT NULL, " +
                "text TEXT NOT NULL, stamp TEXT, error INTEGER NOT NULL DEFAULT 0, at INTEGER NOT NULL)",
        )
        db.execSQL("CREATE INDEX messages_session ON messages(session, id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    /**
     * Stores one finished round of [session] (created with it the first time: its id comes from
     * the conversation in memory, so nothing waits for this write) and keeps the newest [keep]
     * conversations.
     */
    @Synchronized fun saveRound(session: Long, title: String, provider: String, model: String, rows: List<Row>, keep: Int) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            val touched = db.compileStatement("UPDATE sessions SET updated = ?, rounds = rounds + 1 WHERE id = ?").use {
                it.bindLong(1, now)
                it.bindLong(2, session)
                it.executeUpdateDelete()
            }
            if (touched == 0) {
                db.insertOrThrow("sessions", null, ContentValues().apply {
                    put("id", session); put("title", title); put("provider", provider); put("model", model)
                    put("created", now); put("updated", now); put("rounds", 1)
                })
            }
            for (r in rows) {
                db.insertOrThrow("messages", null, ContentValues().apply {
                    put("session", session); put("role", r.role); put("text", r.text)
                    if (r.stamp != null) put("stamp", r.stamp)
                    put("error", if (r.error) 1 else 0); put("at", now)
                })
            }
            if (touched == 0) prune(db, keep)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** newest first; [query]: title or any message containing it */
    @Synchronized fun sessions(limit: Int, offset: Int = 0, query: String? = null): List<ChatSession> {
        val q = query?.trim().orEmpty()
        val (where, args) = if (q.isEmpty()) "" to emptyArray<String>() else {
            val like = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
            " WHERE title LIKE ? ESCAPE '\\' OR id IN (SELECT session FROM messages WHERE text LIKE ? ESCAPE '\\')" to arrayOf(like, like)
        }
        return readableDatabase.rawQuery(
            "SELECT id, title, provider, model, created, updated, rounds FROM sessions$where ORDER BY updated DESC LIMIT $limit OFFSET $offset",
            args,
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(ChatSession(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4), c.getLong(5), c.getInt(6)))
            }
        }
    }

    @Synchronized fun session(id: Long): ChatSession? = readableDatabase.rawQuery(
        "SELECT id, title, provider, model, created, updated, rounds FROM sessions WHERE id = ?", arrayOf(id.toString()),
    ).use { c -> if (c.moveToFirst()) ChatSession(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4), c.getLong(5), c.getInt(6)) else null }

    /** the last [limit] messages of [session] before message [before] (null: the newest), oldest first */
    @Synchronized fun messages(session: Long, before: Long?, limit: Int): List<ChatMessage> = readableDatabase.rawQuery(
        "SELECT id, role, text, error FROM messages WHERE session = ? AND id < ? ORDER BY id DESC LIMIT $limit",
        arrayOf(session.toString(), (before ?: Long.MAX_VALUE).toString()),
    ).use { c ->
        buildList { while (c.moveToNext()) add(ChatMessage(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3) != 0)) }
    }.asReversed()

    /**
     * The last [max] rounds of [session] as plain text, to continue it: the question as the model
     * got it, and what was shown as the answer (tool results included, flattened: no tool calls).
     */
    @Synchronized fun rounds(session: Long, max: Int): List<Pair<String, String>> {
        val db = readableDatabase
        val sid = session.toString()
        val from = db.rawQuery(
            "SELECT id FROM messages WHERE session = ? AND role = '$USER' ORDER BY id DESC LIMIT 1 OFFSET ${max - 1}", arrayOf(sid),
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        val out = ArrayList<Pair<String, String>>()
        var question: String? = null
        val answer = StringBuilder()
        fun flush() {
            val q = question ?: return
            out += q to answer.toString().ifBlank { "（没有回答）" }
            answer.setLength(0)
        }
        db.rawQuery(
            "SELECT role, text, stamp FROM messages WHERE session = ? AND id >= ? AND role != '$NOTE' ORDER BY id", arrayOf(sid, from.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                if (c.getString(0) == USER) {
                    flush()
                    question = if (c.isNull(2)) c.getString(1) else c.getString(2)
                } else {
                    if (answer.isNotEmpty()) answer.append('\n')
                    answer.append(c.getString(1))
                }
            }
        }
        flush()
        return out
    }

    /** the whole conversation as text, for copying */
    @Synchronized fun transcript(session: Long): String {
        val sb = StringBuilder()
        readableDatabase.rawQuery("SELECT role, text FROM messages WHERE session = ? ORDER BY id", arrayOf(session.toString())).use { c ->
            while (c.moveToNext()) {
                val text = c.getString(1)
                when (c.getString(0)) {
                    USER -> sb.append(if (sb.isEmpty()) "" else "\n\n").append("你：").append(text)
                    NOTE -> sb.append(if (sb.isEmpty()) "" else "\n\n").append("（").append(text).append("）")
                    else -> sb.append("\n").append("助手：").append(text)
                }
            }
        }
        return sb.toString()
    }

    @Synchronized fun delete(id: Long) {
        writableDatabase.delete("sessions", "id = ?", arrayOf(id.toString()))
    }

    @Synchronized fun clear(): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val n = db.delete("sessions", null, null)
            db.delete("messages", null, null)  // in case foreign keys were off for a write
            db.setTransactionSuccessful()
            return n
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized fun count(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM sessions", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** keeps the newest [keep] conversations (the setting was lowered) */
    @Synchronized fun prune(keep: Int) = prune(writableDatabase, keep)

    private fun prune(db: SQLiteDatabase, keep: Int) {
        db.execSQL("DELETE FROM sessions WHERE id NOT IN (SELECT id FROM sessions ORDER BY updated DESC LIMIT ${keep.coerceAtLeast(1)})")
    }

    companion object {
        const val USER = "user"
        const val ASSISTANT = "assistant"
        /** files shared, the screen looked at: shown with the question, not sent again */
        const val NOTE = "note"

        @Volatile private var instance: ChatHistoryStore? = null
        fun get(context: Context): ChatHistoryStore = instance ?: synchronized(this) {
            instance ?: ChatHistoryStore(context).also { instance = it }
        }
    }
}
