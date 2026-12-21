package com.cydoniancitizen.bingee.data.importexport

import java.io.Reader

/** Bound Gson allocations before nextName/nextString, including the version scan. */
internal class BackupTokenReader(private val source: Reader) : Reader() {
    private var quoted = false
    private var escaped = false
    private var length = 0

    override fun read(buffer: CharArray, offset: Int, count: Int): Int {
        val size = source.read(buffer, offset, count)
        for (index in offset until offset + size) {
            val c = buffer[index]
            if (quoted) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    quoted = false
                    length = 0
                    continue
                }
            } else if (c == '"') {
                quoted = true
                length = 0
                continue
            } else if (c <= ' ' || c in "{}[],:") {
                length = 0
                continue
            }
            // One UTF-16 unit can occupy six characters in escaped JSON.
            if (++length > BackupLimits.MAX_STRING * 6) throw BackupParseFailure(BackupFailureKind.TOO_LARGE)
        }
        return size
    }

    override fun close() = source.close()
}
