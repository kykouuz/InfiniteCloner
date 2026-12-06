package com.infinitecloner.stub

import android.content.ContentResolver
import android.database.Cursor
import android.database.CursorWrapper
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import com.infinitecloner.core.runtime.DeviceIdentifierCursorDecision
import com.infinitecloner.core.runtime.DeviceIdentifierDecision
import com.infinitecloner.core.runtime.StubRuntime
import com.infinitecloner.core.runtime.VirtualDeviceProfile

internal object DeviceIdentifierInterceptor {
    private val USER_ID_PREFIX_REGEX = Regex("^\\d+@")

    fun interceptServiceCall(
        serviceInterface: String,
        methodName: String,
        profile: VirtualDeviceProfile,
    ): Any? {
        if (!serviceInterface.endsWith("IDeviceIdentifiersPolicyService")) return null
        return when (
            val decision = StubRuntime.resolveDeviceIdentifierServiceCall(
                serviceInterface = serviceInterface,
                methodName = methodName,
                profile = profile,
            )
        ) {
            is DeviceIdentifierDecision.SpoofString -> decision.value
            DeviceIdentifierDecision.PassThrough -> null
        }
    }

    fun interceptContentProviderCall(
        methodName: String,
        args: Array<Any?>,
        profile: VirtualDeviceProfile,
    ): Any? {
        if (methodName == "call") {
            val (authority, callMethod, key) = when {
                args.size >= 5 -> Triple(
                    args[args.size - 4] as? String,
                    args[args.size - 3] as? String,
                    args[args.size - 2] as? String,
                )
                args.size == 4 -> Triple(null, args[1] as? String, args[2] as? String)
                else -> Triple(null, null, null)
            }
            val decision = StubRuntime.resolveSettingsCall(
                authority = authority,
                method = callMethod,
                key = key,
                profile = profile,
            )
            if (decision is DeviceIdentifierDecision.SpoofString) {
                return Bundle().apply { putString("value", decision.value) }
            }
            return null
        }

        if (methodName == "query") {
            val uri = args.firstOrNull { it is Uri } as? Uri ?: return null
            @Suppress("UNCHECKED_CAST")
            val projection = (args.firstOrNull { it is Array<*> && it.isArrayOf<String>() } as? Array<String>)?.toList()
            val queryArgs = args.firstOrNull { it is Bundle } as? Bundle
            val selection = queryArgs?.getString(ContentResolver.QUERY_ARG_SQL_SELECTION)
            val selectionArgs = queryArgs?.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS)?.toList()

            return when (
                val decision = StubRuntime.resolveDeviceIdentifierQuery(
                    authority = uri.authority,
                    path = uri.path,
                    selection = selection,
                    selectionArgs = selectionArgs,
                    projection = projection,
                    profile = profile,
                )
            ) {
                is DeviceIdentifierCursorDecision.SpoofRow -> {
                    MatrixCursor(decision.columns.toTypedArray(), 1).apply {
                        addRow(decision.values.toTypedArray())
                    }
                }
                is DeviceIdentifierCursorDecision.SpoofEmpty -> {
                    MatrixCursor(decision.columns.toTypedArray(), 0)
                }
                DeviceIdentifierCursorDecision.PassThrough -> null
            }
        }

        return null
    }

    fun wrapSettingsCursorIfNeeded(
        methodName: String,
        args: Array<Any?>?,
        result: Any?,
        profile: VirtualDeviceProfile,
    ): Any? {
        if (methodName != "query" || result !is Cursor || args == null) return result
        val uri = args.firstOrNull { it is Uri } as? Uri ?: return result
        val normalizedAuth = uri.authority?.let { USER_ID_PREFIX_REGEX.replaceFirst(it, "") }
        val normalizedPath = uri.path?.trim('/') ?: ""
        if (normalizedAuth != "settings" || !normalizedPath.startsWith("secure")) {
            return result
        }
        return AndroidIdMaskingCursor(result, profile.androidId)
    }

    private class AndroidIdMaskingCursor(
        cursor: Cursor,
        private val spoofedAndroidId: String,
    ) : CursorWrapper(cursor) {
        private val nameColumnIndex: Int by lazy { getColumnIndex("name") }
        private val valueColumnIndex: Int by lazy { getColumnIndex("value") }

        override fun getString(columnIndex: Int): String? {
            if (columnIndex == valueColumnIndex && nameColumnIndex >= 0) {
                val key = runCatching { super.getString(nameColumnIndex) }.getOrNull()
                if (key == "android_id") {
                    return spoofedAndroidId
                }
            }
            return super.getString(columnIndex)
        }
    }
}
