package com.bitchat.android.identity

import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.nostr.GeohashAliasRegistry
import com.bitchat.android.services.ContactDirectory
import com.bitchat.android.services.ContactIdentityResolver

/**
 * Single source of truth for resolving peer identities across all transports
 * (BLE, Wi-Fi LAN, Wi-Fi Direct, Nostr).
 */
object PeerIdentityStore {

    data class PeerRecord(
        val meshPeerID: String?,
        val nostrPubkey: String?,
        val noiseKeyHex: String?,
        val displayName: String?,
        val email: String?
    ) {
        val canonicalConversationID: String
            get() = meshPeerID ?: nostrPubkey ?: email ?: displayName ?: "unknown"

        fun allPossibleKeys(): List<String> {
            val list = mutableListOf<String>()
            meshPeerID?.let {
                list.add(it.lowercase())
                if (it.length >= 16) list.add(it.take(16).lowercase())
                if (it.length >= 8) list.add(it.take(8).lowercase())
            }
            nostrPubkey?.let {
                list.add(it.lowercase())
                if (it.length >= 16) list.add(it.take(16).lowercase())
            }
            noiseKeyHex?.let {
                list.add(it.lowercase())
                if (it.length >= 16) list.add(it.take(16).lowercase())
            }
            email?.let {
                list.add(it.lowercase())
            }
            displayName?.let {
                list.add(it.lowercase())
            }
            return list.distinct()
        }
    }

    /**
     * Resolve any identifier (Gmail, contact_xxx, nostr_xxx, meshPeerID, pubkey, nickname)
     * to a unified PeerRecord.
     */
    fun resolve(anyID: String?): PeerRecord {
        if (anyID.isNullOrBlank()) {
            return PeerRecord(null, null, null, null, null)
        }

        val cleanID = anyID.removePrefix("contact_").removePrefix("nostr_").trim()
        val resolution = ContactDirectory.resolve(anyID)
        
        val meshPeerID = resolution.meshPeerID 
            ?: (if (ContactIdentityResolver.isMeshPeerId(cleanID)) cleanID else null)
            ?: runCatching { FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(cleanID) }.getOrNull()
            ?: runCatching { FavoritesPersistenceService.shared.findPeerIDForNickname(cleanID) }.getOrNull()

        val nostrPubkey = resolution.nostrPubkey
            ?: runCatching { FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(cleanID) }.getOrNull()
            ?: runCatching { FavoritesPersistenceService.shared.findNostrPubkeyForNickname(cleanID) }.getOrNull()
            ?: GeohashAliasRegistry.get(cleanID)
            ?: (if (ContactIdentityResolver.nostrPubkeyHex(cleanID) != null) cleanID else null)

        val noiseKeyHex = resolution.noiseKeyHex
            ?: resolution.noisePublicKey?.let { ContactIdentityResolver.noiseKeyHex(it) }

        val email = if (cleanID.contains("@")) cleanID.lowercase() 
                    else if (anyID.contains("@")) anyID.lowercase() 
                    else null

        val displayName = resolution.displayName
            ?: GeohashAliasRegistry.getNickname(cleanID)
            ?: email
            ?: meshPeerID
            ?: nostrPubkey

        return PeerRecord(
            meshPeerID = meshPeerID,
            nostrPubkey = nostrPubkey,
            noiseKeyHex = noiseKeyHex,
            displayName = displayName,
            email = email
        )
    }

    fun upsertMapping(meshPeerID: String?, nostrPubkey: String?, nickname: String?) {
        if (!meshPeerID.isNullOrBlank() && !nostrPubkey.isNullOrBlank()) {
            runCatching {
                FavoritesPersistenceService.shared.updateNostrPublicKeyForPeerID(meshPeerID, nostrPubkey)
            }
        }
        if (!meshPeerID.isNullOrBlank() && !nickname.isNullOrBlank()) {
            GeohashAliasRegistry.putNickname(meshPeerID, nickname)
        }
        if (!nostrPubkey.isNullOrBlank() && !nickname.isNullOrBlank()) {
            GeohashAliasRegistry.putNickname(nostrPubkey, nickname)
        }
    }
}
