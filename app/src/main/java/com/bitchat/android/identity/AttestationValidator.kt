package com.bitchat.android.identity

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.nio.ByteBuffer
import java.nio.ByteOrder

object AttestationValidator {
    // Hardcoded Server Master Ed25519 Public Key (32 bytes hex) corresponding to Server Private Key
    // Dev Server PrivKey: "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
    const val SERVER_MASTER_PUBKEY_HEX = "3b6a27bcceb6a42d62a3a8d02a6f0d73653215771de243a63ac048a18b59da29"

    /**
     * Verifies a 68-byte Compact Attestation Header (CAH) against sender's BLE Public Key.
     * CAH format: 64 bytes Server Ed25519 Signature + 4 bytes Expiry Timestamp (Big Endian)
     */
    fun verifyCAH(blePubkeyHex: String, cahBytes: ByteArray): Boolean {
        if (cahBytes.size < 68) return false

        try {
            val signature = cahBytes.copyOfRange(0, 64)
            val expiryTimestampBytes = cahBytes.copyOfRange(64, 68)
            val expiryTimestampSec = ByteBuffer.wrap(expiryTimestampBytes).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL

            val currentSec = System.currentTimeMillis() / 1000
            if (currentSec > expiryTimestampSec) {
                // Certificate expired
                return false
            }

            val blePubBytes = IdentityManager.hexToBytes(blePubkeyHex)
            val attestationMsg = ByteArray(blePubBytes.size + 4)
            System.arraycopy(blePubBytes, 0, attestationMsg, 0, blePubBytes.size)
            System.arraycopy(expiryTimestampBytes, 0, attestationMsg, blePubBytes.size, 4)

            val serverPubBytes = IdentityManager.hexToBytes(SERVER_MASTER_PUBKEY_HEX)
            val pubKeyParams = Ed25519PublicKeyParameters(serverPubBytes, 0)

            val signer = Ed25519Signer()
            signer.init(false, pubKeyParams)
            signer.update(attestationMsg, 0, attestationMsg.size)
            return signer.verifySignature(signature)
        } catch (e: Exception) {
            return false
        }
    }
}
