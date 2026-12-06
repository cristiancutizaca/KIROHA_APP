package kiroha.core

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SqliteSyncJournalTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun store(): AndroidKeyValueStore = AndroidKeyValueStore(
        context, "journal_test_" + UUID.randomUUID(),
    )

    private fun event(
        id: String,
        revision: Long,
        entity: SyncEntity = SyncEntity.DOWNLOAD,
        item: String = "chapter",
        device: String = "device-a",
    ) = SyncEvent(id, entity, item, SyncOperation.UPSERT, revision, revision, device, "position=$revision")

    @Test
    fun importsLegacyWithoutLosingEventsAndAcknowledgesOnlySelectedRows() {
        val store = store()
        val events = (1L..2048L).map { event("old-$it", it) }
        store.write("kiroha.sync.journal.v1", events.joinToString("\n", transform = SyncJournalCodec::encode))
        val journal = LocalSyncJournal(store)
        journal.migrateLegacy()
        assertNull(store.read("kiroha.sync.journal.v1"))
        assertEquals(events.take(128), journal.pending(128, "device-a"))
        journal.acknowledge(events.take(128).map { it.eventId }.toSet())
        journal.migrateLegacy()
        assertEquals(events.drop(128).take(128), LocalSyncJournal(store).pending(128))
        assertEquals(1920, journal.pending(4096).size)
    }

    @Test
    fun latestProgressCompactsOnlyItsOwnPendingSnapshots() {
        val journal = LocalSyncJournal(store())
        val download = event("download", 1)
        val old = event("old-progress", 2, SyncEntity.PROGRESS)
        val other = event("other-progress", 3, SyncEntity.PROGRESS, device = "device-b")
        val latest = event("latest-progress", 4, SyncEntity.PROGRESS)
        journal.append(download)
        journal.append(old)
        journal.append(other)
        journal.append(latest)
        journal.acknowledge(setOf(old.eventId)) // An older in-flight acknowledgement cannot remove latest.
        assertEquals(listOf(download, latest), journal.pending(128, "device-a"))
        assertEquals(listOf(other), journal.pending(128, "device-b"))
        journal.append(latest)
        journal.append(event("late-progress", 2, SyncEntity.PROGRESS))
        assertEquals(3, journal.pending().size)
    }

    @Test
    fun committedMigrationIsNotReplayedIfPreferenceCleanupWasInterrupted() {
        val name = "journal_restart_" + UUID.randomUUID()
        val store = AndroidKeyValueStore(context, name)
        val first = event("first", 1)
        val second = event("second", 2)
        val legacy = listOf(first, second).joinToString("\n", transform = SyncJournalCodec::encode)
        store.write("kiroha.sync.journal.v1", legacy)
        SqliteSyncJournal(context, name, store).use { db ->
            db.ensureMigrated()
            db.acknowledge(setOf(first.eventId))
        }
        // Simulate a process dying after the DB commit, before preference cleanup.
        store.write("kiroha.sync.journal.v1", legacy)
        SqliteSyncJournal(context, name, store).use { db ->
            db.ensureMigrated()
            assertEquals(listOf(second), db.pending(128, null))
        }
        assertNull(store.read("kiroha.sync.journal.v1"))
    }

    @Test
    fun importsLegacyJournalLargerThanTwentyTwoMiBAndPreservesMalformedRows() {
        val name = "journal_large_" + UUID.randomUUID()
        val store = AndroidKeyValueStore(context, name)
        val total = 25_000
        val payload = "x".repeat(800)
        val legacy = buildString {
            for (index in 1..total) {
                append(SyncJournalCodec.encode(event("large-$index", index.toLong()).copy(payload = payload)))
                append('\n')
            }
            append("invalid-legacy-record")
        }
        assertTrue(legacy.length > 22 * 1024 * 1024)
        store.write("kiroha.sync.journal.v1", legacy)
        SqliteSyncJournal(context, name, store).use { db ->
            db.ensureMigrated()
            assertNull(store.read("kiroha.sync.journal.v1"))
            assertEquals(128, db.pending(128, "device-a").size)
            db.readableDatabase.rawQuery("SELECT count(*) FROM pending_event", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(total, cursor.getInt(0))
            }
            db.readableDatabase.rawQuery("SELECT encoded FROM legacy_rejected", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("invalid-legacy-record", cursor.getString(0))
            }
        }
    }

    @Test
    fun concurrentWritersKeepDistinctEventsAndBoundedReads() {
        val store = store()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = (1L..2000L).map { revision ->
                pool.submit {
                    LocalSyncJournal(store).append(event("parallel-$revision", revision))
                }
            }
            futures.forEach { it.get(90, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        val journal = LocalSyncJournal(store)
        assertEquals(128, journal.pending(128).size)
        val ids = mutableSetOf<String>()
        while (true) {
            val batch = journal.pending(128)
            if (batch.isEmpty()) break
            batch.forEach { assertTrue(ids.add(it.eventId)) }
            journal.acknowledge(batch.map { it.eventId }.toSet())
        }
        assertEquals(2000, ids.size)
        assertFalse(journal.pending().isNotEmpty())
    }

    @Test
    fun repeatedReadingProgressStaysBoundedAfterMigration() {
        val store = store()
        val old = event("legacy-progress", 1, SyncEntity.PROGRESS, item = "chapter-0")
        val download = event("legacy-download", 2)
        store.write("kiroha.sync.journal.v1", listOf(old, download).joinToString("\n", transform = SyncJournalCodec::encode))
        val journal = LocalSyncJournal(store)
        journal.migrateLegacy()

        val chapters = 32
        val updates = 4096
        for (index in 0 until updates) {
            val revision = index.toLong() + 3
            journal.append(event("read-$index", revision, SyncEntity.PROGRESS, item = "chapter-${index % chapters}"))
        }

        val expected = (updates - chapters until updates).map { index ->
            event("read-$index", index.toLong() + 3, SyncEntity.PROGRESS, item = "chapter-${index % chapters}")
        }
        val reopened = LocalSyncJournal(store)
        assertEquals(listOf(download) + expected, reopened.pending(128, "device-a"))
        assertNull(store.read("kiroha.sync.journal.v1"))
        reopened.acknowledge(setOf(old.eventId, "read-0"))
        assertEquals(listOf(download) + expected, reopened.pending(128, "device-a"))
    }

    @Test
    fun malformedRowsWithExcessSeparatorsAreRejected() {
        val valid = event("valid", 1)
        assertEquals(valid, SyncJournalCodec.decode(SyncJournalCodec.encode(valid)))
        assertNull(SyncJournalCodec.decode(SyncJournalCodec.encode(valid) + "\t"))
        assertNull(SyncJournalCodec.decode("\t".repeat(100_000)))
    }
}
