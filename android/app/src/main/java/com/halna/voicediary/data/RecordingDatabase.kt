package com.halna.voicediary.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.halna.voicediary.security.VaultCrypto

/**
 * Local SQLite history cache where all sensitive text fields (transcript, summary,
 * mood, scene, speakers, segments, diary_paths) are encrypted at rest with
 * Android Keystore AES-256-GCM before hitting disk.
 */
class RecordingDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE recordings (
                client_id TEXT PRIMARY KEY,
                server_id TEXT,
                local_enc_path TEXT,
                started_at TEXT NOT NULL,
                ended_at TEXT NOT NULL,
                duration_ms INTEGER NOT NULL,
                file_size_bytes INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL,
                enc_transcript TEXT NOT NULL DEFAULT '',
                enc_summary TEXT NOT NULL DEFAULT '',
                enc_mood TEXT NOT NULL DEFAULT '',
                enc_scene TEXT NOT NULL DEFAULT '',
                enc_speakers TEXT NOT NULL DEFAULT '',
                enc_segments TEXT NOT NULL DEFAULT '',
                diary_synced INTEGER NOT NULL DEFAULT 0,
                enc_diary_paths TEXT NOT NULL DEFAULT '',
                error_message TEXT,
                created_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_rec_started ON recordings(started_at DESC)")
        db.execSQL("CREATE INDEX idx_rec_server ON recordings(server_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    data class LocalMeta(
        val clientId: String,
        val serverId: String?,
        val localEncPath: String?,
        val createdAtMs: Long
    )

    private fun toContentValues(entry: RecordingEntry): ContentValues = ContentValues().apply {
        put("client_id", entry.clientId)
        put("server_id", entry.serverId)
        put("local_enc_path", entry.localEncPath)
        put("started_at", entry.startedAt)
        put("ended_at", entry.endedAt)
        put("duration_ms", entry.durationMs)
        put("file_size_bytes", entry.fileSizeBytes)
        put("status", entry.status)
        put("enc_transcript", VaultCrypto.encryptString(entry.transcript))
        put("enc_summary", VaultCrypto.encryptString(entry.summary))
        put("enc_mood", VaultCrypto.encryptString(entry.mood))
        put("enc_scene", VaultCrypto.encryptString(entry.scene))
        put("enc_speakers", VaultCrypto.encryptString(RecordingEntry.stringListToJson(entry.speakers)))
        put("enc_segments", VaultCrypto.encryptString(RecordingEntry.segmentsToJson(entry.segments)))
        put("diary_synced", if (entry.diarySynced) 1 else 0)
        put("enc_diary_paths", VaultCrypto.encryptString(RecordingEntry.stringListToJson(entry.diaryPaths)))
        put("error_message", entry.errorMessage)
        put("created_at_ms", entry.createdAtMs)
    }

    @Synchronized
    fun upsert(entry: RecordingEntry) {
        writableDatabase.insertWithOnConflict(
            "recordings",
            null,
            toContentValues(entry),
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    /**
     * Batch-upserts multiple recordings inside a SINGLE SQLite transaction (1 fsync instead of N),
     * dramatically accelerating cold-start and first-install cloud sync.
     */
    @Synchronized
    fun upsertBatch(entries: List<RecordingEntry>, staleClientIdsToDelete: Collection<String> = emptyList()) {
        if (entries.isEmpty() && staleClientIdsToDelete.isEmpty()) return
        val wdb = writableDatabase
        wdb.beginTransaction()
        try {
            for (staleId in staleClientIdsToDelete) {
                wdb.delete("recordings", "client_id = ?", arrayOf(staleId))
            }
            for (entry in entries) {
                wdb.insertWithOnConflict(
                    "recordings",
                    null,
                    toContentValues(entry),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
    }

    /**
     * Reads ONLY unencrypted metadata columns (0 Keystore decrypt calls) so cloud sync can preserve
     * localEncPath and createdAtMs in <2ms without decrypting every row in SQLite.
     */
    @Synchronized
    fun listMeta(): List<LocalMeta> {
        val list = mutableListOf<LocalMeta>()
        readableDatabase.query(
            "recordings",
            arrayOf("client_id", "server_id", "local_enc_path", "created_at_ms"),
            null,
            null,
            null,
            null,
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    LocalMeta(
                        clientId = c.getString(0),
                        serverId = c.getString(1),
                        localEncPath = c.getString(2),
                        createdAtMs = c.getLong(3)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun listAll(limit: Int = 1000): List<RecordingEntry> {
        val list = mutableListOf<RecordingEntry>()
        readableDatabase.query(
            "recordings",
            null,
            null,
            null,
            null,
            null,
            "started_at DESC, created_at_ms DESC",
            limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(readCursor(cursor))
            }
        }
        return list
    }

    @Synchronized
    fun findByClientId(clientId: String): RecordingEntry? {
        readableDatabase.query(
            "recordings",
            null,
            "client_id = ?",
            arrayOf(clientId),
            null,
            null,
            null,
            "1"
        ).use { c ->
            return if (c.moveToFirst()) readCursor(c) else null
        }
    }

    @Synchronized
    fun findByServerId(serverId: String): RecordingEntry? {
        readableDatabase.query(
            "recordings",
            null,
            "server_id = ?",
            arrayOf(serverId),
            null,
            null,
            null,
            "1"
        ).use { c ->
            return if (c.moveToFirst()) readCursor(c) else null
        }
    }

    @Synchronized
    fun deleteByClientId(clientId: String) {
        writableDatabase.delete("recordings", "client_id = ?", arrayOf(clientId))
    }

    @Synchronized
    fun clearLocalEncPaths(clientIds: Collection<String>) {
        if (clientIds.isEmpty()) return
        val wdb = writableDatabase
        wdb.beginTransaction()
        try {
            val cv = ContentValues().apply { putNull("local_enc_path") }
            for (cid in clientIds) {
                wdb.update("recordings", cv, "client_id = ?", arrayOf(cid))
            }
            wdb.setTransactionSuccessful()
        } finally {
            wdb.endTransaction()
        }
    }

    private fun readCursor(c: Cursor): RecordingEntry {
        return RecordingEntry(
            clientId = c.getString(c.getColumnIndexOrThrow("client_id")),
            serverId = c.getString(c.getColumnIndexOrThrow("server_id")),
            localEncPath = c.getString(c.getColumnIndexOrThrow("local_enc_path")),
            startedAt = c.getString(c.getColumnIndexOrThrow("started_at")),
            endedAt = c.getString(c.getColumnIndexOrThrow("ended_at")),
            durationMs = c.getLong(c.getColumnIndexOrThrow("duration_ms")),
            fileSizeBytes = c.getLong(c.getColumnIndexOrThrow("file_size_bytes")),
            status = c.getString(c.getColumnIndexOrThrow("status")),
            transcript = VaultCrypto.decryptString(c.getString(c.getColumnIndexOrThrow("enc_transcript"))),
            summary = VaultCrypto.decryptString(c.getString(c.getColumnIndexOrThrow("enc_summary"))),
            mood = VaultCrypto.decryptString(c.getString(c.getColumnIndexOrThrow("enc_mood"))),
            scene = VaultCrypto.decryptString(c.getString(c.getColumnIndexOrThrow("enc_scene"))),
            speakers = RecordingEntry.stringListFromJson(
                VaultCrypto.decryptString(c.getString(c.getColumnIndexOrThrow("enc_speakers")))
            ),
            segments = RecordingEntry.segmentsFromJson(
                VaultCrypto.decryptString(c.getString(c.getColumnIndexOrThrow("enc_segments")))
            ),
            diarySynced = c.getInt(c.getColumnIndexOrThrow("diary_synced")) != 0,
            diaryPaths = RecordingEntry.stringListFromJson(
                VaultCrypto.decryptString(c.getString(c.getColumnIndexOrThrow("enc_diary_paths")))
            ),
            errorMessage = c.getString(c.getColumnIndexOrThrow("error_message"))
                ?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) },
            createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms"))
        )
    }

    companion object {
        private const val DB_NAME = "halna_voice_diary.db"
        private const val DB_VERSION = 1
    }
}
