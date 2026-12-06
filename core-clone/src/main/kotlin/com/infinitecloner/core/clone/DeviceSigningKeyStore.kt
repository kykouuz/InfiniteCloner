package com.infinitecloner.core.clone

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import java.util.UUID

internal data class SigningMaterial(
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
    val sha256Fingerprint: String,
)

internal class DeviceSigningKeyStore(
    private val signingDir: File,
) {
    private val keyStoreFile: File = File(signingDir, KEYSTORE_FILE_NAME)
    private val secretFile: File = File(signingDir, SECRET_FILE_NAME)

    @Volatile
    private var cached: SigningMaterial? = null

    fun getOrCreate(): SigningMaterial {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val loaded = if (keyStoreFile.isFile && secretFile.isFile) {
                loadExisting()
            } else {
                generateAndPersist()
            }
            cached = loaded
            return loaded
        }
    }

    private fun loadExisting(): SigningMaterial {
        val password = secretFile.readText(Charsets.UTF_8).trim().toCharArray()
        val keyStore = KeyStore.getInstance(KEYSTORE_TYPE)
        keyStoreFile.inputStream().use { keyStore.load(it, password) }
        val privateKey = keyStore.getKey(KEY_ALIAS, password) as? PrivateKey
            ?: error("Signing keystore is missing private key alias '$KEY_ALIAS'")
        val cert = keyStore.getCertificate(KEY_ALIAS) as? X509Certificate
            ?: error("Signing keystore is missing certificate alias '$KEY_ALIAS'")
        return SigningMaterial(
            privateKey = privateKey,
            certificate = cert,
            sha256Fingerprint = sha256Hex(cert.encoded),
        )
    }

    private fun generateAndPersist(): SigningMaterial {
        signingDir.mkdirs()

        val random = SecureRandom()
        val keyPairGen = KeyPairGenerator.getInstance("RSA")
        keyPairGen.initialize(RSA_KEY_BITS, random)
        val keyPair = keyPairGen.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - ONE_DAY_MS)
        val notAfter = Date(now + TWENTY_FIVE_YEARS_MS)
        val serialNumber = BigInteger(128, random).abs().max(BigInteger.ONE)
        val subject = X500Name("CN=InfiniteCloner-${UUID.randomUUID().toString().take(12)}, O=InfiniteCloner")

        val bcProvider = BouncyCastleProvider()
        val certBuilder = JcaX509v3CertificateBuilder(
            subject,
            serialNumber,
            notBefore,
            notAfter,
            subject,
            keyPair.public,
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(bcProvider)
            .build(keyPair.private)
        val certHolder = certBuilder.build(signer)
        val certificate = JcaX509CertificateConverter()
            .setProvider(bcProvider)
            .getCertificate(certHolder)

        val passwordString = ByteArray(24).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val password = passwordString.toCharArray()

        val keyStore = KeyStore.getInstance(KEYSTORE_TYPE)
        keyStore.load(null, null)
        keyStore.setKeyEntry(KEY_ALIAS, keyPair.private, password, arrayOf(certificate))

        val tempKeyStore = File(signingDir, "$KEYSTORE_FILE_NAME.tmp")
        tempKeyStore.outputStream().use { keyStore.store(it, password) }
        val tempSecret = File(signingDir, "$SECRET_FILE_NAME.tmp")
        tempSecret.writeText(passwordString, Charsets.UTF_8)

        if (keyStoreFile.exists()) keyStoreFile.delete()
        if (secretFile.exists()) secretFile.delete()
        check(tempSecret.renameTo(secretFile)) { "Failed to persist keystore secret file" }
        check(tempKeyStore.renameTo(keyStoreFile)) { "Failed to persist keystore file" }

        return SigningMaterial(
            privateKey = keyPair.private,
            certificate = certificate,
            sha256Fingerprint = sha256Hex(certificate.encoded),
        )
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val KEYSTORE_TYPE = "PKCS12"
        private const val KEY_ALIAS = "infinitecloner_device_key"
        private const val KEYSTORE_FILE_NAME = "device_signing_key.p12"
        private const val SECRET_FILE_NAME = "device_signing_key.pass"
        private const val RSA_KEY_BITS = 2048
        private const val ONE_DAY_MS = 24L * 60 * 60 * 1000
        private const val TWENTY_FIVE_YEARS_MS = 25L * 365 * 24 * 60 * 60 * 1000
    }
}
