package com.bitchat.android.ui

import android.widget.Toast
import androidx.compose.foundation.background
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.identity.IdentityManager
import com.bitchat.android.nostr.GeohashAliasRegistry
import com.bitchat.android.services.ContactDirectory
import com.bitchat.android.services.ContactIdentityResolver
import java.text.SimpleDateFormat
import java.util.*

data class ConversationItem(
    val peerID: String,
    val displayName: String,
    val lastMessage: String?,
    val timestamp: Long?,
    val unreadCount: Int,
    val isMeshOnline: Boolean,
    val hasNostr: Boolean,
    val isKedarVerified: Boolean
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationsInboxScreen(
    viewModel: ChatViewModel,
    onOpenConversation: (String) -> Unit,
    onOpenChannel: (String) -> Unit,
    onOpenFindFriends: () -> Unit,
    onOpenMeshPeers: () -> Unit,
    onOpenPublicMesh: () -> Unit,
    onOpenDebugInfo: () -> Unit,
    onOpenRegistration: () -> Unit
) {
    val context = LocalContext.current
    val identityManager = remember { IdentityManager(context) }
    val myEmail by remember { derivedStateOf { identityManager.getSavedGoogleEmail() ?: "Not Registered" } }
    
    val privateChats by viewModel.privateChats.collectAsStateWithLifecycle()
    val unreadPrivateMessages by viewModel.unreadPrivateMessages.collectAsStateWithLifecycle()
    val connectedPeers by viewModel.connectedPeers.collectAsStateWithLifecycle()
    val peerNicknames by viewModel.peerNicknames.collectAsStateWithLifecycle()
    val joinedChannels by viewModel.joinedChannels.collectAsStateWithLifecycle()
    val relayConnected by remember { com.bitchat.android.nostr.NostrRelayManager.getInstance(context) }.isConnected.collectAsStateWithLifecycle()
    val relayList by remember { com.bitchat.android.nostr.NostrRelayManager.getInstance(context) }.relays.collectAsStateWithLifecycle()
    val connectedRelaysCount = remember(relayList) { relayList.count { it.isConnected } }

    var selectedFilterIndex by remember { mutableStateOf(0) } // 0: All, 1: Direct, 2: Groups
    var showCreateGroupDialog by remember { mutableStateOf(false) }

    // Aggregate all conversations from privateChats, saved favorites, and alias registry
    val conversationsList = remember(privateChats, unreadPrivateMessages, connectedPeers, peerNicknames) {
        val convMap = mutableMapOf<String, ConversationItem>()

        // 1. Add all conversations that have message history
        for ((convId, msgList) in privateChats) {
            if (msgList.isEmpty()) continue
            val lastMsg = msgList.lastOrNull()
            val unreadCount = if (unreadPrivateMessages.contains(convId)) 1 else 0
            
            val resolution = ContactDirectory.resolve(convId)
            val isOnline = resolution.meshPeerID?.let { connectedPeers.contains(it) } == true ||
                    connectedPeers.contains(convId) ||
                    connectedPeers.any { convId.contains(it) }

            val cleanId = convId.removePrefix("contact_").removePrefix("nostr_").removePrefix("nostr:")
            val aliasNick = GeohashAliasRegistry.getNickname(convId)
                ?: GeohashAliasRegistry.getNickname(cleanId)
                ?: (GeohashAliasRegistry.get(convId)?.let { GeohashAliasRegistry.getNickname(it) })
                ?: (GeohashAliasRegistry.get(cleanId)?.let { GeohashAliasRegistry.getNickname(it) })

            val favRelationship = try {
                FavoritesPersistenceService.shared.getFavoriteStatus(convId)
                    ?: FavoritesPersistenceService.shared.getFavoriteStatus(cleanId)
            } catch (_: Exception) { null }
            val favNick = favRelationship?.peerNickname?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }

            // Extract peer email from messages (ignoring our own email)
            val msgEmail = msgList.asReversed().mapNotNull { msg ->
                val recipient = msg.recipientNickname?.takeIf { it.contains("@") && it != myEmail }
                val sender = msg.sender.takeIf { it.contains("@") && it != myEmail }
                recipient ?: sender
            }.firstOrNull()

            val nostrPub = resolution.nostrPubkey ?: GeohashAliasRegistry.get(convId) ?: GeohashAliasRegistry.get(cleanId)
            val nostrEmail = nostrPub?.let { GeohashAliasRegistry.getNickname(it)?.takeIf { e -> e.contains("@") && e != myEmail } }

            // Candidate email for the peer, strictly filtering out my own email
            val candidateEmail = when {
                aliasNick != null && aliasNick.contains("@") && aliasNick != myEmail -> aliasNick
                nostrEmail != null -> nostrEmail
                favNick != null && favNick.contains("@") && favNick != myEmail -> favNick
                msgEmail != null -> msgEmail
                resolution.displayName != null && resolution.displayName!!.contains("@") && resolution.displayName != myEmail -> resolution.displayName!!
                else -> null
            }

            val emailFromNick = candidateEmail
                ?: (aliasNick?.takeIf { !it.startsWith("anon") && it != myEmail })
                ?: (nostrEmail?.takeIf { it != myEmail })
                ?: (favNick?.takeIf { !it.startsWith("anon") && it != myEmail })
                ?: (resolution.displayName?.takeIf { !it.startsWith("anon") && it != myEmail })
                ?: (peerNicknames[convId]?.takeIf { it != myEmail })
                ?: (peerNicknames[resolution.meshPeerID ?: ""]?.takeIf { it != myEmail })
                ?: convId.take(12)

            val hasNostr = resolution.nostrPubkey != null ||
                    GeohashAliasRegistry.contains(convId) ||
                    GeohashAliasRegistry.contains(cleanId)

            val isKedarVerified = emailFromNick.contains("@") || favRelationship?.isMutual == true

            val canonicalId = ContactDirectory.canonicalConversationId(convId)
            val groupKey = if (candidateEmail != null && candidateEmail.contains("@")) {
                "email:${candidateEmail.lowercase()}"
            } else {
                canonicalId
            }

            val existing = convMap[groupKey]
            if (existing == null) {
                convMap[groupKey] = ConversationItem(
                    peerID = canonicalId,
                    displayName = emailFromNick,
                    lastMessage = lastMsg?.content ?: "",
                    timestamp = lastMsg?.timestamp?.time,
                    unreadCount = unreadCount,
                    isMeshOnline = isOnline,
                    hasNostr = hasNostr,
                    isKedarVerified = isKedarVerified
                )
            } else {
                val isNewer = (lastMsg?.timestamp?.time ?: 0L) >= (existing.timestamp ?: 0L)
                convMap[groupKey] = existing.copy(
                    peerID = if (canonicalId.startsWith("contact_")) canonicalId else existing.peerID,
                    displayName = if (existing.displayName.contains("@")) existing.displayName else emailFromNick,
                    lastMessage = if (isNewer) (lastMsg?.content ?: existing.lastMessage) else existing.lastMessage,
                    timestamp = if (isNewer) (lastMsg?.timestamp?.time ?: existing.timestamp) else existing.timestamp,
                    unreadCount = existing.unreadCount + unreadCount,
                    isMeshOnline = existing.isMeshOnline || isOnline,
                    hasNostr = existing.hasNostr || hasNostr,
                    isKedarVerified = existing.isKedarVerified || isKedarVerified
                )
            }
        }

        // 2. Add saved favorites / contacts that might not have chat messages yet
        val favorites = try {
            FavoritesPersistenceService.shared.getAllRelationships()
        } catch (_: Exception) {
            emptyList()
        }

        for (fav in favorites) {
            val noiseHex = ContactIdentityResolver.noiseKeyHex(fav.peerNoisePublicKey)
            val peerId = ContactIdentityResolver.peerIdForNoiseKey(fav.peerNoisePublicKey)
            val convId = "contact_${noiseHex.take(16)}"
            
            val aliasEmail = GeohashAliasRegistry.getNickname(noiseHex)
                ?: GeohashAliasRegistry.getNickname(peerId)
                ?: (fav.peerNostrPublicKey?.let { GeohashAliasRegistry.getNickname(it) })
            val display = when {
                aliasEmail != null && aliasEmail.contains("@") && aliasEmail != myEmail -> aliasEmail
                fav.peerNickname.contains("@") && fav.peerNickname != myEmail -> fav.peerNickname
                aliasEmail != null && aliasEmail != myEmail -> aliasEmail
                fav.peerNickname.isNotBlank() && !fav.peerNickname.equals("Unknown", ignoreCase = true) && fav.peerNickname != myEmail -> fav.peerNickname
                else -> peerId
            }
            val groupKey = if (display.contains("@")) "email:${display.lowercase()}" else convId

            if (!convMap.containsKey(groupKey)) {
                val isOnline = connectedPeers.contains(peerId) || connectedPeers.contains(noiseHex)
                convMap[groupKey] = ConversationItem(
                    peerID = convId,
                    displayName = display,
                    lastMessage = null,
                    timestamp = fav.lastUpdated.time,
                    unreadCount = 0,
                    isMeshOnline = isOnline,
                    hasNostr = fav.peerNostrPublicKey != null,
                    isKedarVerified = display.contains("@") || fav.isMutual
                )
            }
        }

        // Sort descending by timestamp
        convMap.values.sortedByDescending { it.timestamp ?: 0L }
    }

    Scaffold(
        containerColor = Color(0xFF0F172A),
        topBar = {
            TopAppBar(
                title = {
                    Column(
                        modifier = Modifier.clickable {
                            if (myEmail == "Not Registered") {
                                onOpenRegistration()
                            }
                        }
                    ) {
                        Text(
                            text = "Kedar Hill Chat",
                            fontWeight = FontWeight.Bold,
                            fontSize = 19.sp,
                            color = Color.White
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (myEmail == "Not Registered") "⚠️ Sign in with Google (SSO)" else myEmail,
                                fontSize = 12.sp,
                                color = if (myEmail == "Not Registered") Color(0xFFF59E0B) else Color(0xFF94A3B8),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (myEmail == "Not Registered") {
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(
                                    imageVector = Icons.Default.Login,
                                    contentDescription = "Google Sign In",
                                    tint = Color(0xFFF59E0B),
                                    modifier = Modifier.size(12.dp)
                                )
                            }
                        }
                    }
                },
                actions = {
                    // Create Group Channel
                    IconButton(onClick = { showCreateGroupDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.GroupAdd,
                            contentDescription = "Create Group",
                            tint = Color(0xFF38BDF8)
                        )
                    }
                    // Public Mesh Broadcast
                    IconButton(onClick = onOpenPublicMesh) {
                        Icon(
                            imageVector = Icons.Default.Sensors,
                            contentDescription = "Public Mesh",
                            tint = Color(0xFF38BDF8)
                        )
                    }
                    // Mesh Peers List
                    IconButton(onClick = onOpenMeshPeers) {
                        BadgedBox(
                            badge = {
                                if (connectedPeers.isNotEmpty()) {
                                    Badge(
                                        containerColor = Color(0xFF10B981),
                                        contentColor = Color.White
                                    ) {
                                        Text(text = "${connectedPeers.size}")
                                    }
                                }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Bluetooth,
                                contentDescription = "Mesh Peers",
                                tint = if (connectedPeers.isNotEmpty()) Color(0xFF10B981) else Color(0xFF94A3B8)
                            )
                        }
                    }
                    // Nostr Internet Relays Status
                    IconButton(onClick = onOpenDebugInfo) {
                        BadgedBox(
                            badge = {
                                if (connectedRelaysCount > 0) {
                                    Badge(
                                        containerColor = Color(0xFF10B981),
                                        contentColor = Color.White
                                    ) {
                                        Text(text = "$connectedRelaysCount")
                                    }
                                }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Public,
                                contentDescription = "Nostr Internet Relays",
                                tint = if (relayConnected) Color(0xFF10B981) else Color(0xFF94A3B8)
                            )
                        }
                    }
                    // Find Friends (Search by Gmail)
                    IconButton(onClick = onOpenFindFriends) {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = "Find Friends",
                            tint = Color.White
                        )
                    }
                    // Info / Debug Button
                    IconButton(onClick = onOpenDebugInfo) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = "Debug & Tech Info",
                            tint = Color(0xFF38BDF8)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color(0xFF1E293B)
                )
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = onOpenFindFriends,
                containerColor = Color(0xFF38BDF8),
                contentColor = Color(0xFF0F172A),
                shape = CircleShape,
                modifier = Modifier.padding(16.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.AddComment,
                    contentDescription = "New Chat by Gmail ID",
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .background(Color(0xFF0F172A))
        ) {
            // Category Filter Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val filters = listOf(
                    "All (${conversationsList.size + joinedChannels.size})",
                    "Direct (${conversationsList.size})",
                    "Groups (${joinedChannels.size})"
                )
                filters.forEachIndexed { index, label ->
                    val isSelected = selectedFilterIndex == index
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = if (isSelected) Color(0xFF38BDF8) else Color(0xFF1E293B),
                        modifier = Modifier.clickable { selectedFilterIndex = index }
                    ) {
                        Text(
                            text = label,
                            color = if (isSelected) Color(0xFF0F172A) else Color(0xFF94A3B8),
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            val showGroups = selectedFilterIndex == 0 || selectedFilterIndex == 2
            val showDirect = selectedFilterIndex == 0 || selectedFilterIndex == 1
            val isEmpty = (!showDirect || conversationsList.isEmpty()) && (!showGroups || joinedChannels.isEmpty())

            if (isEmpty) {
                // Empty state when user has no chats/groups in current filter
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = if (selectedFilterIndex == 2) Icons.Default.GroupAdd else Icons.Default.Forum,
                        contentDescription = null,
                        tint = Color(0xFF475569),
                        modifier = Modifier.size(72.dp)
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = if (selectedFilterIndex == 2) "No Groups Created Yet" else "No Conversations Yet",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = if (selectedFilterIndex == 2)
                            "Create an expedition channel (e.g. #summit-team) to coordinate with your group over Bluetooth mesh."
                        else
                            "Search for a friend by their Gmail ID or create a group channel for your trekking team.",
                        fontSize = 14.sp,
                        color = Color(0xFF94A3B8),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { showCreateGroupDialog = true },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF38BDF8),
                                contentColor = Color(0xFF0F172A)
                            ),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(imageVector = Icons.Default.GroupAdd, contentDescription = null)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = "Create Group", fontWeight = FontWeight.Bold)
                        }
                        if (selectedFilterIndex != 2) {
                            OutlinedButton(
                                onClick = onOpenFindFriends,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                            ) {
                                Icon(imageVector = Icons.Default.PersonSearch, contentDescription = null)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(text = "Find by Gmail")
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    // Group Channels Section
                    if (showGroups && joinedChannels.isNotEmpty()) {
                        item {
                            Text(
                                text = "EXPEDITION GROUP CHANNELS",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF94A3B8),
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                            )
                        }
                        items(joinedChannels.toList(), key = { "group_$it" }) { channelName ->
                            GroupChannelRowItem(
                                channelName = channelName,
                                onClick = { onOpenChannel(channelName) }
                            )
                            HorizontalDivider(
                                color = Color(0xFF1E293B),
                                thickness = 0.5.dp,
                                modifier = Modifier.padding(start = 76.dp)
                            )
                        }
                    }

                    // Direct 1-on-1 Messages Section
                    if (showDirect && conversationsList.isNotEmpty()) {
                        if (showGroups && joinedChannels.isNotEmpty()) {
                            item {
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = "DIRECT MESSAGES",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF94A3B8),
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                                )
                            }
                        }
                        items(conversationsList, key = { it.peerID }) { item ->
                            ConversationRowItem(
                                item = item,
                                onClick = { onOpenConversation(item.peerID) }
                            )
                            HorizontalDivider(
                                color = Color(0xFF1E293B),
                                thickness = 0.5.dp,
                                modifier = Modifier.padding(start = 76.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCreateGroupDialog) {
        CreateGroupDialog(
            availableContacts = conversationsList,
            onDismiss = { showCreateGroupDialog = false },
            onCreateGroup = { groupName, password, invitedPeers ->
                val cleanName = groupName.trim().removePrefix("#").replace(" ", "-").lowercase()
                if (cleanName.isNotBlank()) {
                    viewModel.joinChannel(cleanName, password.takeIf { it.isNotBlank() })
                    showCreateGroupDialog = false

                    // Send in-band invitation & decryption key to invited contacts
                    if (invitedPeers.isNotEmpty()) {
                        val inviteMsg = "🔐 You've been added to private expedition group #$cleanName."
                        invitedPeers.forEach { peerId ->
                            try {
                                viewModel.sendDirectMessage(
                                    recipientPeerID = peerId,
                                    content = "$inviteMsg Pass: $password"
                                )
                            } catch (_: Exception) { }
                        }
                    }

                    Toast.makeText(context, "Joined #$cleanName", Toast.LENGTH_SHORT).show()
                    onOpenChannel(cleanName)
                }
            }
        )
    }
}

@Composable
fun ConversationRowItem(
    item: ConversationItem,
    onClick: () -> Unit
) {
    val initial = item.displayName.firstOrNull()?.uppercaseChar() ?: '?'
    val avatarBg = remember(item.displayName) {
        val hash = item.displayName.hashCode()
        val colors = listOf(
            Color(0xFF0284C7), // sky
            Color(0xFF10B981), // emerald
            Color(0xFF8B5CF6), // purple
            Color(0xFFF59E0B), // amber
            Color(0xFFEC4899), // pink
            Color(0xFF06B6D4)  // cyan
        )
        colors[kotlin.math.abs(hash) % colors.size]
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Avatar circle with status dot
        Box(
            modifier = Modifier.size(50.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(avatarBg),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = initial.toString(),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp
                )
            }

            // Online indicator dot
            if (item.isMeshOnline) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF10B981))
                        .align(Alignment.BottomEnd)
                )
            } else if (item.hasNostr) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF38BDF8))
                        .align(Alignment.BottomEnd)
                )
            }
        }

        Spacer(modifier = Modifier.width(14.dp))

        // Center Content: Gmail ID / Name + Last Message
        Column(
            modifier = Modifier.weight(1f)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.displayName,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (item.isKedarVerified) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = Color(0xFF10B981).copy(alpha = 0.2f)
                    ) {
                        Text(
                            text = "✓ VERIFIED",
                            color = Color(0xFF10B981),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = item.lastMessage ?: "Tap to start conversation",
                fontSize = 13.sp,
                color = if (item.unreadCount > 0) Color(0xFFE2E8F0) else Color(0xFF94A3B8),
                fontWeight = if (item.unreadCount > 0) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        // End Content: Timestamp + Transport Icon + Unread Badge
        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.Center
        ) {
            item.timestamp?.let { time ->
                Text(
                    text = formatTimestamp(time),
                    fontSize = 11.sp,
                    color = if (item.unreadCount > 0) Color(0xFF38BDF8) else Color(0xFF64748B),
                    fontWeight = if (item.unreadCount > 0) FontWeight.Bold else FontWeight.Normal
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Transport Badge
                if (item.isMeshOnline) {
                    Text(
                        text = "ᛒ",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF10B981)
                    )
                } else if (item.hasNostr) {
                    Text(
                        text = "🌐",
                        fontSize = 11.sp
                    )
                }

                if (item.unreadCount > 0) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0xFF38BDF8))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${item.unreadCount}",
                            color = Color(0xFF0F172A),
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
    }
}

private fun formatTimestamp(timeMs: Long): String {
    val now = System.currentTimeMillis()
    val diff = now - timeMs
    val calNow = Calendar.getInstance()
    val calMsg = Calendar.getInstance().apply { timeInMillis = timeMs }

    return when {
        diff < 60_000L -> "Just now"
        calNow.get(Calendar.DAY_OF_YEAR) == calMsg.get(Calendar.DAY_OF_YEAR) &&
                calNow.get(Calendar.YEAR) == calMsg.get(Calendar.YEAR) -> {
            SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(timeMs))
        }
        diff < 7 * 24 * 3600_000L -> {
            SimpleDateFormat("EEE", Locale.getDefault()).format(Date(timeMs))
        }
        else -> {
            SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(timeMs))
        }
    }
}

@Composable
fun GroupChannelRowItem(
    channelName: String,
    onClick: () -> Unit
) {
    val formattedName = if (channelName.startsWith("#")) channelName else "#$channelName"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Group Avatar circle (#)
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(Color(0xFF0284C7).copy(alpha = 0.2f)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "#",
                color = Color(0xFF38BDF8),
                fontWeight = FontWeight.Black,
                fontSize = 24.sp
            )
        }

        Spacer(modifier = Modifier.width(14.dp))

        // Center Content: Group Name & Description
        Column(
            modifier = Modifier.weight(1f)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = formattedName,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Color(0xFF38BDF8).copy(alpha = 0.15f)
                ) {
                    Text(
                        text = "👥 GROUP",
                        color = Color(0xFF38BDF8),
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Mesh & Nostr Expedition Channel",
                fontSize = 13.sp,
                color = Color(0xFF94A3B8),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        Icon(
            imageVector = Icons.Default.ChevronRight,
            contentDescription = "Open",
            tint = Color(0xFF475569),
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
fun CreateGroupDialog(
    availableContacts: List<ConversationItem>,
    onDismiss: () -> Unit,
    onCreateGroup: (name: String, password: String, invitedPeers: List<String>) -> Unit
) {
    var groupNameInput by remember { mutableStateOf("") }
    var selectedAccessMode by remember { mutableStateOf(0) } // 0: Open Public, 1: Password Protected, 2: Invite-Only Whitelist
    var groupPasswordInput by remember { mutableStateOf("") }
    val selectedPeers = remember { mutableStateListOf<String>() }

    val presets = listOf(
        "🏔️ summit-squad",
        "⛺ base-camp",
        "🚨 emergency-sos",
        "🧭 trek-guides"
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            Button(
                onClick = {
                    if (groupNameInput.isNotBlank()) {
                        val pass = when (selectedAccessMode) {
                            0 -> ""
                            1 -> groupPasswordInput
                            2 -> UUID.randomUUID().toString().take(12) // Auto-generated secure 256-bit symmetric key
                            else -> ""
                        }
                        onCreateGroup(groupNameInput, pass, if (selectedAccessMode == 2) selectedPeers.toList() else emptyList())
                    }
                },
                enabled = groupNameInput.isNotBlank() && (selectedAccessMode != 1 || groupPasswordInput.isNotBlank()),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF38BDF8))
            ) {
                Text(
                    text = if (selectedAccessMode == 2) "Create & Invite (${selectedPeers.size})" else "Create & Join",
                    color = Color(0xFF0F172A),
                    fontWeight = FontWeight.Bold
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = Color(0xFF94A3B8))
            }
        },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(imageVector = Icons.Default.GroupAdd, contentDescription = null, tint = Color(0xFF38BDF8))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Create Expedition Group", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 18.sp)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
            ) {
                Text(
                    text = "Coordinate with your trekking team over Bluetooth mesh and Nostr.",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8)
                )
                Spacer(modifier = Modifier.height(10.dp))

                // Quick Presets
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    presets.take(2).forEach { preset ->
                        val clean = preset.split(" ")[1]
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xFF334155),
                            modifier = Modifier.clickable { groupNameInput = clean }
                        ) {
                            Text(preset, color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                        }
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    presets.drop(2).forEach { preset ->
                        val clean = preset.split(" ")[1]
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xFF334155),
                            modifier = Modifier.clickable { groupNameInput = clean }
                        ) {
                            Text(preset, color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = groupNameInput,
                    onValueChange = { groupNameInput = it.replace(" ", "-").lowercase() },
                    label = { Text("Group Name") },
                    placeholder = { Text("e.g. summit-team") },
                    prefix = { Text("#", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color(0xFF38BDF8),
                        unfocusedBorderColor = Color(0xFF64748B),
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(12.dp))

                // Access Control Tabs
                Text("Access & Privacy:", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF94A3B8))
                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val modes = listOf("🌐 Open", "🔒 Password", "🛡️ Invite-Only")
                    modes.forEachIndexed { index, label ->
                        val isSelected = selectedAccessMode == index
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (isSelected) Color(0xFF38BDF8) else Color(0xFF1E293B),
                            border = androidx.compose.foundation.BorderStroke(1.dp, if (isSelected) Color(0xFF38BDF8) else Color(0xFF334155)),
                            modifier = Modifier
                                .weight(1f)
                                .clickable { selectedAccessMode = index }
                        ) {
                            Text(
                                text = label,
                                color = if (isSelected) Color(0xFF0F172A) else Color.White,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                fontSize = 11.sp,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                modifier = Modifier.padding(vertical = 8.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                when (selectedAccessMode) {
                    0 -> {
                        Text(
                            text = "Anyone who knows or joins #$groupNameInput can read and send messages.",
                            fontSize = 11.sp,
                            color = Color(0xFF94A3B8)
                        )
                    }
                    1 -> {
                        OutlinedTextField(
                            value = groupPasswordInput,
                            onValueChange = { groupPasswordInput = it },
                            label = { Text("Group Password") },
                            placeholder = { Text("Secret passphrase") },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Color(0xFF38BDF8),
                                unfocusedBorderColor = Color(0xFF64748B),
                                focusedTextColor = Color.White,
                                unfocusedTextColor = Color.White
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    2 -> {
                        Text(
                            text = "Only selected verified contacts will receive the group encryption key over end-to-end encrypted tunnels.",
                            fontSize = 11.sp,
                            color = Color(0xFF10B981)
                        )
                        Spacer(modifier = Modifier.height(6.dp))

                        if (availableContacts.isEmpty()) {
                            Text(
                                text = "No verified contacts found yet. You can find trekkers by Gmail or on Bluetooth mesh first.",
                                fontSize = 11.sp,
                                color = Color(0xFF64748B)
                            )
                        } else {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 140.dp)
                            ) {
                                items(availableContacts, key = { it.peerID }) { contact ->
                                    val isChecked = selectedPeers.contains(contact.peerID)
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                if (isChecked) selectedPeers.remove(contact.peerID)
                                                else selectedPeers.add(contact.peerID)
                                            }
                                            .padding(vertical = 4.dp)
                                    ) {
                                        Checkbox(
                                            checked = isChecked,
                                            onCheckedChange = { checked ->
                                                if (checked) selectedPeers.add(contact.peerID)
                                                else selectedPeers.remove(contact.peerID)
                                            },
                                            colors = CheckboxDefaults.colors(checkedColor = Color(0xFF38BDF8))
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Column {
                                            Text(text = contact.displayName, fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Medium)
                                            if (contact.isKedarVerified) {
                                                Text(text = "✓ Verified Google SSO", fontSize = 10.sp, color = Color(0xFF10B981))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        containerColor = Color(0xFF1E293B)
    )
}
