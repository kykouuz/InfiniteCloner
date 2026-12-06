package com.infinitecloner.core.runtime

object CloneSeedCodec {
    fun decode(json: String): CloneSeed {
        val fields = parseFlatJsonObject(json)
        val androidId = fields["virtualAndroidId"]
        val oaid = fields["virtualOaid"]
        val vaid = fields["virtualVaid"]
        val aaid = fields["virtualAaid"]
        val hardwareSerial = fields["virtualHardwareSerial"]
        val profile = if (
            !androidId.isNullOrBlank() &&
            !oaid.isNullOrBlank() &&
            !vaid.isNullOrBlank() &&
            !aaid.isNullOrBlank() &&
            !hardwareSerial.isNullOrBlank()
        ) {
            VirtualDeviceProfile(
                androidId = androidId,
                oaid = oaid,
                vaid = vaid,
                aaid = aaid,
                hardwareSerial = hardwareSerial,
            )
        } else {
            null
        }
        return CloneSeed(
            seedVersion = fields["seedVersion"]?.toIntOrNull() ?: 1,
            targetPackageName = requireNotNull(fields["targetPackageName"]) { "Seed missing targetPackageName" },
            sourceDisplayName = fields["sourceDisplayName"] ?: fields["targetPackageName"]!!,
            clonePackageName = requireNotNull(fields["clonePackageName"]) { "Seed missing clonePackageName" },
            cloneDisplayName = fields["cloneDisplayName"] ?: fields["sourceDisplayName"] ?: fields["clonePackageName"]!!,
            slotNumber = fields["slotNumber"]?.toIntOrNull() ?: 1,
            sourceVersionCode = fields["sourceVersionCode"]?.toLongOrNull() ?: 0L,
            createdAtEpochMs = fields["createdAtEpochMs"]?.toLongOrNull() ?: 0L,
            virtualDeviceProfile = profile,
            customRemark = fields["customRemark"]?.takeIf { it.isNotBlank() },
            wipeDataOnApply = fields["wipeDataOnApply"]?.equals("true", ignoreCase = true) == true,
            resetGeneration = fields["resetGeneration"]?.toIntOrNull() ?: 0,
        )
    }

    fun encode(seed: CloneSeed): String = buildString {
        append('{')
        append("\"seedVersion\":").append(seed.seedVersion).append(',')
        append("\"targetPackageName\":\"").append(escape(seed.targetPackageName)).append("\",")
        append("\"sourceDisplayName\":\"").append(escape(seed.sourceDisplayName)).append("\",")
        append("\"clonePackageName\":\"").append(escape(seed.clonePackageName)).append("\",")
        append("\"cloneDisplayName\":\"").append(escape(seed.cloneDisplayName)).append("\",")
        append("\"slotNumber\":").append(seed.slotNumber).append(',')
        append("\"sourceVersionCode\":").append(seed.sourceVersionCode).append(',')
        append("\"createdAtEpochMs\":").append(seed.createdAtEpochMs)
        seed.virtualDeviceProfile?.let { profile ->
            append(",\"virtualAndroidId\":\"").append(escape(profile.androidId)).append('"')
            append(",\"virtualOaid\":\"").append(escape(profile.oaid)).append('"')
            append(",\"virtualVaid\":\"").append(escape(profile.vaid)).append('"')
            append(",\"virtualAaid\":\"").append(escape(profile.aaid)).append('"')
            append(",\"virtualHardwareSerial\":\"").append(escape(profile.hardwareSerial)).append('"')
        }
        seed.customRemark?.trim()?.takeIf { it.isNotEmpty() }?.let { remark ->
            append(",\"customRemark\":\"").append(escape(remark)).append('"')
        }
        if (seed.wipeDataOnApply) {
            append(",\"wipeDataOnApply\":true")
        }
        if (seed.resetGeneration > 0) {
            append(",\"resetGeneration\":").append(seed.resetGeneration)
        }
        append('}')
    }

    private fun escape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    private fun parseFlatJsonObject(json: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var i = 0
        val n = json.length
        fun skipWs() {
            while (i < n && json[i].isWhitespace()) i++
        }
        fun readQuotedString(): String {
            require(i < n && json[i] == '"') { "Expected '\"' at index $i" }
            i++
            val sb = StringBuilder()
            while (i < n) {
                val ch = json[i++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        require(i < n) { "Unterminated escape in JSON" }
                        when (val esc = json[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val hex = json.substring(i, i + 4)
                                sb.append(hex.toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            error("Unterminated JSON string")
        }

        skipWs()
        require(i < n && json[i] == '{') { "Expected '{' at start of seed JSON" }
        i++
        while (i < n) {
            skipWs()
            if (i < n && json[i] == '}') break
            val key = readQuotedString()
            skipWs()
            require(i < n && json[i] == ':') { "Expected ':' after key '$key'" }
            i++
            skipWs()
            val value = if (i < n && json[i] == '"') {
                readQuotedString()
            } else {
                val start = i
                while (i < n && json[i] != ',' && json[i] != '}' && !json[i].isWhitespace()) i++
                json.substring(start, i)
            }
            result[key] = value
            skipWs()
            if (i < n && json[i] == ',') i++
        }
        return result
    }
}
