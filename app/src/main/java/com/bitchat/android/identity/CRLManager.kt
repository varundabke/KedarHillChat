package com.bitchat.android.identity

import android.content.Context
import java.nio.ByteBuffer
import java.util.zip.CRC32

object CRLManager {
    private val revokedBlePubkeys = mutableSetOf<String>()
    private var currentCrlHash: ByteArray = ByteArray(4)

    fun updateRevocationList(newList: List<String>) {
        synchronized(revokedBlePubkeys) {
            revokedBlePubkeys.clear()
            revokedBlePubkeys.addAll(newList)
            currentCrlHash = computeCrlHash(revokedBlePubkeys)
        }
    }

    fun isBlacklisted(blePubkeyHex: String): Boolean {
        synchronized(revokedBlePubkeys) {
            return revokedBlePubkeys.contains(blePubkeyHex)
        }
    }

    fun getCurrentCrlHash(): ByteArray {
        synchronized(revokedBlePubkeys) {
            return currentCrlHash
        }
    }

    private fun computeCrlHash(list: Set<String>): ByteArray {
        val crc = CRC32()
        list.sorted().forEach { pubkey ->
            crc.update(pubkey.toByteArray(Charsets.UTF_8))
        }
        val value = crc.value.toInt()
        return ByteBuffer.allocate(4).putInt(value).array()
    }
}
