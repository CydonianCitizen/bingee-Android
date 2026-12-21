package com.cydoniancitizen.bingee.data.library.local

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import androidx.glance.GlanceId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cydoniancitizen.bingee.feature.widget.ContinueWatchingWidget
import com.cydoniancitizen.bingee.feature.widget.ContinueWatchingWidgetReceiver
import com.cydoniancitizen.bingee.feature.widget.UpNextWidget
import com.cydoniancitizen.bingee.feature.widget.UpNextWidgetReceiver
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IncompatibleDatabaseWorkerAndWidgetTest {
    private val baseContext: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun createVersionedDb(name: String, version: Int, payload: String): File {
        val dir = File(baseContext.cacheDir, "incompatible_db_test").apply { mkdirs() }
        val file = File(dir, name).also { if (it.exists()) it.delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS sentinel (id INTEGER PRIMARY KEY, payload TEXT NOT NULL)")
            db.execSQL("INSERT INTO sentinel (id, payload) VALUES (42, ?)", arrayOf(payload))
            db.version = version
        }
        return file
    }

    private fun assertSentinelPreserved(file: File, expectedVersion: Int, expectedPayload: String, sizeBefore: Long) {
        assertTrue(file.exists())
        assertEquals(sizeBefore, file.length())
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(expectedVersion, db.version)
            db.rawQuery("SELECT payload FROM sentinel WHERE id = 42", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(expectedPayload, cursor.getString(0))
            }
        }
    }

    /**
     * Context wrapper redirecting [BingeeDatabase.DATABASE_NAME] to [dbFile] and returning itself as
     * `applicationContext` (not a Hilt component manager) so any accidental Room/Hilt access fails immediately.
     */
    private fun isolatedContext(dbFile: File): Context = object : ContextWrapper(baseContext) {
        override fun getDatabasePath(name: String?): File =
            if (name == BingeeDatabase.DATABASE_NAME) dbFile else super.getDatabasePath(name)

        override fun getApplicationContext(): Context = this
    }

    private fun assertWidgetsSkipIncompatibleDb(version: Int) = runTest {
        val payload = "keep-v$version"
        val dbFile = createVersionedDb("widgets_v$version.db", version, payload)
        try {
            val sizeBefore = dbFile.length()
            val context = isolatedContext(dbFile)

            val compat = DatabaseCompatibilityCheck.check(context)
            assertFalse(compat.isCompatible)
            assertEquals(version, compat.foundVersion)
            assertEquals(DatabaseCompatibilityCheck.EXPECTED_SCHEMA_VERSION, compat.expectedVersion)

            val updateIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
            ContinueWatchingWidgetReceiver().onReceive(context, updateIntent)
            UpNextWidgetReceiver().onReceive(context, updateIntent)

            val fakeGlanceId = object : GlanceId {}
            ContinueWatchingWidget().provideGlance(context, fakeGlanceId)
            UpNextWidget().provideGlance(context, fakeGlanceId)

            assertSentinelPreserved(dbFile, version, payload, sizeBefore)
        } finally {
            dbFile.delete()
        }
    }

    private fun assertDatabaseGuardBlocksWorkers(version: Int) {
        val payload = "worker-keep-v$version"
        val dbFile = createVersionedDb("workers_v$version.db", version, payload)
        try {
            val sizeBefore = dbFile.length()
            val context = isolatedContext(dbFile)

            val compat = DatabaseCompatibilityCheck.check(context)
            assertFalse(compat.isCompatible)
            assertEquals(version, compat.foundVersion)
            assertEquals(DatabaseCompatibilityCheck.EXPECTED_SCHEMA_VERSION, compat.expectedVersion)

            assertSentinelPreserved(dbFile, version, payload, sizeBefore)
        } finally {
            dbFile.delete()
        }
    }

    @Test
    fun widgetsWithVersion9DatabaseDoNotCrashAccessRoomOrModifyData() {
        assertWidgetsSkipIncompatibleDb(version = 9)
    }

    @Test
    fun widgetsWithVersion12DatabaseDoNotCrashAccessRoomOrModifyData() {
        assertWidgetsSkipIncompatibleDb(version = 12)
    }

    @Test
    fun workerGuardWithVersion9DatabaseRejectsAccessAndPreservesData() {
        assertDatabaseGuardBlocksWorkers(version = 9)
    }

    @Test
    fun workerGuardWithVersion12DatabaseRejectsAccessAndPreservesData() {
        assertDatabaseGuardBlocksWorkers(version = 12)
    }
}
