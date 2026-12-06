package com.infinitecloner.core.runtime

import java.security.SecureRandom

internal object VirtualDeviceProfileGenerator {
    private val secureRandom = SecureRandom()
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val SERIAL_CHARS = "0123456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray()

    fun generate(random: SecureRandom = secureRandom): VirtualDeviceProfile {
        return VirtualDeviceProfile(
            androidId = generateNonZeroHex(length = 16, random = random),
            oaid = generateNonZeroHex(length = 64, random = random),
            vaid = generateNonZeroHex(length = 64, random = random),
            aaid = generateNonZeroHex(length = 64, random = random),
            hardwareSerial = generateSerial(length = 15, random = random),
        )
    }

    private fun generateNonZeroHex(length: Int, random: SecureRandom): String {
        val bytes = ByteArray(length / 2)
        while (true) {
            random.nextBytes(bytes)
            if (bytes.any { it.toInt() != 0 }) {
                val out = CharArray(length)
                for (i in bytes.indices) {
                    val v = bytes[i].toInt() and 0xFF
                    out[i * 2] = HEX_CHARS[v ushr 4]
                    out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
                }
                return String(out)
            }
        }
    }

    private fun generateSerial(length: Int, random: SecureRandom): String {
        val out = CharArray(length)
        for (i in 0 until length) {
            out[i] = SERIAL_CHARS[random.nextInt(SERIAL_CHARS.size)]
        }
        return String(out)
    }
}
