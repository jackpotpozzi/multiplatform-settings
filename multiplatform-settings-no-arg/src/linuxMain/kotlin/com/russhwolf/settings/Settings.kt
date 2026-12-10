/*
 * Copyright 2020 Russell Wolf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

@file:OptIn(ExperimentalForeignApi::class)

package com.russhwolf.settings

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.EEXIST
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.ENOENT
import platform.posix.EROFS
import platform.posix.F_OK
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.access
import platform.posix.close
import platform.posix.errno
import platform.posix.fsync
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.mkdir
import platform.posix.open
import platform.posix.pthread_mutex_init
import platform.posix.pthread_mutex_lock
import platform.posix.pthread_mutex_t
import platform.posix.pthread_mutex_unlock
import platform.posix.read
import platform.posix.rename
import platform.posix.stat
import platform.posix.strerror
import platform.posix.unlink
import platform.posix.write

/**
 * Returns a default [Settings] instance.
 *
 * On Linux, this persists key-value pairs atomically to a file at `$MULTIPLATFORM_SETTINGS_PATH`, or
 * `$XDG_CONFIG_HOME/multiplatform-settings/settings.dat`, or `$HOME/.config/multiplatform-settings/settings.dat`.
 */
public actual fun Settings(): Settings = LinuxFileSettings(resolveDefaultSettingsPath())

internal fun resolveDefaultSettingsPath(): String {
    readEnvVar("MULTIPLATFORM_SETTINGS_PATH")?.let { return it }
    readEnvVar("XDG_CONFIG_HOME")?.let { xdg ->
        return "${xdg.trimEnd('/')}/multiplatform-settings/settings.dat"
    }
    readEnvVar("HOME")?.let { home ->
        return "${home.trimEnd('/')}/.config/multiplatform-settings/settings.dat"
    }
    return "/tmp/multiplatform-settings/settings.dat"
}

private fun readEnvVar(name: String): String? =
    getenv(name)?.toKString()?.takeIf { it.isNotBlank() }

private object LinuxSettingsLock {
    private val mutex: pthread_mutex_t = nativeHeap.alloc<pthread_mutex_t>().also { m ->
        val rc = pthread_mutex_init(m.ptr, null)
        check(rc == 0) { "Failed to initialize settings mutex: ${posixErrorMessage(rc)}" }
    }

    private var tempFileSequence: Long = 0L

    fun <T> withLock(block: () -> T): T {
        val lockRc = pthread_mutex_lock(mutex.ptr)
        check(lockRc == 0) { "Failed to lock settings mutex: ${posixErrorMessage(lockRc)}" }
        return try {
            block()
        } finally {
            val unlockRc = pthread_mutex_unlock(mutex.ptr)
            check(unlockRc == 0) { "Failed to unlock settings mutex: ${posixErrorMessage(unlockRc)}" }
        }
    }

    fun nextTempFilePath(basePath: String): String {
        tempFileSequence += 1L
        return "$basePath.tmp.${getpid()}.$tempFileSequence"
    }
}

internal class LinuxFileSettings(internal val filePath: String) : Settings {

    public override val keys: Set<String>
        get() = LinuxSettingsLock.withLock { loadEntries().keys.toSet() }

    public override val size: Int
        get() = LinuxSettingsLock.withLock { loadEntries().size }

    public override fun clear() {
        LinuxSettingsLock.withLock {
            if (access(filePath, F_OK) == 0) {
                writeEntriesAtomic(emptyMap())
            }
        }
    }

    public override fun remove(key: String) {
        LinuxSettingsLock.withLock {
            val entries = loadEntries()
            if (entries.remove(key) != null) {
                writeEntriesAtomic(entries)
            }
        }
    }

    public override fun hasKey(key: String): Boolean =
        LinuxSettingsLock.withLock { loadEntries().containsKey(key) }

    public override fun putInt(key: String, value: Int) {
        putEntry(key, value)
    }

    public override fun getInt(key: String, defaultValue: Int): Int =
        getIntOrNull(key) ?: defaultValue

    public override fun getIntOrNull(key: String): Int? =
        getEntry<Int>(key)

    public override fun putLong(key: String, value: Long) {
        putEntry(key, value)
    }

    public override fun getLong(key: String, defaultValue: Long): Long =
        getLongOrNull(key) ?: defaultValue

    public override fun getLongOrNull(key: String): Long? =
        getEntry<Long>(key)

    public override fun putString(key: String, value: String) {
        putEntry(key, value)
    }

    public override fun getString(key: String, defaultValue: String): String =
        getStringOrNull(key) ?: defaultValue

    public override fun getStringOrNull(key: String): String? =
        getEntry<String>(key)

    public override fun putFloat(key: String, value: Float) {
        putEntry(key, value)
    }

    public override fun getFloat(key: String, defaultValue: Float): Float =
        getFloatOrNull(key) ?: defaultValue

    public override fun getFloatOrNull(key: String): Float? =
        getEntry<Float>(key)

    public override fun putDouble(key: String, value: Double) {
        putEntry(key, value)
    }

    public override fun getDouble(key: String, defaultValue: Double): Double =
        getDoubleOrNull(key) ?: defaultValue

    public override fun getDoubleOrNull(key: String): Double? =
        getEntry<Double>(key)

    public override fun putBoolean(key: String, value: Boolean) {
        putEntry(key, value)
    }

    public override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        getBooleanOrNull(key) ?: defaultValue

    public override fun getBooleanOrNull(key: String): Boolean? =
        getEntry<Boolean>(key)

    private fun putEntry(key: String, value: Any) {
        LinuxSettingsLock.withLock {
            val entries = loadEntries()
            entries[key] = value
            writeEntriesAtomic(entries)
        }
    }

    private inline fun <reified T> getEntry(key: String): T? =
        LinuxSettingsLock.withLock { loadEntries()[key] as? T }

    private fun loadEntries(): MutableMap<String, Any> {
        val bytes = readFileBytes(filePath)
        return deserializeEntries(bytes)
    }

    private fun writeEntriesAtomic(entries: Map<String, Any>) {
        ensureParentDirectories(filePath)
        val payload = serializeEntries(entries)
        val tmpPath = LinuxSettingsLock.nextTempFilePath(filePath)
        writeFileBytesAtomic(tmpPath, filePath, payload)
    }
}

private const val FILE_HEADER = "# multiplatform-settings v1"
private const val HEX_DIGITS = "0123456789ABCDEF"

internal fun encodeField(value: String): String {
    val bytes = value.encodeToByteArray()
    val sb = StringBuilder(bytes.size)
    for (b in bytes) {
        val v = b.toInt() and 0xFF
        if (v in 0x20..0x7E && v != 0x25) {
            sb.append(v.toChar())
        } else {
            sb.append('%')
            sb.append(HEX_DIGITS[(v ushr 4) and 0x0F])
            sb.append(HEX_DIGITS[v and 0x0F])
        }
    }
    return sb.toString()
}

internal fun decodeField(encoded: String): String? {
    val out = ByteArray(encoded.length)
    var outIdx = 0
    var i = 0
    while (i < encoded.length) {
        val c = encoded[i]
        if (c == '%') {
            if (i + 2 >= encoded.length) return null
            val hi = hexDigit(encoded[i + 1])
            val lo = hexDigit(encoded[i + 2])
            if (hi < 0 || lo < 0) return null
            out[outIdx++] = ((hi shl 4) or lo).toByte()
            i += 3
        } else {
            val code = c.code
            if (code > 0x7F) return null
            out[outIdx++] = code.toByte()
            i += 1
        }
    }
    return out.decodeToString(0, outIdx)
}

private fun hexDigit(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'A'..'F' -> c - 'A' + 10
    in 'a'..'f' -> c - 'a' + 10
    else -> -1
}

internal fun serializeEntries(entries: Map<String, Any>): ByteArray {
    val sb = StringBuilder()
    sb.append(FILE_HEADER).append('\n')
    for ((key, value) in entries) {
        val encodedKey = encodeField(key)
        when (value) {
            is Int -> sb.append("I\t").append(encodedKey).append('\t').append(value).append('\n')
            is Long -> sb.append("L\t").append(encodedKey).append('\t').append(value).append('\n')
            is String -> sb.append("S\t").append(encodedKey).append('\t').append(encodeField(value)).append('\n')
            is Float -> sb.append("F\t").append(encodedKey).append('\t').append(value.toRawBits()).append('\n')
            is Double -> sb.append("D\t").append(encodedKey).append('\t').append(value.toRawBits()).append('\n')
            is Boolean -> sb.append("B\t").append(encodedKey).append('\t').append(value).append('\n')
        }
    }
    return sb.toString().encodeToByteArray()
}

internal fun deserializeEntries(bytes: ByteArray): MutableMap<String, Any> {
    val map = linkedMapOf<String, Any>()
    if (bytes.isEmpty()) return map
    val content = bytes.decodeToString()
    var lineStart = 0
    while (lineStart < content.length) {
        val nl = content.indexOf('\n', lineStart)
        val lineEnd = if (nl == -1) content.length else nl
        val rawLine = if (lineEnd > lineStart && content[lineEnd - 1] == '\r') {
            content.substring(lineStart, lineEnd - 1)
        } else {
            content.substring(lineStart, lineEnd)
        }
        parseLine(rawLine, map)
        if (nl == -1) break
        lineStart = nl + 1
    }
    return map
}

private fun parseLine(line: String, target: MutableMap<String, Any>) {
    if (line.isEmpty() || line[0] == '#') return
    val tab1 = line.indexOf('\t')
    if (tab1 != 1) return
    val tab2 = line.indexOf('\t', 2)
    if (tab2 < 0) return

    val type = line[0]
    val key = decodeField(line.substring(2, tab2)) ?: return
    val rawValue = line.substring(tab2 + 1)
    val parsed: Any? = when (type) {
        'I' -> rawValue.toIntOrNull()
        'L' -> rawValue.toLongOrNull()
        'S' -> decodeField(rawValue)
        'F' -> rawValue.toIntOrNull()?.let { Float.fromBits(it) }
        'D' -> rawValue.toLongOrNull()?.let { Double.fromBits(it) }
        'B' -> when (rawValue) {
            "true" -> true
            "false" -> false
            else -> null
        }

        else -> null
    }
    if (parsed != null) {
        target[key] = parsed
    }
}

private fun readFileBytes(filePath: String): ByteArray {
    val fd = open(filePath, O_RDONLY)
    if (fd < 0) {
        val err = errno
        if (err == ENOENT) return ByteArray(0)
        error("Failed to open settings file '$filePath': ${posixErrorMessage(err)}")
    }
    try {
        val chunks = mutableListOf<ByteArray>()
        var totalSize = 0
        val buffer = ByteArray(4096)
        buffer.usePinned { pinned ->
            while (true) {
                val n = read(fd, pinned.addressOf(0), buffer.size.convert())
                if (n < 0L) {
                    val err = errno
                    if (err == EINTR) continue
                    error("Failed to read settings file '$filePath': ${posixErrorMessage(err)}")
                }
                if (n == 0L) break
                val count = n.toInt()
                chunks.add(buffer.copyOf(count))
                totalSize += count
            }
        }
        val result = ByteArray(totalSize)
        var pos = 0
        for (chunk in chunks) {
            chunk.copyInto(result, pos)
            pos += chunk.size
        }
        return result
    } finally {
        close(fd)
    }
}

private fun writeFileBytesAtomic(tmpPath: String, targetPath: String, bytes: ByteArray) {
    val fd = open(tmpPath, O_WRONLY or O_CREAT or O_TRUNC, 0x180)
    if (fd < 0) {
        error("Failed to open temp settings file '$tmpPath': ${posixErrorMessage(errno)}")
    }
    var ok = false
    try {
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                var offset = 0
                while (offset < bytes.size) {
                    val written = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert())
                    if (written < 0L) {
                        val err = errno
                        if (err == EINTR) continue
                        error("Failed to write temp settings file '$tmpPath': ${posixErrorMessage(err)}")
                    }
                    offset += written.toInt()
                }
            }
        }
        if (fsync(fd) != 0) {
            val err = errno
            if (err != EINVAL && err != EROFS) {
                error("Failed to fsync temp settings file '$tmpPath': ${posixErrorMessage(err)}")
            }
        }
        ok = true
    } finally {
        val closeRc = close(fd)
        if (!ok) {
            unlink(tmpPath)
        } else if (closeRc != 0) {
            val err = errno
            unlink(tmpPath)
            error("Failed to close temp settings file '$tmpPath': ${posixErrorMessage(err)}")
        }
    }

    if (rename(tmpPath, targetPath) != 0) {
        val err = errno
        unlink(tmpPath)
        error("Failed to atomically rename '$tmpPath' to '$targetPath': ${posixErrorMessage(err)}")
    }
}

private fun ensureParentDirectories(filePath: String) {
    val lastSlash = filePath.lastIndexOf('/')
    if (lastSlash <= 0) return
    val parentDir = filePath.substring(0, lastSlash)
    if (directoryExists(parentDir)) return

    val startIndex = if (parentDir.startsWith('/')) 1 else 0
    var idx = startIndex
    while (idx <= parentDir.length) {
        val nextSlash = parentDir.indexOf('/', idx)
        val end = if (nextSlash == -1) parentDir.length else nextSlash
        val current = parentDir.substring(0, end)
        if (current.isNotEmpty() && !directoryExists(current)) {
            if (mkdir(current, 0x1C0u) != 0) {
                val err = errno
                if (err != EEXIST) {
                    error("Failed to create settings directory '$current': ${posixErrorMessage(err)}")
                }
            }
        }
        if (nextSlash == -1) break
        idx = nextSlash + 1
    }
}

private fun directoryExists(path: String): Boolean = memScoped {
    val st = alloc<stat>()
    if (stat(path, st.ptr) != 0) return false
    (st.st_mode.toInt() and S_IFMT) == S_IFDIR
}

private fun posixErrorMessage(err: Int): String =
    strerror(err)?.toKString() ?: "errno $err"
