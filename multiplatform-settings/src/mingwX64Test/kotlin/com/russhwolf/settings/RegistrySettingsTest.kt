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

package com.russhwolf.settings

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.windows.ERROR_SUCCESS
import platform.windows.HKEYVar
import platform.windows.HKEY_CURRENT_USER
import platform.windows.KEY_READ
import platform.windows.KEY_WRITE
import platform.windows.REG_DWORD
import platform.windows.REG_OPTION_NON_VOLATILE
import platform.windows.REG_SZ
import platform.windows.RegCloseKey
import platform.windows.RegCreateKeyExW
import platform.windows.RegDeleteKeyW
import platform.windows.RegSetValueExW
import platform.windows.ULONGVar
import platform.windows.WCHARVar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalSettingsImplementation::class)
private val factory = RegistrySettings.Factory("multiplatform-settings-test")

@OptIn(ExperimentalSettingsImplementation::class, ExperimentalForeignApi::class)
class RegistrySettingsTest : BaseSettingsTest(
    platformFactory = factory,
    hasListeners = false
) {
    @Test
    fun formatMessageFromSystem() {
        val formatted = formatMessageFromSystem(ERROR_SUCCESS)
        assertTrue(formatted.startsWith("[0x00000000] "), "Unexpected prefix: $formatted")
        assertTrue(formatted.removePrefix("[0x00000000] ").isNotBlank(), "Expected non-blank system message: $formatted")
    }

    @Test
    fun constructor_keyName() {
        val rootKeyName = "SOFTWARE\\multiplatform-settings-test"
        val settings = RegistrySettings(rootKeyName)
        settings -= "key"

        insertTestValue(rootKeyName, "key")

        assertEquals(3, settings["key", 0])
    }

    @Test
    fun factory_name() {
        val settings = factory.create("test")
        settings -= "key"

        insertTestValue("SOFTWARE\\multiplatform-settings-test\\test", "key")

        assertEquals(3, settings["key", 0])
    }

    @Test
    fun factory_noName() {
        val settings = factory.create()
        settings -= "key"

        insertTestValue("SOFTWARE\\multiplatform-settings-test", "key")

        assertEquals(3, settings["key", 0])
    }

    @Test
    fun error_type() {
        val settings = RegistrySettings("SOFTWARE\\multiplatform-settings-test")
        settings["key"] = 3
        assertFailsWith<IllegalStateException> {
            @Suppress("UNUSED_VARIABLE")
            val string: String? = settings["key"]
        }
    }

    @Test
    fun persistentHandle_reusedAcrossOperationsAndSeesExternalMutationsLive() {
        val rootKeyName = "SOFTWARE\\multiplatform-settings-test\\persistent-handle"
        val settings = RegistrySettings(rootKeyName)
        try {
            // Lazy open: no HKEY handle opened on construction
            assertNull(settings.cachedHandleForTest())
            assertEquals(0, settings.handleOpenCountForTest())

            settings.clear()
            assertEquals(1, settings.handleOpenCountForTest())
            val firstHandle = assertNotNull(settings.cachedHandleForTest())

            // Repeated reads and writes reuse the same persistent HKEY handle
            settings.putInt("counter", 10)
            assertEquals(10, settings.getIntOrNull("counter"))
            settings.putString("label", "initial")
            assertEquals("initial", settings.getStringOrNull("label"))
            assertTrue(settings.hasKey("counter"))
            assertEquals(setOf("counter", "label"), settings.keys)
            assertEquals(2, settings.size)
            assertEquals(firstHandle, settings.cachedHandleForTest())
            assertEquals(1, settings.handleOpenCountForTest())

            // External registry mutation must be visible immediately on the existing instance
            insertTestValue(rootKeyName, "external_key", 3u)
            assertEquals(3, settings.getIntOrNull("external_key"))
            insertTestValue(rootKeyName, "external_key", 99u)
            assertEquals(99, settings.getIntOrNull("external_key"))
            insertTestValue(rootKeyName, "counter", 42u)
            assertEquals(42, settings.getIntOrNull("counter"))
            assertEquals(firstHandle, settings.cachedHandleForTest())
            assertEquals(1, settings.handleOpenCountForTest())

            // Idempotent close releases the handle; subsequent access lazily reopens it
            settings.close()
            assertNull(settings.cachedHandleForTest())
            settings.close()
            assertNull(settings.cachedHandleForTest())
            assertEquals(42, settings.getIntOrNull("counter"))
            assertNotNull(settings.cachedHandleForTest())
            assertEquals(2, settings.handleOpenCountForTest())
        } finally {
            settings.clear()
            settings.close()
            RegDeleteKeyW(HKEY_CURRENT_USER, rootKeyName)
        }
    }

    @Test
    fun persistentHandle_recoversFromInvalidHandleAndDeletedKey() {
        val rootKeyName = "SOFTWARE\\multiplatform-settings-test\\handle-recovery"
        val settings = RegistrySettings(rootKeyName)
        try {
            settings.clear()
            settings.putString("k", "v1")
            assertEquals(1, settings.handleOpenCountForTest())

            // Invalidate the cached handle directly to simulate ERROR_INVALID_HANDLE
            val oldHandle = assertNotNull(settings.cachedHandleForTest())
            RegCloseKey(oldHandle).also { assertEquals(ERROR_SUCCESS, it) }

            // Next operation should reopen the handle once and retry cleanly
            assertEquals("v1", settings.getStringOrNull("k"))
            assertEquals(2, settings.handleOpenCountForTest())
            assertNotNull(settings.cachedHandleForTest())

            // Externally delete the registry key while our handle is still open (ERROR_KEY_DELETED)
            RegDeleteKeyW(HKEY_CURRENT_USER, rootKeyName).also { assertEquals(ERROR_SUCCESS, it) }

            // Next write should close the stale deleted-key handle, recreate the key, and succeed
            settings.putString("k", "v2")
            assertEquals(3, settings.handleOpenCountForTest())
            assertEquals("v2", settings.getStringOrNull("k"))
            assertEquals(3, settings.handleOpenCountForTest())
        } finally {
            settings.clear()
            settings.close()
            RegDeleteKeyW(HKEY_CURRENT_USER, rootKeyName)
        }
    }

    @Test
    fun getStringOrNull_utf16BufferAndUnicodeRoundtrips() {
        val rootKeyName = "SOFTWARE\\multiplatform-settings-test\\string-buffer"
        val settings = RegistrySettings(rootKeyName)
        try {
            settings.clear()
            val samples = listOf(
                "",
                "a",
                "ab",
                "abc",
                "abcd",
                "12345",
                "τ",
                "Привет!",
                "日本語テスト",
                "😀",
                "a😀",
                "τ > 🥧 🚀✨",
                "x".repeat(4097),
                "a".repeat(8192),
                "🎉Привет世界abc".repeat(500),
                "Ω".repeat(2049),
            )
            samples.forEachIndexed { index, expected ->
                val key = "str_$index"
                settings.putString(key, expected)
                assertEquals(expected, settings.getStringOrNull(key), "Mismatch for sample #$index (len=${expected.length})")
            }

            // External 0-byte REG_SZ value (no null terminator, empty)
            insertRawRegistryString(rootKeyName, "empty_zero_bytes", byteLength = 0, chars = emptyList())
            assertEquals("", settings.getStringOrNull("empty_zero_bytes"))

            // External non-null-terminated REG_SZ value (3 UTF-16 chars = 6 bytes, no trailing '\0')
            insertRawRegistryString(rootKeyName, "unterminated", byteLength = 6, chars = listOf('A', 'B', 'C'))
            assertEquals("ABC", settings.getStringOrNull("unterminated"))
        } finally {
            settings.clear()
            settings.close()
            RegDeleteKeyW(HKEY_CURRENT_USER, rootKeyName)
        }
    }

    private fun insertTestValue(rootKeyName: String, keyName: String, value: UInt = 3u) {
        memScoped {
            val hkey = alloc<HKEYVar>()
            RegCreateKeyExW(
                HKEY_CURRENT_USER,
                rootKeyName,
                0u,
                null,
                REG_OPTION_NON_VOLATILE.toUInt(),
                (KEY_READ or KEY_WRITE).toUInt(),
                null,
                hkey.ptr,
                null
            ).also { assertEquals(ERROR_SUCCESS, it) }

            RegSetValueExW(
                hkey.value,
                keyName,
                0u,
                REG_DWORD.toUInt(),
                alloc<ULONGVar> { this.value = value }.ptr.reinterpret(),
                sizeOf<ULONGVar>().toUInt()
            ).also { assertEquals(ERROR_SUCCESS, it) }

            RegCloseKey(hkey.value)
                .also { assertEquals(ERROR_SUCCESS, it) }
        }
    }

    private fun insertRawRegistryString(rootKeyName: String, keyName: String, byteLength: Int, chars: List<Char>) {
        memScoped {
            val hkey = alloc<HKEYVar>()
            RegCreateKeyExW(
                HKEY_CURRENT_USER,
                rootKeyName,
                0u,
                null,
                REG_OPTION_NON_VOLATILE.toUInt(),
                (KEY_READ or KEY_WRITE).toUInt(),
                null,
                hkey.ptr,
                null
            ).also { assertEquals(ERROR_SUCCESS, it) }

            val dataPtr = if (chars.isEmpty()) {
                null
            } else {
                allocArray<WCHARVar>(chars.size).also { buf ->
                    chars.forEachIndexed { idx, ch -> buf[idx] = ch.code.toUShort() }
                }.reinterpret<platform.windows.BYTEVar>()
            }
            RegSetValueExW(
                hkey.value,
                keyName,
                0u,
                REG_SZ.toUInt(),
                dataPtr,
                byteLength.toUInt()
            ).also { assertEquals(ERROR_SUCCESS, it) }

            RegCloseKey(hkey.value)
                .also { assertEquals(ERROR_SUCCESS, it) }
        }
    }
}
