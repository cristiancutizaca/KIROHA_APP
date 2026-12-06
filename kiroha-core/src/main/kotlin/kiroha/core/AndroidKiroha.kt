package kiroha.core

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import android.provider.Settings
import java.util.Base64

/** SharedPreferences adapter for small bootstrap values; sync events live in SQLite. */
class AndroidKeyValueStore(
    context: Context,
    private val preferencesName: String = "kiroha_core_v1",
) : KeyValueStore {
    private val appContext = context.applicationContext
    private val preferences: SharedPreferences = appContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    internal fun syncJournal(): SqliteSyncJournal = synchronized(journals) {
        journals.getOrPut(preferencesName) { SqliteSyncJournal(appContext, preferencesName, this) }
    }

    internal fun removeLegacyJournal(): Boolean = preferences.edit().remove(LEGACY_JOURNAL_KEY).commit()

    private companion object {
        val journals = mutableMapOf<String, SqliteSyncJournal>()
    }

    override fun read(key: String): String? = preferences.getString(key, null)

    override fun write(key: String, value: String) {
        check(preferences.edit().putString(key, value).commit()) { "Unable to persist Kiroha key: $key" }
    }
}

object AndroidDeviceInfo {
    fun name(context: Context): String {
        val configuredName = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        return configuredName?.takeIf { it.isNotBlank() } ?: listOf(Build.MANUFACTURER, Build.MODEL)
            .joinToString(" ")
            .trim()
            .ifBlank { "Android device" }
    }
}

enum class SyncEntity { DEVICE, LIBRARY, PROGRESS, HISTORY, FAVORITE, CATEGORY, DOWNLOAD }
enum class SyncOperation { UPSERT, DELETE, HEARTBEAT }

data class SyncEvent(
    val eventId: String,
    val entity: SyncEntity,
    val entityId: String,
    val operation: SyncOperation,
    val revision: Long,
    val timestamp: Long,
    val deviceId: String,
    val payload: String,
)

private const val LEGACY_JOURNAL_KEY = "kiroha.sync.journal.v1"

/**
 * Local-first durable outbox. Android uses rows, not a single ever-growing preference string.
 * The non-Android adapter is retained for small in-memory protocol tests.
 */
class LocalSyncJournal(
    private val store: KeyValueStore,
    private val idGenerator: () -> String = ::secureEventId,
) {
    private val sqlite get() = (store as? AndroidKeyValueStore)?.syncJournal()

    fun migrateLegacy() {
        sqlite?.ensureMigrated()
    }

    fun append(event: SyncEvent): SyncEvent {
        val normalized = if (event.eventId.isBlank()) event.copy(eventId = idGenerator()) else event
        val backend = sqlite
        if (backend != null) {
            backend.append(normalized)
        } else {
            synchronized(store) {
                val encoded = SyncJournalCodec.encode(normalized)
                val current = store.read(LEGACY_JOURNAL_KEY).orEmpty()
                store.write(LEGACY_JOURNAL_KEY, if (current.isBlank()) encoded else "$current\n$encoded")
            }
        }
        return normalized
    }

    fun pending(limit: Int = 256, deviceId: String? = null): List<SyncEvent> {
        require(limit in 1..4096)
        return sqlite?.pending(limit, deviceId) ?: synchronized(store) {
            store.read(LEGACY_JOURNAL_KEY).orEmpty().lineSequence()
                .filter(String::isNotBlank)
                .mapNotNull(SyncJournalCodec::decode)
                .filter { deviceId == null || it.deviceId == deviceId }
                .take(limit)
                .toList()
        }
    }

    fun acknowledge(eventIds: Set<String>) {
        if (eventIds.isEmpty()) return
        val backend = sqlite
        if (backend != null) {
            backend.acknowledge(eventIds)
        } else {
            synchronized(store) {
                val remaining = store.read(LEGACY_JOURNAL_KEY).orEmpty().lineSequence()
                    .filter(String::isNotBlank)
                    .filterNot { SyncJournalCodec.decode(it)?.eventId in eventIds }
                    .joinToString("\n")
                store.write(LEGACY_JOURNAL_KEY, remaining)
            }
        }
    }
}

/** One helper per preferences namespace. The migration marker and rows commit together. */
internal class SqliteSyncJournal(
    context: Context,
    preferencesName: String,
    private val legacy: AndroidKeyValueStore,
) : SQLiteOpenHelper(context, "$preferencesName.sync.db", null, 1) {
    @Volatile private var migrated = false

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE pending_event (
                sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                event_id TEXT NOT NULL UNIQUE,
                entity TEXT NOT NULL,
                entity_id TEXT NOT NULL,
                operation TEXT NOT NULL,
                revision INTEGER NOT NULL,
                timestamp INTEGER NOT NULL,
                device_id TEXT NOT NULL,
                encoded TEXT NOT NULL
            )""".trimIndent(),
        )
        db.execSQL("CREATE INDEX pending_device_order ON pending_event(device_id, timestamp, sequence)")
        db.execSQL("CREATE INDEX pending_progress ON pending_event(device_id, entity, entity_id, operation, revision)")
        db.execSQL("CREATE TABLE journal_meta (name TEXT PRIMARY KEY)")
        // Retain malformed legacy records rather than silently deleting them.
        db.execSQL("CREATE TABLE legacy_rejected (sequence INTEGER PRIMARY KEY AUTOINCREMENT, encoded TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported sync journal upgrade: $oldVersion -> $newVersion")
    }

    @Synchronized
    fun ensureMigrated() {
        if (migrated) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val alreadyImported = db.rawQuery(
                "SELECT 1 FROM journal_meta WHERE name = 'legacy_v1_imported'",
                null,
            ).use { it.moveToFirst() }
            if (!alreadyImported) {
                // The legacy value must be read once, but never split into a list or copied wholesale.
                legacy.read(LEGACY_JOURNAL_KEY).orEmpty().lineSequence()
                    .filter(String::isNotBlank)
                    .forEach { line ->
                        val event = SyncJournalCodec.decode(line)
                        if (event != null) {
                            insert(db, event, line)
                        } else {
                            db.insertOrThrow("legacy_rejected", null, ContentValues().apply {
                                put("encoded", line)
                            })
                        }
                    }
                db.execSQL("INSERT INTO journal_meta(name) VALUES ('legacy_v1_imported')")
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        // Never clear the source until the SQLite transaction has committed.
        // A crash between commit and removal cannot reimport acknowledged events.
        if (legacy.read(LEGACY_JOURNAL_KEY) != null) {
            if (!legacy.removeLegacyJournal()) {
                android.util.Log.w("KirohaSyncJournal", "Legacy journal imported; preference cleanup will retry next launch")
            }
        }
        migrated = true
    }

    fun append(event: SyncEvent) {
        ensureMigrated()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val replaceable = event.entity == SyncEntity.PROGRESS && event.operation == SyncOperation.UPSERT
            // Reader and player callbacks may arrive out of order on IO workers.
            // A newer pending snapshot already subsumes an older one.
            if (replaceable && hasNewerPendingProgress(db, event)) {
                db.setTransactionSuccessful()
                return
            }
            val inserted = insert(db, event, SyncJournalCodec.encode(event))
            // Only progress UPSERTs are replaceable snapshots. Keep the latest event ID
            // and never discard download, delete, history or other journal operations.
            if (inserted && replaceable) {
                db.delete(
                    "pending_event",
                    "device_id = ? AND entity = ? AND entity_id = ? AND operation = ? AND revision <= ? AND timestamp <= ? AND event_id != ?",
                    arrayOf(event.deviceId, event.entity.name, event.entityId, event.operation.name,
                        event.revision.toString(), event.timestamp.toString(), event.eventId),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun pending(limit: Int, deviceId: String?): List<SyncEvent> {
        ensureMigrated()
        return readableDatabase.query(
            "pending_event", arrayOf("encoded"),
            if (deviceId == null) null else "device_id = ?",
            deviceId?.let { arrayOf(it) }, null, null, "timestamp ASC, sequence ASC", limit.toString(),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val event = SyncJournalCodec.decode(cursor.getString(0))
                    checkNotNull(event) { "Invalid SQLite sync journal row" }
                    add(event)
                }
            }
        }
    }

    fun acknowledge(eventIds: Set<String>) {
        ensureMigrated()
        val db = writableDatabase
        db.beginTransaction()
        try {
            eventIds.forEach { db.delete("pending_event", "event_id = ?", arrayOf(it)) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun hasNewerPendingProgress(db: SQLiteDatabase, event: SyncEvent): Boolean = db.query(
        "pending_event",
        arrayOf("event_id"),
        "device_id = ? AND entity = ? AND entity_id = ? AND operation = ? AND (revision > ? OR (revision = ? AND timestamp > ?))",
        arrayOf(
            event.deviceId, event.entity.name, event.entityId, event.operation.name,
            event.revision.toString(), event.revision.toString(), event.timestamp.toString(),
        ),
        null, null, null, "1",
    ).use { it.moveToFirst() }

    private fun insert(db: SQLiteDatabase, event: SyncEvent, encoded: String): Boolean {
        val row = ContentValues().apply {
            put("event_id", event.eventId)
            put("entity", event.entity.name)
            put("entity_id", event.entityId)
            put("operation", event.operation.name)
            put("revision", event.revision)
            put("timestamp", event.timestamp)
            put("device_id", event.deviceId)
            put("encoded", encoded)
        }
        // Event IDs are idempotent. Other database failures must not silently lose events.
        val existing = db.query("pending_event", arrayOf("event_id"), "event_id = ?",
            arrayOf(event.eventId), null, null, null, "1").use { it.moveToFirst() }
        if (existing) return false
        db.insertOrThrow("pending_event", null, row)
        return true
    }
}

internal object SyncJournalCodec {
    fun encode(event: SyncEvent): String = listOf(
        event.eventId, event.entity.name, event.entityId, event.operation.name,
        event.revision.toString(), event.timestamp.toString(), event.deviceId, event.payload,
    ).joinToString("\t", transform = ::encodePart)

    fun decode(value: String): SyncEvent? = try {
        // Reject malformed legacy rows before decoding; never allocate an unbounded field list.
        val encodedFields = value.split('\t', limit = 9)
        require(encodedFields.size == 8)
        val fields = encodedFields.map(::decodePart)
        SyncEvent(
            eventId = fields[0], entity = SyncEntity.valueOf(fields[1]), entityId = fields[2],
            operation = SyncOperation.valueOf(fields[3]), revision = fields[4].toLong(),
            timestamp = fields[5].toLong(), deviceId = fields[6], payload = fields[7],
        )
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun encodePart(value: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decodePart(value: String): String = String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
}

private fun secureEventId(): String = java.util.UUID.randomUUID().toString()
