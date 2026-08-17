package com.bitchat.android.services

import android.content.Context
import android.util.Log
import com.bitchat.android.favorites.FavoriteControlMessage
import com.bitchat.android.mesh.MeshService
import com.bitchat.android.model.ReadReceipt
import com.bitchat.android.nostr.NostrTransport
import com.bitchat.android.util.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Routes messages between local mesh transports and Nostr, matching iOS behavior.
 */
class MessageRouter private constructor(
    private val context: Context,
    private var mesh: MeshService,
    private val nostr: NostrTransport
) {
    enum class RouteResult {
        MESH,
        WIFI_LAN,
        WIFI_AWARE,
        NOSTR,
        QUEUED,
        DROPPED
    }

    private data class QueuedMessage(
        val content: String,
        val nickname: String,
        val messageID: String,
        val enqueuedAtMs: Long
    )

    private data class ConversationRetry(
        val handshakeAttempts: Int,
        val nextHandshakeAttemptAtMs: Long
    )

    companion object {
        private const val TAG = "MessageRouter"
        private const val OUTBOX_TICK_MS = AppConstants.Router.OUTBOX_TICK_MS
        private const val OUTBOX_MESSAGE_TTL_MS = AppConstants.Router.OUTBOX_MESSAGE_TTL_MS
        private const val OUTBOX_MAX_PER_PEER = AppConstants.Router.OUTBOX_MAX_PER_PEER
        private val HANDSHAKE_RETRY_BACKOFF_MS = AppConstants.Router.HANDSHAKE_RETRY_BACKOFF_MS

        @Volatile private var INSTANCE: MessageRouter? = null
        internal var disableSchedulerForTesting = false
        fun tryGetInstance(): MessageRouter? = INSTANCE
        fun getInstance(context: Context, mesh: MeshService): MessageRouter {
            val instance = INSTANCE ?: synchronized(this) {
                INSTANCE ?: run {
                    val nostr = NostrTransport.getInstance(context)
                    MessageRouter(context.applicationContext, mesh, nostr).also { instance ->
                        // Register for favorites changes to flush outbox
                        try {
                            com.bitchat.android.favorites.FavoritesPersistenceService.shared.addListener(instance.favoriteListener)
                        } catch (_: Exception) {}
                        INSTANCE = instance
                    }
                }
            }
            // Always update mesh reference and sync peer ID, and make sure the retry
            // scheduler is running (it is stopped together with MeshForegroundService).
            instance.mesh = mesh
            instance.nostr.senderPeerID = mesh.myPeerID
            instance.startOutboxScheduler()
            return instance
        }

        internal fun resetForTesting() {
            INSTANCE?.schedulerScope?.cancel()
            INSTANCE = null
        }
    }

    // Outbox: conversationID -> queued messages, oldest first
    private val outbox = ConcurrentHashMap<String, MutableList<QueuedMessage>>()

    // Per-conversation handshake retry state for queued messages
    private val retryState = ConcurrentHashMap<String, ConversationRetry>()

    private val schedulerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var schedulerJob: kotlinx.coroutines.Job? = null

    // Injectable clock for tests
    internal var clock: () -> Long = { System.currentTimeMillis() }

    // Called with the messageID of queued messages that expired or were evicted
    var onMessageExpired: ((String) -> Unit)? = null

    init {
        startOutboxScheduler()
    }

    fun clearAll() {
        outbox.clear()
        retryState.clear()
        Log.d(TAG, "Cleared all MessageRouter outbox messages and retry state")
    }

    // Listener for favorites changes to flush outbox when npub mapping appears/changes
    private val favoriteListener = object: com.bitchat.android.favorites.FavoritesChangeListener {

        override fun onFavoriteChanged(noiseKeyHex: String) {
            flushOutboxFor(noiseKeyHex)
            ContactIdentityResolver.peerIdForNoiseKeyHex(noiseKeyHex)?.let { flushOutboxFor(it) }
        }
        override fun onAllCleared() {
        }
    }

    fun sendPrivate(content: String, toPeerID: String, recipientNickname: String, messageID: String): RouteResult {
        val resolution = ContactDirectory.resolve(toPeerID)
        val conversationID = resolution.conversationID
        val meshTarget = resolution.meshPeerID ?: toPeerID.takeIf { ContactIdentityResolver.isMeshPeerId(it) }
        val nostrTarget = resolution.nostrPubkey
            ?: runCatching { com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(toPeerID) }.getOrNull()
            ?: com.bitchat.android.nostr.GeohashAliasRegistry.get(toPeerID)
            ?: recipientNickname?.let { com.bitchat.android.nostr.GeohashAliasRegistry.get(it) }
            ?: toPeerID.takeIf { ContactIdentityResolver.nostrPubkeyHex(it) != null }

        val isBtOn = isBluetoothAdapterEnabled()
        val hasDiscoveredPeer = meshTarget != null && (isReady(mesh, meshTarget) || isConnected(mesh, meshTarget) || mesh.getPeerInfo(meshTarget) != null || mesh.getPeerNicknames().containsKey(meshTarget))
        val targetID = meshTarget ?: toPeerID
        val wifiLan = com.bitchat.android.net.WifiLanMeshService.getInstance(context)
        val wifiDirect = com.bitchat.android.net.WifiDirectMeshService.getInstance(context)

        val targetCandidates = listOfNotNull(
            targetID,
            toPeerID,
            meshTarget,
            nostrTarget,
            conversationID.removePrefix("contact_").removePrefix("nostr_")
        ).distinct()

        val lanKey = targetCandidates.firstOrNull { wifiLan.hasPeer(it) }
        val p2pKey = targetCandidates.firstOrNull { wifiDirect.hasPeer(it) }

        if (meshTarget != null && isBtOn && hasDiscoveredPeer) {
            val hasSession = mesh.hasEstablishedSession(meshTarget)
            if (hasSession) {
                Log.i("TRANSPORT_CHECK", ">>> SENT VIA MESH to $meshTarget msg_id=${messageID.take(8)} <<<")
                MessageRoutingLogTracker.log(messageID, "Sent directly via BLE Mesh to $meshTarget (Noise encrypted)")
                mesh.sendPrivateMessage(content, meshTarget, recipientNickname, messageID)
                return RouteResult.MESH
            } else {
                Log.i("TRANSPORT_CHECK", ">>> MESH PEER DISCOVERED ($meshTarget) - ENQUEUEING & INITIATING HANDSHAKE msg_id=${messageID.take(8)} <<<")
                MessageRoutingLogTracker.log(messageID, "BLE peer discovered ($meshTarget). Initiating Noise handshake...")
                enqueue(conversationID, QueuedMessage(content, recipientNickname, messageID, clock()))
                mesh.initiateNoiseHandshake(meshTarget)
                kickHandshake(conversationID, meshTarget, immediate = true)
                return RouteResult.MESH
            }
        } else if (lanKey != null) {
            val sent = wifiLan.sendPrivateMessage(content, lanKey, recipientNickname, messageID)
            if (sent) {
                Log.i("TRANSPORT_CHECK", ">>> SENT VIA LOCAL WIFI LAN (ROUTER) to $lanKey msg_id=${messageID.take(8)} <<<")
                MessageRoutingLogTracker.log(messageID, "Routing directly via Local Wi-Fi LAN (Router / mDNS)...")
                return RouteResult.WIFI_LAN
            }
            // If LAN failed, proceed to Wi-Fi Direct or Nostr
            MessageRoutingLogTracker.log(messageID, "Local Wi-Fi LAN send failed. Falling back to next transport...")
            if (p2pKey != null) {
                val directSent = wifiDirect.sendPrivateMessage(content, p2pKey, recipientNickname, messageID)
                if (directSent) {
                    Log.i("TRANSPORT_CHECK", ">>> SENT VIA WI-FI DIRECT to $p2pKey msg_id=${messageID.take(8)} <<<")
                    MessageRoutingLogTracker.log(messageID, "Routing directly via Wi-Fi Direct (P2P)...")
                    return RouteResult.WIFI_AWARE
                }
            }
            if (nostrTarget != null && canSendViaNostr(nostrTarget) && ContactIdentityResolver.nostrPubkeyHex(nostrTarget) != null) {
                Log.i("TRANSPORT_CHECK", ">>> LAN FAILED - FALLING BACK TO NOSTR to $nostrTarget msg_id=${messageID.take(8)} <<<")
                nostr.sendPrivateMessage(content, nostrTarget, recipientNickname, messageID)
                return RouteResult.NOSTR
            }
            return RouteResult.DROPPED
        } else if (p2pKey != null) {
            val directSent = wifiDirect.sendPrivateMessage(content, p2pKey, recipientNickname, messageID)
            if (directSent) {
                Log.i("TRANSPORT_CHECK", ">>> SENT VIA WI-FI DIRECT to $p2pKey msg_id=${messageID.take(8)} <<<")
                MessageRoutingLogTracker.log(messageID, "Routing directly via Wi-Fi Direct (P2P)...")
                return RouteResult.WIFI_AWARE
            }
            MessageRoutingLogTracker.log(messageID, "Wi-Fi Direct send failed. Falling back to Nostr relays...")
            if (nostrTarget != null && canSendViaNostr(nostrTarget) && ContactIdentityResolver.nostrPubkeyHex(nostrTarget) != null) {
                Log.i("TRANSPORT_CHECK", ">>> WI-FI DIRECT FAILED - FALLING BACK TO NOSTR to $nostrTarget msg_id=${messageID.take(8)} <<<")
                nostr.sendPrivateMessage(content, nostrTarget, recipientNickname, messageID)
                return RouteResult.NOSTR
            }
            return RouteResult.DROPPED
        } else {
            // BLE peer is not in direct range and not found on Local Wi-Fi LAN - try fast on-demand Wi-Fi Direct burst probe
            val discoveredKey: String? = runBlocking {
                withTimeoutOrNull(6000) {
                    wifiDirect.triggerOnDemandScan()
                    for (i in 0 until 30) {
                        delay(200)
                        val found = targetCandidates.firstOrNull { wifiDirect.hasPeer(it) }
                        if (found != null) return@withTimeoutOrNull found
                    }
                    null
                }
            }
            if (discoveredKey != null) {
                val directSent = wifiDirect.sendPrivateMessage(content, discoveredKey, recipientNickname, messageID)
                if (directSent) {
                    Log.i("TRANSPORT_CHECK", ">>> SENT VIA WI-FI DIRECT to $discoveredKey msg_id=${messageID.take(8)} <<<")
                    MessageRoutingLogTracker.log(messageID, "Routing directly via Wi-Fi Direct (P2P)...")
                    return RouteResult.WIFI_AWARE
                }
            }
            if (nostrTarget != null && canSendViaNostr(nostrTarget) && ContactIdentityResolver.nostrPubkeyHex(nostrTarget) != null) {
                Log.i("TRANSPORT_CHECK", ">>> PEER NOT ON BLE/LAN/P2P - SENT VIA NOSTR to $nostrTarget msg_id=${messageID.take(8)} <<<")
                MessageRoutingLogTracker.log(messageID, "Local peers not in range. Routing via Nostr internet relays...")
                nostr.sendPrivateMessage(content, nostrTarget, recipientNickname, messageID)
                return RouteResult.NOSTR
            }
            val sourceGeohash = com.bitchat.android.nostr.GeohashConversationRegistry.get(toPeerID)
            if (sourceGeohash != null && com.bitchat.android.nostr.GeohashAliasRegistry.contains(toPeerID)) {
                Log.d(TAG, "Routing PM via Nostr (geohash) to alias ${toPeerID.take(12)}… id=${messageID.take(8)}…")
                val recipientHex = com.bitchat.android.nostr.GeohashAliasRegistry.get(toPeerID)
                if (recipientHex != null) {
                    MessageRoutingLogTracker.log(messageID, "Dispatching via Nostr Geohash relays ($sourceGeohash)")
                    nostr.sendPrivateMessageGeohash(content, recipientHex, messageID, sourceGeohash)
                    return RouteResult.NOSTR
                }
                MessageRoutingLogTracker.log(messageID, "Error: Geohash recipient alias could not be resolved", isError = true)
                return RouteResult.DROPPED
            }
            if (isBtOn) {
                // BLE is on but no Nostr mapping exists; queue for BLE mesh discovery
                Log.i("TRANSPORT_CHECK", ">>> BLUETOOTH ACTIVE - QUEUING PM FOR MESH DISCOVERY (${conversationID.take(16)}) msg_id=${messageID.take(8)} <<<")
                MessageRoutingLogTracker.log(messageID, "BLE peer not currently discovered. Enqueued in BLE Store-and-Forward Outbox...")
                enqueue(conversationID, QueuedMessage(content, recipientNickname, messageID, clock()))
                if (meshTarget != null) {
                    MessageRoutingLogTracker.log(messageID, "Initiating handshake with target $meshTarget")
                    mesh.initiateNoiseHandshake(meshTarget)
                    kickHandshake(conversationID, meshTarget, immediate = true)
                }
                return RouteResult.QUEUED
            }
            return RouteResult.DROPPED
        }
    }

    fun sendReadReceipt(receipt: ReadReceipt, toPeerID: String) {
        val resolution = ContactDirectory.resolve(toPeerID)
        val meshTarget = resolution.meshPeerID ?: toPeerID.takeIf { ContactIdentityResolver.isMeshPeerId(it) }
        val nostrTarget = resolution.noiseKeyHex ?: toPeerID
        if (meshTarget != null && isReady(mesh, meshTarget)) {
            Log.d(TAG, "Routing READ via mesh to ${meshTarget.take(8)}… id=${receipt.originalMessageID.take(8)}…")
            mesh.sendReadReceipt(receipt.originalMessageID, meshTarget, mesh.getPeerNicknames()[meshTarget] ?: mesh.myPeerID)
        } else {
            Log.d(TAG, "Routing READ via Nostr to ${toPeerID.take(8)}… id=${receipt.originalMessageID.take(8)}…")
            nostr.sendReadReceipt(receipt, nostrTarget)
        }
    }

    fun sendDeliveryAck(messageID: String, toPeerID: String) {
        // Mesh delivery ACKs are sent by the receiver automatically.
        // Only route via Nostr when mesh path isn't available or when this is a geohash alias
        if (com.bitchat.android.nostr.GeohashAliasRegistry.contains(toPeerID)) {
            val recipientHex = com.bitchat.android.nostr.GeohashAliasRegistry.get(toPeerID)
            if (recipientHex != null) {
                nostr.sendDeliveryAckGeohash(messageID, recipientHex, try { com.bitchat.android.nostr.NostrIdentityBridge.getCurrentNostrIdentity(context)!! } catch (_: Exception) { return })
                return
            }
        }
        val resolution = ContactDirectory.resolve(toPeerID)
        val meshTarget = resolution.meshPeerID ?: toPeerID.takeIf { ContactIdentityResolver.isMeshPeerId(it) }
        if (!(meshTarget != null && (mesh.getPeerInfo(meshTarget)?.isConnected == true) && mesh.hasEstablishedSession(meshTarget))) {
            nostr.sendDeliveryAck(messageID, resolution.noiseKeyHex ?: toPeerID)
        }
    }

    fun sendFavoriteNotification(toPeerID: String, isFavorite: Boolean) {
        val resolution = ContactDirectory.resolve(toPeerID)
        val meshTarget = resolution.meshPeerID ?: toPeerID.takeIf { ContactIdentityResolver.isMeshPeerId(it) }
        if (meshTarget != null && mesh.getPeerInfo(meshTarget)?.isConnected == true && mesh.hasEstablishedSession(meshTarget)) {
            val myNpub = try { com.bitchat.android.nostr.NostrIdentityBridge.getCurrentNostrIdentity(context)?.npub } catch (_: Exception) { null }
            val content = FavoriteControlMessage.encode(isFavorite, myNpub)
            val nickname = mesh.getPeerNicknames()[meshTarget] ?: meshTarget
            mesh.sendPrivateMessage(content, meshTarget, nickname, null)
        } else {
            nostr.sendFavoriteNotification(resolution.noiseKeyHex ?: toPeerID, isFavorite)
        }
    }

    // Flush any queued messages for a specific peerID or all active outbox entries
    @Synchronized
    fun flushOutboxFor(peerID: String) {
        val conversationID = ContactDirectory.canonicalConversationId(peerID)
        val keysToFlush = mutableSetOf(conversationID, peerID)
        outbox.keys.forEach { convKey ->
            val res = ContactDirectory.resolve(convKey)
            if (res.meshPeerID == peerID || res.conversationID == conversationID || convKey.contains(peerID)) {
                keysToFlush.add(convKey)
            }
        }

        for (targetKey in keysToFlush) {
            val queued = outbox[targetKey] ?: continue
            if (queued.isEmpty()) continue
            Log.d(TAG, "Flushing outbox for ${targetKey.take(16)}… count=${queued.size}")
            val iterator = queued.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val resolution = ContactDirectory.resolve(targetKey)
                val meshTarget = resolution.meshPeerID ?: peerID.takeIf { isConnected(mesh, it) || mesh.getPeerInfo(it) != null || mesh.getPeerNicknames().containsKey(it) }
                val nostrTarget = resolution.nostrPubkey
                    ?: runCatching { com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(targetKey) }.getOrNull()
                    ?: com.bitchat.android.nostr.GeohashAliasRegistry.get(targetKey)
                    ?: entry.nickname?.let { com.bitchat.android.nostr.GeohashAliasRegistry.get(it) }
                val isMeshLive = meshTarget != null && (isReady(mesh, meshTarget) || isConnected(mesh, meshTarget) || mesh.getPeerInfo(meshTarget) != null || mesh.getPeerNicknames().containsKey(meshTarget))
                val timeEnqueued = clock() - entry.enqueuedAtMs
                val isHandshakeTimedOut = timeEnqueued >= 7000L

                val targetCandidates = listOfNotNull(
                    targetKey,
                    peerID,
                    meshTarget,
                    nostrTarget,
                    targetKey.removePrefix("contact_").removePrefix("nostr_")
                ).distinct()

                val wifiLan = com.bitchat.android.net.WifiLanMeshService.getInstance(context)
                val wifiDirect = com.bitchat.android.net.WifiDirectMeshService.getInstance(context)
                val lanKey = targetCandidates.firstOrNull { wifiLan.hasPeer(it) }
                val p2pKey = targetCandidates.firstOrNull { wifiDirect.hasPeer(it) }

                if (meshTarget != null && isReady(mesh, meshTarget)) {
                    Log.i("TRANSPORT_CHECK", ">>> FLUSHING OUTBOX VIA MESH to $meshTarget msg_id=${entry.messageID.take(8)} <<<")
                    MessageRoutingLogTracker.log(entry.messageID, "Sent directly via BLE Mesh to $meshTarget (Noise encrypted)")
                    mesh.sendPrivateMessage(entry.content, meshTarget, entry.nickname, entry.messageID)
                    iterator.remove()
                } else if (!isBluetoothAdapterEnabled() || !isMeshLive || isHandshakeTimedOut) {
                    val timeoutReason = if (!isBluetoothAdapterEnabled()) "BLE disabled"
                        else if (!isMeshLive) "BLE peer not in range"
                        else "BLE handshake timed out (${timeEnqueued / 1000}s)"

                    var sentViaLocal = false
                    if (lanKey != null) {
                        MessageRoutingLogTracker.log(entry.messageID, "$timeoutReason. Routing via Local Wi-Fi LAN (Router / mDNS)...")
                        val lanSent = wifiLan.sendPrivateMessage(entry.content, lanKey, entry.nickname, entry.messageID)
                        if (lanSent) {
                            Log.i("TRANSPORT_CHECK", ">>> FLUSHED VIA LOCAL WIFI LAN to $lanKey msg_id=${entry.messageID.take(8)} <<<")
                            MessageRoutingLogTracker.log(entry.messageID, "Sent directly via Local Wi-Fi LAN (Router / mDNS) to $lanKey")
                            sentViaLocal = true
                            iterator.remove()
                        } else {
                            MessageRoutingLogTracker.log(entry.messageID, "Local Wi-Fi LAN send failed. Checking Wi-Fi Direct...")
                        }
                    }

                    if (!sentViaLocal && p2pKey != null) {
                        MessageRoutingLogTracker.log(entry.messageID, "Routing via Wi-Fi Direct (P2P)...")
                        val p2pSent = wifiDirect.sendPrivateMessage(entry.content, p2pKey, entry.nickname, entry.messageID)
                        if (p2pSent) {
                            Log.i("TRANSPORT_CHECK", ">>> FLUSHED VIA WI-FI DIRECT to $p2pKey msg_id=${entry.messageID.take(8)} <<<")
                            MessageRoutingLogTracker.log(entry.messageID, "Sent directly via Wi-Fi Direct to $p2pKey")
                            sentViaLocal = true
                            iterator.remove()
                        }
                    }

                    if (!sentViaLocal) {
                        if (nostrTarget != null && canSendViaNostr(nostrTarget) && ContactIdentityResolver.nostrPubkeyHex(nostrTarget) != null) {
                            Log.i("TRANSPORT_CHECK", ">>> FLUSHING OUTBOX VIA NOSTR to $nostrTarget msg_id=${entry.messageID.take(8)} <<<")
                            MessageRoutingLogTracker.log(entry.messageID, "$timeoutReason. Dispatching via Nostr internet relays...")
                            nostr.sendPrivateMessage(entry.content, nostrTarget, entry.nickname, entry.messageID)
                            iterator.remove()
                        }
                    }
                } else if (meshTarget != null && !mesh.hasEstablishedSession(meshTarget) && isMeshLive) {
                    MessageRoutingLogTracker.log(entry.messageID, "BLE peer detected ($meshTarget). Initiating Noise handshake...")
                    mesh.initiateNoiseHandshake(meshTarget)
                }
            }
            if (queued.isEmpty()) {
                outbox.remove(targetKey)
                retryState.remove(targetKey)
            }
        }
    }

    // Flush everything (rarely used)
    fun flushAllOutbox() {
        outbox.keys.toList().forEach { flushOutboxFor(it) }
    }

    @Synchronized
    private fun enqueue(conversationID: String, entry: QueuedMessage) {
        val queue = outbox.getOrPut(conversationID) { mutableListOf() }
        queue.add(entry)
        while (queue.size > OUTBOX_MAX_PER_PEER) {
            val evicted = queue.removeAt(0)
            Log.w(TAG, "Outbox full for ${conversationID.take(16)}…; evicting oldest msg_id=${evicted.messageID.take(8)}…")
            notifyExpired(evicted.messageID)
        }
    }

    private fun notifyExpired(messageID: String) {
        try { onMessageExpired?.invoke(messageID) } catch (_: Exception) { }
    }

    /**
     * Initiate a Noise handshake for a conversation with queued messages, applying
     * exponential backoff between attempts. [immediate] resets the backoff (peer just
     * appeared or a new message was queued). Kicks are suppressed while a previous
     * attempt is still inside its backoff window, so alias duplicates and frequent
     * peer-list updates cannot spam handshakes.
     */
    @Synchronized
    private fun kickHandshake(conversationID: String, meshTarget: String, immediate: Boolean) {
        val now = clock()
        val current = retryState[conversationID]
        if (current != null && now < current.nextHandshakeAttemptAtMs) return
        val attempts = if (immediate) 0 else (current?.handshakeAttempts ?: 0)
        try { mesh.initiateNoiseHandshake(meshTarget) } catch (_: Exception) { }
        val backoff = HANDSHAKE_RETRY_BACKOFF_MS[attempts.coerceAtMost(HANDSHAKE_RETRY_BACKOFF_MS.size - 1)]
        retryState[conversationID] = ConversationRetry(
            handshakeAttempts = attempts + 1,
            nextHandshakeAttemptAtMs = now + backoff
        )
        Log.d(TAG, "Handshake attempt ${attempts + 1} for ${conversationID.take(16)}…, next retry in ${backoff}ms")
    }

    @Synchronized
    private fun startOutboxScheduler() {
        if (disableSchedulerForTesting) return
        if (schedulerJob?.isActive == true) return
        schedulerJob = schedulerScope.launch {
            while (isActive) {
                delay(OUTBOX_TICK_MS)
                try { tickOutbox() } catch (e: Exception) {
                    Log.w(TAG, "Outbox scheduler tick failed: ${e.message}")
                }
            }
        }
    }

    /**
     * Stop retrying while the mesh transports are down. Persistent network work must
     * follow the MeshForegroundService lifecycle; getInstance restarts the scheduler
     * and rebinds the mesh reference when the service comes back.
     */
    fun stopOutboxScheduler() {
        schedulerJob?.cancel()
        schedulerJob = null
    }

    internal val isSchedulerRunning: Boolean get() = schedulerJob?.isActive == true

    /**
     * One scheduler pass over the outbox: expire old entries, flush what can be sent,
     * and re-initiate handshakes (with backoff) for peers that are connected but have
     * no established session yet.
     */
    @Synchronized
    internal fun tickOutbox(nowMs: Long = clock()) {
        outbox.keys.toList().forEach { conversationID ->
            expireOldEntries(conversationID, nowMs)
            val queued = outbox[conversationID] ?: return@forEach
            if (queued.isEmpty()) return@forEach

            val resolution = ContactDirectory.resolve(conversationID)
            val meshTarget = resolution.meshPeerID

            if (meshTarget != null && isReady(mesh, meshTarget)) {
                flushOutboxFor(conversationID)
                return@forEach
            }
            if (canSendViaNostr(resolution.noiseKeyHex ?: conversationID)) {
                flushOutboxFor(conversationID)
                return@forEach
            }
            // Peer visible but no session: retry the handshake with backoff.
            if (meshTarget != null && isConnected(mesh, meshTarget)) {
                kickHandshake(conversationID, meshTarget, immediate = false)
            }
        }
    }

    private fun expireOldEntries(conversationID: String, nowMs: Long) {
        val queued = outbox[conversationID] ?: return
        val iterator = queued.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.enqueuedAtMs > OUTBOX_MESSAGE_TTL_MS) {
                Log.w(TAG, "Expiring queued PM for ${conversationID.take(16)}… msg_id=${entry.messageID.take(8)}…")
                iterator.remove()
                notifyExpired(entry.messageID)
            }
        }
        if (queued.isEmpty()) {
            outbox.remove(conversationID, queued)
            retryState.remove(conversationID)
        }
    }

    private fun canSendViaNostr(peerID: String): Boolean {
        return try {
            val pubHex = ContactIdentityResolver.nostrPubkeyHex(peerID)
                ?: ContactDirectory.resolve(peerID).nostrPubkey
                ?: com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(peerID)
                ?: com.bitchat.android.nostr.GeohashAliasRegistry.get(peerID)
            pubHex != null && ContactIdentityResolver.nostrPubkeyHex(pubHex) != null
        } catch (_: Exception) { false }
    }

    private fun isBluetoothAdapterEnabled(): Boolean {
        return try {
            android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
        } catch (_: Exception) {
            false
        }
    }

    private fun isConnected(service: MeshService, peerID: String): Boolean {
        return try {
            isBluetoothAdapterEnabled() && service.getPeerInfo(peerID)?.isConnected == true
        } catch (_: Exception) {
            false
        }
    }

    private fun isReady(service: MeshService, peerID: String): Boolean {
        return try {
            isBluetoothAdapterEnabled() &&
                service.getPeerInfo(peerID)?.isConnected == true &&
                service.hasEstablishedSession(peerID)
        } catch (_: Exception) {
            false
        }
    }

    // Called when mesh peer list changes; attempt to flush any matching outbox entries
    fun onPeersUpdated(peers: List<String>) {
        peers.forEach { pid ->
            kickHandshakeIfPending(pid)
            flushOutboxFor(pid)
            val noiseHex = try {
                mesh.getPeerInfo(pid)?.noisePublicKey?.let { ContactIdentityResolver.noiseKeyHex(it) }
            } catch (_: Exception) { null }
            noiseHex?.let {
                kickHandshakeIfPending(it)
                flushOutboxFor(it)
            }
        }
    }

    // Called when a Noise session becomes established; flush both the mesh peerID and its noiseHex alias
    fun onSessionEstablished(peerID: String) {
        resetRetry(peerID)
        flushOutboxFor(peerID)
        val noiseHex = try {
            mesh.getPeerInfo(peerID)?.noisePublicKey?.let { ContactIdentityResolver.noiseKeyHex(it) }
        } catch (_: Exception) { null }
        noiseHex?.let {
            resetRetry(it)
            flushOutboxFor(it)
        }
    }

    /** Reset handshake backoff for a conversation whose session just came up. */
    private fun resetRetry(peerID: String) {
        retryState.remove(ContactDirectory.canonicalConversationId(peerID))
        retryState.remove(peerID)
    }

    /**
     * A peer (re)appeared: if we still owe them queued messages and there is no working
     * session yet, restart the handshake immediately instead of waiting for the backoff.
     */
    @Synchronized
    private fun kickHandshakeIfPending(peerID: String) {
        val conversationID = ContactDirectory.canonicalConversationId(peerID)
        val queued = outbox[conversationID] ?: outbox[peerID] ?: return
        if (queued.isEmpty()) return
        val resolution = ContactDirectory.resolve(conversationID)
        val meshTarget = resolution.meshPeerID ?: return
        if (isReady(mesh, meshTarget)) return
        if (!isConnected(mesh, meshTarget)) return
        Log.d(TAG, "Peer ${meshTarget.take(8)}… reappeared with ${queued.size} queued PM(s); re-initiating handshake")
        kickHandshake(conversationID, meshTarget, immediate = true)
    }
}
