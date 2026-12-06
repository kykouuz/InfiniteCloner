package com.infinitecloner.core.clone

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class DecodedService(
    val name: String,
    val foregroundServiceType: Int,
)

internal data class DecodedManifestSummary(
    val packageName: String?,
    val applicationLabel: String?,
    val providerAuthorities: List<String>,
    val usesPermissions: List<String>,
    val activityNames: List<String>,
    val services: List<DecodedService>,
    val receiverNames: List<String>,
    val providerNames: List<String>,
)

/**
 * Independent read-only binary AXML inspector for tests.
 */
internal object BinaryManifestInspector {
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_TYPE = 0x0003
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val UTF8_FLAG = 0x00000100
    private const val TYPE_STRING = 0x03

    fun inspect(bytes: ByteArray): DecodedManifestSummary {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require((buf.getShort(0).toInt() and 0xFFFF) == RES_XML_TYPE) { "Invalid AXML magic" }
        val headerSize = buf.getShort(2).toInt() and 0xFFFF
        val totalSize = buf.getInt(4)

        var strings = emptyList<String>()
        var packageName: String? = null
        var applicationLabel: String? = null
        val authorities = mutableListOf<String>()
        val permissions = mutableListOf<String>()
        val activities = mutableListOf<String>()
        val services = mutableListOf<DecodedService>()
        val receivers = mutableListOf<String>()
        val providers = mutableListOf<String>()

        var offset = headerSize
        while (offset + 8 <= totalSize) {
            val type = buf.getShort(offset).toInt() and 0xFFFF
            val chunkSize = buf.getInt(offset + 4)
            when (type) {
                RES_STRING_POOL_TYPE -> strings = readStringPool(bytes, offset)
                RES_XML_START_ELEMENT_TYPE -> {
                    val tagName = strings[buf.getInt(offset + 20)]
                    val attrStart = buf.getShort(offset + 24).toInt() and 0xFFFF
                    val attrSize = buf.getShort(offset + 26).toInt() and 0xFFFF
                    val attrCount = buf.getShort(offset + 28).toInt() and 0xFFFF
                    var attrOff = offset + 16 + attrStart
                    var elementName: String? = null
                    var fgsType = 0
                    repeat(attrCount) {
                        val attrName = strings[buf.getInt(attrOff + 4)]
                        val rawValue = buf.getInt(attrOff + 8)
                        val valueType = buf.get(attrOff + 15).toInt() and 0xFF
                        val valueData = buf.getInt(attrOff + 16)
                        val strVal = when {
                            rawValue >= 0 -> strings[rawValue]
                            valueType == TYPE_STRING && valueData >= 0 -> strings[valueData]
                            else -> null
                        }
                        when {
                            tagName == "manifest" && attrName == "package" -> packageName = strVal
                            tagName == "application" && attrName == "label" -> applicationLabel = strVal
                            tagName == "provider" && attrName == "authorities" && strVal != null -> {
                                authorities += strVal.split(';').map { it.trim() }.filter { it.isNotEmpty() }
                            }
                            tagName == "uses-permission" && attrName == "name" && strVal != null -> {
                                permissions += strVal
                            }
                            attrName == "name" && strVal != null -> elementName = strVal
                            tagName == "service" && attrName == "foregroundServiceType" -> fgsType = valueData
                        }
                        attrOff += attrSize
                    }
                    when (tagName) {
                        "activity" -> elementName?.let { activities += it }
                        "service" -> elementName?.let { services += DecodedService(it, fgsType) }
                        "receiver" -> elementName?.let { receivers += it }
                        "provider" -> elementName?.let { providers += it }
                    }
                }
            }
            offset += chunkSize
        }

        return DecodedManifestSummary(
            packageName = packageName,
            applicationLabel = applicationLabel,
            providerAuthorities = authorities,
            usesPermissions = permissions,
            activityNames = activities,
            services = services,
            receiverNames = receivers,
            providerNames = providers,
        )
    }

    private fun readStringPool(bytes: ByteArray, start: Int): List<String> {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.getInt(start + 8)
        val flags = buf.getInt(start + 16)
        val stringsStart = buf.getInt(start + 20)
        val isUtf8 = (flags and UTF8_FLAG) != 0
        return List(count) { i ->
            var pos = start + stringsStart + buf.getInt(start + 28 + i * 4)
            if (isUtf8) {
                val c1 = bytes[pos++].toInt() and 0xFF
                if ((c1 and 0x80) != 0) pos++
                var bLen = bytes[pos++].toInt() and 0xFF
                if ((bLen and 0x80) != 0) {
                    bLen = ((bLen and 0x7F) shl 8) or (bytes[pos++].toInt() and 0xFF)
                }
                String(bytes, pos, bLen, Charsets.UTF_8)
            } else {
                var cLen = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
                pos += 2
                if ((cLen and 0x8000) != 0) {
                    val low = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
                    cLen = ((cLen and 0x7FFF) shl 16) or low
                    pos += 2
                }
                CharArray(cLen) { j ->
                    ((bytes[pos + j * 2].toInt() and 0xFF) or ((bytes[pos + j * 2 + 1].toInt() and 0xFF) shl 8)).toChar()
                }.concatToString()
            }
        }
    }
}
