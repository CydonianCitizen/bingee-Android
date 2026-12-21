package com.cydoniancitizen.bingee.data.importexport

import java.util.Arrays

/**
 * Compact open-addressing hash set for positive [Long] keys (0L is the empty sentinel).
 * Avoids per-entry boxing so large backup validation stays bounded on mobile heaps.
 */
internal class PositiveLongHashSet(initialCapacity: Int = 16) {
    private var table: LongArray
    private var mask: Int
    private var resizeThreshold: Int
    var size: Int = 0
        private set

    init {
        val capacity = tableSizeFor(initialCapacity)
        table = LongArray(capacity)
        mask = capacity - 1
        resizeThreshold = (capacity * LOAD_FACTOR).toInt().coerceAtLeast(1)
    }

    fun add(key: Long): Boolean {
        require(key > 0L) { "PositiveLongHashSet requires positive keys" }
        if (size >= resizeThreshold) rehash(table.size shl 1)
        val keys = table
        val m = mask
        var slot = mix64(key).toInt() and m
        while (true) {
            val existing = keys[slot]
            if (existing == 0L) {
                keys[slot] = key
                size++
                return true
            }
            if (existing == key) return false
            slot = (slot + 1) and m
        }
    }

    fun contains(key: Long): Boolean {
        if (key <= 0L || size == 0) return false
        val keys = table
        val m = mask
        var slot = mix64(key).toInt() and m
        while (true) {
            val existing = keys[slot]
            if (existing == 0L) return false
            if (existing == key) return true
            slot = (slot + 1) and m
        }
    }

    fun clear() {
        if (size == 0) return
        if (table.size > SHRINK_THRESHOLD) {
            val capacity = tableSizeFor(DEFAULT_CAPACITY)
            table = LongArray(capacity)
            mask = capacity - 1
            resizeThreshold = (capacity * LOAD_FACTOR).toInt().coerceAtLeast(1)
        } else {
            Arrays.fill(table, 0L)
        }
        size = 0
    }

    private fun rehash(newCapacity: Int) {
        val oldKeys = table
        val newKeys = LongArray(newCapacity)
        val newMask = newCapacity - 1
        for (key in oldKeys) {
            if (key == 0L) continue
            var slot = mix64(key).toInt() and newMask
            while (newKeys[slot] != 0L) {
                slot = (slot + 1) and newMask
            }
            newKeys[slot] = key
        }
        table = newKeys
        mask = newMask
        resizeThreshold = (newCapacity * LOAD_FACTOR).toInt().coerceAtLeast(1)
    }

    private companion object {
        const val LOAD_FACTOR = 0.65
        const val DEFAULT_CAPACITY = 16
        const val SHRINK_THRESHOLD = 4_096
    }
}

/**
 * Compact open-addressing map from positive [Long] keys to positive [Long] values (0L = empty).
 * Reused per series during streaming validation to distinguish exact duplicates from conflicts.
 */
internal class PositiveLongLongMap(initialCapacity: Int = 16) {
    private var keys: LongArray
    private var values: LongArray
    private var mask: Int
    private var resizeThreshold: Int
    var size: Int = 0
        private set

    init {
        val capacity = tableSizeFor(initialCapacity)
        keys = LongArray(capacity)
        values = LongArray(capacity)
        mask = capacity - 1
        resizeThreshold = (capacity * LOAD_FACTOR).toInt().coerceAtLeast(1)
    }

    /** Returns 0L when [key] was absent and inserted; otherwise returns the existing value. */
    fun putIfAbsent(key: Long, value: Long): Long {
        require(key > 0L && value > 0L) { "PositiveLongLongMap requires positive keys and values" }
        if (size >= resizeThreshold) rehash(keys.size shl 1)
        val k = keys
        val v = values
        val m = mask
        var slot = mix64(key).toInt() and m
        while (true) {
            val existing = k[slot]
            if (existing == 0L) {
                k[slot] = key
                v[slot] = value
                size++
                return 0L
            }
            if (existing == key) return v[slot]
            slot = (slot + 1) and m
        }
    }

    fun clear() {
        if (size == 0) return
        if (keys.size > SHRINK_THRESHOLD) {
            val capacity = tableSizeFor(DEFAULT_CAPACITY)
            keys = LongArray(capacity)
            values = LongArray(capacity)
            mask = capacity - 1
            resizeThreshold = (capacity * LOAD_FACTOR).toInt().coerceAtLeast(1)
        } else {
            Arrays.fill(keys, 0L)
            Arrays.fill(values, 0L)
        }
        size = 0
    }

    private fun rehash(newCapacity: Int) {
        val oldKeys = keys
        val oldValues = values
        val newKeys = LongArray(newCapacity)
        val newValues = LongArray(newCapacity)
        val newMask = newCapacity - 1
        for (i in oldKeys.indices) {
            val key = oldKeys[i]
            if (key == 0L) continue
            var slot = mix64(key).toInt() and newMask
            while (newKeys[slot] != 0L) {
                slot = (slot + 1) and newMask
            }
            newKeys[slot] = key
            newValues[slot] = oldValues[i]
        }
        keys = newKeys
        values = newValues
        mask = newMask
        resizeThreshold = (newCapacity * LOAD_FACTOR).toInt().coerceAtLeast(1)
    }

    private companion object {
        const val LOAD_FACTOR = 0.65
        const val DEFAULT_CAPACITY = 16
        const val SHRINK_THRESHOLD = 4_096
    }
}

private fun tableSizeFor(requested: Int): Int {
    val target = requested.coerceAtLeast(16)
    var capacity = 16
    while (capacity < target && capacity < (1 shl 30)) {
        capacity = capacity shl 1
    }
    return capacity
}

private fun mix64(value: Long): Long {
    var z = value
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    return z xor (z ushr 31)
}
