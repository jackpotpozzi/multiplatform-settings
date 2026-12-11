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

import com.russhwolf.settings.RegistrySettings.Factory
import kotlinx.cinterop.CVariable
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import platform.windows.CRITICAL_SECTION
import platform.windows.DWORDVar
import platform.windows.ERROR_FILE_NOT_FOUND
import platform.windows.ERROR_INVALID_HANDLE
import platform.windows.ERROR_KEY_DELETED
import platform.windows.ERROR_MORE_DATA
import platform.windows.ERROR_NO_MORE_ITEMS
import platform.windows.ERROR_SUCCESS
import platform.windows.EnterCriticalSection
import platform.windows.FORMAT_MESSAGE_ALLOCATE_BUFFER
import platform.windows.FORMAT_MESSAGE_FROM_SYSTEM
import platform.windows.FORMAT_MESSAGE_IGNORE_INSERTS
import platform.windows.FormatMessageW
import platform.windows.HKEY
import platform.windows.HKEYVar
import platform.windows.HKEY_CURRENT_USER
import platform.windows.InitializeCriticalSection
import platform.windows.KEY_READ
import platform.windows.KEY_WRITE
import platform.windows.LANG_NEUTRAL
import platform.windows.LPWSTRVar
import platform.windows.LeaveCriticalSection
import platform.windows.LocalFree
import platform.windows.REG_DWORD
import platform.windows.REG_OPTION_NON_VOLATILE
import platform.windows.REG_QWORD
import platform.windows.REG_SZ
import platform.windows.RegCloseKey
import platform.windows.RegCreateKeyExW
import platform.windows.RegDeleteValueW
import platform.windows.RegEnumValueW
import platform.windows.RegQueryInfoKeyW
import platform.windows.RegQueryValueExW
import platform.windows.RegSetValueExW
import platform.windows.SUBLANG_DEFAULT
import platform.windows.ULONGLONGVar
import platform.windows.ULONGVar
import platform.windows.WCHARVar
import kotlin.concurrent.AtomicInt
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner

/**
 * A collection of storage-backed key-value data
 *
 * This class allows storage of values with the [Int], [Long], [String], [Float], [Double], or [Boolean] types, using a
 * [String] reference as a key. Values will be persisted across app launches.
 *
 * The specific persistence mechanism is defined using a platform-specific implementation, so certain behavior may vary
 * across platforms. In general, updates will be reflected immediately in-memory, but will be persisted to disk
 * asynchronously.
 *
 * Operator extensions are defined in order to simplify usage. In addition, property delegates are provided for cleaner
 * syntax and better type-safety when interacting with values stored in a `Settings` instance.
 *
 * On the Windows platform, this class can be created by passing a `String` which will be used as the name of the parent
 * registry key, or via a [Factory].
 */
@ExperimentalSettingsImplementation
public class RegistrySettings public constructor(private val rootKeyName: String) : Settings {

    private val handleHolder = HandleHolder(rootKeyName)

    @OptIn(ExperimentalNativeApi::class)
    @Suppress("unused")
    private val cleaner = createCleaner(handleHolder) { it.dispose() }

    internal fun close() {
        handleHolder.close()
    }

    internal fun cachedHandleForTest(): HKEY? = handleHolder.cachedHandleForTest()

    internal fun handleOpenCountForTest(): Int = handleHolder.openCountForTest()

    /**
     * A factory that can produce [Settings] instances.
     *
     * On the Windows platform, this class creates `Settings` objects backed by the Windows registry. The factory must
     * be supplied with a string which will be interpreted as a subkey of [HKEY_CURRENT_USER/SOFTWARE][HKEY_CURRENT_USER].
     * Instances created by this factory will be subkeys of that key.
     */
    public class Factory(private val parentKeyName: String) : Settings.Factory {
        public override fun create(name: String?): RegistrySettings {
            val key = "SOFTWARE\\$parentKeyName" + if (name != null) "\\$name" else ""
            return RegistrySettings(key)
        }
    }

    public override val keys: Set<String>
        get() = registryOperation { rootKey ->
            val nameLength = alloc<DWORDVar>()
            RegQueryInfoKeyW(
                rootKey,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                nameLength.ptr,
                null,
                null,
                null
            ).checkWinApiSuccess { "Unable to get key info" }

            val maxNameLength = nameLength.value + 1u // +1 to hold null-terminator
            val keys = mutableListOf<String>()
            var index = 0u
            while (true) {
                // Apparently things only seem to work if we reallocate this each time
                @Suppress("NAME_SHADOWING")
                val nameLength = alloc<DWORDVar> { value = maxNameLength }
                val nameBuffer = allocArray<WCHARVar>(maxNameLength.toInt())
                val error = RegEnumValueW(
                    rootKey,
                    index++,
                    nameBuffer,
                    nameLength.ptr,
                    null,
                    null,
                    null,
                    null
                )
                if (error == ERROR_NO_MORE_ITEMS) break
                error.checkWinApiSuccess(ERROR_MORE_DATA) { "Error enumerating keys" }
                val key = nameBuffer.toKString()
                keys.add(key)
            }
            keys.toSet()
        }

    public override val size: Int
        get() = registryOperation { rootKey ->
            val size = alloc<DWORDVar>()
            RegQueryInfoKeyW(
                rootKey,
                null,
                null,
                null,
                null,
                null,
                null,
                size.ptr,
                null,
                null,
                null,
                null
            ).checkWinApiSuccess { "Unable to get key info" }
            size.value.toInt()
        }

    public override fun clear(): Unit = keys.forEach { remove(it) }

    public override fun remove(key: String): Unit = registryOperation { rootKey ->
        RegDeleteValueW(rootKey, key)
            .checkWinApiSuccess(ERROR_FILE_NOT_FOUND) { "Unable to remove key \"$key\"" }
    }

    public override fun hasKey(key: String): Boolean = registryOperation { rootKey ->
        val type = alloc<DWORDVar>()
        val error = RegQueryValueExW(
            rootKey,
            key,
            null,
            type.ptr,
            null,
            null
        )
        error.checkWinApiSuccess(ERROR_FILE_NOT_FOUND) { "Error checking if key \"$key\" is present" }
        error == ERROR_SUCCESS
    }

    public override fun putInt(key: String, value: Int): Unit =
        putRegistryValue(key, REG_DWORD) { alloc<ULONGVar> { this.value = value.toUInt() } }

    public override fun getInt(key: String, defaultValue: Int): Int =
        getIntOrNull(key) ?: defaultValue

    public override fun getIntOrNull(key: String): Int? =
        getRegistryValue<ULONGVar, Int>(key, REG_DWORD) { it.value.toInt() }

    public override fun putLong(key: String, value: Long): Unit =
        putRegistryValue(key, REG_QWORD) { alloc<ULONGLONGVar> { this.value = value.toULong() } }

    public override fun getLong(key: String, defaultValue: Long): Long =
        getLongOrNull(key) ?: defaultValue

    public override fun getLongOrNull(key: String): Long? =
        getRegistryValue<ULONGLONGVar, Long>(key, REG_QWORD) { it.value.toLong() }

    public override fun putString(key: String, value: String): Unit = registryOperation { rootKey ->
        // Variable length so this behaves a little differently than primitives
        val cValue = value.wcstr
        RegSetValueExW(
            rootKey,
            key,
            0u,
            REG_SZ.toUInt(),
            cValue.ptr.reinterpret(),
            cValue.size.toUInt()
        ).checkWinApiSuccess { "Unable to put value for key \"$key\"" }
    }

    public override fun getString(key: String, defaultValue: String): String =
        getStringOrNull(key) ?: defaultValue

    public override fun getStringOrNull(key: String): String? = registryOperation { rootKey ->
        // Variable length so this behaves a little differently than primitives

        val length = alloc<DWORDVar>()
        val type = alloc<DWORDVar>()
        val error = RegQueryValueExW(
            rootKey,
            key,
            null,
            type.ptr,
            null,
            length.ptr
        )
        if (error == ERROR_FILE_NOT_FOUND) return@registryOperation null
        error.checkWinApiSuccess(ERROR_FILE_NOT_FOUND) { "Unable to query value length for key \"$key\"" }
        checkType(REG_SZ, type, key)

        var result: String? = null
        while (true) {
            val byteLength = length.value.toInt()
            if (byteLength == 0) {
                result = ""
                break
            }

            // RegQueryValueExW reports data length in bytes, whereas allocArray<WCHARVar> takes UTF-16 code units.
            val wcharCount = (byteLength + 1) / 2
            val value = allocArray<WCHARVar>(wcharCount + 1)
            value[wcharCount] = 0u
            val readError = RegQueryValueExW(
                rootKey,
                key,
                null,
                type.ptr,
                value.reinterpret(),
                length.ptr
            )
            if (readError == ERROR_FILE_NOT_FOUND) {
                result = null
                break
            }
            if (readError == ERROR_MORE_DATA) continue
            readError.checkWinApiSuccess { "Unable to query value for key \"$key\"" }
            checkType(REG_SZ, type, key)

            val actualByteLength = length.value.toInt()
            result = if (actualByteLength == 0) {
                ""
            } else {
                val actualWcharCount = minOf((actualByteLength + 1) / 2, wcharCount)
                value[actualWcharCount] = 0u
                value.toKString()
            }
            break
        }
        result
    }

    public override fun putFloat(key: String, value: Float): Unit =
        putRegistryValue(key, REG_DWORD) { alloc<ULONGVar> { this.value = value.toRawBits().toUInt() } }

    public override fun getFloat(key: String, defaultValue: Float): Float =
        getFloatOrNull(key) ?: defaultValue

    public override fun getFloatOrNull(key: String): Float? =
        getRegistryValue<ULONGVar, Float>(key, REG_DWORD) { Float.fromBits(it.value.toInt()) }

    public override fun putDouble(key: String, value: Double): Unit =
        putRegistryValue(key, REG_QWORD) { alloc<ULONGLONGVar> { this.value = value.toRawBits().toULong() } }

    public override fun getDouble(key: String, defaultValue: Double): Double =
        getDoubleOrNull(key) ?: defaultValue

    public override fun getDoubleOrNull(key: String): Double? =
        getRegistryValue<ULONGLONGVar, Double>(key, REG_QWORD) { Double.fromBits(it.value.toLong()) }

    public override fun putBoolean(key: String, value: Boolean): Unit =
        putRegistryValue(key, REG_DWORD) { alloc<ULONGVar> { this.value = (if (value) 1u else 0u) } }

    public override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        getBooleanOrNull(key) ?: defaultValue

    public override fun getBooleanOrNull(key: String): Boolean? =
        getRegistryValue<DWORDVar, Boolean>(key, REG_DWORD) { it.value.toInt() != 0 }

    private inline fun <reified T : CVariable, R> getRegistryValue(
        key: String,
        expectedType: Int,
        crossinline transform: (T) -> R
    ): R? =
        registryOperation { rootKey ->
            val value = alloc<T>()
            val type = alloc<DWORDVar>()
            val error = RegQueryValueExW(
                rootKey,
                key,
                null,
                type.ptr,
                value.ptr.reinterpret(),
                alloc<DWORDVar> { this.value = sizeOf<T>().convert() }.ptr
            )
            error.checkWinApiSuccess(ERROR_FILE_NOT_FOUND) { "Error checking if key \"$key\" is present" }
            if (error == ERROR_FILE_NOT_FOUND) {
                null
            } else {
                checkType(expectedType, type, key)
                transform(value)
            }
        }

    private inline fun <reified T : CVariable> putRegistryValue(
        key: String,
        type: Int,
        crossinline getValue: MemScope.() -> T
    ): Unit = registryOperation { rootKey ->
        RegSetValueExW(
            rootKey,
            key,
            0u,
            type.convert(),
            getValue().ptr.reinterpret(),
            sizeOf<T>().convert()
        ).checkWinApiSuccess { "Unable to put value for key \"$key\"" }
    }

    private fun <T> registryOperation(action: MemScope.(rootKey: HKEY) -> T): T =
        handleHolder.withKey(action)
}

private object RegistryHandleLocks {
    private const val STRIPE_COUNT = 16
    private val nextStripe = AtomicInt(0)
    private val locks: Array<CRITICAL_SECTION> = Array(STRIPE_COUNT) {
        nativeHeap.alloc<CRITICAL_SECTION>().also { cs ->
            InitializeCriticalSection(cs.ptr)
        }
    }

    fun nextStripeIndex(): Int = (nextStripe.addAndGet(1) and 0x7fffffff) % STRIPE_COUNT

    fun <T> withLock(stripeIndex: Int, block: () -> T): T {
        val lock = locks[stripeIndex]
        EnterCriticalSection(lock.ptr)
        return try {
            block()
        } finally {
            LeaveCriticalSection(lock.ptr)
        }
    }
}

private class HandleHolder(private val rootKeyName: String) {
    private val stripeIndex: Int = RegistryHandleLocks.nextStripeIndex()
    private var hkey: HKEY? = null
    private var disposed: Boolean = false
    private var openCount: Int = 0

    fun <T> withKey(action: MemScope.(rootKey: HKEY) -> T): T =
        RegistryHandleLocks.withLock(stripeIndex) {
            if (disposed) {
                return@withLock withTemporaryKey(action)
            }

            val key = hkey ?: openKeyLocked().also { hkey = it }
            try {
                memScoped { action(key) }
            } catch (e: RegistryHandleInvalidatedException) {
                discardKeyLocked(key, closeHandle = e.errorCode != ERROR_INVALID_HANDLE)
                val reopened = openKeyLocked().also { hkey = it }
                memScoped { action(reopened) }
            }
        }

    fun close() {
        RegistryHandleLocks.withLock(stripeIndex) {
            closeCurrentLocked()
        }
    }

    fun dispose() {
        RegistryHandleLocks.withLock(stripeIndex) {
            disposed = true
            closeCurrentLocked()
        }
    }

    fun cachedHandleForTest(): HKEY? =
        RegistryHandleLocks.withLock(stripeIndex) { hkey }

    fun openCountForTest(): Int =
        RegistryHandleLocks.withLock(stripeIndex) { openCount }

    private fun <T> withTemporaryKey(action: MemScope.(rootKey: HKEY) -> T): T {
        val tempKey = openKeyLocked()
        return try {
            memScoped { action(tempKey) }
        } finally {
            RegCloseKey(tempKey)
        }
    }

    private fun openKeyLocked(): HKEY = memScoped {
        val hkeyVar = alloc<HKEYVar>()
        RegCreateKeyExW(
            HKEY_CURRENT_USER,
            rootKeyName,
            0u,
            null,
            REG_OPTION_NON_VOLATILE.toUInt(),
            (KEY_READ or KEY_WRITE).toUInt(),
            null,
            hkeyVar.ptr,
            null
        ).checkWinApiSuccess { "Unable to create/open registry key for \"$rootKeyName\"" }
        openCount++
        hkeyVar.value!!
    }

    private fun discardKeyLocked(badKey: HKEY, closeHandle: Boolean) {
        if (hkey == badKey) {
            hkey = null
        }
        if (closeHandle) {
            RegCloseKey(badKey)
        }
    }

    private fun closeCurrentLocked() {
        val current = hkey
        if (current != null) {
            hkey = null
            RegCloseKey(current)
        }
    }
}

private class RegistryHandleInvalidatedException(
    val errorCode: Int,
    message: String
) : IllegalStateException(message)

private fun checkType(expected: Int, actual: DWORDVar, key: String) =
    check(actual.value.toInt() == expected) {
        "Invalid type stored in registry for key \"$key\": ${actual.value}"
    }


private fun Int.checkWinApiSuccess(vararg expectedErrors: Int, message: () -> String) {
    if (this != ERROR_SUCCESS && this !in expectedErrors) {
        val errorMessage = "${message()}: ${formatMessageFromSystem(this)}"
        if (this == ERROR_INVALID_HANDLE || this == ERROR_KEY_DELETED) {
            throw RegistryHandleInvalidatedException(this, errorMessage)
        }
        error(errorMessage)
    }
}

internal fun formatMessageFromSystem(errorCode: Int): String = memScoped {
    val errorText = alloc<LPWSTRVar>()

    FormatMessageW(
        (FORMAT_MESSAGE_FROM_SYSTEM or
                FORMAT_MESSAGE_ALLOCATE_BUFFER or
                FORMAT_MESSAGE_IGNORE_INSERTS).toUInt(),
        null,
        errorCode.toUInt(),
        makeLangId(LANG_NEUTRAL, SUBLANG_DEFAULT),
        errorText.reinterpret<WCHARVar>().ptr,
        0u,
        null
    )

    val message = errorText.value?.toKString().orEmpty().trim()
    LocalFree(errorText.value)

    return "[0x${errorCode.toString(16).padStart(8, '0')}] $message"
}

private fun makeLangId(primary: Int, sub: Int) =
    sub.toUInt() shl 10 or primary.toUInt()

