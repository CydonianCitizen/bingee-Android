package com.cydoniancitizen.bingee.data.library.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.io.File

internal data class DatabaseCompatibilityResult(
    val isCompatible: Boolean,
    val foundVersion: Int? = null,
    val expectedVersion: Int = DatabaseCompatibilityCheck.EXPECTED_SCHEMA_VERSION
)

internal object DatabaseCompatibilityCheck {
    const val EXPECTED_SCHEMA_VERSION = 1

    fun check(context: Context): DatabaseCompatibilityResult {
        val dbFile = context.getDatabasePath(BingeeDatabase.DATABASE_NAME)
        return checkFile(dbFile, EXPECTED_SCHEMA_VERSION)
    }

    fun checkFile(dbFile: File, expectedVersion: Int = EXPECTED_SCHEMA_VERSION): DatabaseCompatibilityResult {
        if (!dbFile.exists() || dbFile.length() == 0L) {
            return DatabaseCompatibilityResult(
                isCompatible = true,
                foundVersion = null,
                expectedVersion = expectedVersion
            )
        }
        return try {
            SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY
            ).use { db ->
                evaluateVersion(foundVersion = db.version, expectedVersion = expectedVersion)
            }
        } catch (_: SQLiteException) {
            // Unreadable or corrupted SQLite file: never delete automatically.
            DatabaseCompatibilityResult(
                isCompatible = false,
                foundVersion = null,
                expectedVersion = expectedVersion
            )
        }
    }

    fun evaluateVersion(
        foundVersion: Int?,
        expectedVersion: Int = EXPECTED_SCHEMA_VERSION
    ): DatabaseCompatibilityResult {
        val compatible = foundVersion == null || foundVersion == 0 || foundVersion == expectedVersion
        return DatabaseCompatibilityResult(
            isCompatible = compatible,
            foundVersion = foundVersion,
            expectedVersion = expectedVersion
        )
    }
}
