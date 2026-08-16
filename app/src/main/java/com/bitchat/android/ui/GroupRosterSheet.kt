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
import com.bitchat.android.nostr.GeohashAliasRegistry

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupRosterSheet(
    channelName: String,
    viewModel: ChatViewModel,
    onDismiss: () -> Unit,
    onOpenConversation: (String) -> Unit
) {
    val context = LocalContext.current
    val connectedPeers by viewModel.connectedPeers.collectAsStateWithLifecycle()
    
    val channelTag = if (channelName.startsWith("#")) channelName else "#$channelName"
    val isProtected = viewModel.hasChannelKey(channelTag) || viewModel.hasChannelKey(channelName)
    val isCreator = viewModel.isChannelCreator(channelTag)
    val creatorId = viewModel.getChannelCreator(channelTag)
    val rawMembers = viewModel.getChannelMembers(channelTag)

    // Build rich member list from raw members and connected peers
    val allChannelMembers = remember(rawMembers, connectedPeers) {
        val memberSet = (rawMembers + connectedPeers).toSet()
        memberSet.toList()
    }

    var peerToKick by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0F172A),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 10.dp)
                    .width(36.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color(0xFF334155))
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp)
        ) {
            // Header: Group Name & Type
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF0284C7).copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "#",
                            color = Color(0xFF38BDF8),
                            fontWeight = FontWeight.Black,
                            fontSize = 22.sp
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = channelTag,
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp,
                            color = Color.White
                        )
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = if (isProtected) Color(0xFF10B981).copy(alpha = 0.15f) else Color(0xFF38BDF8).copy(alpha = 0.15f)
                        ) {
                            Text(
                                text = if (isProtected) "🔒 AES Encrypted / Whitelisted" else "🌐 Open Public Channel",
                                color = if (isProtected) Color(0xFF10B981) else Color(0xFF38BDF8),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                IconButton(onClick = onDismiss) {
                    Icon(imageVector = Icons.Default.Close, contentDescription = "Close", tint = Color.White)
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Admin Status Banner
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = if (isCreator) Color(0xFF38BDF8).copy(alpha = 0.1f) else Color(0xFF1E293B),
                border = androidx.compose.foundation.BorderStroke(
                    1.dp,
                    if (isCreator) Color(0xFF38BDF8).copy(alpha = 0.4f) else Color(0xFF334155)
                )
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isCreator) Icons.Default.AdminPanelSettings else Icons.Default.Info,
                        contentDescription = null,
                        tint = if (isCreator) Color(0xFF38BDF8) else Color(0xFF94A3B8),
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = if (isCreator)
                            "👑 You are the Group Creator (Admin). You can remove members and rotate encryption keys."
                        else
                            "Only the Group Creator can remove members or rotate encryption keys.",
                        fontSize = 12.sp,
                        color = if (isCreator) Color(0xFF38BDF8) else Color(0xFF94A3B8)
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Members Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "GROUP MEMBERS (${allChannelMembers.size})",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF94A3B8)
                )
                Text(
                    text = "${connectedPeers.size} on Mesh",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF10B981)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (allChannelMembers.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = "No other members active in this channel yet.", color = Color(0xFF64748B), fontSize = 13.sp)
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp)
                ) {
                    items(allChannelMembers, key = { it }) { peerId ->
                        val isOnline = connectedPeers.contains(peerId)
                        val isUserCreator = (peerId == creatorId) || (peerId == viewModel.myPeerID && isCreator)
                        val isSelf = peerId == viewModel.myPeerID
                        
                        val aliasNick = GeohashAliasRegistry.getNickname(peerId)
                        val favRelationship = try { FavoritesPersistenceService.shared.getFavoriteStatus(peerId) } catch (_: Exception) { null }
                        val displayName = when {
                            aliasNick != null && aliasNick.contains("@") -> aliasNick
                            favRelationship?.peerNickname?.contains("@") == true -> favRelationship.peerNickname ?: peerId.take(12)
                            isSelf -> "You (${viewModel.userNickname})"
                            else -> viewModel.nicknameForPeer(peerId) ?: peerId.take(12)
                        }
                        val isVerified = displayName.contains("@") || favRelationship?.isMutual == true

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Avatar
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(if (isSelf) Color(0xFF38BDF8) else Color(0xFF334155)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = displayName.take(1).uppercase(),
                                    color = if (isSelf) Color(0xFF0F172A) else Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp
                                )
                            }

                            Spacer(modifier = Modifier.width(10.dp))

                            // Name & Badges
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = displayName,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (isUserCreator) {
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Surface(
                                            shape = RoundedCornerShape(4.dp),
                                            color = Color(0xFFF59E0B).copy(alpha = 0.2f)
                                        ) {
                                            Text(
                                                text = "👑 ADMIN",
                                                color = Color(0xFFF59E0B),
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }

                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (isVerified) {
                                        Text(text = "✓ Verified Google SSO", fontSize = 10.sp, color = Color(0xFF10B981))
                                        Spacer(modifier = Modifier.width(6.dp))
                                    }
                                    Text(
                                        text = if (isOnline) "● Mesh Online" else "○ Nostr / Idle",
                                        fontSize = 10.sp,
                                        color = if (isOnline) Color(0xFF10B981) else Color(0xFF94A3B8)
                                    )
                                }
                            }

                            // Kick Action Button (Only for Creator, and not on self)
                            if (isCreator && !isSelf) {
                                IconButton(
                                    onClick = { peerToKick = peerId },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.PersonRemove,
                                        contentDescription = "Remove Member",
                                        tint = Color(0xFFEF4444),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                        HorizontalDivider(color = Color(0xFF1E293B), thickness = 0.5.dp, modifier = Modifier.padding(start = 48.dp))
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Leave Channel Button
            OutlinedButton(
                onClick = {
                    viewModel.leaveChannel(channelTag)
                    onDismiss()
                    Toast.makeText(context, "Left $channelTag", Toast.LENGTH_SHORT).show()
                },
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFEF4444)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(imageVector = Icons.Default.ExitToApp, contentDescription = null, tint = Color(0xFFEF4444))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Leave Group Channel", fontWeight = FontWeight.Bold)
            }
        }
    }

    // Kick Confirmation Dialog
    if (peerToKick != null) {
        val targetId = peerToKick!!
        val targetNick = viewModel.nicknameForPeer(targetId) ?: targetId.take(12)
        AlertDialog(
            onDismissRequest = { peerToKick = null },
            title = {
                Text("Remove Member from Group?", fontWeight = FontWeight.Bold, color = Color.White)
            },
            text = {
                Text(
                    text = "Are you sure you want to remove $targetNick from $channelTag? The group encryption key will be automatically rotated and revoked from this user.",
                    color = Color(0xFF94A3B8),
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.removeMemberFromChannel(channelTag, targetId)
                        peerToKick = null
                        Toast.makeText(context, "Removed $targetNick from $channelTag", Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                ) {
                    Text("Remove Member", color = Color.White, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { peerToKick = null }) {
                    Text("Cancel", color = Color(0xFF94A3B8))
                }
            },
            containerColor = Color(0xFF1E293B)
        )
    }
}
