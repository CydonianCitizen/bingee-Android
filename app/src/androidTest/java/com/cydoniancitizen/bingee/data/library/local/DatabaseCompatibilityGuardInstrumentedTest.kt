package com.cydoniancitizen.bingee.data.library.local

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseCompatibilityGuardInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun tempDbFile(name: String): File {
        val dir = File(context.cacheDir, "db_guard_test").apply { mkdirs() }
        return File(dir, name).also { if (it.exists()) it.delete() }
    }

    private fun createSqliteDb(file: File, version: Int) {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS sentinel (id INTEGER PRIMARY KEY)")
            db.execSQL("INSERT INTO sentinel (id) VALUES (42)")
            db.version = version
        }
    }

    @Test
    fun missingDatabaseIsCompatible() {
        val file = tempDbFile("missing.db")
        val result = DatabaseCompatibilityCheck.checkFile(file)
        assertTrue(result.isCompatible)
        assertNull(result.foundVersion)
        assertEquals(DatabaseCompatibilityCheck.EXPECTED_SCHEMA_VERSION, result.expectedVersion)
    }

    @Test
    fun version1DatabaseIsCompatibleAndPreserved() {
        val file = tempDbFile("v1.db")
        try {
            createSqliteDb(file, version = 1)
            val result = DatabaseCompatibilityCheck.checkFile(file)
            assertTrue(result.isCompatible)
            assertEquals(1, result.foundVersion)
            assertTrue(file.exists())
            assertTrue(file.length() > 0L)
        } finally {
            file.delete()
        }
    }

    @Test
    fun version9DatabaseIsIncompatibleAndPreserved() {
        val file = tempDbFile("v9.db")
        try {
            createSqliteDb(file, version = 9)
            val sizeBefore = file.length()
            val result = DatabaseCompatibilityCheck.checkFile(file)
            assertFalse(result.isCompatible)
            assertEquals(9, result.foundVersion)
            assertEquals(1, result.expectedVersion)
            assertTrue(file.exists())
            assertEquals(sizeBefore, file.length())
        } finally {
            file.delete()
        }
    }

    @Test
    fun version12DatabaseIsIncompatibleAndPreserved() {
        val file = tempDbFile("v12.db")
        try {
            createSqliteDb(file, version = 12)
            val sizeBefore = file.length()
            val result = DatabaseCompatibilityCheck.checkFile(file)
            assertFalse(result.isCompatible)
            assertEquals(12, result.foundVersion)
            assertEquals(1, result.expectedVersion)
            assertTrue(file.exists())
            assertEquals(sizeBefore, file.length())
        } finally {
            file.delete()
        }
    }
}
