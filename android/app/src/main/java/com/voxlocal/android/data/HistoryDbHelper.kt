package com.voxlocal.android.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class TranscriptEntry(
    val id: String,
    val title: String,
    val text: String,
    val mode: String,
    val wordCount: Int,
    val createdAt: String
)

class HistoryDbHelper(context: Context) :
    SQLiteOpenHelper(context, "voxlocal_history.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS transcripts (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                text TEXT NOT NULL,
                mode TEXT NOT NULL,
                word_count INTEGER NOT NULL,
                created_at TEXT NOT NULL,
                ts INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun insert(entry: TranscriptEntry) {
        val values = ContentValues().apply {
            put("id", entry.id)
            put("title", entry.title)
            put("text", entry.text)
            put("mode", entry.mode)
            put("word_count", entry.wordCount)
            put("created_at", entry.createdAt)
            put("ts", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("transcripts", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getAll(query: String = ""): List<TranscriptEntry> {
        val list = mutableListOf<TranscriptEntry>()
        val sql = if (query.isBlank()) {
            "SELECT id, title, text, mode, word_count, created_at FROM transcripts ORDER BY ts DESC LIMIT 200"
        } else {
            "SELECT id, title, text, mode, word_count, created_at FROM transcripts WHERE text LIKE ? OR title LIKE ? ORDER BY ts DESC LIMIT 200"
        }
        val args = if (query.isBlank()) null else arrayOf("%$query%", "%$query%")
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                list.add(
                    TranscriptEntry(
                        id = c.getString(0),
                        title = c.getString(1),
                        text = c.getString(2),
                        mode = c.getString(3),
                        wordCount = c.getInt(4),
                        createdAt = c.getString(5)
                    )
                )
            }
        }
        return list
    }

    fun deleteById(id: String) {
        writableDatabase.delete("transcripts", "id = ?", arrayOf(id))
    }

    fun clearAll() {
        writableDatabase.delete("transcripts", null, null)
    }
}
