package com.bitchat.android.services

import android.content.Context
import com.bitchat.android.favorites.FavoriteRelationship
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.mesh.MeshService
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.nostr.GeohashAliasRegistry

object ContactDirectory {
    data class ContactResolution(
        val conversationID: String,
        val meshPeerID: String?,
        val noisePublicKey: ByteArray?,
        val nostrPubkey: String?,
        val displayName: String?,
        val isMutualFavorite: Boolean
    ) {
        val noiseKeyHex: String? get() = noisePublicKey?.let { ContactIdentityResolver.noiseKeyHex(it) }
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var meshProvider: (() -> MeshService?)? = null

    @Volatile
    internal var identityManagerProvider: (Context) -> SecureIdentityStateManager =
        { SecureIdentityStateManager(it) }

    fun initialize(context: Context, meshProvider: () -> MeshService?) {
        appContext = context.applicationContext
        this.meshProvider = meshProvider
    }

    fun isContactConversationID(value: String): Boolean =
        ContactIdentityResolver.isContactConversationId(value)

    fun canonicalConversationId(peerOrConversationID: String): String {
        val value = peerOrConversationID.trim()
        if (ContactIdentityResolver.isContactConversationId(value)) return value.lowercase()

        val clean = value.removePrefix("contact_").removePrefix("nostr_").removePrefix("nostr:").trim().lowercase()

        // 1. Direct Noise key check
        noiseKeyForAlias(value)?.let {
            return ContactIdentityResolver.contactConversationIdForNoiseKey(it)
        }

        // 2. Favorite by Mesh Peer ID or mapped Peer ID
        if (ContactIdentityResolver.isMeshPeerId(value) || ContactIdentityResolver.isMeshPeerId(clean)) {
            val meshId = if (ContactIdentityResolver.isMeshPeerId(value)) value else clean
            favoriteForMeshPeerID(meshId)?.peerNoisePublicKey?.let {
                return ContactIdentityResolver.contactConversationIdForNoiseKey(it)
            }
            val mappedNostr = runCatching {
                FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(meshId)
                    ?: com.bitchat.android.nostr.GeohashAliasRegistry.get(meshId)
            }.getOrNull()
            if (mappedNostr != null) {
                findFavoriteByNostrHex(ContactIdentityResolver.nostrPubkeyHex(mappedNostr) ?: mappedNostr)?.peerNoisePublicKey?.let {
                    return ContactIdentityResolver.contactConversationIdForNoiseKey(it)
                }
            }
            return "contact_${meshId.take(16).lowercase()}"
        }

        // 3. Nostr alias or pubkey (npub or 64-hex)
        if (ContactIdentityResolver.isNostrAlias(value) || clean.startsWith("npub") || clean.length == 64) {
            val pubHex = nostrPubkeyHexForAlias(value) ?: (if (clean.length == 64) clean else ContactIdentityResolver.nostrPubkeyHex(clean))
            if (pubHex != null) {
                findFavoriteByNostrHex(pubHex)?.peerNoisePublicKey?.let {
                    return ContactIdentityResolver.contactConversationIdForNoiseKey(it)
                }
                val mappedBle = runCatching {
                    FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(pubHex)
                        ?: FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(clean)
                }.getOrNull()
                if (mappedBle != null) {
                    favoriteForMeshPeerID(mappedBle)?.peerNoisePublicKey?.let {
                        return ContactIdentityResolver.contactConversationIdForNoiseKey(it)
                    }
                    return "contact_${mappedBle.take(16).lowercase()}"
                }
                return "contact_${pubHex.take(16).lowercase()}"
            }
        }

        // 4. Nickname / Email mapping
        if (value.contains("@")) {
            val mappedNostr = runCatching { FavoritesPersistenceService.shared.findNostrPubkeyForNickname(value) }.getOrNull()
            val mappedPeer = runCatching { FavoritesPersistenceService.shared.findPeerIDForNickname(value) }.getOrNull()
            if (mappedPeer != null) {
                return canonicalConversationId(mappedPeer)
            }
            if (mappedNostr != null) {
                return canonicalConversationId(mappedNostr)
            }
        }

        return if (clean.length >= 16) "contact_${clean.take(16)}" else value
    }

    fun resolve(peerOrConversationID: String): ContactResolution {
        val conversationID = canonicalConversationId(peerOrConversationID)
        val contactFingerprint = ContactIdentityResolver.fingerprintFromContactConversationId(conversationID)

        val favorite = contactFingerprint?.let { findFavoriteByFingerprint(it) }
        val noiseKey = when {
            favorite != null -> favorite.peerNoisePublicKey
            ContactIdentityResolver.isNoiseKeyHex(peerOrConversationID) ->
                ContactIdentityResolver.bytesFromHex(peerOrConversationID)
            else -> null
        }
        val mappedBlePeerID = runCatching {
            val nostrPub = com.bitchat.android.nostr.GeohashAliasRegistry.get(peerOrConversationID) ?: peerOrConversationID
            val nostrHex = ContactIdentityResolver.nostrPubkeyHex(nostrPub) ?: nostrPub
            com.bitchat.android.favorites.FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(nostrHex)
                ?: com.bitchat.android.favorites.FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(nostrPub)
                ?: com.bitchat.android.favorites.FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(peerOrConversationID)
        }.getOrNull()

        val liveMeshPeerID = contactFingerprint?.let { findLiveMeshPeerForFingerprint(it) }
            ?: findLiveMeshPeerForTarget(peerOrConversationID)
            ?: mappedBlePeerID?.takeIf { isMeshPeerConnected(it) }
            ?: peerOrConversationID.takeIf { ContactIdentityResolver.isMeshPeerId(it) && isMeshPeerConnected(it) }

        return ContactResolution(
            conversationID = conversationID,
            meshPeerID = liveMeshPeerID,
            noisePublicKey = noiseKey ?: liveMeshPeerID?.let { meshProvider?.invoke()?.getPeerInfo(it)?.noisePublicKey },
            nostrPubkey = favorite?.peerNostrPublicKey
                ?: liveMeshPeerID?.let {
                    runCatching {
                        FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(it)
                    }.getOrNull()
                }
                ?: contactFingerprint?.let {
                    runCatching { FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(it) }.getOrNull()
                }
                ?: runCatching {
                    FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(peerOrConversationID)
                }.getOrNull()
                ?: contactFingerprint?.let { com.bitchat.android.nostr.GeohashAliasRegistry.get(it) }
                ?: com.bitchat.android.nostr.GeohashAliasRegistry.get(peerOrConversationID),
            displayName = run {
                val cleanId = peerOrConversationID.removePrefix("contact_").removePrefix("nostr_").removePrefix("nostr:")
                val aliasNick = com.bitchat.android.nostr.GeohashAliasRegistry.getNickname(peerOrConversationID)
                    ?: com.bitchat.android.nostr.GeohashAliasRegistry.getNickname(cleanId)
                    ?: (com.bitchat.android.nostr.GeohashAliasRegistry.get(peerOrConversationID)?.let { com.bitchat.android.nostr.GeohashAliasRegistry.getNickname(it) })
                    ?: (com.bitchat.android.nostr.GeohashAliasRegistry.get(cleanId)?.let { com.bitchat.android.nostr.GeohashAliasRegistry.getNickname(it) })
                val favNick = favorite?.peerNickname?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
                val meshNick = liveMeshPeerID?.let { meshProvider?.invoke()?.getPeerInfo(it)?.nickname }
                    ?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }

                when {
                    aliasNick != null && aliasNick.contains("@") -> aliasNick
                    favNick != null && favNick.contains("@") -> favNick
                    meshNick != null && meshNick.contains("@") -> meshNick
                    aliasNick != null && !aliasNick.startsWith("anon") -> aliasNick
                    favNick != null && !favNick.startsWith("anon") -> favNick
                    meshNick != null -> meshNick
                    favNick != null -> favNick
                    contactFingerprint != null -> cachedFingerprintNickname(contactFingerprint)
                    else -> null
                }
            },
            isMutualFavorite = favorite?.isMutual == true
        )
    }

    fun canonicalizePrivateChats(
        chats: Map<String, List<BitchatMessage>>
    ): Map<String, List<BitchatMessage>> {
        if (chats.isEmpty()) return chats

        val merged = linkedMapOf<String, MutableList<BitchatMessage>>()
        chats.forEach { (key, messages) ->
            val canonical = canonicalConversationId(key)
            val list = merged.getOrPut(canonical) { mutableListOf() }
            list.addAll(messages)
        }

        return merged.mapValues { (_, messages) ->
            // A private message's timestamp comes from the sender and is not a reliable ordering
            // signal when peers' clocks differ. Use the local receipt sequence so interleaved
            // alias lists can be merged back into their global arrival order.
            PrivateMessageArrivalOrder.order(messages.distinctBy { it.id })
        }
    }

    fun aliasesForConversation(peerOrConversationID: String): Set<String> {
        val resolution = resolve(peerOrConversationID)
        val aliases = mutableSetOf<String>()
        aliases.add(peerOrConversationID)
        aliases.add(resolution.conversationID)
        resolution.meshPeerID?.let { aliases.add(it) }
        resolution.noiseKeyHex?.let { aliases.add(it) }
        resolution.nostrPubkey
            ?.let { ContactIdentityResolver.nostrAliasForPubkey(it) }
            ?.let { aliases.add(it) }
        return aliases
    }

    private fun noiseKeyForAlias(value: String): ByteArray? {
        if (ContactIdentityResolver.isNoiseKeyHex(value)) {
            return ContactIdentityResolver.bytesFromHex(value)
        }

        if (ContactIdentityResolver.isMeshPeerId(value)) {
            meshProvider?.invoke()?.getPeerInfo(value)?.noisePublicKey?.let { return it }
            cachedNoiseKey(value)?.let { return it }
        }

        return null
    }

    private fun cachedNoiseKey(peerID: String): ByteArray? {
        val context = appContext ?: return null
        return try {
            identityManagerProvider(context)
                .getCachedNoiseKey(peerID)
                ?.let { ContactIdentityResolver.bytesFromHex(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun cachedFingerprintNickname(fingerprint: String): String? {
        val context = appContext ?: return null
        return try {
            identityManagerProvider(context)
                .getCachedFingerprintNickname(fingerprint)
                ?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
        } catch (_: Exception) {
            null
        }
    }

    private fun favoriteForMeshPeerID(peerID: String): FavoriteRelationship? =
        try {
            FavoritesPersistenceService.shared.getFavoriteStatus(peerID)
        } catch (_: Exception) {
            null
        }

    private fun findFavoriteByFingerprint(fingerprint: String): FavoriteRelationship? =
        try {
            FavoritesPersistenceService.shared.getAllRelationships().firstOrNull {
                ContactIdentityResolver.fingerprintHex(it.peerNoisePublicKey).equals(fingerprint, ignoreCase = true)
            }
        } catch (_: Exception) {
            null
        }

    private fun findFavoriteByNostrHex(pubHex: String): FavoriteRelationship? =
        try {
            FavoritesPersistenceService.shared.getAllRelationships().firstOrNull {
                it.peerNostrPublicKey
                    ?.let { npub -> ContactIdentityResolver.nostrPubkeyHex(npub) }
                    ?.equals(pubHex, ignoreCase = true) == true
            }
        } catch (_: Exception) {
            null
        }

    private fun nostrPubkeyHexForAlias(alias: String): String? {
        GeohashAliasRegistry.get(alias)?.let { return it.lowercase() }
        val prefix = alias.removePrefix("nostr_").removePrefix("nostr:")
        if (prefix.isBlank()) return null
        return try {
            FavoritesPersistenceService.shared.getAllRelationships()
                .asSequence()
                .mapNotNull { it.peerNostrPublicKey?.let { npub -> ContactIdentityResolver.nostrPubkeyHex(npub) } }
                .firstOrNull { it.startsWith(prefix, ignoreCase = true) }
        } catch (_: Exception) {
            null
        }
    }

    private fun findLiveMeshPeerForFingerprint(fingerprint: String): String? {
        val mesh = meshProvider?.invoke() ?: return null
        return mesh.getPeerNicknames().keys.firstOrNull { peerID ->
            val info = mesh.getPeerInfo(peerID)
            val noiseKey = info?.noisePublicKey ?: cachedNoiseKey(peerID)
            noiseKey != null &&
                ContactIdentityResolver.fingerprintHex(noiseKey).equals(fingerprint, ignoreCase = true)
        }
    }

    private fun findLiveMeshPeerForTarget(target: String): String? {
        val mesh = meshProvider?.invoke() ?: return null
        val cleanTarget = target.removePrefix("nostr_").removePrefix("nostr:").removePrefix("contact_").lowercase()
        val targetAliasHex = com.bitchat.android.nostr.GeohashAliasRegistry.get(target)?.lowercase()
        val targetNickname = com.bitchat.android.nostr.GeohashAliasRegistry.getNickname(target)?.lowercase()

        val allPeers = mesh.getPeerNicknames().keys.toList()
        for (peerID in allPeers) {
            val info = mesh.getPeerInfo(peerID)
            val pidLower = peerID.lowercase()
            val peerNoiseHex = info?.noisePublicKey?.let { ContactIdentityResolver.noiseKeyHex(it) }?.lowercase()
            val peerNick = (mesh.getPeerNicknames()[peerID] ?: com.bitchat.android.nostr.GeohashAliasRegistry.getNickname(peerID))?.lowercase()

            if (pidLower.startsWith(cleanTarget) || cleanTarget.startsWith(pidLower)) {
                return peerID
            }
            if (peerNoiseHex != null && (peerNoiseHex.startsWith(cleanTarget) || cleanTarget.startsWith(peerNoiseHex))) {
                return peerID
            }
            if (targetAliasHex != null && peerNoiseHex != null && (peerNoiseHex.startsWith(targetAliasHex) || targetAliasHex.startsWith(peerNoiseHex))) {
                return peerID
            }
            if (targetNickname != null && peerNick != null && (peerNick == targetNickname || peerNick.contains(targetNickname) || targetNickname.contains(peerNick))) {
                return peerID
            }
            val mappedNostr = runCatching { com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(peerID) }.getOrNull()
            val mappedNostrHex = mappedNostr?.let { ContactIdentityResolver.nostrPubkeyHex(it) }?.lowercase() ?: mappedNostr?.lowercase()
            if (mappedNostrHex != null) {
                if (mappedNostrHex.startsWith(cleanTarget) || cleanTarget.startsWith(mappedNostrHex)) {
                    return peerID
                }
                if (targetAliasHex != null && (mappedNostrHex.startsWith(targetAliasHex) || targetAliasHex.startsWith(mappedNostrHex))) {
                    return peerID
                }
            }
        }
        return null
    }

    private fun isMeshPeerConnected(peerID: String): Boolean =
        try {
            val mesh = meshProvider?.invoke()
            mesh != null && (mesh.getPeerInfo(peerID) != null || mesh.getPeerNicknames().containsKey(peerID))
        } catch (_: Exception) {
            false
        }
}
