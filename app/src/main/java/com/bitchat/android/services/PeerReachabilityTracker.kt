package com.bitchat.android.services

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.util.Log
import com.bitchat.android.identity.PeerIdentityStore
import com.bitchat.android.net.WifiDirectMeshService
import com.bitchat.android.net.WifiLanMeshService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Status layer: maintains pre-computed reachability maps per transport using
 * independent, differently timed status check loops.
 */
class PeerReachabilityTracker private constructor(private val context: Context) {

    enum class Transport {
        BLE,
        WIFI_LAN,
        WIFI_DIRECT,
        NOSTR
    }

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var bleJob: Job? = null
    private var lanJob: Job? = null
    private var p2pJob: Job? = null
    private var nostrJob: Job? = null

    private val _reachability = MutableStateFlow<Map<String, Set<Transport>>>(emptyMap())
    val reachability: StateFlow<Map<String, Set<Transport>>> = _reachability.asStateFlow()

    // Internal tracker map: peer canonical/mesh ID -> active transports
    private val peerTransports = ConcurrentHashMap<String, MutableSet<Transport>>()

    companion object {
        private const val TAG = "PeerReachabilityTracker"

        private const val BLE_INTERVAL_MS = 15_000L
        private const val LAN_INTERVAL_MS = 45_000L
        private const val P2P_INTERVAL_MS = 90_000L
        private const val NOSTR_INTERVAL_MS = 180_000L

        @Volatile
        private var instance: PeerReachabilityTracker? = null

        fun getInstance(context: Context): PeerReachabilityTracker {
            return instance ?: synchronized(this) {
                instance ?: PeerReachabilityTracker(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }

    fun start() {
        if (bleJob?.isActive == true) return
        Log.i(TAG, "Starting PeerReachabilityTracker loops...")

        startBleLoop()
        startLanLoop()
        startP2pLoop()
        startNostrLoop()
    }

    fun stop() {
        Log.i(TAG, "Stopping PeerReachabilityTracker loops...")
        bleJob?.cancel()
        lanJob?.cancel()
        p2pJob?.cancel()
        nostrJob?.cancel()
        peerTransports.clear()
        _reachability.value = emptyMap()
    }

    fun getReachableTransports(peerID: String): Set<Transport> {
        val record = PeerIdentityStore.resolve(peerID)
        val keys = (listOf(peerID.removePrefix("contact_").removePrefix("nostr_").trim().lowercase()) + record.allPossibleKeys()).distinct()
        val result = mutableSetOf<Transport>()
        for (k in keys) {
            peerTransports[k]?.let { result.addAll(it) }
        }
        return result
    }

    fun isTransportReachable(peerID: String, transport: Transport): Boolean {
        return transport in getReachableTransports(peerID)
    }

    private fun updateTransportStatus(peerKey: String, transport: Transport, isAvailable: Boolean) {
        val currentSet = peerTransports.computeIfAbsent(peerKey) { ConcurrentHashMap.newKeySet() }
        val changed = if (isAvailable) {
            currentSet.add(transport)
        } else {
            currentSet.remove(transport)
        }
        if (changed) {
            publishSnapshot()
        }
    }

    private fun publishSnapshot() {
        val snapshot = peerTransports.mapValues { it.value.toSet() }
        _reachability.value = snapshot
        AppStateStore.setReachabilitySnapshot(snapshot)
    }

    private fun startBleLoop() {
        bleJob = scope.launch {
            while (isActive) {
                try {
                    val btEnabled = BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
                    val activePeers = AppStateStore.peers.value
                    
                    if (btEnabled) {
                        for (pid in activePeers) {
                            val record = PeerIdentityStore.resolve(pid)
                            for (key in record.allPossibleKeys()) {
                                updateTransportStatus(key, Transport.BLE, true)
                            }
                        }
                    } else {
                        // Clear BLE for all if BT is OFF
                        peerTransports.values.forEach { it.remove(Transport.BLE) }
                        publishSnapshot()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error in BLE reachability check: ${e.message}")
                }
                delay(BLE_INTERVAL_MS)
            }
        }
    }

    private fun startLanLoop() {
        lanJob = scope.launch {
            while (isActive) {
                try {
                    val lanService = WifiLanMeshService.getInstance(context)
                    val discovered = lanService.getDiscoveredPeers()
                    
                    for (endpoint in discovered) {
                        val record = PeerIdentityStore.resolve(endpoint.peerID)
                        for (key in record.allPossibleKeys()) {
                            updateTransportStatus(key, Transport.WIFI_LAN, true)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error in LAN reachability check: ${e.message}")
                }
                delay(LAN_INTERVAL_MS)
            }
        }
    }

    private fun startP2pLoop() {
        p2pJob = scope.launch {
            while (isActive) {
                try {
                    val p2pService = WifiDirectMeshService.getInstance(context)
                    val discovered = p2pService.getDiscoveredPeers()
                    
                    for (endpoint in discovered) {
                        val record = PeerIdentityStore.resolve(endpoint.peerID)
                        for (key in record.allPossibleKeys()) {
                            updateTransportStatus(key, Transport.WIFI_DIRECT, true)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error in P2P reachability check: ${e.message}")
                }
                delay(P2P_INTERVAL_MS)
            }
        }
    }

    private fun startNostrLoop() {
        nostrJob = scope.launch {
            while (isActive) {
                try {
                    // All peers with a valid 64-char Nostr pubkey are considered reachable via Nostr relays
                    for ((key, _) in peerTransports) {
                        val record = PeerIdentityStore.resolve(key)
                        if (!record.nostrPubkey.isNullOrBlank() && record.nostrPubkey.length == 64) {
                            updateTransportStatus(key, Transport.NOSTR, true)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error in Nostr reachability check: ${e.message}")
                }
                delay(NOSTR_INTERVAL_MS)
            }
        }
    }
}
