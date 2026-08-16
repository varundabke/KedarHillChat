package com.bitchat.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.identity.IdentityManager
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.net.ArtiTorManager
import com.bitchat.android.nostr.GeohashAliasRegistry
import com.bitchat.android.nostr.NostrIdentityBridge
import com.bitchat.android.nostr.NostrRelayManager
import com.bitchat.android.services.ContactIdentityResolver
import java.text.SimpleDateFormat
import java.util.*

data class PeerDebugData(
    val id: String,
    val gmail: String?,
    val nickname: String?,
    val meshPeerID: String?,
    val noiseKeyHex: String?,
    val nostrPubHex: String?,
    val nostrNpub: String?,
    val isMeshConnected: Boolean,
    val isDirect: Boolean,
    val isMutualFavorite: Boolean,
    val isVerified: Boolean,
    val lastUpdated: String?
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PeerDebugInfoSheet(
    viewModel: ChatViewModel,
    onOpenRegistration: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val dataManager = remember { DataManager(context) }
    val identityManager = remember { IdentityManager(context) }
    val secureStateManager = remember { SecureIdentityStateManager(context) }
    
    var currentMeshMode by remember { mutableStateOf(dataManager.getMeshDiscoveryMode()) }
    val myEmail by remember { derivedStateOf { identityManager.getSavedGoogleEmail() ?: "Not Registered" } }
    val myStaticKey = remember { secureStateManager.loadStaticKey() }
    val myNoisePubHex = remember(myStaticKey) {
        myStaticKey?.second?.let { ContactIdentityResolver.noiseKeyHex(it) } ?: "None"
    }
    val myPeerId = remember(myStaticKey) {
        myStaticKey?.second?.let { ContactIdentityResolver.peerIdForNoiseKey(it) } ?: "Unknown"
    }
    val myNostrIdentity = remember {
        try { NostrIdentityBridge.getCurrentNostrIdentity(context) } catch (_: Exception) { null }
    }
    val myNostrPubHex = remember(myNostrIdentity) {
        myNostrIdentity?.publicKeyHex ?: "None"
    }
    val myNostrNpub = remember(myNostrPubHex) {
        if (myNostrPubHex != "None") ContactIdentityResolver.npubFromHex(myNostrPubHex) ?: myNostrPubHex else "None"
    }

    val connectedPeers by viewModel.connectedPeers.collectAsStateWithLifecycle()
    val peerNicknames by viewModel.peerNicknames.collectAsStateWithLifecycle()
    val peerDirectMap by viewModel.peerDirect.collectAsStateWithLifecycle()
    val verifiedFingerprints by viewModel.verifiedFingerprints.collectAsStateWithLifecycle()
    val favoritePeers by viewModel.favoritePeers.collectAsStateWithLifecycle()
    val torStatus by remember { ArtiTorManager.getInstance() }.statusFlow.collectAsStateWithLifecycle()

    val relayStatuses by remember {
        NostrRelayManager.getInstance(context)
    }.relays.collectAsStateWithLifecycle()

    // Aggregate debug peer list
    val allPeersList = remember(connectedPeers, peerNicknames, favoritePeers, verifiedFingerprints) {
        val peersMap = mutableMapOf<String, PeerDebugData>()

        // 1. Process all saved relationships
        val favorites = try {
            FavoritesPersistenceService.shared.getAllRelationships()
        } catch (_: Exception) {
            emptyList()
        }

        for (fav in favorites) {
            val noiseHex = ContactIdentityResolver.noiseKeyHex(fav.peerNoisePublicKey)
            val peerId = ContactIdentityResolver.peerIdForNoiseKey(fav.peerNoisePublicKey)
            val nostrPub = fav.peerNostrPublicKey?.let { ContactIdentityResolver.nostrPubkeyHex(it) }
            val npub = nostrPub?.let { ContactIdentityResolver.npubFromHex(it) }

            val aliasEmail = GeohashAliasRegistry.getNickname(noiseHex)
                ?: GeohashAliasRegistry.getNickname(peerId)
                ?: (nostrPub?.let { GeohashAliasRegistry.getNickname(it) })
                ?: fav.peerNickname.takeIf { it.contains("@") }

            val isConn = connectedPeers.contains(peerId) || connectedPeers.contains(noiseHex)
            val isDirect = peerDirectMap[peerId] == true || peerDirectMap[noiseHex] == true
            val isVer = viewModel.isNoisePublicKeyVerified(fav.peerNoisePublicKey, verifiedFingerprints)

            peersMap[peerId] = PeerDebugData(
                id = "fav_$peerId",
                gmail = aliasEmail ?: fav.peerNickname.takeIf { it.contains("@") },
                nickname = fav.peerNickname.takeIf { !it.contains("@") && it.isNotBlank() },
                meshPeerID = peerId,
                noiseKeyHex = noiseHex,
                nostrPubHex = nostrPub,
                nostrNpub = npub,
                isMeshConnected = isConn,
                isDirect = isDirect,
                isMutualFavorite = fav.isMutual,
                isVerified = isVer,
                lastUpdated = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(fav.lastUpdated)
            )
        }

        // 2. Process all connected BLE Mesh peers
        for (peerId in connectedPeers) {
            if (!peersMap.containsKey(peerId)) {
                val peerInfo = try { viewModel.meshServiceFacade?.getPeerInfo(peerId) } catch (_: Exception) { null }
                val noiseKey = peerInfo?.noisePublicKey
                val noiseHex = noiseKey?.let { ContactIdentityResolver.noiseKeyHex(it) }
                val aliasEmail = GeohashAliasRegistry.getNickname(peerId)
                    ?: noiseHex?.let { GeohashAliasRegistry.getNickname(it) }
                val nostrPub = noiseHex?.let { GeohashAliasRegistry.get(it) }
                    ?: GeohashAliasRegistry.get(peerId)
                val npub = nostrPub?.let { ContactIdentityResolver.npubFromHex(it) }

                peersMap[peerId] = PeerDebugData(
                    id = "mesh_$peerId",
                    gmail = aliasEmail,
                    nickname = peerNicknames[peerId] ?: peerInfo?.nickname,
                    meshPeerID = peerId,
                    noiseKeyHex = noiseHex,
                    nostrPubHex = nostrPub,
                    nostrNpub = npub,
                    isMeshConnected = true,
                    isDirect = peerDirectMap[peerId] == true,
                    isMutualFavorite = false,
                    isVerified = noiseKey?.let { viewModel.isNoisePublicKeyVerified(it, verifiedFingerprints) } == true,
                    lastUpdated = "Live Connected"
                )
            }
        }

        peersMap.values.sortedWith(
            compareByDescending<PeerDebugData> { it.isMeshConnected }
                .thenByDescending { it.gmail != null }
                .thenBy { it.meshPeerID ?: "" }
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0F172A),
        dragHandle = { BottomSheetDefaults.DragHandle(color = Color(0xFF64748B)) }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Terminal,
                        contentDescription = null,
                        tint = Color(0xFF38BDF8),
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Debug & Peer Keys",
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        color = Color.White
                    )
                }

                Row {
                    // Copy Full Diagnostic Report
                    IconButton(onClick = {
                        val report = buildString {
                            appendLine("=== KEDAR HILL CHAT DEBUG REPORT ===")
                            appendLine("Generated: ${Date()}")
                            appendLine("Local Gmail: $myEmail")
                            appendLine("Local Peer ID: $myPeerId")
                            appendLine("Local Noise Key: $myNoisePubHex")
                            appendLine("Local Nostr Pubkey: $myNostrPubHex")
                            appendLine("Tor Status: ${torStatus.state}, Socks: ${ArtiTorManager.getInstance().currentSocksAddress()}")
                            appendLine("Relays: ${relayStatuses.joinToString(", ") { "${it.url} (connected=${it.isConnected})" }}")
                            appendLine("\n=== KNOWN PEERS (${allPeersList.size}) ===")
                            allPeersList.forEach { p ->
                                appendLine("--- Peer [${p.meshPeerID}] ---")
                                appendLine("  Gmail: ${p.gmail ?: "None"}")
                                appendLine("  Nickname: ${p.nickname ?: "None"}")
                                appendLine("  Noise Key: ${p.noiseKeyHex ?: "Unknown"}")
                                appendLine("  Nostr Key: ${p.nostrPubHex ?: "Unknown"}")
                                appendLine("  Mesh Connected: ${p.isMeshConnected} (Direct: ${p.isDirect})")
                                appendLine("  Verified: ${p.isVerified}, Mutual: ${p.isMutualFavorite}")
                            }
                        }
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Debug Report", report))
                        Toast.makeText(context, "Full Debug Report Copied to Clipboard!", Toast.LENGTH_SHORT).show()
                    }) {
                        Icon(imageVector = Icons.Default.ContentCopy, contentDescription = "Copy Report", tint = Color(0xFF38BDF8))
                    }

                    IconButton(onClick = onDismiss) {
                        Icon(imageVector = Icons.Default.Close, contentDescription = "Close", tint = Color.White)
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 32.dp)
            ) {
                // Section 1: Local Device Identity
                item {
                    Text(
                        text = "LOCAL DEVICE IDENTITY",
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = Color(0xFF94A3B8),
                        modifier = Modifier.padding(vertical = 6.dp)
                    )

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    DebugKeyRow(label = "Gmail ID (Google SSO)", value = myEmail, isHighlight = true, context = context)
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                                if (myEmail == "Not Registered") {
                                    Button(
                                        onClick = {
                                            onDismiss()
                                            onOpenRegistration()
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF38BDF8)),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        shape = RoundedCornerShape(8.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) {
                                        Text(
                                            text = "Sign in with Google",
                                            color = Color(0xFF0F172A),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                } else {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = Color(0xFF10B981).copy(alpha = 0.2f)
                                    ) {
                                        Text(
                                            text = "✓ GOOGLE SSO",
                                            color = Color(0xFF10B981),
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                            DebugKeyRow(label = "16-hex Peer ID", value = myPeerId, context = context)
                            DebugKeyRow(label = "Noise Public Key (32B)", value = myNoisePubHex, context = context)
                            DebugKeyRow(label = "Nostr Public Key (64B)", value = myNostrPubHex, context = context)
                            DebugKeyRow(label = "Nostr npub", value = myNostrNpub, context = context)
                            
                            HorizontalDivider(color = Color(0xFF334155), modifier = Modifier.padding(vertical = 8.dp))
                            
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(text = "Tor SOCKS:", fontSize = 12.sp, color = Color(0xFF94A3B8))
                                Text(
                                    text = if (torStatus.running) "Running (${torStatus.bootstrapPercent}%)" else "Off/Direct",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (torStatus.running) Color(0xFF10B981) else Color(0xFFF59E0B)
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(text = "Configured Relays:", fontSize = 12.sp, color = Color(0xFF94A3B8))
                                val connectedCount = relayStatuses.count { it.isConnected }
                                Text(
                                    text = "$connectedCount / ${relayStatuses.size} connected",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (connectedCount > 0) Color(0xFF10B981) else Color(0xFFEF4444)
                                )
                            }
                            relayStatuses.forEach { r ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = r.url.removePrefix("wss://").removePrefix("ws://"),
                                        fontSize = 11.sp,
                                        color = Color(0xFFCBD5E1),
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                    )
                                    Text(
                                        text = if (r.isConnected) "● Connected" else if (r.reconnectAttempts > 0) "○ Retrying (${r.reconnectAttempts})" else "○ Disconnected",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (r.isConnected) Color(0xFF10B981) else if (r.reconnectAttempts > 0) Color(0xFFF59E0B) else Color(0xFF94A3B8)
                                    )
                                }
                            }
                        }
                    }
                }

                // Section 2: Mesh Discovery & Visibility Mode
                item {
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = "MESH DISCOVERY & VISIBILITY MODE",
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = Color(0xFF94A3B8),
                        modifier = Modifier.padding(vertical = 6.dp)
                    )

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = "Choose who can discover and communicate with this device on Bluetooth Mesh & Local Wi-Fi:",
                                fontSize = 12.sp,
                                color = Color(0xFF94A3B8)
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            com.bitchat.android.util.AppConstants.MeshDiscoveryMode.values().forEach { mode ->
                                val isSelected = currentMeshMode == mode
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp)
                                        .clickable {
                                            currentMeshMode = mode
                                            dataManager.saveMeshDiscoveryMode(mode)
                                            Toast.makeText(context, "Mesh mode: ${mode.title}", Toast.LENGTH_SHORT).show()
                                            try { viewModel.meshServiceFacade?.sendBroadcastAnnounce() } catch (_: Exception) { }
                                        },
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isSelected) Color(0xFF38BDF8).copy(alpha = 0.15f) else Color(0xFF0F172A),
                                    border = androidx.compose.foundation.BorderStroke(
                                        width = if (isSelected) 1.5.dp else 1.dp,
                                        color = if (isSelected) Color(0xFF38BDF8) else Color(0xFF334155)
                                    )
                                ) {
                                    Row(
                                        modifier = Modifier.padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        RadioButton(
                                            selected = isSelected,
                                            onClick = {
                                                currentMeshMode = mode
                                                dataManager.saveMeshDiscoveryMode(mode)
                                                Toast.makeText(context, "Mesh mode: ${mode.title}", Toast.LENGTH_SHORT).show()
                                                try { viewModel.meshServiceFacade?.sendBroadcastAnnounce() } catch (_: Exception) { }
                                            },
                                            colors = RadioButtonDefaults.colors(
                                                selectedColor = Color(0xFF38BDF8),
                                                unselectedColor = Color(0xFF64748B)
                                            )
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Column {
                                            Text(
                                                text = mode.title,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 13.sp,
                                                color = if (isSelected) Color(0xFF38BDF8) else Color.White
                                            )
                                            Text(
                                                text = mode.description,
                                                fontSize = 11.sp,
                                                color = Color(0xFF94A3B8)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Section 3: Known Peers & Mappings
                item {
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "PEERS & KEY MAPPINGS (${allPeersList.size})",
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                            color = Color(0xFF94A3B8)
                        )
                        Text(
                            text = "${connectedPeers.size} Mesh Active",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF10B981)
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                }

                if (allPeersList.isEmpty()) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Box(modifier = Modifier.padding(24.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Text(text = "No peers discovered or saved yet.", color = Color(0xFF64748B), fontSize = 13.sp)
                            }
                        }
                    }
                } else {
                    items(allPeersList, key = { it.id }) { peer ->
                        PeerDebugCard(peer = peer, context = context)
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                }
            }
        }
    }
}

@Composable
fun PeerDebugCard(
    peer: PeerDebugData,
    context: Context
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = if (peer.isMeshConnected) Color(0xFF10B981).copy(alpha = 0.5f) else Color(0xFF334155),
                shape = RoundedCornerShape(12.dp)
            ),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Top Row: Gmail / Nickname + Badges
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (peer.isMeshConnected) Color(0xFF10B981) else if (peer.nostrPubHex != null) Color(0xFF38BDF8) else Color(0xFF64748B))
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = peer.gmail ?: peer.nickname ?: peer.meshPeerID ?: "Unknown Peer",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (peer.isMeshConnected) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Color(0xFF10B981).copy(alpha = 0.2f)
                        ) {
                            Text(
                                text = if (peer.isDirect) "ᛒ DIRECT" else "ᛒ MESH",
                                color = Color(0xFF10B981),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    } else if (peer.nostrPubHex != null) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Color(0xFF38BDF8).copy(alpha = 0.2f)
                        ) {
                            Text(
                                text = "🌐 NOSTR",
                                color = Color(0xFF38BDF8),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Details
            peer.meshPeerID?.let {
                DebugKeyRow(label = "BLE Peer ID", value = it, context = context)
            }
            peer.noiseKeyHex?.let {
                DebugKeyRow(label = "Noise Key (Curve25519)", value = it, context = context)
            }
            peer.nostrPubHex?.let {
                DebugKeyRow(label = "Nostr Key (secp256k1)", value = it, context = context)
            }
            peer.nostrNpub?.let {
                DebugKeyRow(label = "Nostr npub", value = it, context = context)
            }

            peer.lastUpdated?.let {
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Text(
                        text = "Status: $it",
                        fontSize = 10.sp,
                        color = Color(0xFF64748B)
                    )
                }
            }
        }
    }
}

@Composable
fun DebugKeyRow(
    label: String,
    value: String,
    isHighlight: Boolean = false,
    context: Context
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(4.dp))
            .clickable {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
                Toast.makeText(context, "Copied $label", Toast.LENGTH_SHORT).show()
            }
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "$label:",
            fontSize = 11.sp,
            color = Color(0xFF94A3B8),
            modifier = Modifier.width(130.dp)
        )
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = value,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = if (isHighlight) FontWeight.Bold else FontWeight.Normal,
                color = if (isHighlight) Color(0xFF38BDF8) else Color(0xFFE2E8F0),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = "Copy",
                tint = Color(0xFF64748B),
                modifier = Modifier.size(12.dp)
            )
        }
    }
}
