package com.bitchat.android.services

import android.content.Context
import com.bitchat.android.ui.DataManager

/**
 * Provides current user's nickname for public BLE announcements and broadcast messages.
 * Never broadcasts raw Google Email over unencrypted BLE airwaves; uses privacy-preserving
 * Trekker pseudonym or custom nickname. Verified Google ID is exchanged only over encrypted Noise tunnels.
 */
object NicknameProvider {
    fun getNickname(context: Context, myPeerID: String): String {
        return try {
            val dm = DataManager(context.applicationContext)
            val nick = dm.loadNickname()
            if (!nick.isNullOrBlank() && !nick.contains("@")) {
                nick
            } else {
                "Trekker_${myPeerID.take(4)}"
            }
        } catch (_: Exception) {
            "Trekker_${myPeerID.take(4)}"
        }
    }
}
