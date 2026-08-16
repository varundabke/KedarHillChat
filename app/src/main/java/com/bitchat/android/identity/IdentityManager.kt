package com.bitchat.android.identity

import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.signers.ECDSASigner
import org.bouncycastle.jce.ECNamedCurveTable
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.Security

data class TrekkerKeys(
    val mnemonic: String,
    val nostrPrivKeyHex: String,
    val nostrPubKeyHex: String,
    val blePrivKeyHex: String,
    val blePubKeyHex: String
)

data class XCertPayload(
    val googleEmail: String,
    val phoneNumber: String?,
    val isPhoneVerified: Boolean,
    val nostrPubkey: String,
    val blePubkey: String,
    val timestamp: Long,
    val secp256k1Signature: String,
    val ed25519Signature: String
)

class IdentityManager(private val context: Context) {

    init {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }

    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val encryptedPrefs = EncryptedSharedPreferences.create(
        context,
        "trekker_identity_prefs",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun generateMnemonic(): String {
        val entropy = ByteArray(16) // 128 bits -> 12 words
        SecureRandom().nextBytes(entropy)
        return bytesToHex(entropy) // Compact 128-bit hex representation of mnemonic entropy
    }

    fun deriveSeedFromMnemonic(mnemonicHex: String, passphrase: String = ""): ByteArray {
        val generator = PKCS5S2ParametersGenerator(SHA512Digest())
        val salt = ("mnemonic" + passphrase).toByteArray(StandardCharsets.UTF_8)
        generator.init(mnemonicHex.toByteArray(StandardCharsets.UTF_8), salt, 2048)
        return (generator.generateDerivedParameters(512) as KeyParameter).key
    }

    fun deriveTrekkerKeys(mnemonicHex: String): TrekkerKeys {
        val seed = deriveSeedFromMnemonic(mnemonicHex)

        // 1. Derive Nostr secp256k1 key (m/44'/1237'/0'/0/0)
        val nostrPrivKey = hmacSha512("NostrSeed".toByteArray(), seed).copyOfRange(0, 32)
        val nostrPrivKeyHex = bytesToHex(nostrPrivKey)
        val nostrPubKeyHex = deriveSecp256k1PubKey(nostrPrivKey)

        // 2. Derive BLE Ed25519 key via SLIP-0010 (m/44'/360'/0'/0/0)
        val blePrivKey = slip0010Derive(seed, intArrayOf(44 or 0x80000000.toInt(), 360 or 0x80000000.toInt(), 0 or 0x80000000.toInt(), 0 or 0x80000000.toInt(), 0 or 0x80000000.toInt()))
        val blePrivKeyParams = Ed25519PrivateKeyParameters(blePrivKey, 0)
        val blePubKeyParams = blePrivKeyParams.generatePublicKey()
        val blePrivKeyHex = bytesToHex(blePrivKey)
        val blePubKeyHex = bytesToHex(blePubKeyParams.encoded)

        return TrekkerKeys(
            mnemonic = mnemonicHex,
            nostrPrivKeyHex = nostrPrivKeyHex,
            nostrPubKeyHex = nostrPubKeyHex,
            blePrivKeyHex = blePrivKeyHex,
            blePubKeyHex = blePubKeyHex
        )
    }

    private fun deriveSecp256k1PubKey(privKey: ByteArray): String {
        val ecSpec = ECNamedCurveTable.getParameterSpec("secp256k1")
        val domainParams = ECDomainParameters(ecSpec.curve, ecSpec.g, ecSpec.n, ecSpec.h)
        val privKeyParams = ECPrivateKeyParameters(java.math.BigInteger(1, privKey), domainParams)
        val q = domainParams.g.multiply(privKeyParams.d).normalize()
        val pubKeyBytes = q.getEncoded(true) // Compressed 33 bytes
        // Nostr x-only pubkey (32 bytes)
        return bytesToHex(pubKeyBytes.copyOfRange(1, 33))
    }

    fun signEd25519(privKeyHex: String, data: ByteArray): String {
        val privKeyBytes = hexToBytes(privKeyHex)
        val privKeyParams = Ed25519PrivateKeyParameters(privKeyBytes, 0)
        val signer = Ed25519Signer()
        signer.init(true, privKeyParams)
        signer.update(data, 0, data.size)
        return bytesToHex(signer.generateSignature())
    }

    fun signSecp256k1(privKeyHex: String, data: ByteArray): String {
        val privKeyBytes = hexToBytes(privKeyHex)
        val ecSpec = ECNamedCurveTable.getParameterSpec("secp256k1")
        val domainParams = ECDomainParameters(ecSpec.curve, ecSpec.g, ecSpec.n, ecSpec.h)
        val privKeyParams = ECPrivateKeyParameters(java.math.BigInteger(1, privKeyBytes), domainParams)
        val signer = ECDSASigner()
        signer.init(true, privKeyParams)
        val sigParts = signer.generateSignature(data)
        val r = sigParts[0].toByteArray()
        val s = sigParts[1].toByteArray()
        val compactSig = ByteArray(64)
        System.arraycopy(r, maxOf(0, r.size - 32), compactSig, 32 - minOf(32, r.size), minOf(32, r.size))
        System.arraycopy(s, maxOf(0, s.size - 32), compactSig, 64 - minOf(32, s.size), minOf(32, s.size))
        return bytesToHex(compactSig)
    }

    fun constructXCert(
        googleEmail: String,
        phoneNumber: String?,
        isPhoneVerified: Boolean,
        keys: TrekkerKeys
    ): XCertPayload {
        val timestamp = System.currentTimeMillis() / 1000
        val blePubBytes = keys.blePubKeyHex.toByteArray(StandardCharsets.UTF_8)
        val nostrPubBytes = keys.nostrPubKeyHex.toByteArray(StandardCharsets.UTF_8)

        val secpSig = signSecp256k1(keys.nostrPrivKeyHex, blePubBytes)
        val ed25519Sig = signEd25519(keys.blePrivKeyHex, nostrPubBytes)

        return XCertPayload(
            googleEmail = googleEmail,
            phoneNumber = phoneNumber,
            isPhoneVerified = isPhoneVerified,
            nostrPubkey = keys.nostrPubKeyHex,
            blePubkey = keys.blePubKeyHex,
            timestamp = timestamp,
            secp256k1Signature = secpSig,
            ed25519Signature = ed25519Sig
        )
    }

    private fun saveNostrKeyToBridge(stateManager: SecureIdentityStateManager, nostrPrivKeyHex: String) {
        try {
            val bridgeClass = Class.forName("com.bitchat.android.nostr.NostrIdentityBridge")
            val method = bridgeClass.getMethod("saveNostrPrivateKey", SecureIdentityStateManager::class.java, String::class.java)
            val instance = bridgeClass.getField("INSTANCE").get(null)
            method.invoke(instance, stateManager, nostrPrivKeyHex)
        } catch (_: Throwable) { }
    }

    fun saveAttestationCertificate(cahHex: String, blePubkeyHex: String, nostrPubkeyHex: String, nostrPrivKeyHex: String? = null) {
        val editor = encryptedPrefs.edit()
            .putString("cah_hex", cahHex)
            .putString("ble_pubkey", blePubkeyHex)
            .putString("nostr_pubkey", nostrPubkeyHex)
        if (!nostrPrivKeyHex.isNullOrBlank()) {
            editor.putString("nostr_privkey", nostrPrivKeyHex)
            val stateManager = SecureIdentityStateManager(context)
            saveNostrKeyToBridge(stateManager, nostrPrivKeyHex)
        }
        editor.apply()
    }

    fun syncNostrIdentity(context: Context) {
        val mnemonic = getSavedSeedMnemonic() ?: return
        try {
            val keys = deriveTrekkerKeys(mnemonic)
            val stateManager = SecureIdentityStateManager(context)
            saveNostrKeyToBridge(stateManager, keys.nostrPrivKeyHex)
            saveAttestationCertificate(
                cahHex = getAttestationCertificateHex() ?: "",
                blePubkeyHex = keys.blePubKeyHex,
                nostrPubkeyHex = keys.nostrPubKeyHex,
                nostrPrivKeyHex = keys.nostrPrivKeyHex
            )
            Log.i(TAG, "Successfully synced Nostr identity for pubkey: ${keys.nostrPubKeyHex}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync Nostr identity: ${e.message}")
        }
    }

    fun saveGoogleEmail(email: String) {
        val trimmed = email.trim()
        encryptedPrefs.edit().putString("google_email", trimmed).apply()
        try {
            val prefs = context.getSharedPreferences("bitchat_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("nickname", trimmed).apply()
            val appStateClass = Class.forName("com.bitchat.android.services.AppStateStore")
            val method = appStateClass.getMethod("setNickname", String::class.java)
            val instance = appStateClass.getField("INSTANCE").get(null)
            method.invoke(instance, trimmed)
        } catch (_: Throwable) { }

        try {
            val secureStateManagerClass = Class.forName("com.bitchat.android.identity.SecureIdentityStateManager")
            val secManager = secureStateManagerClass.getConstructor(Context::class.java).newInstance(context)
            val loadStaticKeyMethod = secureStateManagerClass.getMethod("loadStaticKey")
            val staticKey = loadStaticKeyMethod.invoke(secManager) as? Pair<*, *>
            val pubKeyBytes = staticKey?.second as? ByteArray
            if (pubKeyBytes != null) {
                val resolverClass = Class.forName("com.bitchat.android.services.ContactIdentityResolver")
                val noiseHexMethod = resolverClass.getMethod("noiseKeyHex", ByteArray::class.java)
                val peerIdMethod = resolverClass.getMethod("peerIdForNoiseKey", ByteArray::class.java)
                val noiseHex = noiseHexMethod.invoke(null, pubKeyBytes) as? String
                val peerId = peerIdMethod.invoke(null, pubKeyBytes) as? String
                
                val registryClass = Class.forName("com.bitchat.android.nostr.GeohashAliasRegistry")
                val putMethod = registryClass.getMethod("putNickname", String::class.java, String::class.java)
                if (noiseHex != null) putMethod.invoke(null, noiseHex, trimmed)
                if (peerId != null) putMethod.invoke(null, peerId, trimmed)
            }
        } catch (_: Throwable) { }

        try {
            val bridgeClass = Class.forName("com.bitchat.android.nostr.NostrIdentityBridge")
            val getMethod = bridgeClass.getMethod("getCurrentNostrIdentity", Context::class.java)
            val nostrIdentity = getMethod.invoke(null, context)
            if (nostrIdentity != null) {
                val hexField = nostrIdentity.javaClass.getMethod("getPublicKeyHex")
                val pubHex = hexField.invoke(nostrIdentity) as? String
                if (pubHex != null) {
                    val registryClass = Class.forName("com.bitchat.android.nostr.GeohashAliasRegistry")
                    val putMethod = registryClass.getMethod("putNickname", String::class.java, String::class.java)
                    putMethod.invoke(null, pubHex, trimmed)
                }
            }
        } catch (_: Throwable) { }
    }

    fun getSavedGoogleEmail(): String? {
        return encryptedPrefs.getString("google_email", null)
    }

    fun getAttestationCertificateHex(): String? {
        return encryptedPrefs.getString("cah_hex", null)
    }

    private fun slip0010Derive(seed: ByteArray, path: IntArray): ByteArray {
        var hmac = hmacSha512("ed25519 seed".toByteArray(StandardCharsets.UTF_8), seed)
        var k = hmac.copyOfRange(0, 32)
        var c = hmac.copyOfRange(32, 64)

        for (index in path) {
            val data = ByteArray(37)
            data[0] = 0x00
            System.arraycopy(k, 0, data, 1, 32)
            data[33] = (index shr 24).toByte()
            data[34] = (index shr 16).toByte()
            data[35] = (index shr 8).toByte()
            data[36] = index.toByte()

            hmac = hmacSha512(c, data)
            k = hmac.copyOfRange(0, 32)
            c = hmac.copyOfRange(32, 64)
        }
        return k
    }

    private fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA512")
        val secretKey = javax.crypto.spec.SecretKeySpec(key, "HmacSHA512")
        mac.init(secretKey)
        return mac.doFinal(data)
    }

    fun clearIdentity() {
        encryptedPrefs.edit().clear().apply()
    }

    fun saveSeedMnemonic(mnemonicHex: String) {
        encryptedPrefs.edit().putString("seed_mnemonic", mnemonicHex).apply()
    }

    fun getSavedSeedMnemonic(): String? {
        return encryptedPrefs.getString("seed_mnemonic", null)
    }

    fun encryptSeed(mnemonicHex: String, secretKeyPass: String): String {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        val keyBytes = hmacSha512("TrekkerSeedVault".toByteArray(StandardCharsets.UTF_8), secretKeyPass.toByteArray(StandardCharsets.UTF_8)).copyOfRange(0, 32)
        val secretKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
        val iv = ByteArray(12)
        SecureRandom().nextBytes(iv)
        val gcmSpec = javax.crypto.spec.GCMParameterSpec(128, iv)
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, secretKey, gcmSpec)
        val cipherText = cipher.doFinal(mnemonicHex.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + cipherText.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(cipherText, 0, combined, iv.size, cipherText.size)
        return bytesToHex(combined)
    }

    fun decryptSeed(encryptedHex: String, secretKeyPass: String): String? {
        return try {
            val combined = hexToBytes(encryptedHex)
            if (combined.size <= 12) return null
            val iv = combined.copyOfRange(0, 12)
            val cipherText = combined.copyOfRange(12, combined.size)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            val keyBytes = hmacSha512("TrekkerSeedVault".toByteArray(StandardCharsets.UTF_8), secretKeyPass.toByteArray(StandardCharsets.UTF_8)).copyOfRange(0, 32)
            val secretKey = javax.crypto.spec.SecretKeySpec(keyBytes, "AES")
            val gcmSpec = javax.crypto.spec.GCMParameterSpec(128, iv)
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secretKey, gcmSpec)
            val plainTextBytes = cipher.doFinal(cipherText)
            String(plainTextBytes, StandardCharsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "IdentityManager"

        fun bytesToHex(bytes: ByteArray): String {
            val sb = StringBuilder()
            for (b in bytes) {
                sb.append(String.format("%02x", b))
            }
            return sb.toString()
        }

        fun hexToBytes(hex: String): ByteArray {
            val len = hex.length
            val data = ByteArray(len / 2)
            var i = 0
            while (i < len) {
                data[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
                i += 2
            }
            return data
        }
    }
}
