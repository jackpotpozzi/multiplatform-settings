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

@file:OptIn(ExperimentalForeignApi::class, ObsoleteWorkersApi::class)

package com.russhwolf.settings

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.O_CREAT
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.close
import platform.posix.closedir
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.open
import platform.posix.opendir
import platform.posix.readdir
import platform.posix.rmdir
import platform.posix.setenv
import platform.posix.unlink
import platform.posix.unsetenv
import platform.posix.write
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private var testDirSequence = 0

private fun nextTempDir(prefix: String): String {
    testDirSequence += 1
    return "/tmp/$prefix-${getpid()}-$testDirSequence"
}

private fun deleteDirectoryRecursive(path: String) {
    val dir = opendir(path) ?: run {
        unlink(path)
        return
    }
    try {
        while (true) {
            val entry = readdir(dir) ?: break
            val name = entry.pointed.d_name.toKString()
            if (name == "." || name == "..") continue
            val child = "$path/$name"
            if (unlink(child) != 0) {
                deleteDirectoryRecursive(child)
            }
        }
    } finally {
        closedir(dir)
    }
    rmdir(path)
}

private fun listDirectoryEntries(path: String): List<String> {
    val dir = opendir(path) ?: return emptyList()
    val names = mutableListOf<String>()
    try {
        while (true) {
            val entry = readdir(dir) ?: break
            val name = entry.pointed.d_name.toKString()
            if (name != "." && name != "..") {
                names.add(name)
            }
        }
    } finally {
        closedir(dir)
    }
    return names
}

private fun restoreEnvVar(name: String, original: String?) {
    if (original != null) {
        setenv(name, original, 1)
    } else {
        unsetenv(name)
    }
}

class LinuxNoArgTest : NoArgTest() {
    private val originalPath = getenv("MULTIPLATFORM_SETTINGS_PATH")?.toKString()
    private val tempDir = nextTempDir("mps-noarg")
    private val filePath = "$tempDir/nested/settings.dat"

    init {
        setenv("MULTIPLATFORM_SETTINGS_PATH", filePath, 1)
    }

    @AfterTest
    fun cleanupLinuxNoArg() {
        restoreEnvVar("MULTIPLATFORM_SETTINGS_PATH", originalPath)
        deleteDirectoryRecursive(tempDir)
    }

    override fun getString(key: String, defaultValue: String): String =
        LinuxFileSettings(filePath).getString(key, defaultValue)

    override fun setString(key: String, value: String) {
        LinuxFileSettings(filePath).putString(key, value)
    }
}

class LinuxFileSettingsBaseTest : BaseSettingsTest(
    platformFactory = TestFileSettingsFactory(),
    hasNamedInstances = true,
    allowsDuplicateInstances = true,
    hasListeners = false
) {
    private class TestFileSettingsFactory : Settings.Factory {
        val rootDir: String = nextTempDir("mps-base")

        override fun create(name: String?): Settings {
            val fileName = (name ?: "default").replace('/', '_') + ".dat"
            return LinuxFileSettings("$rootDir/$fileName")
        }
    }

    @AfterTest
    fun cleanupBaseTest() {
        val dir = (settings as? LinuxFileSettings)?.filePath?.substringBeforeLast('/')
        if (dir != null) {
            deleteDirectoryRecursive(dir)
        }
    }
}

class LinuxSettingsPersistenceTest {
    private var originalSettingsPath: String? = null
    private var originalXdgConfigHome: String? = null
    private var originalHome: String? = null
    private lateinit var tempDir: String
    private lateinit var settingsPath: String

    @BeforeTest
    fun setUp() {
        originalSettingsPath = getenv("MULTIPLATFORM_SETTINGS_PATH")?.toKString()
        originalXdgConfigHome = getenv("XDG_CONFIG_HOME")?.toKString()
        originalHome = getenv("HOME")?.toKString()

        tempDir = nextTempDir("mps-persist")
        settingsPath = "$tempDir/deep/dir/settings.dat"
        setenv("MULTIPLATFORM_SETTINGS_PATH", settingsPath, 1)
    }

    @AfterTest
    fun tearDown() {
        restoreEnvVar("MULTIPLATFORM_SETTINGS_PATH", originalSettingsPath)
        restoreEnvVar("XDG_CONFIG_HOME", originalXdgConfigHome)
        restoreEnvVar("HOME", originalHome)
        deleteDirectoryRecursive(tempDir)
    }

    @Test
    fun allPrimitiveTypesPersistAcrossInstances() {
        val writer = Settings()
        writer.putInt("int_zero", 0)
        writer.putInt("int_min", Int.MIN_VALUE)
        writer.putInt("int_max", Int.MAX_VALUE)

        writer.putLong("long_zero", 0L)
        writer.putLong("long_min", Long.MIN_VALUE)
        writer.putLong("long_max", Long.MAX_VALUE)

        writer.putString("str_empty", "")
        writer.putString("str_ascii", "hello world")
        writer.putString("str_unicode", "τ > 🥧 Привет 世界")

        writer.putFloat("float_pos", 3.25f)
        writer.putFloat("float_neg_zero", -0.0f)
        writer.putFloat("float_min", Float.MIN_VALUE)
        writer.putFloat("float_max", Float.MAX_VALUE)
        writer.putFloat("float_pos_inf", Float.POSITIVE_INFINITY)
        writer.putFloat("float_neg_inf", Float.NEGATIVE_INFINITY)
        writer.putFloat("float_nan", Float.NaN)

        writer.putDouble("double_pos", 2.718281828459045)
        writer.putDouble("double_neg_zero", -0.0)
        writer.putDouble("double_min", Double.MIN_VALUE)
        writer.putDouble("double_max", Double.MAX_VALUE)
        writer.putDouble("double_pos_inf", Double.POSITIVE_INFINITY)
        writer.putDouble("double_neg_inf", Double.NEGATIVE_INFINITY)
        writer.putDouble("double_nan", Double.NaN)

        writer.putBoolean("bool_true", true)
        writer.putBoolean("bool_false", false)

        val reader = Settings()
        assertEquals(25, reader.size)
        assertEquals(writer.keys, reader.keys)

        assertEquals(0, reader.getInt("int_zero", -1))
        assertEquals(Int.MIN_VALUE, reader.getInt("int_min", 0))
        assertEquals(Int.MAX_VALUE, reader.getInt("int_max", 0))
        assertEquals(Int.MAX_VALUE, reader.getIntOrNull("int_max"))
        assertNull(reader.getIntOrNull("missing"))
        assertEquals(99, reader.getInt("missing", 99))

        assertEquals(0L, reader.getLong("long_zero", -1L))
        assertEquals(Long.MIN_VALUE, reader.getLong("long_min", 0L))
        assertEquals(Long.MAX_VALUE, reader.getLong("long_max", 0L))
        assertEquals(Long.MIN_VALUE, reader.getLongOrNull("long_min"))
        assertNull(reader.getLongOrNull("missing"))
        assertEquals(123L, reader.getLong("missing", 123L))

        assertEquals("", reader.getString("str_empty", "fallback"))
        assertEquals("hello world", reader.getString("str_ascii", ""))
        assertEquals("τ > 🥧 Привет 世界", reader.getString("str_unicode", ""))
        assertEquals("", reader.getStringOrNull("str_empty"))
        assertNull(reader.getStringOrNull("missing"))

        assertEquals(3.25f, reader.getFloat("float_pos", 0f))
        assertEquals((-0.0f).toRawBits(), reader.getFloat("float_neg_zero", 1f).toRawBits())
        assertEquals(Float.MIN_VALUE, reader.getFloat("float_min", 0f))
        assertEquals(Float.MAX_VALUE, reader.getFloat("float_max", 0f))
        assertEquals(Float.POSITIVE_INFINITY, reader.getFloat("float_pos_inf", 0f))
        assertEquals(Float.NEGATIVE_INFINITY, reader.getFloat("float_neg_inf", 0f))
        assertTrue(reader.getFloat("float_nan", 0f).isNaN())
        assertTrue(reader.getFloatOrNull("float_nan")!!.isNaN())
        assertNull(reader.getFloatOrNull("missing"))

        assertEquals(2.718281828459045, reader.getDouble("double_pos", 0.0))
        assertEquals((-0.0).toRawBits(), reader.getDouble("double_neg_zero", 1.0).toRawBits())
        assertEquals(Double.MIN_VALUE, reader.getDouble("double_min", 0.0))
        assertEquals(Double.MAX_VALUE, reader.getDouble("double_max", 0.0))
        assertEquals(Double.POSITIVE_INFINITY, reader.getDouble("double_pos_inf", 0.0))
        assertEquals(Double.NEGATIVE_INFINITY, reader.getDouble("double_neg_inf", 0.0))
        assertTrue(reader.getDouble("double_nan", 0.0).isNaN())
        assertTrue(reader.getDoubleOrNull("double_nan")!!.isNaN())
        assertNull(reader.getDoubleOrNull("missing"))

        assertEquals(true, reader.getBoolean("bool_true", false))
        assertEquals(false, reader.getBoolean("bool_false", true))
        assertEquals(true, reader.getBooleanOrNull("bool_true"))
        assertEquals(false, reader.getBooleanOrNull("bool_false"))
        assertNull(reader.getBooleanOrNull("missing"))
        assertEquals(true, reader.getBoolean("missing", true))
    }

    @Test
    fun specialCharactersAndNewlinesInKeysAndValues() {
        val entries = listOf(
            "" to "",
            "empty_value" to "",
            "multiline\nkey\r\nwith\ttabs" to "line1\nline2\r\nline3\tend",
            "#hash_leading_key" to "#hash_value",
            "percent%25%0A%00key" to "100% legit %25 %0A %ZZ",
            "null\u0000byte\u0000key" to "before\u0000middle\u0000after",
            "equals=and:colons\\slash" to "a=b:c\\d\"e'f",
            "emoji_🔑_ключ" to "value_🚀_τ > 🥧\nnext"
        )

        val writer = Settings()
        for ((k, v) in entries) {
            writer.putString(k, v)
        }

        val reader = Settings()
        assertEquals(entries.size, reader.size)
        for ((k, v) in entries) {
            assertTrue(reader.hasKey(k), "Expected key to exist: ${encodeField(k)}")
            assertEquals(v, reader.getStringOrNull(k), "Mismatch for key: ${encodeField(k)}")
            assertEquals(v, reader.getString(k, "DEFAULT"))
        }
    }

    @Test
    fun removeAndClearPersistAcrossInstances() {
        val first = Settings()
        first.putInt("a", 1)
        first.putString("b", "two")
        first.putBoolean("c", true)

        assertTrue(first.hasKey("a"))
        assertEquals(3, first.size)

        first.remove("b")
        first.remove("non_existent")

        val second = Settings()
        assertEquals(2, second.size)
        assertEquals(setOf("a", "c"), second.keys)
        assertFalse(second.hasKey("b"))
        assertNull(second.getStringOrNull("b"))
        assertEquals(1, second.getIntOrNull("a"))
        assertEquals(true, second.getBooleanOrNull("c"))

        second.clear()

        val third = Settings()
        assertEquals(0, third.size)
        assertTrue(third.keys.isEmpty())
        assertFalse(third.hasKey("a"))
        assertFalse(third.hasKey("c"))
        assertNull(third.getIntOrNull("a"))
        assertEquals(42, third.getInt("a", 42))
    }

    @Test
    fun overwriteKeyAcrossDifferentTypes() {
        val settings = Settings()
        settings.putInt("k", 7)
        assertEquals(7, settings.getIntOrNull("k"))
        assertNull(settings.getStringOrNull("k"))

        settings.putString("k", "seven")
        val reloaded = Settings()
        assertEquals("seven", reloaded.getStringOrNull("k"))
        assertNull(reloaded.getIntOrNull("k"))

        reloaded.putBoolean("k", true)
        assertEquals(true, Settings().getBooleanOrNull("k"))
        assertNull(Settings().getStringOrNull("k"))
    }

    @Test
    fun pathResolutionPrecedence() {
        setenv("MULTIPLATFORM_SETTINGS_PATH", "/custom/explicit.dat", 1)
        setenv("XDG_CONFIG_HOME", "/custom/xdg", 1)
        setenv("HOME", "/custom/home", 1)
        assertEquals("/custom/explicit.dat", resolveDefaultSettingsPath())

        unsetenv("MULTIPLATFORM_SETTINGS_PATH")
        setenv("XDG_CONFIG_HOME", "/custom/xdg/", 1)
        assertEquals("/custom/xdg/multiplatform-settings/settings.dat", resolveDefaultSettingsPath())

        unsetenv("XDG_CONFIG_HOME")
        setenv("HOME", "/custom/home/", 1)
        assertEquals("/custom/home/.config/multiplatform-settings/settings.dat", resolveDefaultSettingsPath())

        unsetenv("HOME")
        assertEquals("/tmp/multiplatform-settings/settings.dat", resolveDefaultSettingsPath())
    }

    @Test
    fun atomicPersistenceLeavesNoTempFilesAndSkipsMalformedLines() {
        val settings = Settings()
        for (i in 1..20) {
            settings.putInt("counter", i)
        }
        assertEquals(20, Settings().getIntOrNull("counter"))

        val parentDir = settingsPath.substringBeforeLast('/')
        assertEquals(listOf("settings.dat"), listDirectoryEntries(parentDir))

        // Inject malformed lines alongside valid entries to verify resilient parsing
        val mixedPayload = (
            "# multiplatform-settings v1\n" +
                "\n" +
                "corrupted_no_tabs\n" +
                "X\tunknown_type\t123\n" +
                "I\tbad_int\tnot_a_number\n" +
                "S\tbad_escape\tabc%ZZ\n" +
                "I\tvalid_int\t42\n" +
                "S\tvalid_str\thello%20world\r\n"
            ).encodeToByteArray()

        val fd = open(settingsPath, O_WRONLY or O_CREAT or O_TRUNC, 0x180)
        assertTrue(fd >= 0)
        try {
            mixedPayload.usePinned { pinned ->
                val written = write(fd, pinned.addressOf(0), mixedPayload.size.convert())
                assertEquals(mixedPayload.size.toLong(), written)
            }
        } finally {
            close(fd)
        }

        val reloaded = Settings()
        assertEquals(setOf("valid_int", "valid_str"), reloaded.keys)
        assertEquals(42, reloaded.getIntOrNull("valid_int"))
        assertEquals("hello world", reloaded.getStringOrNull("valid_str"))
    }

    @Test
    fun concurrentMultiThreadedWritesAreThreadSafe() {
        val workerCount = 4
        val writesPerWorker = 15
        val targetPath = settingsPath
        val workers = List(workerCount) { Worker.start() }
        try {
            val futures = workers.mapIndexed { workerIndex, worker ->
                worker.execute(
                    TransferMode.SAFE,
                    { Triple(targetPath, workerIndex, writesPerWorker) }
                ) { (path, idx, count) ->
                    val s = LinuxFileSettings(path)
                    for (i in 0 until count) {
                        s.putInt("w${idx}_k$i", idx * 1000 + i)
                    }
                    true
                }
            }
            for (future in futures) {
                assertTrue(future.result)
            }
        } finally {
            for (worker in workers) {
                worker.requestTermination().result
            }
        }

        val verified = Settings()
        assertEquals(workerCount * writesPerWorker, verified.size)
        for (w in 0 until workerCount) {
            for (i in 0 until writesPerWorker) {
                assertEquals(w * 1000 + i, verified.getIntOrNull("w${w}_k$i"))
            }
        }
    }
}
