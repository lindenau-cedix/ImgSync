package app.imgsync.client.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.imgsync.client.core.SyncState

/** Remembers what has been uploaded / delivered so runs stay idempotent. */
class SqliteStateStore(context: Context) : SyncState {

    private val helper = Helper(context)

    override fun isUploaded(key: String): Boolean = exists("uploaded", "key", key)

    override fun markUploaded(key: String, remoteId: String) {
        helper.writableDatabase.insertWithOnConflict(
            "uploaded",
            null,
            ContentValues().apply {
                put("key", key)
                put("remote_id", remoteId)
                put("uploaded_at", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    override fun isDelivered(id: String): Boolean = exists("delivered", "id", id)

    override fun markDelivered(id: String) {
        helper.writableDatabase.insertWithOnConflict(
            "delivered",
            null,
            ContentValues().apply {
                put("id", id)
                put("delivered_at", System.currentTimeMillis())
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    private fun exists(table: String, column: String, value: String): Boolean {
        helper.readableDatabase.query(
            table,
            arrayOf(column),
            "$column = ?",
            arrayOf(value),
            null,
            null,
            null,
            "1",
        ).use { cursor -> return cursor.moveToFirst() }
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, "imgsync-state.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE uploaded (" +
                    "key TEXT PRIMARY KEY, remote_id TEXT NOT NULL, uploaded_at INTEGER NOT NULL)",
            )
            db.execSQL(
                "CREATE TABLE delivered (id TEXT PRIMARY KEY, delivered_at INTEGER NOT NULL)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
}
