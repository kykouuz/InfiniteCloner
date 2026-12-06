package com.infinitecloner.core.runtime

internal object DeviceIdentifierPolicy {
    const val SETTINGS_AUTHORITY = "settings"
    const val VIVO_ID_PROVIDER_AUTHORITY = "com.vivo.vms.IdProvider"
    private const val METHOD_GET_SECURE = "GET_secure"
    private const val KEY_ANDROID_ID = "android_id"
    private val VIVO_DEFAULT_COLUMNS = listOf("id", "key", "value")
    private val SETTINGS_DEFAULT_COLUMNS = listOf("name", "value")
    private val SELECTION_ANDROID_ID_REGEX = Regex("(?i)\\bname\\s*=\\s*['\"]?android_id['\"]?")
    private val USER_ID_AUTHORITY_PREFIX_REGEX = Regex("^\\d+@")

    fun resolveSettingsCall(
        authority: String?,
        method: String?,
        key: String?,
        profile: VirtualDeviceProfile,
    ): DeviceIdentifierDecision {
        val normalizedAuth = stripUserIdPrefix(authority)
        val matchesAuthority = normalizedAuth == null || normalizedAuth == SETTINGS_AUTHORITY
        if (matchesAuthority && method == METHOD_GET_SECURE && key == KEY_ANDROID_ID) {
            return DeviceIdentifierDecision.SpoofString(profile.androidId)
        }
        return DeviceIdentifierDecision.PassThrough
    }

    fun resolveDeviceIdentifierQuery(
        authority: String?,
        path: String?,
        selection: String?,
        selectionArgs: List<String>?,
        projection: List<String>?,
        profile: VirtualDeviceProfile,
    ): DeviceIdentifierCursorDecision {
        val normalizedAuth = stripUserIdPrefix(authority)
        val normalizedPath = path?.trim('/') ?: ""
        return when (normalizedAuth) {
            VIVO_ID_PROVIDER_AUTHORITY -> resolveVivoIdProviderQuery(normalizedPath, projection, profile)
            SETTINGS_AUTHORITY -> resolveSettingsSecureQuery(normalizedPath, selection, selectionArgs, projection, profile)
            else -> DeviceIdentifierCursorDecision.PassThrough
        }
    }

    private fun stripUserIdPrefix(authority: String?): String? {
        if (authority == null) return null
        return USER_ID_AUTHORITY_PREFIX_REGEX.replaceFirst(authority, "")
    }

    fun resolveDeviceIdentifierServiceCall(
        serviceInterface: String,
        methodName: String,
        profile: VirtualDeviceProfile,
    ): DeviceIdentifierDecision {
        if (serviceInterface.endsWith("IDeviceIdentifiersPolicyService") &&
            (methodName == "getSerial" || methodName == "getSerialForPackage")
        ) {
            return DeviceIdentifierDecision.SpoofString(profile.hardwareSerial)
        }
        return DeviceIdentifierDecision.PassThrough
    }

    private fun resolveVivoIdProviderQuery(
        normalizedPath: String,
        projection: List<String>?,
        profile: VirtualDeviceProfile,
    ): DeviceIdentifierCursorDecision {
        val segments = normalizedPath.split('/').filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "IdentifierId") {
            return DeviceIdentifierCursorDecision.PassThrough
        }
        val token = segments[1]
        val cols = projection?.takeIf { it.isNotEmpty() } ?: VIVO_DEFAULT_COLUMNS

        val (keyName, spoofValue) = when {
            token == "OAIDSTATUS" -> "OAIDSTATUS" to "0"
            token == "OAID" || token.startsWith("OAID_") -> "OAID" to profile.oaid
            token == "VAID" || token.startsWith("VAID_") -> "VAID" to profile.vaid
            token == "AAID" || token.startsWith("AAID_") -> "AAID" to profile.aaid
            token == "UDID" || token.startsWith("UDID_") -> {
                return DeviceIdentifierCursorDecision.SpoofEmpty(columns = cols)
            }
            else -> return DeviceIdentifierCursorDecision.PassThrough
        }

        val rowMap = mapOf<String, Any?>(
            "id" to 0,
            "_id" to 0,
            "key" to keyName,
            "value" to spoofValue,
        )
        return DeviceIdentifierCursorDecision.SpoofRow(
            columns = cols,
            values = cols.map { col -> rowMap[col] },
        )
    }

    private fun resolveSettingsSecureQuery(
        normalizedPath: String,
        selection: String?,
        selectionArgs: List<String>?,
        projection: List<String>?,
        profile: VirtualDeviceProfile,
    ): DeviceIdentifierCursorDecision {
        val isAndroidIdPath = normalizedPath == "secure/$KEY_ANDROID_ID"
        val isAndroidIdSelection = normalizedPath == "secure" && (
            selectionArgs?.any { it == KEY_ANDROID_ID } == true ||
                (selection != null && SELECTION_ANDROID_ID_REGEX.containsMatchIn(selection))
            )

        if (!isAndroidIdPath && !isAndroidIdSelection) {
            return DeviceIdentifierCursorDecision.PassThrough
        }

        val cols = projection?.takeIf { it.isNotEmpty() } ?: SETTINGS_DEFAULT_COLUMNS
        val rowMap = mapOf<String, Any?>(
            "_id" to 0,
            "name" to KEY_ANDROID_ID,
            "value" to profile.androidId,
        )
        return DeviceIdentifierCursorDecision.SpoofRow(
            columns = cols,
            values = cols.map { col -> rowMap[col] },
        )
    }
}
