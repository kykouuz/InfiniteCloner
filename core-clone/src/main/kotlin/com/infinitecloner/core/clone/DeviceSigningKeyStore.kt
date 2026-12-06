package com.infinitecloner.core.clone

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal data class SigningMaterial(
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
    val sha256Fingerprint: String,
)

internal class DeviceSigningKeyStore(
    private val signingDir: File,
) {
    private data class CachedSigningMaterial(
        val generation: Long,
        val material: SigningMaterial,
    )

    private val keyStoreFile: File = File(signingDir, KEYSTORE_FILE_NAME)
    private val secretFile: File = File(signingDir, SECRET_FILE_NAME)
    private val dirKey: String = runCatching { signingDir.canonicalPath }.getOrDefault(signingDir.absolutePath)

    @Volatile
    private var cachedEntry: CachedSigningMaterial? = null

    fun getOrCreate(): SigningMaterial {
        val currentGen = generationFor(dirKey).get()
        cachedEntry?.takeIf { it.generation == currentGen }?.let { return it.material }
        synchronized(dirLockFor(dirKey)) {
            val latestGen = generationFor(dirKey).get()
            cachedEntry?.takeIf { it.generation == latestGen }?.let { return it.material }
            val loaded = if (keyStoreFile.isFile && secretFile.isFile) {
                loadExisting(keyStoreFile, secretFile)
            } else {
                generateAndPersist()
            }
            cachedEntry = CachedSigningMaterial(
                generation = generationFor(dirKey).get(),
                material = loaded,
            )
            return loaded
        }
    }

    fun getSummary(): SigningKeySummary {
        val material = getOrCreate()
        return SigningKeySummary(
            sha256Fingerprint = material.sha256Fingerprint,
            formattedSha256Fingerprint = formatSha256ColonHex(material.sha256Fingerprint),
            shortFingerprint = material.sha256Fingerprint.take(12).uppercase(),
            subjectDn = material.certificate.subjectX500Principal.name,
            notBeforeEpochMs = material.certificate.notBefore.time,
            notAfterEpochMs = material.certificate.notAfter.time,
        )
    }

    fun exportEncryptedBackup(passphrase: String): SigningKeyExportResult {
        if (passphrase.isBlank()) {
            return SigningKeyExportResult(
                succeeded = false,
                errorCode = SigningKeyBackupError.EMPTY_PASSPHRASE,
                errorMessage = "请输入备份口令以加密导出本机签名密钥",
            )
        }
        if (passphrase.length < MIN_PASSPHRASE_LENGTH) {
            return SigningKeyExportResult(
                succeeded = false,
                errorCode = SigningKeyBackupError.WEAK_PASSPHRASE,
                errorMessage = "备份口令长度至少为 $MIN_PASSPHRASE_LENGTH 位，请重新输入",
            )
        }

        val material = getOrCreate()
        val plaintext = encodeKeyPayload(material)
        return try {
            val random = SecureRandom()
            val salt = ByteArray(BACKUP_SALT_BYTES).also { random.nextBytes(it) }
            val iv = ByteArray(BACKUP_IV_BYTES).also { random.nextBytes(it) }
            val header = buildBackupHeader(BACKUP_PBKDF2_ITERATIONS, salt, iv)
            val derivedKey = deriveAesKey(passphrase, salt, BACKUP_PBKDF2_ITERATIONS)
            try {
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(derivedKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(header)
                val cipherBytes = cipher.doFinal(plaintext)

                val out = ByteArray(header.size + cipherBytes.size)
                System.arraycopy(header, 0, out, 0, header.size)
                System.arraycopy(cipherBytes, 0, out, header.size, cipherBytes.size)

                SigningKeyExportResult(
                    succeeded = true,
                    backupBytes = out,
                    sha256Fingerprint = material.sha256Fingerprint,
                    suggestedFileName = "infinitecloner-signing-key-${material.sha256Fingerprint.take(8)}.ickb",
                )
            } finally {
                derivedKey.fill(0)
            }
        } catch (err: Exception) {
            SigningKeyExportResult(
                succeeded = false,
                errorCode = SigningKeyBackupError.STORAGE_ERROR,
                errorMessage = "导出加密密钥备份失败：${err.message ?: err.javaClass.simpleName}",
            )
        } finally {
            plaintext.fill(0)
        }
    }

    fun importEncryptedBackup(backupBytes: ByteArray, passphrase: String): SigningKeyImportResult {
        synchronized(dirLockFor(dirKey)) {
            val current = getOrCreate()

            if (passphrase.isBlank()) {
                return failedImport(
                    current = current,
                    errorCode = SigningKeyBackupError.EMPTY_PASSPHRASE,
                    errorMessage = "请输入备份口令，当前本机签名密钥未被覆盖",
                )
            }

            if (backupBytes.size < BACKUP_FIXED_PREFIX_SIZE) {
                return failedImport(
                    current = current,
                    errorCode = SigningKeyBackupError.INVALID_FORMAT,
                    errorMessage = "备份文件无效或内容残缺，不是有效的 InfiniteCloner 签名密钥备份文件，当前本机密钥未被覆盖",
                )
            }

            val parsedHeader = parseBackupHeader(backupBytes)
            if (parsedHeader.errorCode != null) {
                return failedImport(
                    current = current,
                    errorCode = parsedHeader.errorCode,
                    errorMessage = parsedHeader.errorMessage!!,
                )
            }

            val headerBytes = backupBytes.copyOfRange(0, parsedHeader.headerLength)
            val ciphertext = backupBytes.copyOfRange(parsedHeader.headerLength, backupBytes.size)
            val derivedKey = deriveAesKey(passphrase, parsedHeader.salt, parsedHeader.iterations)
            val plaintext = try {
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(derivedKey, "AES"),
                    GCMParameterSpec(GCM_TAG_BITS, parsedHeader.iv),
                )
                cipher.updateAAD(headerBytes)
                cipher.doFinal(ciphertext)
            } catch (_: GeneralSecurityException) {
                return failedImport(
                    current = current,
                    errorCode = SigningKeyBackupError.WRONG_PASSPHRASE_OR_CORRUPTED,
                    errorMessage = "备份口令错误或备份文件已损坏，校验未通过，当前本机签名密钥未被覆盖",
                )
            } finally {
                derivedKey.fill(0)
            }

            val restoredMaterial = try {
                decodeAndVerifyKeyPayload(plaintext)
            } catch (_: Exception) {
                return failedImport(
                    current = current,
                    errorCode = SigningKeyBackupError.CORRUPTED_KEY_MATERIAL,
                    errorMessage = "备份文件内的签名密钥数据损坏或不匹配，当前本机签名密钥未被覆盖",
                )
            } finally {
                plaintext.fill(0)
            }

            return try {
                persistAtomically(restoredMaterial.privateKey, restoredMaterial.certificate)
                val nextGen = generationFor(dirKey).incrementAndGet()
                cachedEntry = CachedSigningMaterial(generation = nextGen, material = restoredMaterial)
                SigningKeyImportResult(
                    succeeded = true,
                    previousSha256Fingerprint = current.sha256Fingerprint,
                    activeSha256Fingerprint = restoredMaterial.sha256Fingerprint,
                    keyChanged = current.sha256Fingerprint != restoredMaterial.sha256Fingerprint,
                )
            } catch (err: Exception) {
                // Ensure cachedEntry stays at the verified active key
                cachedEntry = CachedSigningMaterial(
                    generation = generationFor(dirKey).get(),
                    material = current,
                )
                failedImport(
                    current = current,
                    errorCode = SigningKeyBackupError.STORAGE_ERROR,
                    errorMessage = "写入恢复密钥失败，已保留原有效密钥：${err.message ?: err.javaClass.simpleName}",
                )
            }
        }
    }

    private fun failedImport(
        current: SigningMaterial,
        errorCode: SigningKeyBackupError,
        errorMessage: String,
    ): SigningKeyImportResult = SigningKeyImportResult(
        succeeded = false,
        previousSha256Fingerprint = current.sha256Fingerprint,
        activeSha256Fingerprint = current.sha256Fingerprint,
        keyChanged = false,
        errorCode = errorCode,
        errorMessage = errorMessage,
    )

    private fun loadExisting(storeFile: File, passFile: File): SigningMaterial {
        val password = passFile.readText(Charsets.UTF_8).trim().toCharArray()
        return try {
            val keyStore = KeyStore.getInstance(KEYSTORE_TYPE)
            storeFile.inputStream().use { keyStore.load(it, password) }
            val privateKey = keyStore.getKey(KEY_ALIAS, password) as? PrivateKey
                ?: error("Signing keystore is missing private key alias '$KEY_ALIAS'")
            val cert = keyStore.getCertificate(KEY_ALIAS) as? X509Certificate
                ?: error("Signing keystore is missing certificate alias '$KEY_ALIAS'")
            SigningMaterial(
                privateKey = privateKey,
                certificate = cert,
                sha256Fingerprint = sha256Hex(cert.encoded),
            )
        } finally {
            password.fill('\u0000')
        }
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

        persistAtomically(keyPair.private, certificate)

        return SigningMaterial(
            privateKey = keyPair.private,
            certificate = certificate,
            sha256Fingerprint = sha256Hex(certificate.encoded),
        )
    }

    private fun persistAtomically(privateKey: PrivateKey, certificate: X509Certificate) {
        signingDir.mkdirs()
        val random = SecureRandom()
        val passwordString = ByteArray(24).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val password = passwordString.toCharArray()

        val tempKeyStore = File(signingDir, "$KEYSTORE_FILE_NAME.tmp")
        val tempSecret = File(signingDir, "$SECRET_FILE_NAME.tmp")
        val backupKeyStore = File(signingDir, "$KEYSTORE_FILE_NAME.bak")
        val backupSecret = File(signingDir, "$SECRET_FILE_NAME.bak")

        try {
            val keyStore = KeyStore.getInstance(KEYSTORE_TYPE)
            keyStore.load(null, null)
            keyStore.setKeyEntry(KEY_ALIAS, privateKey, password, arrayOf(certificate))

            tempKeyStore.outputStream().use { keyStore.store(it, password) }
            tempSecret.writeText(passwordString, Charsets.UTF_8)

            // Verify temp files reload cleanly before touching live keystore files
            val verified = loadExisting(tempKeyStore, tempSecret)
            check(verified.sha256Fingerprint == sha256Hex(certificate.encoded)) {
                "Persisted signing keystore fingerprint verification mismatch"
            }

            // Snapshot existing live files for rollback safety
            val hadExistingKeyStore = keyStoreFile.isFile
            val hadExistingSecret = secretFile.isFile
            if (hadExistingKeyStore) {
                Files.copy(keyStoreFile.toPath(), backupKeyStore.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            if (hadExistingSecret) {
                Files.copy(secretFile.toPath(), backupSecret.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }

            try {
                Files.move(tempSecret.toPath(), secretFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                Files.move(tempKeyStore.toPath(), keyStoreFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (moveErr: Exception) {
                if (hadExistingSecret && backupSecret.isFile) {
                    runCatching {
                        Files.move(backupSecret.toPath(), secretFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                }
                if (hadExistingKeyStore && backupKeyStore.isFile) {
                    runCatching {
                        Files.move(backupKeyStore.toPath(), keyStoreFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                }
                throw moveErr
            }
        } finally {
            password.fill('\u0000')
            runCatching { tempKeyStore.delete() }
            runCatching { tempSecret.delete() }
            runCatching { backupKeyStore.delete() }
            runCatching { backupSecret.delete() }
        }
    }

    private fun buildBackupHeader(iterations: Int, salt: ByteArray, iv: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(BACKUP_FIXED_PREFIX_SIZE + salt.size + iv.size)
        DataOutputStream(baos).use { dos ->
            dos.write(BACKUP_MAGIC)
            dos.writeByte(BACKUP_VERSION)
            dos.writeInt(iterations)
            dos.writeByte(salt.size)
            dos.writeByte(iv.size)
            dos.write(salt)
            dos.write(iv)
        }
        return baos.toByteArray()
    }

    private data class ParsedBackupHeader(
        val iterations: Int = 0,
        val salt: ByteArray = ByteArray(0),
        val iv: ByteArray = ByteArray(0),
        val headerLength: Int = 0,
        val errorCode: SigningKeyBackupError? = null,
        val errorMessage: String? = null,
    )

    private fun parseBackupHeader(bytes: ByteArray): ParsedBackupHeader {
        val dis = DataInputStream(ByteArrayInputStream(bytes))
        val magic = ByteArray(BACKUP_MAGIC.size)
        dis.readFully(magic)
        if (!magic.contentEquals(BACKUP_MAGIC)) {
            return ParsedBackupHeader(
                errorCode = SigningKeyBackupError.INVALID_FORMAT,
                errorMessage = "文件格式无效，不是有效的 InfiniteCloner 签名密钥备份文件，当前本机密钥未被覆盖",
            )
        }
        val version = dis.readUnsignedByte()
        if (version != BACKUP_VERSION) {
            return ParsedBackupHeader(
                errorCode = SigningKeyBackupError.UNSUPPORTED_VERSION,
                errorMessage = "不支持的备份文件版本（v$version），请升级分身管理器后重试，当前本机密钥未被覆盖",
            )
        }
        val iterations = dis.readInt()
        val saltLen = dis.readUnsignedByte()
        val ivLen = dis.readUnsignedByte()
        val headerLength = BACKUP_FIXED_PREFIX_SIZE + saltLen + ivLen
        if (iterations !in MIN_BACKUP_ITERATIONS..MAX_BACKUP_ITERATIONS ||
            saltLen != BACKUP_SALT_BYTES ||
            ivLen != BACKUP_IV_BYTES ||
            bytes.size < headerLength + GCM_TAG_BYTES
        ) {
            return ParsedBackupHeader(
                errorCode = SigningKeyBackupError.INVALID_FORMAT,
                errorMessage = "备份文件头损坏或内容截断，校验失败，当前本机密钥未被覆盖",
            )
        }
        val salt = ByteArray(saltLen).also { dis.readFully(it) }
        val iv = ByteArray(ivLen).also { dis.readFully(it) }
        return ParsedBackupHeader(
            iterations = iterations,
            salt = salt,
            iv = iv,
            headerLength = headerLength,
        )
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val passChars = passphrase.toCharArray()
        val spec = PBEKeySpec(passChars, salt, iterations, AES_KEY_BITS)
        return try {
            SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            passChars.fill('\u0000')
        }
    }

    private fun encodeKeyPayload(material: SigningMaterial): ByteArray {
        val certDer = material.certificate.encoded
        val keyPkcs8 = material.privateKey.encoded
        val fpBytes = material.sha256Fingerprint.toByteArray(Charsets.UTF_8)
        return try {
            val baos = ByteArrayOutputStream(16 + certDer.size + keyPkcs8.size + fpBytes.size)
            DataOutputStream(baos).use { dos ->
                dos.write(PAYLOAD_MAGIC)
                dos.writeInt(certDer.size)
                dos.write(certDer)
                dos.writeInt(keyPkcs8.size)
                dos.write(keyPkcs8)
                dos.writeInt(fpBytes.size)
                dos.write(fpBytes)
            }
            baos.toByteArray()
        } finally {
            keyPkcs8.fill(0)
        }
    }

    private fun decodeAndVerifyKeyPayload(plaintext: ByteArray): SigningMaterial {
        val dis = DataInputStream(ByteArrayInputStream(plaintext))
        val magic = ByteArray(PAYLOAD_MAGIC.size)
        dis.readFully(magic)
        require(magic.contentEquals(PAYLOAD_MAGIC)) { "Invalid decrypted key payload header" }

        val certLen = dis.readInt()
        require(certLen in 64..MAX_COMPONENT_BYTES) { "Invalid certificate length: $certLen" }
        val certBytes = ByteArray(certLen).also { dis.readFully(it) }

        val keyLen = dis.readInt()
        require(keyLen in 64..MAX_COMPONENT_BYTES) { "Invalid private key length: $keyLen" }
        val keyBytes = ByteArray(keyLen).also { dis.readFully(it) }

        return try {
            val fpLen = dis.readInt()
            require(fpLen == 64) { "Invalid SHA-256 fingerprint length: $fpLen" }
            val fpBytes = ByteArray(fpLen).also { dis.readFully(it) }
            val expectedFp = String(fpBytes, Charsets.UTF_8)

            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certBytes)) as? X509Certificate
                ?: error("Backup payload does not contain an X.509 certificate")

            val keyAlgorithm = cert.publicKey.algorithm.ifBlank { "RSA" }
            val privateKey = KeyFactory.getInstance(keyAlgorithm)
                .generatePrivate(PKCS8EncodedKeySpec(keyBytes))

            val actualFp = sha256Hex(cert.encoded)
            require(actualFp.equals(expectedFp, ignoreCase = true)) {
                "Certificate fingerprint mismatch inside backup payload"
            }

            // Cryptographically verify that privateKey matches certificate.publicKey
            val sigAlgorithm = when (keyAlgorithm.uppercase()) {
                "EC" -> "SHA256withECDSA"
                else -> "SHA256withRSA"
            }
            val challenge = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val signed = Signature.getInstance(sigAlgorithm).run {
                initSign(privateKey)
                update(challenge)
                sign()
            }
            val verified = Signature.getInstance(sigAlgorithm).run {
                initVerify(cert.publicKey)
                update(challenge)
                verify(signed)
            }
            require(verified) { "Private key does not match X.509 certificate public key" }

            SigningMaterial(
                privateKey = privateKey,
                certificate = cert,
                sha256Fingerprint = actualFp,
            )
        } finally {
            keyBytes.fill(0)
        }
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

        private val BACKUP_MAGIC = byteArrayOf('I'.code.toByte(), 'C'.code.toByte(), 'K'.code.toByte(), 'B'.code.toByte())
        private val PAYLOAD_MAGIC = byteArrayOf('I'.code.toByte(), 'C'.code.toByte(), 'P'.code.toByte(), 'K'.code.toByte())
        private const val BACKUP_VERSION = 1
        private const val BACKUP_FIXED_PREFIX_SIZE = 4 + 1 + 4 + 1 + 1 // magic + ver + iter + saltLen + ivLen
        private const val BACKUP_SALT_BYTES = 16
        private const val BACKUP_IV_BYTES = 12
        private const val BACKUP_PBKDF2_ITERATIONS = 120_000
        private const val MIN_BACKUP_ITERATIONS = 10_000
        private const val MAX_BACKUP_ITERATIONS = 1_000_000
        private const val AES_KEY_BITS = 256
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16
        private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val MIN_PASSPHRASE_LENGTH = 4
        private const val MAX_COMPONENT_BYTES = 64 * 1024

        private val dirGenerations = ConcurrentHashMap<String, AtomicLong>()
        private val dirLocks = ConcurrentHashMap<String, Any>()

        private fun generationFor(dirKey: String): AtomicLong =
            dirGenerations.computeIfAbsent(dirKey) { AtomicLong(0L) }

        private fun dirLockFor(dirKey: String): Any =
            dirLocks.computeIfAbsent(dirKey) { Any() }

        internal fun formatSha256ColonHex(sha256Hex: String): String {
            val upper = sha256Hex.trim().uppercase()
            return upper.chunked(2).joinToString(":")
        }
    }
}
