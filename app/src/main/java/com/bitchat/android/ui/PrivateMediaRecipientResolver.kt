package com.bitchat.android.ui

import com.bitchat.android.mesh.MeshService
import com.bitchat.android.services.ContactDirectory
import com.bitchat.android.services.ContactIdentityResolver

internal data class PrivateMediaRecipient(
    val conversationID: String,
    val meshPeerID: String
)

/**
 * Private-chat state is keyed by a stable contact/conversation ID, while mesh
 * encryption and transport APIs require the current 16-hex peer ID.
 */
internal object PrivateMediaRecipientResolver {
    fun resolve(requestedRecipientID: String, meshService: MeshService): PrivateMediaRecipient? {
        val requested = requestedRecipientID.trim()
        val conversationID = ContactDirectory.canonicalConversationId(requested)

        val nostrPubkey = com.bitchat.android.nostr.GeohashAliasRegistry.get(requested) ?: requested
        val mappedBlePeerID = runCatching {
            com.bitchat.android.favorites.FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(nostrPubkey)
        }.getOrNull()

        val directoryPeerID = runCatching {
            ContactDirectory.resolve(requested).meshPeerID
        }.getOrNull()
        val directPeerID = requested.takeIf(ContactIdentityResolver::isMeshPeerId)

        val connectedPeers = runCatching { meshService.getPeerNicknames().keys }.getOrDefault(emptySet())
        val candidateIDs = listOfNotNull(mappedBlePeerID, directoryPeerID, directPeerID)
        val connectedMeshPeerID = candidateIDs.firstOrNull { candidate ->
            ContactIdentityResolver.isMeshPeerId(candidate) &&
            (meshService.getPeerInfo(candidate)?.isConnected == true ||
             connectedPeers.any { it.startsWith(candidate, ignoreCase = true) || candidate.startsWith(it, ignoreCase = true) })
        }

        if (connectedMeshPeerID != null) {
            return PrivateMediaRecipient(conversationID, connectedMeshPeerID)
        }

        // If any connected peer is online, attempt best-match
        val activeDiscoveredPeerID = connectedPeers.firstOrNull { candidate ->
            val info = meshService.getPeerInfo(candidate)
            info?.isConnected == true
        }

        val meshPeerID = (connectedMeshPeerID ?: activeDiscoveredPeerID ?: mappedBlePeerID ?: directoryPeerID ?: directPeerID)
            ?.takeIf(ContactIdentityResolver::isMeshPeerId)
            ?: ""

        return PrivateMediaRecipient(conversationID, meshPeerID)
    }
}
