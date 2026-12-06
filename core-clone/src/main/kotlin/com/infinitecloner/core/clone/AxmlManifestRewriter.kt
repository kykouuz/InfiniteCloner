package com.infinitecloner.core.clone

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class ManifestRewriteRequest(
    val newPackageName: String,
    val newApplicationLabel: String,
    val mirroredPermissions: List<String>,
    val foregroundServiceTypes: Int = 0,
)

internal object AxmlManifestRewriter {
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_TYPE = 0x0003
    private const val RES_XML_START_NAMESPACE_TYPE = 0x0100
    private const val RES_XML_END_NAMESPACE_TYPE = 0x0101
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_END_ELEMENT_TYPE = 0x0103
    private const val RES_XML_CDATA_TYPE = 0x0104
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180

    private const val UTF8_FLAG = 0x00000100
    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_HEX = 0x11
    private const val ANDROID_NAMESPACE_URI = "http://schemas.android.com/apk/res/android"

    private const val ATTR_RES_ID_LABEL = 0x01010001
    private const val ATTR_RES_ID_NAME = 0x01010003
    private const val ATTR_RES_ID_AUTHORITIES = 0x01010018
    private const val ATTR_RES_ID_FOREGROUND_SERVICE_TYPE = 0x01010599

    private val COMPONENT_TAGS = setOf("application", "activity", "activity-alias", "service", "receiver", "provider")

    fun rewrite(axmlBytes: ByteArray, request: ManifestRewriteRequest): ByteArray {
        val buf = ByteBuffer.wrap(axmlBytes).order(ByteOrder.LITTLE_ENDIAN)
        val fileType = buf.u16(0)
        val fileHeaderSize = buf.u16(2)
        val fileSize = buf.i32(4)
        require(fileType == RES_XML_TYPE) { "Not a binary Android XML file (header type=0x${fileType.toString(16)})" }

        var stringPool: MutableStringPool? = null
        var resourceMap = mutableListOf<Int>()
        val nodes = mutableListOf<XmlNode>()

        var offset = fileHeaderSize
        while (offset + 8 <= fileSize) {
            val chunkType = buf.u16(offset)
            val chunkHeaderSize = buf.u16(offset + 2)
            val chunkSize = buf.i32(offset + 4)
            require(chunkSize >= 8 && offset + chunkSize <= fileSize) {
                "Corrupt AXML chunk at offset=$offset size=$chunkSize"
            }

            when (chunkType) {
                RES_STRING_POOL_TYPE -> {
                    stringPool = parseStringPool(axmlBytes, offset, chunkSize)
                }

                RES_XML_RESOURCE_MAP_TYPE -> {
                    val count = (chunkSize - chunkHeaderSize) / 4
                    resourceMap = MutableList(count) { i -> buf.i32(offset + chunkHeaderSize + i * 4) }
                }

                RES_XML_START_NAMESPACE_TYPE,
                RES_XML_END_NAMESPACE_TYPE,
                -> {
                    nodes += XmlNode.Namespace(
                        type = chunkType,
                        lineNumber = buf.i32(offset + 8),
                        comment = buf.i32(offset + 12),
                        prefix = buf.i32(offset + 16),
                        uri = buf.i32(offset + 20),
                    )
                }

                RES_XML_START_ELEMENT_TYPE -> {
                    val lineNumber = buf.i32(offset + 8)
                    val comment = buf.i32(offset + 12)
                    val ns = buf.i32(offset + 16)
                    val name = buf.i32(offset + 20)
                    val attrStart = buf.u16(offset + 24)
                    val attrSize = buf.u16(offset + 26)
                    val attrCount = buf.u16(offset + 28)
                    val idIndex = buf.u16(offset + 30)
                    val classIndex = buf.u16(offset + 32)
                    val styleIndex = buf.u16(offset + 34)
                    val attrs = mutableListOf<XmlAttribute>()
                    var attrOffset = offset + 16 + attrStart
                    repeat(attrCount) {
                        attrs += XmlAttribute(
                            ns = buf.i32(attrOffset),
                            name = buf.i32(attrOffset + 4),
                            rawValue = buf.i32(attrOffset + 8),
                            valueSize = buf.u16(attrOffset + 12),
                            valueRes0 = buf.u8(attrOffset + 14),
                            valueType = buf.u8(attrOffset + 15),
                            valueData = buf.i32(attrOffset + 16),
                        )
                        attrOffset += attrSize
                    }
                    nodes += XmlNode.StartElement(
                        lineNumber = lineNumber,
                        comment = comment,
                        ns = ns,
                        name = name,
                        idIndex = idIndex,
                        classIndex = classIndex,
                        styleIndex = styleIndex,
                        attributes = attrs,
                    )
                }

                RES_XML_END_ELEMENT_TYPE -> {
                    nodes += XmlNode.EndElement(
                        lineNumber = buf.i32(offset + 8),
                        comment = buf.i32(offset + 12),
                        ns = buf.i32(offset + 16),
                        name = buf.i32(offset + 20),
                    )
                }

                RES_XML_CDATA_TYPE -> {
                    nodes += XmlNode.Raw(axmlBytes.copyOfRange(offset, offset + chunkSize))
                }

                else -> {
                    nodes += XmlNode.Raw(axmlBytes.copyOfRange(offset, offset + chunkSize))
                }
            }
            offset += chunkSize
        }

        val pool = requireNotNull(stringPool) { "AXML missing string pool chunk" }

        val androidNsUriIndex = pool.indexOf(ANDROID_NAMESPACE_URI)
        require(androidNsUriIndex >= 0) { "AXML missing Android namespace URI" }

        val oldPackageName = findOriginalPackageName(nodes, pool)
            ?: error("AXML <manifest> element missing package attribute")

        val existingPermissions = collectExistingPermissions(nodes, pool, androidNsUriIndex)
        val newPermissions = request.mirroredPermissions
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in existingPermissions }
            .distinct()

        // Mutate existing elements in place (appending new strings to the pool so existing indices never shift)
        var applicationNodeIndex = -1
        for (idx in nodes.indices) {
            val node = nodes[idx] as? XmlNode.StartElement ?: continue
            val tagName = pool.get(node.name)

            if (tagName == "manifest" && node.ns == -1) {
                val pkgAttr = node.attributes.firstOrNull { it.ns == -1 && pool.get(it.name) == "package" }
                if (pkgAttr != null) {
                    val newPkgIdx = pool.addString(request.newPackageName)
                    pkgAttr.setStringValue(newPkgIdx)
                }
            }

            if (tagName == "application" && node.ns == -1) {
                applicationNodeIndex = idx
                val labelAttr = node.attributes.firstOrNull { isAndroidAttr(it, androidNsUriIndex, "label", ATTR_RES_ID_LABEL, pool, resourceMap) }
                val newLabelIdx = pool.addString(request.newApplicationLabel)
                if (labelAttr != null) {
                    labelAttr.setStringValue(newLabelIdx)
                } else {
                    val labelNameIdx = findResourceAttrNameIndex(ATTR_RES_ID_LABEL, "label", pool, resourceMap)
                    node.attributes += XmlAttribute.stringAttr(
                        ns = androidNsUriIndex,
                        name = labelNameIdx,
                        stringIndex = newLabelIdx,
                    )
                }
            }

            if (tagName == "provider" && node.ns == -1) {
                val authAttr = node.attributes.firstOrNull {
                    isAndroidAttr(it, androidNsUriIndex, "authorities", ATTR_RES_ID_AUTHORITIES, pool, resourceMap)
                }
                if (authAttr != null) {
                    val originalAuth = extractStringValue(authAttr, pool)
                    if (!originalAuth.isNullOrBlank()) {
                        val rewrittenAuth = rewriteAuthorities(
                            originalAuthorities = originalAuth,
                            oldPackageName = oldPackageName,
                            newPackageName = request.newPackageName,
                        )
                        authAttr.setStringValue(pool.addString(rewrittenAuth))
                    }
                }
            }

            if (tagName == "service" && node.ns == -1) {
                val fgsAttr = node.attributes.firstOrNull {
                    isAndroidAttr(it, androidNsUriIndex, "foregroundServiceType", ATTR_RES_ID_FOREGROUND_SERVICE_TYPE, pool, resourceMap)
                }
                if (request.foregroundServiceTypes != 0) {
                    if (fgsAttr != null) {
                        fgsAttr.setIntHexValue(request.foregroundServiceTypes)
                    } else if (resourceMap.indexOf(ATTR_RES_ID_FOREGROUND_SERVICE_TYPE) >= 0) {
                        val fgsNameIdx = resourceMap.indexOf(ATTR_RES_ID_FOREGROUND_SERVICE_TYPE)
                        node.attributes += XmlAttribute.intHexAttr(
                            ns = androidNsUriIndex,
                            name = fgsNameIdx,
                            value = request.foregroundServiceTypes,
                        )
                    }
                } else if (fgsAttr != null) {
                    node.attributes.remove(fgsAttr)
                }
            }

            if (tagName in COMPONENT_TAGS && node.ns == -1) {
                val nameAttr = node.attributes.firstOrNull {
                    isAndroidAttr(it, androidNsUriIndex, "name", ATTR_RES_ID_NAME, pool, resourceMap)
                }
                val rawName = nameAttr?.let { extractStringValue(it, pool) }
                if (nameAttr != null && rawName != null && rawName.startsWith(".")) {
                    nameAttr.setStringValue(pool.addString("$oldPackageName$rawName"))
                }
            }
        }

        // Insert mirrored <uses-permission> elements right before <application>
        if (newPermissions.isNotEmpty() && applicationNodeIndex >= 0) {
            val usesPermTagIdx = pool.getOrAdd("uses-permission")
            val nameAttrIdx = findResourceAttrNameIndex(ATTR_RES_ID_NAME, "name", pool, resourceMap)
            val insertedNodes = mutableListOf<XmlNode>()
            for (permission in newPermissions) {
                val permValueIdx = pool.addString(permission)
                insertedNodes += XmlNode.StartElement(
                    lineNumber = 0,
                    comment = -1,
                    ns = -1,
                    name = usesPermTagIdx,
                    idIndex = 0,
                    classIndex = 0,
                    styleIndex = 0,
                    attributes = mutableListOf(
                        XmlAttribute.stringAttr(
                            ns = androidNsUriIndex,
                            name = nameAttrIdx,
                            stringIndex = permValueIdx,
                        ),
                    ),
                )
                insertedNodes += XmlNode.EndElement(
                    lineNumber = 0,
                    comment = -1,
                    ns = -1,
                    name = usesPermTagIdx,
                )
            }
            nodes.addAll(applicationNodeIndex, insertedNodes)
        }

        return serializeAxml(pool, resourceMap, nodes)
    }

    private fun rewriteAuthorities(
        originalAuthorities: String,
        oldPackageName: String,
        newPackageName: String,
    ): String {
        val parts = originalAuthorities.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        return parts.joinToString(";") { authority ->
            when {
                authority == oldPackageName -> "$newPackageName.provider"
                authority.startsWith("$oldPackageName.") ->
                    "$newPackageName.${authority.removePrefix("$oldPackageName.")}"
                else -> "$newPackageName.$authority"
            }
        }
    }

    private fun findOriginalPackageName(nodes: List<XmlNode>, pool: MutableStringPool): String? {
        for (node in nodes) {
            if (node is XmlNode.StartElement && node.ns == -1 && pool.get(node.name) == "manifest") {
                val attr = node.attributes.firstOrNull { it.ns == -1 && pool.get(it.name) == "package" }
                return attr?.let { extractStringValue(it, pool) }
            }
        }
        return null
    }

    private fun collectExistingPermissions(
        nodes: List<XmlNode>,
        pool: MutableStringPool,
        androidNsUriIndex: Int,
    ): Set<String> {
        val existing = linkedSetOf<String>()
        for (node in nodes) {
            if (node is XmlNode.StartElement && node.ns == -1 && pool.get(node.name) == "uses-permission") {
                val nameAttr = node.attributes.firstOrNull {
                    it.ns == androidNsUriIndex && pool.get(it.name) == "name"
                }
                val perm = nameAttr?.let { extractStringValue(it, pool) }
                if (!perm.isNullOrBlank()) existing += perm
            }
        }
        return existing
    }

    private fun isAndroidAttr(
        attr: XmlAttribute,
        androidNsUriIndex: Int,
        attrName: String,
        attrResId: Int,
        pool: MutableStringPool,
        resourceMap: List<Int>,
    ): Boolean {
        if (attr.ns != androidNsUriIndex) return false
        if (attr.name in resourceMap.indices && resourceMap[attr.name] == attrResId) return true
        return pool.get(attr.name) == attrName
    }

    private fun findResourceAttrNameIndex(
        resId: Int,
        fallbackName: String,
        pool: MutableStringPool,
        resourceMap: List<Int>,
    ): Int {
        val byResId = resourceMap.indexOf(resId)
        if (byResId >= 0) return byResId
        val existing = pool.indexOf(fallbackName)
        require(existing >= 0) { "Template AXML missing resource attribute '$fallbackName' (0x${resId.toString(16)})" }
        return existing
    }

    private fun extractStringValue(attr: XmlAttribute, pool: MutableStringPool): String? {
        return when {
            attr.rawValue >= 0 -> pool.get(attr.rawValue)
            attr.valueType == TYPE_STRING && attr.valueData >= 0 -> pool.get(attr.valueData)
            else -> null
        }
    }

    private fun parseStringPool(bytes: ByteArray, chunkStart: Int, chunkSize: Int): MutableStringPool {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val stringCount = buf.i32(chunkStart + 8)
        val styleCount = buf.i32(chunkStart + 12)
        val flags = buf.i32(chunkStart + 16)
        val stringsStart = buf.i32(chunkStart + 20)
        val stylesStart = buf.i32(chunkStart + 24)
        val isUtf8 = (flags and UTF8_FLAG) != 0

        val offsetsBase = chunkStart + 28
        val strings = MutableList(stringCount) { i ->
            val strOffset = chunkStart + stringsStart + buf.i32(offsetsBase + i * 4)
            if (isUtf8) readUtf8PoolString(bytes, strOffset) else readUtf16PoolString(bytes, strOffset)
        }

        val styleOffsets = IntArray(styleCount) { i ->
            buf.i32(offsetsBase + (stringCount + i) * 4)
        }
        val styleData = if (styleCount > 0 && stylesStart > 0) {
            bytes.copyOfRange(chunkStart + stylesStart, chunkStart + chunkSize)
        } else {
            ByteArray(0)
        }

        return MutableStringPool(
            strings = strings,
            styleOffsets = styleOffsets,
            styleData = styleData,
        )
    }

    private fun readUtf8PoolString(bytes: ByteArray, startOffset: Int): String {
        var pos = startOffset
        // Skip UTF-16 character length (1 or 2 bytes)
        val charLenFirst = bytes[pos++].toInt() and 0xFF
        if ((charLenFirst and 0x80) != 0) {
            pos++
        }
        // Read UTF-8 byte length (1 or 2 bytes)
        var byteLen = bytes[pos++].toInt() and 0xFF
        if ((byteLen and 0x80) != 0) {
            byteLen = ((byteLen and 0x7F) shl 8) or (bytes[pos++].toInt() and 0xFF)
        }
        return String(bytes, pos, byteLen, Charsets.UTF_8)
    }

    private fun readUtf16PoolString(bytes: ByteArray, startOffset: Int): String {
        var pos = startOffset
        var charLen = u16At(bytes, pos)
        pos += 2
        if ((charLen and 0x8000) != 0) {
            charLen = ((charLen and 0x7FFF) shl 16) or u16At(bytes, pos)
            pos += 2
        }
        val chars = CharArray(charLen) { i -> u16At(bytes, pos + i * 2).toChar() }
        return String(chars)
    }

    private fun serializeAxml(
        pool: MutableStringPool,
        resourceMap: List<Int>,
        nodes: List<XmlNode>,
    ): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(serializeStringPool(pool))
        if (resourceMap.isNotEmpty()) {
            body.write(serializeResourceMap(resourceMap))
        }
        for (node in nodes) {
            body.write(serializeNode(node))
        }
        val bodyBytes = body.toByteArray()
        val totalSize = 8 + bodyBytes.size

        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(RES_XML_TYPE.toShort())
        out.putShort(8.toShort())
        out.putInt(totalSize)
        out.put(bodyBytes)
        return out.array()
    }

    private fun serializeStringPool(pool: MutableStringPool): ByteArray {
        val stringCount = pool.strings.size
        val styleCount = pool.styleOffsets.size
        val offsets = IntArray(stringCount)
        val stringDataOut = ByteArrayOutputStream()

        // Encode as UTF-16LE (flags = 0: clean, unsorted, universally supported across Android 1-15 & aapt2)
        for (i in 0 until stringCount) {
            offsets[i] = stringDataOut.size()
            val s = pool.strings[i]
            val len = s.length
            if (len >= 0x8000) {
                writeU16(stringDataOut, ((len ushr 16) and 0x7FFF) or 0x8000)
                writeU16(stringDataOut, len and 0xFFFF)
            } else {
                writeU16(stringDataOut, len)
            }
            for (c in s) {
                writeU16(stringDataOut, c.code)
            }
            writeU16(stringDataOut, 0)
        }
        while (stringDataOut.size() % 4 != 0) {
            stringDataOut.write(0)
        }

        val stringData = stringDataOut.toByteArray()
        val headerSize = 28
        val stringsStart = headerSize + (stringCount + styleCount) * 4
        val stylesStart = if (styleCount > 0) stringsStart + stringData.size else 0
        val paddedStyleData = if (styleCount > 0) {
            val rem = pool.styleData.size % 4
            if (rem == 0) pool.styleData else pool.styleData + ByteArray(4 - rem)
        } else {
            ByteArray(0)
        }
        val chunkSize = stringsStart + stringData.size + paddedStyleData.size

        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(RES_STRING_POOL_TYPE.toShort())
        buf.putShort(headerSize.toShort())
        buf.putInt(chunkSize)
        buf.putInt(stringCount)
        buf.putInt(styleCount)
        buf.putInt(0) // UTF-16LE, unsorted
        buf.putInt(stringsStart)
        buf.putInt(stylesStart)
        for (o in offsets) buf.putInt(o)
        for (o in pool.styleOffsets) buf.putInt(o)
        buf.put(stringData)
        buf.put(paddedStyleData)
        return buf.array()
    }

    private fun serializeResourceMap(resourceMap: List<Int>): ByteArray {
        val chunkSize = 8 + resourceMap.size * 4
        val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(RES_XML_RESOURCE_MAP_TYPE.toShort())
        buf.putShort(8.toShort())
        buf.putInt(chunkSize)
        for (resId in resourceMap) buf.putInt(resId)
        return buf.array()
    }

    private fun serializeNode(node: XmlNode): ByteArray {
        return when (node) {
            is XmlNode.Namespace -> {
                val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                buf.putShort(node.type.toShort())
                buf.putShort(16.toShort())
                buf.putInt(24)
                buf.putInt(node.lineNumber)
                buf.putInt(node.comment)
                buf.putInt(node.prefix)
                buf.putInt(node.uri)
                buf.array()
            }

            is XmlNode.StartElement -> {
                val chunkSize = 36 + node.attributes.size * 20
                val buf = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN)
                buf.putShort(RES_XML_START_ELEMENT_TYPE.toShort())
                buf.putShort(16.toShort())
                buf.putInt(chunkSize)
                buf.putInt(node.lineNumber)
                buf.putInt(node.comment)
                buf.putInt(node.ns)
                buf.putInt(node.name)
                buf.putShort(20.toShort()) // attributeStart
                buf.putShort(20.toShort()) // attributeSize
                buf.putShort(node.attributes.size.toShort())
                buf.putShort(node.idIndex.toShort())
                buf.putShort(node.classIndex.toShort())
                buf.putShort(node.styleIndex.toShort())
                for (attr in node.attributes) {
                    buf.putInt(attr.ns)
                    buf.putInt(attr.name)
                    buf.putInt(attr.rawValue)
                    buf.putShort(attr.valueSize.toShort())
                    buf.put(attr.valueRes0.toByte())
                    buf.put(attr.valueType.toByte())
                    buf.putInt(attr.valueData)
                }
                buf.array()
            }

            is XmlNode.EndElement -> {
                val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                buf.putShort(RES_XML_END_ELEMENT_TYPE.toShort())
                buf.putShort(16.toShort())
                buf.putInt(24)
                buf.putInt(node.lineNumber)
                buf.putInt(node.comment)
                buf.putInt(node.ns)
                buf.putInt(node.name)
                buf.array()
            }

            is XmlNode.Raw -> node.bytes
        }
    }

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }

    private fun u16At(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun ByteBuffer.u8(offset: Int): Int = get(offset).toInt() and 0xFF
    private fun ByteBuffer.u16(offset: Int): Int = getShort(offset).toInt() and 0xFFFF
    private fun ByteBuffer.i32(offset: Int): Int = getInt(offset)

    private class MutableStringPool(
        val strings: MutableList<String>,
        val styleOffsets: IntArray,
        val styleData: ByteArray,
    ) {
        fun get(index: Int): String = strings[index]
        fun indexOf(value: String): Int = strings.indexOf(value)
        fun addString(value: String): Int {
            strings += value
            return strings.lastIndex
        }

        fun getOrAdd(value: String): Int {
            val existing = strings.indexOf(value)
            return if (existing >= 0) existing else addString(value)
        }
    }

    private data class XmlAttribute(
        val ns: Int,
        val name: Int,
        var rawValue: Int,
        var valueSize: Int,
        var valueRes0: Int,
        var valueType: Int,
        var valueData: Int,
    ) {
        fun setStringValue(stringIndex: Int) {
            rawValue = stringIndex
            valueSize = 8
            valueRes0 = 0
            valueType = TYPE_STRING
            valueData = stringIndex
        }

        fun setIntHexValue(value: Int) {
            rawValue = -1
            valueSize = 8
            valueRes0 = 0
            valueType = TYPE_INT_HEX
            valueData = value
        }

        companion object {
            fun stringAttr(ns: Int, name: Int, stringIndex: Int): XmlAttribute = XmlAttribute(
                ns = ns,
                name = name,
                rawValue = stringIndex,
                valueSize = 8,
                valueRes0 = 0,
                valueType = TYPE_STRING,
                valueData = stringIndex,
            )

            fun intHexAttr(ns: Int, name: Int, value: Int): XmlAttribute = XmlAttribute(
                ns = ns,
                name = name,
                rawValue = -1,
                valueSize = 8,
                valueRes0 = 0,
                valueType = TYPE_INT_HEX,
                valueData = value,
            )
        }
    }

    private sealed class XmlNode {
        class Namespace(
            val type: Int,
            val lineNumber: Int,
            val comment: Int,
            val prefix: Int,
            val uri: Int,
        ) : XmlNode()

        class StartElement(
            val lineNumber: Int,
            val comment: Int,
            val ns: Int,
            val name: Int,
            val idIndex: Int,
            val classIndex: Int,
            val styleIndex: Int,
            val attributes: MutableList<XmlAttribute>,
        ) : XmlNode()

        class EndElement(
            val lineNumber: Int,
            val comment: Int,
            val ns: Int,
            val name: Int,
        ) : XmlNode()

        class Raw(val bytes: ByteArray) : XmlNode()
    }
}
