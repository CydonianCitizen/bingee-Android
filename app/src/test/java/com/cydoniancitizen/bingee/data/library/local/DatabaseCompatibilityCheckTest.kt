package com.cydoniancitizen.bingee.data.library.local

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DatabaseCompatibilityCheckTest {
    @Test
    fun missingDatabaseFileIsCompatibleForCleanStartup() {
        val missing = File(System.getProperty("java.io.tmpdir"), "bingee_missing_${System.nanoTime()}.db")
        val result = DatabaseCompatibilityCheck.checkFile(missing)
        assertTrue(result.isCompatible)
        assertNull(result.foundVersion)
        assertEquals(DatabaseCompatibilityCheck.EXPECTED_SCHEMA_VERSION, result.expectedVersion)
    }

    @Test
    fun emptyDatabaseFileIsCompatibleForCleanStartup() {
        val empty = File.createTempFile("bingee_empty_", ".db")
        try {
            val result = DatabaseCompatibilityCheck.checkFile(empty)
            assertTrue(result.isCompatible)
            assertNull(result.foundVersion)
        } finally {
            empty.delete()
        }
    }

    @Test
    fun evaluateVersionAcceptsNullZeroAndExpectedVersion() {
        assertTrue(DatabaseCompatibilityCheck.evaluateVersion(null).isCompatible)
        assertTrue(DatabaseCompatibilityCheck.evaluateVersion(0).isCompatible)
        assertTrue(DatabaseCompatibilityCheck.evaluateVersion(1).isCompatible)
    }

    @Test
    fun evaluateVersionRejectsLegacyVersionsWithoutCrash() {
        val v9 = DatabaseCompatibilityCheck.evaluateVersion(9)
        assertFalse(v9.isCompatible)
        assertEquals(9, v9.foundVersion)
        assertEquals(1, v9.expectedVersion)

        val v12 = DatabaseCompatibilityCheck.evaluateVersion(12)
        assertFalse(v12.isCompatible)
        assertEquals(12, v12.foundVersion)
        assertEquals(1, v12.expectedVersion)
    }

    @Test
    fun expectedSchemaVersionMatchesExportedRoomSchema() {
        val schemaDir = File("schemas/com.cydoniancitizen.bingee.data.library.local.BingeeDatabase")
        val schemaFile = File(schemaDir, "${DatabaseCompatibilityCheck.EXPECTED_SCHEMA_VERSION}.json")
        assertTrue("Expected Room schema file ${schemaFile.path} to exist", schemaFile.exists())
        val content = schemaFile.readText()
        assertTrue(
            "Expected schema JSON to declare version ${DatabaseCompatibilityCheck.EXPECTED_SCHEMA_VERSION}",
            content.contains("\"version\": ${DatabaseCompatibilityCheck.EXPECTED_SCHEMA_VERSION}")
        )
    }
}
