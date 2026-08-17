package com.bitchat.android.net

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Looper
import android.util.Log
import com.bitchat.android.crypto.EncryptionService
import com.bitchat.android.favorites.FavoritesPersistenceService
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
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wi-Fi Direct (Wi-Fi P2P) direct device-to-device transport layer.
 * Enables high-speed direct communication when devices are in physical proximity
 * without requiring any local Wi-Fi router or internet access (Tier 2.5).
 */
@SuppressLint("MissingPermission")
class WifiDirectMeshService private constructor(private val context: Context) : TransportBridgeService.TransportLayer {

    companion object {
        private const val TAG = "WifiDirectMesh"
        private const val SERVICE_TYPE_KEDAR = "_kedarhill._tcp"
        private const val DEFAULT_P2P_PORT = 44222

        @Volatile
        private var instance: WifiDirectMeshService? = null

        fun getInstance(context: Context): WifiDirectMeshService {
            return instance ?: synchronized(this) {
                instance ?: WifiDirectMeshService(context.applicationContext).also { instance = it }
            }
        }
    }

    private val isRunning = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val wifiP2pManager: WifiP2pManager? =
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null

    private var serverSocket: ServerSocket? = null
    private var localPort: Int = DEFAULT_P2P_PORT

    data class P2pEndpoint(
        val peerID: String,
        val deviceAddress: String,
        val host: InetAddress?,
        val port: Int,
        val nickname: String? = null,
        val email: String? = null,
        val lastSeen: Long = System.currentTimeMillis()
    )

    private val discoveredPeers = ConcurrentHashMap<String, P2pEndpoint>()
    private val activeSockets = ConcurrentHashMap<String, Socket>()

    private var currentGroup: WifiP2pGroup? = null
    private var isGroupOwner = false
    private var groupOwnerAddress: InetAddress? = null

    private var serviceRequest: WifiP2pDnsSdServiceRequest? = null

    val myPeerID: String by lazy {
        try {
            EncryptionService(context).getIdentityFingerprint().take(16)
        } catch (_: Exception) {
            "p2p_${android.os.Process.myPid()}"
        }
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    val enabled = (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED)
                    Log.i(TAG, "Wi-Fi P2P state changed: ${if (enabled) "ENABLED" else "DISABLED"}")
                    if (enabled) {
                        setupServiceDiscovery()
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val networkInfo = intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                    if (networkInfo?.isConnected == true) {
                        requestConnectionInfo()
                    } else {
                        onDisconnected()
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    val manager = wifiP2pManager
                    val ch = channel
                    if (manager != null && ch != null) {
                        manager.requestPeers(ch) { peers ->
                            for (device in peers.deviceList) {
                                Log.i(TAG, "Wi-Fi P2P Device in radio range: ${device.deviceName} (${device.deviceAddress}) status=${device.status}")
                            }
                            manager.discoverServices(ch, null)
                        }
                    }
                }
            }
        }
    }

    fun start() {
        if (!isRunning.compareAndSet(false, true)) return
        Log.i(TAG, "Starting Wi-Fi Direct (P2P) Mesh Service...")

        TransportBridgeService.register("WIFI_DIRECT", this)

        val manager = wifiP2pManager ?: run {
            Log.w(TAG, "WifiP2pManager not supported on this device")
            return
        }

        channel = manager.initialize(context, Looper.getMainLooper()) {
            Log.w(TAG, "Wi-Fi P2P Channel disconnected")
        }

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        try {
            context.registerReceiver(p2pReceiver, filter)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register P2P receiver: ${e.message}")
        }

        initTcpServer()
        setupServiceDiscovery()
        startDiscoveryLoop()
    }

    private fun startDiscoveryLoop() {
        scope.launch(Dispatchers.IO) {
            while (isRunning.get()) {
                // If already connected in a P2P group or sockets active, skip scan to preserve battery
                if (currentGroup == null && activeSockets.isEmpty()) {
                    try {
                        val manager = wifiP2pManager
                        val ch = channel
                        if (manager != null && ch != null) {
                            manager.discoverPeers(ch, null)
                            delay(2000)
                            manager.discoverServices(ch, null)
                        }
                    } catch (_: Exception) { }
                }
                delay(120_000L) // 120 seconds idle polling interval
            }
        }
    }

    /**
     * Fast on-demand 3-second burst scan triggered when opening chat or sending a message.
     */
    fun triggerOnDemandScan() {
        scope.launch(Dispatchers.IO) {
            try {
                val manager = wifiP2pManager ?: return@launch
                var ch = channel
                if (ch == null) {
                    ch = manager.initialize(context, Looper.getMainLooper(), null)
                    channel = ch
                    setupServiceDiscovery()
                }
                if (ch != null) {
                    Log.i(TAG, "Triggering fast on-demand Wi-Fi Direct burst scan...")
                    manager.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            manager.discoverServices(ch, null)
                        }
                        override fun onFailure(reason: Int) {
                            manager.discoverServices(ch, null)
                        }
                    })
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error triggering on-demand Wi-Fi Direct scan: ${e.message}")
            }
        }
    }

    fun stop() {
        if (!isRunning.compareAndSet(true, false)) return
        Log.i(TAG, "Stopping Wi-Fi Direct (P2P) Mesh Service...")

        TransportBridgeService.unregister("WIFI_DIRECT")
        try {
            context.unregisterReceiver(p2pReceiver)
        } catch (_: Exception) { }

        stopTcpServer()
        activeSockets.values.forEach { runCatching { it.close() } }
        activeSockets.clear()
        discoveredPeers.clear()
        scope.cancel()
    }

    fun hasPeer(peerID: String): Boolean {
        val clean = peerID.removePrefix("contact_").removePrefix("nostr_").trim().lowercase()
        val mappedBle = FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(clean)
            ?: FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(peerID)
        val mappedNostr = FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(clean)
            ?: FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(peerID)

        val res = discoveredPeers.containsKey(clean)
            || discoveredPeers.containsKey(clean.take(16))
            || (mappedBle != null && (discoveredPeers.containsKey(mappedBle.lowercase()) || discoveredPeers.containsKey(mappedBle.take(16).lowercase())))
            || (mappedNostr != null && (discoveredPeers.containsKey(mappedNostr.lowercase()) || discoveredPeers.containsKey(mappedNostr.take(16).lowercase())))

        Log.i(TAG, "hasPeer('$clean' / mappedBle='$mappedBle') -> $res. DiscoveredPeers keys: ${discoveredPeers.keys}")
        return res
    }

    fun getDiscoveredPeers(): List<P2pEndpoint> = discoveredPeers.values.toList()

    private fun initTcpServer(): Boolean {
        return try {
            val srv = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DEFAULT_P2P_PORT))
                }
            } catch (_: Exception) {
                ServerSocket(0).apply { reuseAddress = true }
            }
            serverSocket = srv
            localPort = srv.localPort
            Log.i(TAG, "Wi-Fi Direct TCP Server listening on port $localPort")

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
            Log.e(TAG, "Failed to start Wi-Fi Direct TCP server: ${e.message}")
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
        val hostKey = "${socket.inetAddress.hostAddress}:$DEFAULT_P2P_PORT"
        activeSockets[hostKey] = socket
        scope.launch(Dispatchers.IO) {
            try {
                val input = DataInputStream(socket.getInputStream())
                while (isRunning.get() && socket.isConnected && !socket.isClosed) {
                    val length = input.readInt()
                    if (length <= 0 || length > 1_000_000) break
                    val data = ByteArray(length)
                    input.readFully(data)

                    val packet = BitchatPacket.fromBinaryData(data)
                    if (packet != null) {
                        onPacketReceived(packet, socket.inetAddress, socket)
                    }
                }
            } catch (_: Exception) {
            } finally {
                activeSockets.remove(hostKey)
                runCatching { socket.close() }
            }
        }
    }

    private fun onPacketReceived(packet: BitchatPacket, fromHost: InetAddress, socket: Socket? = null) {
        val senderHex = packet.senderID.joinToString("") { "%02x".format(it) }.lowercase()
        Log.i(TAG, "Wi-Fi Direct received packet type=${packet.type} size=${packet.payload.size} from $senderHex ($fromHost)")

        val endpoint = P2pEndpoint(
            peerID = senderHex,
            deviceAddress = "",
            host = fromHost,
            port = localPort
        )
        discoveredPeers[senderHex] = endpoint
        discoveredPeers[senderHex.take(16)] = endpoint

        if (socket != null && socket.isConnected && !socket.isClosed) {
            activeSockets[senderHex] = socket
            activeSockets[senderHex.take(16)] = socket
        }

        val mappedNostr = FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(senderHex)
            ?: FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(senderHex.take(16))
        if (mappedNostr != null) {
            val np = mappedNostr.trim().lowercase()
            discoveredPeers[np] = endpoint
            discoveredPeers[np.take(16)] = endpoint
            if (socket != null && socket.isConnected && !socket.isClosed) {
                activeSockets[np] = socket
                activeSockets[np.take(16)] = socket
            }
        }

        try {
            val noisePayload = NoisePayload.decode(packet.payload) ?: return
            if (noisePayload.type == NoisePayloadType.PRIVATE_MESSAGE) {
                val pm = PrivateMessagePacket.decode(noisePayload.data) ?: return
                val convID = ContactDirectory.canonicalConversationId(senderHex)

                val knownEmail = FavoritesPersistenceService.shared.findNicknameForNostrPubkey(senderHex)
                val senderDisplay = knownEmail
                    ?: FavoritesPersistenceService.shared.getFavoriteStatus(senderHex)?.peerNickname
                    ?: FavoritesPersistenceService.shared.getFavoriteStatus(convID)?.peerNickname
                    ?: "P2P_Peer_$senderHex"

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
            Log.w(TAG, "Error decoding Wi-Fi Direct packet: ${e.message}")
        }
    }

    private fun setupServiceDiscovery() {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return

        val nostrPub = runCatching { com.bitchat.android.nostr.NostrIdentityBridge.getCurrentNostrIdentity(context)?.publicKeyHex }.getOrNull() ?: ""
        val txtRecord = mutableMapOf(
            "peer_id" to myPeerID,
            "nickname" to AppStateStore.nickname.value,
            "port" to localPort.toString(),
            "nostr_pubkey" to nostrPub
        )

        val serviceInfo = WifiP2pDnsSdServiceInfo.newInstance(
            "Kedar_${myPeerID.take(8)}",
            SERVICE_TYPE_KEDAR,
            txtRecord
        )

        manager.clearLocalServices(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                manager.addLocalService(ch, serviceInfo, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        Log.i(TAG, "Wi-Fi Direct DNS-SD Local Service added successfully")
                    }
                    override fun onFailure(reason: Int) {
                        Log.w(TAG, "Failed to add Wi-Fi Direct local service: $reason")
                    }
                })
            }
            override fun onFailure(reason: Int) {
                manager.addLocalService(ch, serviceInfo, null)
            }
        })

        manager.setDnsSdResponseListeners(
            ch,
            { instanceName, registrationType, srcDevice ->
                Log.i(TAG, "Discovered Wi-Fi Direct service: $instanceName ($registrationType) on ${srcDevice.deviceAddress}")
            },
            { fullDomainName, txtRecordMap, srcDevice ->
                val peerID = txtRecordMap["peer_id"] ?: return@setDnsSdResponseListeners
                val nick = txtRecordMap["nickname"]
                val nostrPub = txtRecordMap["nostr_pubkey"]
                val portStr = txtRecordMap["port"]?.toIntOrNull() ?: DEFAULT_P2P_PORT

                val endpoint = P2pEndpoint(
                    peerID = peerID,
                    deviceAddress = srcDevice.deviceAddress,
                    host = null,
                    port = portStr,
                    nickname = nick
                )
                val clean = peerID.trim().lowercase()
                discoveredPeers[clean] = endpoint
                discoveredPeers[clean.take(16)] = endpoint
                if (!nostrPub.isNullOrBlank()) {
                    val np = nostrPub.trim().lowercase()
                    discoveredPeers[np] = endpoint
                    discoveredPeers[np.take(16)] = endpoint
                    FavoritesPersistenceService.shared.updateNostrPublicKeyForPeerID(clean, np)
                    FavoritesPersistenceService.shared.updateNostrPublicKeyForPeerID(clean.take(16), np)
                }
                nick?.let {
                    com.bitchat.android.nostr.GeohashAliasRegistry.putNickname(clean, it)
                }
                Log.i(TAG, "Registered Wi-Fi Direct peer: $clean (${srcDevice.deviceName} / ${srcDevice.deviceAddress})")

                // Auto-initiate P2P connection to form group
                if (currentGroup == null && !isGroupOwner) {
                    val config = WifiP2pConfig().apply {
                        deviceAddress = srcDevice.deviceAddress
                    }
                    manager.connect(ch, config, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            Log.i(TAG, "Wi-Fi Direct P2P connection initiated to ${srcDevice.deviceAddress}")
                        }
                        override fun onFailure(reason: Int) {
                            Log.w(TAG, "Wi-Fi Direct P2P connection failed: $reason")
                        }
                    })
                }
            }
        )

        serviceRequest = WifiP2pDnsSdServiceRequest.newInstance()
        manager.clearServiceRequests(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                manager.addServiceRequest(ch, serviceRequest, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        manager.discoverServices(ch, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                Log.i(TAG, "Wi-Fi Direct service discovery initiated")
                            }
                            override fun onFailure(reason: Int) {
                                Log.w(TAG, "discoverServices failed: $reason")
                            }
                        })
                    }
                    override fun onFailure(reason: Int) {
                        Log.w(TAG, "addServiceRequest failed: $reason")
                    }
                })
            }
            override fun onFailure(reason: Int) {
                manager.addServiceRequest(ch, serviceRequest, null)
            }
        })

        // Also trigger radio peer scan
        manager.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i(TAG, "Wi-Fi Direct discoverPeers initiated")
            }
            override fun onFailure(reason: Int) { }
        })
    }

    private fun requestConnectionInfo() {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return

        manager.requestConnectionInfo(ch) { info ->
            if (info == null) return@requestConnectionInfo
            isGroupOwner = info.isGroupOwner
            groupOwnerAddress = info.groupOwnerAddress

            Log.i(TAG, "Wi-Fi Direct Connection formed: isGO=$isGroupOwner GO=${groupOwnerAddress?.hostAddress}")

            if (!isGroupOwner && groupOwnerAddress != null) {
                // Connect client socket to Group Owner
                scope.launch(Dispatchers.IO) {
                    try {
                        val socket = Socket()
                        socket.tcpNoDelay = true
                        socket.connect(InetSocketAddress(groupOwnerAddress, DEFAULT_P2P_PORT), 3000)
                        val key = "${groupOwnerAddress!!.hostAddress}:$DEFAULT_P2P_PORT"
                        activeSockets[key] = socket
                        handleIncomingConnection(socket)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to connect to Wi-Fi Direct GO socket: ${e.message}")
                    }
                }
            }
        }
    }

    private fun onDisconnected() {
        Log.i(TAG, "Wi-Fi Direct P2P disconnected")
        currentGroup = null
        isGroupOwner = false
        groupOwnerAddress = null
        activeSockets.values.forEach { runCatching { it.close() } }
        activeSockets.clear()
    }

    fun sendPrivateMessage(content: String, toPeerID: String, recipientNickname: String?, messageID: String): Boolean {
        val clean = toPeerID.removePrefix("contact_").removePrefix("nostr_").trim().lowercase()
        val mappedBle = FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(clean)
            ?: FavoritesPersistenceService.shared.findPeerIDForNostrPubkey(toPeerID)
        val mappedNostr = FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(clean)
            ?: FavoritesPersistenceService.shared.findNostrPubkeyForPeerID(toPeerID)

        val endpoint = discoveredPeers[clean]
            ?: discoveredPeers[clean.take(16)]
            ?: (mappedBle?.let { discoveredPeers[it.lowercase()] ?: discoveredPeers[it.take(16).lowercase()] })
            ?: (mappedNostr?.let { discoveredPeers[it.lowercase()] ?: discoveredPeers[it.take(16).lowercase()] })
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
            var targetHost = endpoint.host ?: groupOwnerAddress
            if (targetHost == null) {
                Log.i(TAG, "Waiting for Wi-Fi Direct group IP assignment...")
                for (i in 0 until 15) {
                    Thread.sleep(200)
                    targetHost = endpoint.host ?: groupOwnerAddress
                    if (targetHost != null) break
                }
            }
            if (targetHost == null) {
                Log.w(TAG, "Wi-Fi Direct send failed: No IP address for peer ${endpoint.peerID}")
                return false
            }

            val future = scope.async(Dispatchers.IO) {
                try {
                    val socket = getOrCreateSocket(targetHost, endpoint.port, endpoint.peerID) ?: return@async false
                    val out = DataOutputStream(socket.getOutputStream())
                    out.writeInt(data.size)
                    out.write(data)
                    out.flush()
                    Log.i(TAG, "Successfully sent PM ${messageID.take(8)} over Wi-Fi Direct to ${endpoint.peerID}")
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "Error sending over Wi-Fi Direct socket: ${e.message}")
                    false
                }
            }

            return runBlocking {
                try {
                    withTimeout(2000) { future.await() }
                } catch (e: Exception) {
                    Log.w(TAG, "Wi-Fi Direct send timed out: ${e.message}")
                    false
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send private message over Wi-Fi Direct: ${e.message}")
            return false
        }
    }

    private fun getOrCreateSocket(host: InetAddress, port: Int, peerID: String? = null): Socket? {
        if (peerID != null) {
            val s = activeSockets[peerID] ?: activeSockets[peerID.take(16)]
            if (s != null && s.isConnected && !s.isClosed && !s.isOutputShutdown) {
                return s
            }
        }
        val key = "${host.hostAddress}:$port"
        val existing = activeSockets[key]
        if (existing != null && existing.isConnected && !existing.isClosed && !existing.isOutputShutdown) {
            return existing
        }

        return try {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.soTimeout = 5000
            socket.connect(InetSocketAddress(host, port), 2000)
            activeSockets[key] = socket
            if (peerID != null) activeSockets[peerID] = socket
            socket
        } catch (e: Exception) {
            Log.w(TAG, "Failed to connect to Wi-Fi Direct peer at $key: ${e.message}")
            activeSockets.remove(key)
            if (peerID != null) activeSockets.remove(peerID)
            null
        }
    }

    override fun send(packet: RoutedPacket) {
        val binary = packet.packet.toBinaryData() ?: return
        for (endpoint in discoveredPeers.values) {
            val host = endpoint.host ?: groupOwnerAddress ?: continue
            scope.launch(Dispatchers.IO) {
                try {
                    val socket = getOrCreateSocket(host, endpoint.port) ?: return@launch
                    val out = DataOutputStream(socket.getOutputStream())
                    out.writeInt(binary.size)
                    out.write(binary)
                    out.flush()
                } catch (_: Exception) { }
            }
        }
    }
}
