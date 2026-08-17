package com.bitchat.android.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.mesh.MeshPacketUtils
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.model.DeliveryStatus
import com.bitchat.android.model.NoisePayload
import com.bitchat.android.model.NoisePayloadType
import com.bitchat.android.model.PrivateMessagePacket
import com.bitchat.android.model.RoutedPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.service.TransportBridgeService
import com.bitchat.android.services.AppStateStore
import com.bitchat.android.services.ContactDirectory
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * High-Speed Local Wi-Fi LAN / Router Mesh Service (Tier 2 Transport)
 * Uses mDNS / Android Network Service Discovery (NSD) for _kedarhill._tcp
 * and establishes direct high-throughput TCP socket connections across the local Wi-Fi router.
 */
class WifiLanMeshService private constructor(private val context: Context) : TransportBridgeService.TransportLayer {

    companion object {
        private const val TAG = "WifiLanMeshService"
        const val SERVICE_TYPE_KEDAR = "_kedarhill._tcp."
        const val DEFAULT_PORT = 44220

        @Volatile
        private var INSTANCE: WifiLanMeshService? = null

        fun getInstance(context: Context): WifiLanMeshService {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: WifiLanMeshService(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val nsdManager: NsdManager? = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val isRunning = AtomicBoolean(false)

    private var serverSocket: ServerSocket? = null
    private var localPort: Int = DEFAULT_PORT

    // Discovered LAN peers: peerID -> PeerEndpoint
    data class PeerEndpoint(
        val peerID: String,
        val host: InetAddress,
        val port: Int,
        val serviceName: String,
        var nickname: String? = null,
        var lastSeenMs: Long = System.currentTimeMillis()
    )

    private val discoveredPeers = ConcurrentHashMap<String, PeerEndpoint>()
    private val activeClientSockets = ConcurrentHashMap<String, Socket>()

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    val myPeerID: String by lazy {
        try {
            EncryptionService(context).getIdentityFingerprint().take(16)
        } catch (_: Exception) {
            "anon_local_lan"
        }
    }

    fun start() {
        if (!isRunning.compareAndSet(false, true)) return
        Log.i(TAG, "Starting Wi-Fi LAN Mesh Service (mDNS _kedarhill._tcp & UDP Beacons)...")

        TransportBridgeService.register("LAN", this)
        registerNetworkCallback()
        val bound = initTcpServer()
        if (bound) {
            registerNsdService()
            startNsdDiscovery()
            startUdpBeaconAndListener()
        }
    }

    fun stop() {
        if (!isRunning.compareAndSet(true, false)) return
        Log.i(TAG, "Stopping Wi-Fi LAN Mesh Service...")

        TransportBridgeService.unregister("LAN")
        unregisterNetworkCallback()
        stopNsdDiscovery()
        unregisterNsdService()
        stopTcpServer()
        runCatching { udpSocket?.close() }
        udpSocket = null
        activeClientSockets.values.forEach { runCatching { it.close() } }
        activeClientSockets.clear()
        discoveredPeers.clear()
        scope.cancel()
    }

    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    private fun registerNetworkCallback() {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return
            val request = android.net.NetworkRequest.Builder()
                .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
                .build()

            networkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onLost(network: android.net.Network) {
                    Log.i(TAG, "Wi-Fi Network lost - clearing LAN sockets & peer cache")
                    activeClientSockets.values.forEach { runCatching { it.close() } }
                    activeClientSockets.clear()
                    discoveredPeers.clear()
                }

                override fun onAvailable(network: android.net.Network) {
                    Log.i(TAG, "Wi-Fi Network available - restarting mDNS registration & discovery")
                    scope.launch {
                        delay(1000)
                        stopNsdDiscovery()
                        unregisterNsdService()
                        registerNsdService()
                        startNsdDiscovery()
                    }
                }
            }
            cm.registerNetworkCallback(request, networkCallback!!)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        networkCallback?.let {
            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                cm?.unregisterNetworkCallback(it)
            } catch (_: Exception) { }
            networkCallback = null
        }
    }

    fun hasPeer(peerID: String): Boolean {
        val clean = peerID.removePrefix("contact_").removePrefix("nostr_").trim().lowercase()
        val canonical = ContactDirectory.canonicalConversationId(peerID).removePrefix("contact_")
        val mappedBle = com.bitchat.android.favorites.FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(clean)
            ?: com.bitchat.android.favorites.FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(peerID)
        val mappedNostr = com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(clean)
            ?: com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(peerID)
        val res = ContactDirectory.resolve(peerID)

        val keysToCheck = listOfNotNull(
            clean,
            clean.take(16),
            canonical,
            canonical.take(16),
            mappedBle?.lowercase(),
            mappedBle?.take(16)?.lowercase(),
            mappedNostr?.lowercase(),
            mappedNostr?.take(16)?.lowercase(),
            res.meshPeerID?.lowercase(),
            res.meshPeerID?.take(16)?.lowercase(),
            res.noiseKeyHex?.lowercase(),
            res.noiseKeyHex?.take(16)?.lowercase()
        ).distinct()

        return keysToCheck.any { discoveredPeers.containsKey(it) }
    }

    fun getDiscoveredPeers(): List<PeerEndpoint> = discoveredPeers.values.toList()

    private fun initTcpServer(): Boolean {
        return try {
            val srv = try {
                ServerSocket(DEFAULT_PORT).apply { reuseAddress = true }
            } catch (_: Exception) {
                ServerSocket(0).apply { reuseAddress = true }
            }
            serverSocket = srv
            localPort = srv.localPort
            Log.i(TAG, "Wi-Fi LAN TCP Server listening on port $localPort")

            scope.launch(Dispatchers.IO) {
                while (isRunning.get() && !srv.isClosed) {
                    try {
                        val socket = srv.accept()
                        handleIncomingConnection(socket)
                    } catch (e: IOException) {
                        if (!isRunning.get()) break
                    }
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Wi-Fi LAN TCP server: ${e.message}")
            false
        }
    }

    private fun stopTcpServer() {
        try {
            serverSocket?.close()
            serverSocket = null
        } catch (_: Exception) { }
    }

    private fun handleIncomingConnection(socket: Socket) {
        scope.launch {
            try {
                val input = DataInputStream(socket.getInputStream())
                while (isRunning.get() && socket.isConnected && !socket.isClosed) {
                    val length = input.readInt()
                    if (length <= 0 || length > 1_000_000) break
                    val data = ByteArray(length)
                    input.readFully(data)

                    val packet = BitchatPacket.fromBinaryData(data)
                    if (packet != null) {
                        onPacketReceived(packet, socket.inetAddress)
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    private fun onPacketReceived(packet: BitchatPacket, fromAddress: InetAddress) {
        val senderHex = packet.senderID.joinToString("") { "%02x".format(it) }
        Log.i(TAG, "Received Wi-Fi LAN packet from $senderHex via ${fromAddress.hostAddress} (${packet.payload.size} bytes)")

        val ep = PeerEndpoint(
            peerID = senderHex,
            host = fromAddress,
            port = DEFAULT_PORT,
            serviceName = "LAN_${senderHex.take(8)}"
        )
        discoveredPeers[senderHex] = ep
        if (senderHex.length >= 16) {
            discoveredPeers[senderHex.take(16)] = ep
        }

        // 1. Bridge to other transports
        TransportBridgeService.broadcast("LAN", RoutedPacket(packet))

        // 2. Decode payload if it's a private message for us
        try {
            val noisePayload = NoisePayload.decode(packet.payload) ?: return
            if (noisePayload.type == NoisePayloadType.PRIVATE_MESSAGE) {
                val pm = PrivateMessagePacket.decode(noisePayload.data) ?: return
                val convID = ContactDirectory.canonicalConversationId(senderHex)
                val senderDisplay = com.bitchat.android.nostr.GeohashAliasRegistry.getNickname(convID)
                    ?: com.bitchat.android.nostr.GeohashAliasRegistry.getNickname(senderHex)
                    ?: com.bitchat.android.favorites.FavoritesPersistenceService.shared.getFavoriteStatus(senderHex)?.peerNickname
                    ?: com.bitchat.android.favorites.FavoritesPersistenceService.shared.getFavoriteStatus(convID)?.peerNickname
                    ?: ContactDirectory.resolve(convID).displayName
                    ?: "LAN_Peer_$senderHex"

                val myNick = AppStateStore.nickname.value.ifBlank { "Me" }

                val bitchatMessage = BitchatMessage(
                    id = pm.messageID,
                    sender = senderDisplay,
                    content = pm.content,
                    timestamp = Date(packet.timestamp.toLong()),
                    isRelay = false,
                    isPrivate = true,
                    recipientNickname = myNick,
                    senderPeerID = convID,
                    deliveryStatus = DeliveryStatus.Delivered(to = myNick, at = Date())
                )

                scope.launch(Dispatchers.Main) {
                    AppStateStore.addPrivateMessage(convID, bitchatMessage)
                    val isViewing = AppStateStore.selectedPrivateChatPeer.value == convID
                    if (!isViewing) {
                        try {
                            val notifManager = com.bitchat.android.ui.NotificationManager(
                                context,
                                androidx.core.app.NotificationManagerCompat.from(context)
                            )
                            val preview = com.bitchat.android.ui.NotificationTextUtils.buildPrivateMessagePreview(bitchatMessage)
                            notifManager.showPrivateMessageNotification(
                                senderPeerID = convID,
                                senderNickname = senderDisplay,
                                messageContent = preview
                            )
                        } catch (_: Exception) { }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error decoding LAN message payload: ${e.message}")
        }
    }

    private fun registerNsdService() {
        val nsd = nsdManager ?: return
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "Kedar_${myPeerID.take(8)}"
            serviceType = SERVICE_TYPE_KEDAR
            port = localPort
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                setAttribute("peer_id", myPeerID)
                val nostrPub = runCatching { com.bitchat.android.nostr.NostrIdentityBridge.getCurrentNostrIdentity(context)?.publicKeyHex }.getOrNull()
                if (!nostrPub.isNullOrBlank()) {
                    setAttribute("nostr_pubkey", nostrPub)
                }
            }
        }

        registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "Wi-Fi LAN mDNS Service registered: ${info.serviceName} on port ${info.port}")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Wi-Fi LAN mDNS Registration failed: $errorCode")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.d(TAG, "Wi-Fi LAN mDNS Service unregistered")
            }
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) { }
        }

        try {
            nsd.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener)
        } catch (e: Exception) {
            Log.e(TAG, "Error registering NSD service: ${e.message}")
        }
    }

    private fun unregisterNsdService() {
        registrationListener?.let {
            try { nsdManager?.unregisterService(it) } catch (_: Exception) { }
            registrationListener = null
        }
    }

    private fun startNsdDiscovery() {
        val nsd = nsdManager ?: return
        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.i(TAG, "Wi-Fi LAN mDNS Discovery started for $regType")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                Log.d(TAG, "Wi-Fi LAN Service found: ${service.serviceName}")
                if (service.serviceName.contains(myPeerID.take(8))) return // Ignore ourself

                try {
                    nsd.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                            Log.w(TAG, "Resolve failed for ${serviceInfo.serviceName}: $errorCode")
                        }

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            val host = serviceInfo.host ?: return
                            val port = serviceInfo.port
                            var peerId = ""
                            var nick: String? = null
                            var nostrPub: String? = null

                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                peerId = serviceInfo.attributes["peer_id"]?.let { String(it) } ?: ""
                                nick = serviceInfo.attributes["nickname"]?.let { String(it) }
                                nostrPub = serviceInfo.attributes["nostr_pubkey"]?.let { String(it) }?.trim()?.lowercase()
                            }
                            if (peerId.isBlank() && serviceInfo.serviceName.startsWith("Kedar_")) {
                                peerId = serviceInfo.serviceName.removePrefix("Kedar_")
                            }

                            if (peerId.isNotBlank()) {
                                val clean = peerId.trim().lowercase()
                                val endpoint = PeerEndpoint(clean, host, port, serviceInfo.serviceName, nick)
                                discoveredPeers[clean] = endpoint
                                discoveredPeers[clean.take(16)] = endpoint
                                if (!nostrPub.isNullOrBlank()) {
                                    discoveredPeers[nostrPub] = endpoint
                                    discoveredPeers[nostrPub.take(16)] = endpoint
                                    com.bitchat.android.favorites.FavoritesPersistenceService.shared.updateNostrPublicKeyForPeerID(clean, nostrPub)
                                }
                                nick?.let { com.bitchat.android.nostr.GeohashAliasRegistry.putNickname(clean, it) }
                                Log.i(TAG, "Discovered Wi-Fi LAN Peer: $clean at ${host.hostAddress}:$port ($nick)")
                            }
                        }
                    })
                } catch (e: Exception) {
                    Log.w(TAG, "Error resolving NSD service: ${e.message}")
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                Log.d(TAG, "Wi-Fi LAN Service lost: ${service.serviceName}")
                discoveredPeers.entries.removeIf { it.value.serviceName == service.serviceName }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "Wi-Fi LAN Discovery stopped for $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Wi-Fi LAN Discovery start failed: $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { }
        }

        try {
            nsd.discoverServices(SERVICE_TYPE_KEDAR, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Log.e(TAG, "Error starting NSD discovery: ${e.message}")
        }
    }

    private fun stopNsdDiscovery() {
        discoveryListener?.let {
            try { nsdManager?.stopServiceDiscovery(it) } catch (_: Exception) { }
            discoveryListener = null
        }
    }

    private var udpSocket: java.net.DatagramSocket? = null
    private val UDP_PORT = 44220

    private fun startUdpBeaconAndListener() {
        scope.launch(Dispatchers.IO) {
            try {
                val s = java.net.DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(java.net.InetSocketAddress(UDP_PORT))
                }
                udpSocket = s
                Log.i(TAG, "Wi-Fi LAN UDP Beacon Listener bound on port $UDP_PORT")

                // Launch sender
                launch {
                    while (isRunning.get() && !s.isClosed) {
                        try {
                            sendUdpBeacon(s)
                        } catch (e: Exception) {
                            Log.w(TAG, "Error sending UDP beacon: ${e.message}")
                        }
                        delay(3000)
                    }
                }

                // Launch receiver
                val buffer = ByteArray(2048)
                while (isRunning.get() && !s.isClosed) {
                    try {
                        val packet = java.net.DatagramPacket(buffer, buffer.size)
                        s.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        handleUdpBeacon(text, packet.address)
                    } catch (e: Exception) {
                        if (!isRunning.get()) break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start UDP beacon listener on port $UDP_PORT: ${e.message}")
            }
        }
    }

    private fun sendUdpBeacon(socket: java.net.DatagramSocket) {
        val nostrPub = runCatching { com.bitchat.android.nostr.NostrIdentityBridge.getCurrentNostrIdentity(context)?.publicKeyHex }.getOrNull() ?: ""
        val nick = AppStateStore.nickname.value
        val json = org.json.JSONObject().apply {
            put("cmd", "BEACON")
            put("peer_id", myPeerID)
            put("nostr_pubkey", nostrPub)
            put("nick", nick)
            put("port", localPort)
        }.toString()

        val bytes = json.toByteArray(Charsets.UTF_8)
        val broadcastAddresses = listOf(
            InetAddress.getByName("255.255.255.255"),
            InetAddress.getByName("192.168.1.255")
        )
        for (addr in broadcastAddresses) {
            try {
                val packet = java.net.DatagramPacket(bytes, bytes.size, addr, UDP_PORT)
                socket.send(packet)
            } catch (_: Exception) { }
        }
    }

    private fun handleUdpBeacon(jsonStr: String, fromAddr: InetAddress) {
        try {
            val json = org.json.JSONObject(jsonStr)
            if (json.optString("cmd") != "BEACON") return
            val peerId = json.optString("peer_id").trim().lowercase()
            if (peerId.isBlank() || peerId == myPeerID.lowercase() || peerId == myPeerID.take(16).lowercase()) return

            val nostrPub = json.optString("nostr_pubkey").trim().lowercase()
            val nick = json.optString("nick").takeIf { it.isNotBlank() }
            val port = json.optInt("port", DEFAULT_PORT)

            val endpoint = PeerEndpoint(peerId, fromAddr, port, "Kedar_${peerId.take(8)}", nick)
            discoveredPeers[peerId] = endpoint
            discoveredPeers[peerId.take(16)] = endpoint
            if (nostrPub.isNotBlank()) {
                discoveredPeers[nostrPub] = endpoint
                discoveredPeers[nostrPub.take(16)] = endpoint
                com.bitchat.android.favorites.FavoritesPersistenceService.shared.updateNostrPublicKeyForPeerID(peerId, nostrPub)
                com.bitchat.android.favorites.FavoritesPersistenceService.shared.updateNostrPublicKeyForPeerID(peerId.take(16), nostrPub)
                com.bitchat.android.nostr.GeohashAliasRegistry.put(peerId, nostrPub)
                com.bitchat.android.nostr.GeohashAliasRegistry.put(peerId.take(16), nostrPub)
            }
            nick?.let {
                com.bitchat.android.nostr.GeohashAliasRegistry.putNickname(peerId, it)
                if (nostrPub.isNotBlank()) com.bitchat.android.nostr.GeohashAliasRegistry.putNickname(nostrPub, it)
            }
        } catch (_: Exception) { }
    }

    fun sendPrivateMessage(content: String, toPeerID: String, recipientNickname: String?, messageID: String): Boolean {
        val clean = toPeerID.removePrefix("contact_").removePrefix("nostr_").trim().lowercase()
        val canonical = ContactDirectory.canonicalConversationId(toPeerID).removePrefix("contact_")
        val mappedBle = com.bitchat.android.favorites.FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(clean)
            ?: com.bitchat.android.favorites.FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(toPeerID)
        val mappedNostr = com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(clean)
            ?: com.bitchat.android.favorites.FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(toPeerID)
        val res = ContactDirectory.resolve(toPeerID)

        val keysToCheck = listOfNotNull(
            clean,
            clean.take(16),
            canonical,
            canonical.take(16),
            mappedBle?.lowercase(),
            mappedBle?.take(16)?.lowercase(),
            mappedNostr?.lowercase(),
            mappedNostr?.take(16)?.lowercase(),
            res.meshPeerID?.lowercase(),
            res.meshPeerID?.take(16)?.lowercase(),
            res.noiseKeyHex?.lowercase(),
            res.noiseKeyHex?.take(16)?.lowercase()
        ).distinct()

        val endpoint = keysToCheck.firstNotNullOfOrNull { discoveredPeers[it] }
            ?: return false

        try {
            val pm = PrivateMessagePacket(messageID = messageID, content = content)
            val tlv = pm.encode() ?: return false
            val payload = ByteArray(1 + tlv.size)
            payload[0] = NoisePayloadType.PRIVATE_MESSAGE.value.toByte()
            System.arraycopy(tlv, 0, payload, 1, tlv.size)

            val senderBytes = MeshPacketUtils.hexStringToByteArray(myPeerID.take(16))
            val recipientBytes = MeshPacketUtils.hexStringToByteArray(clean.take(16))

            val packet = BitchatPacket(
                version = 1u,
                type = MessageType.NOISE_ENCRYPTED.value,
                senderID = senderBytes,
                recipientID = recipientBytes,
                timestamp = System.currentTimeMillis().toULong(),
                payload = payload,
                signature = null,
                ttl = 3u
            )

            val data = packet.toBinaryData() ?: return false
            val future = scope.async(Dispatchers.IO) {
                try {
                    val socket = getOrCreateSocket(endpoint) ?: return@async false
                    val out = DataOutputStream(socket.getOutputStream())
                    out.writeInt(data.size)
                    out.write(data)
                    out.flush()
                    Log.i(TAG, "Successfully sent PM ${messageID.take(8)} to LAN peer ${endpoint.peerID} (${endpoint.host.hostAddress}:${endpoint.port})")
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "Error sending packet over LAN socket: ${e.message}")
                    activeClientSockets.remove("${endpoint.host.hostAddress}:${endpoint.port}")
                    discoveredPeers.remove(clean)
                    false
                }
            }

            return runBlocking {
                try {
                    withTimeout(2000) { future.await() }
                } catch (e: Exception) {
                    Log.w(TAG, "LAN send timed out for ${endpoint.peerID}: ${e.message}")
                    activeClientSockets.remove("${endpoint.host.hostAddress}:${endpoint.port}")
                    discoveredPeers.remove(clean)
                    false
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send private message over LAN: ${e.message}")
            return false
        }
    }

    private fun getOrCreateSocket(endpoint: PeerEndpoint): Socket? {
        val key = "${endpoint.host.hostAddress}:${endpoint.port}"
        return try {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.soTimeout = 5000
            socket.connect(java.net.InetSocketAddress(endpoint.host, endpoint.port), 1500)
            socket
        } catch (e: Exception) {
            Log.w(TAG, "Failed to connect to LAN peer at $key: ${e.message}")
            discoveredPeers.remove(endpoint.peerID)
            discoveredPeers.remove(endpoint.peerID.take(16))
            null
        }
    }

    private fun sendPacketToEndpoint(endpoint: PeerEndpoint, packet: BitchatPacket) {
        scope.launch(Dispatchers.IO) {
            try {
                val data = packet.toBinaryData() ?: return@launch
                val socket = getOrCreateSocket(endpoint) ?: return@launch
                val out = DataOutputStream(socket.getOutputStream())
                out.writeInt(data.size)
                out.write(data)
                out.flush()
                Log.i(TAG, "Successfully sent ${data.size} bytes to LAN peer ${endpoint.peerID} at ${endpoint.host.hostAddress}:${endpoint.port}")
            } catch (e: Exception) {
                Log.w(TAG, "Error sending packet over LAN socket: ${e.message}")
                activeClientSockets.remove("${endpoint.host.hostAddress}:${endpoint.port}")
                discoveredPeers.remove(endpoint.peerID)
            }
        }
    }

    // TransportBridgeService.TransportLayer implementation
    override fun send(packet: RoutedPacket) {
        val binary = packet.packet.toBinaryData() ?: return
        for (endpoint in discoveredPeers.values) {
            scope.launch {
                try {
                    val socket = getOrCreateSocket(endpoint) ?: return@launch
                    val out = DataOutputStream(socket.getOutputStream())
                    out.writeInt(binary.size)
                    out.write(binary)
                    out.flush()
                } catch (_: Exception) { }
            }
        }
    }

    override suspend fun sendAndReport(packet: RoutedPacket): Boolean {
        send(packet)
        return discoveredPeers.isNotEmpty()
    }

    override fun sendToPeer(peerID: String, packet: BitchatPacket) {
        val clean = peerID.removePrefix("contact_").removePrefix("nostr_").trim().lowercase()
        val endpoint = discoveredPeers[clean] ?: discoveredPeers[clean.take(16)] ?: return
        sendPacketToEndpoint(endpoint, packet)
    }
}
