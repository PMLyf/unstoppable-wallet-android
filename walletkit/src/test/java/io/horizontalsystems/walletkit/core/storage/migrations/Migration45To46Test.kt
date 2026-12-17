package io.horizontalsystems.walletkit.core.storage.migrations

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Verifies that [Migration_45_46] always closes the `EnabledWallet` query [Cursor] before
 * running follow-up `UPDATE` and `ALTER TABLE RENAME` statements and when row reading fails,
 * while still rewriting legacy `coinId` values to token query IDs.
 */
class Migration45To46Test {

    // walletsCursor must close before both the coinId UPDATE and ALTER TABLE RENAME execute.
    @Test
    fun closesWalletsCursorBeforeUpdatingAndRenamingTable() {
        val db = MigrationTestDatabase(
            rows = listOf(mapOf("coinId" to "bitcoin")),
        )

        Migration_45_46.migrate(db.asSupportSQLiteDatabase())

        assertEquals(1, db.openedCursors.size)
        assertTrue(db.openedCursors.single().closed)
        db.assertClosedBefore(
            "UPDATE EnabledWallet SET `coinId` = 'bitcoin|native' WHERE `coinId` = 'bitcoin'",
        )
        db.assertClosedBefore(
            "ALTER TABLE EnabledWallet RENAME TO TempEnabledWallet",
        )
    }

    // If reading a row from EnabledWallet throws mid-scan, walletsCursor must still be closed.
    @Test
    fun closesWalletsCursorWhenReadingRowFails() {
        val db = MigrationTestDatabase(
            rows = listOf(mapOf("coinId" to "bitcoin")),
            failOnRead = true,
        )

        assertThrows(IllegalStateException::class.java) {
            Migration_45_46.migrate(db.asSupportSQLiteDatabase())
        }

        assertEquals(1, db.openedCursors.size)
        assertTrue(db.openedCursors.single().closed)
    }

    // An empty EnabledWallet table must still open and close walletsCursor cleanly.
    @Test
    fun closesWalletsCursorWhenEnabledWalletTableIsEmpty() {
        val db = MigrationTestDatabase(rows = emptyList())

        Migration_45_46.migrate(db.asSupportSQLiteDatabase())

        assertEquals(1, db.openedCursors.size)
        assertTrue(db.openedCursors.single().closed)
    }

    /**
     * Ordered database events recorded by [MigrationTestDatabase] so tests verify cursor
     * closure ordering without brittle string prefixes.
     */
    private sealed interface Event {
        data class Query(val sql: String) : Event
        data class ExecSql(val sql: String) : Event
        data class Close(val sql: String) : Event
    }

    /**
     * Minimal JVM stub for [Cursor] tracking iteration and closure.
     * Uses a JDK dynamic proxy because `walletkit` unit tests depend only on JUnit 4
     * and `Cursor` declares ~40 methods.
     */
    private class TrackedCursor(
        private val sql: String,
        private val rows: List<Map<String, String>>,
        private val events: MutableList<Event>,
        private val failOnRead: Boolean,
    ) {
        var closed: Boolean = false
            private set

        private val columns: List<String> = rows.firstOrNull()?.keys?.toList().orEmpty()
        private var position: Int = -1

        /** Returns a [Cursor] proxy delegating only the read/close operations used by the migration. */
        fun asCursor(): Cursor = Proxy.newProxyInstance(
            Cursor::class.java.classLoader,
            arrayOf(Cursor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "moveToNext" -> {
                    position += 1
                    position < rows.size
                }
                "getColumnIndex" -> columns.indexOf(args[0] as String)
                "getString" -> readStringColumn(args[0] as Int)
                "close" -> {
                    closed = true
                    events.add(Event.Close(sql))
                    Unit
                }
                "isClosed" -> closed
                "toString" -> "TrackedCursor($sql)"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected Cursor call: ${method.name}")
            }
        } as Cursor

        private fun readStringColumn(columnIndex: Int): String? {
            check(!failOnRead) { "Simulated cursor read failure for $sql" }
            return rows[position][columns[columnIndex]]
        }
    }

    /**
     * Minimal JVM stub for [SupportSQLiteDatabase] that fails fast on unexpected queries
     * and records exact query/exec/close ordering for [Migration_45_46].
     */
    private class MigrationTestDatabase(
        private val rows: List<Map<String, String>>,
        private val failOnRead: Boolean = false,
    ) {
        val openedCursors = mutableListOf<TrackedCursor>()
        val events = mutableListOf<Event>()

        /** Asserts that the `EnabledWallet` cursor closed strictly before [execSql] executed. */
        fun assertClosedBefore(execSql: String) {
            val closeIndex = events.indexOf(Event.Close(ENABLED_WALLET_QUERY))
            val execIndex = events.indexOf(Event.ExecSql(execSql))
            assertTrue(closeIndex >= 0 && closeIndex < execIndex)
        }

        /** Returns a [SupportSQLiteDatabase] proxy supporting `query(String)` and `execSQL(String)`. */
        fun asSupportSQLiteDatabase(): SupportSQLiteDatabase = Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "query" -> handleQuery(args[0] as String)
                "execSQL" -> {
                    events.add(Event.ExecSql(args[0] as String))
                    Unit
                }
                "toString" -> "MigrationTestDatabase"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected SupportSQLiteDatabase call: ${method.name}")
            }
        } as SupportSQLiteDatabase

        private fun handleQuery(sql: String): Cursor {
            check(sql == ENABLED_WALLET_QUERY) { "Unexpected SQL query: $sql" }
            events.add(Event.Query(sql))
            val tracked = TrackedCursor(sql, rows, events, failOnRead)
            openedCursors.add(tracked)
            return tracked.asCursor()
        }
    }

    private companion object {
        const val ENABLED_WALLET_QUERY = "SELECT * FROM EnabledWallet"
    }
}
