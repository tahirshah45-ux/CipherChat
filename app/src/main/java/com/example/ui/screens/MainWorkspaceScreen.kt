package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockPerson
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.auth.signOutUser
import com.example.data.ChannelSummary
import com.example.ui.components.PairPartnerDialog
import com.example.viewmodel.CipherChatViewModel
import com.example.viewmodel.WorkspaceTab
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MainWorkspaceScreen(
    viewModel: CipherChatViewModel,
    currentUserId: String
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val channels by viewModel.channels.collectAsStateWithLifecycle()
    val activeChannel by viewModel.activeChannel.collectAsStateWithLifecycle()
    val activeMessages by viewModel.activeMessages.collectAsStateWithLifecycle()
    val pendingOutboxCount by viewModel.pendingOutboxCount.collectAsStateWithLifecycle()
    val totalStoredCount by viewModel.totalStoredMessagesCount.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    LaunchedEffect(uiState.bannerMessage) {
        val msg = uiState.bannerMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.dismissBanner()
    }

    LaunchedEffect(uiState.errorMessage) {
        val err = uiState.errorMessage ?: return@LaunchedEffect
        if (!uiState.showPairDialog) {
            snackbarHostState.showSnackbar(err)
            viewModel.dismissError()
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpandedLayout = maxWidth >= 700.dp

        // Compact phone full-screen chat thread
        if (!isExpandedLayout && activeChannel != null) {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                contentWindowInsets = WindowInsets(0, 0, 0, 0)
            ) { innerPadding ->
                ChatThreadScreen(
                    channel = activeChannel!!,
                    currentUserId = currentUserId,
                    messages = activeMessages,
                    isEffectivelyOnline = uiState.isEffectivelyOnline,
                    showBackButton = true,
                    inspectedMessage = uiState.inspectedMessage,
                    showSafetyDialog = uiState.showSafetyDialog,
                    onBack = viewModel::closeActiveChannel,
                    onSendMessage = viewModel::sendMessage,
                    onInspectMessage = viewModel::inspectMessage,
                    onToggleSafetyDialog = viewModel::setSafetyDialogVisible,
                    onSetPartnerVerified = viewModel::setPartnerVerified,
                    onRetrySync = viewModel::triggerManualSync,
                    modifier = Modifier.padding(innerPadding)
                )
            }
        } else if (isExpandedLayout) {
            // Adaptive Medium/Expanded Layout: NavigationRail + List-Detail Split View
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                contentWindowInsets = WindowInsets.safeDrawing
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        Spacer(modifier = Modifier.height(12.dp))
                        NavigationRailItem(
                            selected = uiState.selectedTab == WorkspaceTab.CHATS,
                            onClick = { viewModel.selectTab(WorkspaceTab.CHATS) },
                            icon = {
                                Icon(
                                    imageVector = if (uiState.selectedTab == WorkspaceTab.CHATS) {
                                        Icons.Rounded.ChatBubble
                                    } else {
                                        Icons.Rounded.ChatBubbleOutline
                                    },
                                    contentDescription = stringResource(R.string.tab_chats)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_chats)) }
                        )
                        NavigationRailItem(
                            selected = uiState.selectedTab == WorkspaceTab.SECURITY,
                            onClick = { viewModel.selectTab(WorkspaceTab.SECURITY) },
                            icon = {
                                Icon(
                                    imageVector = Icons.Rounded.Security,
                                    contentDescription = stringResource(R.string.tab_vault)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_vault)) }
                        )
                    }

                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    if (uiState.selectedTab == WorkspaceTab.SECURITY) {
                        VaultSecurityScreen(
                            uiState = uiState,
                            totalStoredCount = totalStoredCount,
                            pendingOutboxCount = pendingOutboxCount,
                            verifiedPartnerCount = channels.count { it.channel.verifiedLocally },
                            onToggleOfflinePause = viewModel::toggleOfflinePause,
                            onManualSync = viewModel::triggerManualSync,
                            onClearMemoryCache = viewModel::clearDecryptedMemoryCache,
                            onSignOut = {
                                signOutUser(
                                    credentialManager = credentialManager,
                                    scope = scope,
                                    onBeforeSignOut = viewModel::prepareForSignOut
                                )
                            },
                            onCopiedNotice = { notice ->
                                scope.launchSnackbar(snackbarHostState, notice)
                            }
                        )
                    } else {
                        // List-Detail Split Pane
                        ChatsListPane(
                            channels = channels,
                            selectedPairId = activeChannel?.pairId,
                            isEffectivelyOnline = uiState.isEffectivelyOnline,
                            isOfflinePaused = uiState.isOfflinePaused,
                            isSyncing = uiState.isSyncingOutbox,
                            pendingOutboxCount = pendingOutboxCount,
                            myCipherCode = uiState.identity?.cipherCode ?: "",
                            onToggleOfflinePause = viewModel::toggleOfflinePause,
                            onManualSync = viewModel::triggerManualSync,
                            onOpenChannel = viewModel::openChannel,
                            onOpenPairDialog = { viewModel.setPairDialogVisible(true) },
                            onOpenPersonalVault = viewModel::openPersonalVault,
                            modifier = Modifier.width(340.dp).fillMaxHeight()
                        )
                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            if (activeChannel != null) {
                                ChatThreadScreen(
                                    channel = activeChannel!!,
                                    currentUserId = currentUserId,
                                    messages = activeMessages,
                                    isEffectivelyOnline = uiState.isEffectivelyOnline,
                                    showBackButton = false,
                                    inspectedMessage = uiState.inspectedMessage,
                                    showSafetyDialog = uiState.showSafetyDialog,
                                    onBack = viewModel::closeActiveChannel,
                                    onSendMessage = viewModel::sendMessage,
                                    onInspectMessage = viewModel::inspectMessage,
                                    onToggleSafetyDialog = viewModel::setSafetyDialogVisible,
                                    onSetPartnerVerified = viewModel::setPartnerVerified,
                                    onRetrySync = viewModel::triggerManualSync
                                )
                            } else {
                                EmptyDetailPlaceholder(
                                    onPairClick = { viewModel.setPairDialogVisible(true) },
                                    onVaultClick = viewModel::openPersonalVault
                                )
                            }
                        }
                    }
                }
            }
        } else {
            // Compact Phone Layout: Bottom NavigationBar + FAB
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                contentWindowInsets = WindowInsets.safeDrawing,
                floatingActionButton = {
                    if (uiState.selectedTab == WorkspaceTab.CHATS) {
                        ExtendedFloatingActionButton(
                            onClick = { viewModel.setPairDialogVisible(true) },
                            icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                            text = { Text(stringResource(R.string.pair_partner)) },
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.testTag("pair_partner_fab")
                        )
                    }
                },
                bottomBar = {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        NavigationBarItem(
                            selected = uiState.selectedTab == WorkspaceTab.CHATS,
                            onClick = { viewModel.selectTab(WorkspaceTab.CHATS) },
                            icon = {
                                Icon(
                                    imageVector = if (uiState.selectedTab == WorkspaceTab.CHATS) {
                                        Icons.Rounded.ChatBubble
                                    } else {
                                        Icons.Rounded.ChatBubbleOutline
                                    },
                                    contentDescription = stringResource(R.string.tab_chats)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_chats)) },
                            modifier = Modifier.testTag("nav_tab_chats")
                        )
                        NavigationBarItem(
                            selected = uiState.selectedTab == WorkspaceTab.SECURITY,
                            onClick = { viewModel.selectTab(WorkspaceTab.SECURITY) },
                            icon = {
                                Icon(
                                    imageVector = Icons.Rounded.Security,
                                    contentDescription = stringResource(R.string.tab_vault)
                                )
                            },
                            label = { Text(stringResource(R.string.tab_vault)) },
                            modifier = Modifier.testTag("nav_tab_security")
                        )
                    }
                }
            ) { innerPadding ->
                if (uiState.selectedTab == WorkspaceTab.CHATS) {
                    ChatsListPane(
                        channels = channels,
                        selectedPairId = activeChannel?.pairId,
                        isEffectivelyOnline = uiState.isEffectivelyOnline,
                        isOfflinePaused = uiState.isOfflinePaused,
                        isSyncing = uiState.isSyncingOutbox,
                        pendingOutboxCount = pendingOutboxCount,
                        myCipherCode = uiState.identity?.cipherCode ?: "",
                        onToggleOfflinePause = viewModel::toggleOfflinePause,
                        onManualSync = viewModel::triggerManualSync,
                        onOpenChannel = viewModel::openChannel,
                        onOpenPairDialog = { viewModel.setPairDialogVisible(true) },
                        onOpenPersonalVault = viewModel::openPersonalVault,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    )
                } else {
                    VaultSecurityScreen(
                        uiState = uiState,
                        totalStoredCount = totalStoredCount,
                        pendingOutboxCount = pendingOutboxCount,
                        verifiedPartnerCount = channels.count { it.channel.verifiedLocally },
                        onToggleOfflinePause = viewModel::toggleOfflinePause,
                        onManualSync = viewModel::triggerManualSync,
                        onClearMemoryCache = viewModel::clearDecryptedMemoryCache,
                        onSignOut = {
                            signOutUser(
                                credentialManager = credentialManager,
                                scope = scope,
                                onBeforeSignOut = viewModel::prepareForSignOut
                            )
                        },
                        onCopiedNotice = { notice ->
                            scope.launchSnackbar(snackbarHostState, notice)
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    )
                }
            }
        }
    }

    if (uiState.showPairDialog) {
        PairPartnerDialog(
            myCipherCode = uiState.identity?.cipherCode ?: "—",
            isPairing = uiState.isPairing,
            errorMessage = uiState.errorMessage,
            onDismiss = { viewModel.setPairDialogVisible(false) },
            onPairWithCode = viewModel::pairWithCipherCode,
            onOpenPersonalVault = viewModel::openPersonalVault
        )
    }
}

@Composable
private fun ChatsListPane(
    channels: List<ChannelSummary>,
    selectedPairId: String?,
    isEffectivelyOnline: Boolean,
    isOfflinePaused: Boolean,
    isSyncing: Boolean,
    pendingOutboxCount: Int,
    myCipherCode: String,
    onToggleOfflinePause: (Boolean) -> Unit,
    onManualSync: () -> Unit,
    onOpenChannel: (String) -> Unit,
    onOpenPairDialog: () -> Unit,
    onOpenPersonalVault: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Top Header + Live Sync Status Strip
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    if (myCipherCode.isNotBlank()) {
                        Text(
                            text = "ID: $myCipherCode",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                // Quick Offline-Pause Test Chip
                FilterChip(
                    selected = isOfflinePaused,
                    onClick = { onToggleOfflinePause(!isOfflinePaused) },
                    label = {
                        Text(
                            text = if (isOfflinePaused) "Offline" else "Online",
                            style = MaterialTheme.typography.labelMedium
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (isEffectivelyOnline) Icons.Rounded.CloudDone else Icons.Rounded.CloudOff,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.tertiary,
                        selectedLeadingIconColor = MaterialTheme.colorScheme.tertiary
                    ),
                    modifier = Modifier.testTag("offline_toggle_chip")
                )
            }

            // Outbox Sync Status Banner
            AnimatedVisibility(visible = !isEffectivelyOnline || pendingOutboxCount > 0 || isSyncing) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = if (!isEffectivelyOnline) {
                        MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.75f)
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.75f)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = isEffectivelyOnline && !isSyncing, onClick = onManualSync)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = when {
                                isSyncing -> Icons.Rounded.Sync
                                !isEffectivelyOnline -> Icons.Rounded.CloudOff
                                else -> Icons.Rounded.Sync
                            },
                            contentDescription = null,
                            tint = if (!isEffectivelyOnline) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.secondary
                            },
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = when {
                                isSyncing -> stringResource(R.string.status_syncing)
                                !isEffectivelyOnline && pendingOutboxCount > 0 ->
                                    "Offline · $pendingOutboxCount encrypted message${if (pendingOutboxCount == 1) "" else "s"} queued in SQLite"
                                !isEffectivelyOnline ->
                                    stringResource(R.string.status_offline_paused)
                                else ->
                                    "$pendingOutboxCount queued in outbox · Tap to sync now"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }

        if (channels.isEmpty()) {
            EmptyChannelsView(
                onPairPartner = onOpenPairDialog,
                onOpenPersonalVault = onOpenPersonalVault,
                modifier = Modifier.weight(1f)
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 92.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(channels, key = { it.channel.pairId }) { summary ->
                    ChannelListCard(
                        summary = summary,
                        selected = summary.channel.pairId == selectedPairId,
                        onClick = { onOpenChannel(summary.channel.pairId) }
                    )
                }
            }
        }
    }
}

@Composable
private fun ChannelListCard(
    summary: ChannelSummary,
    selected: Boolean,
    onClick: () -> Unit
) {
    val channel = summary.channel
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                },
                shape = MaterialTheme.shapes.medium
            )
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onClick)
            .testTag("channel_card_${channel.pairId}")
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(
                        if (channel.selfVault) MaterialTheme.colorScheme.secondaryContainer
                        else MaterialTheme.colorScheme.primaryContainer
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (channel.selfVault) {
                    Icon(
                        imageVector = Icons.Rounded.LockPerson,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary
                    )
                } else {
                    Text(
                        text = channel.partnerName.take(2).uppercase(),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = channel.partnerName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (channel.verifiedLocally) {
                            Spacer(modifier = Modifier.width(5.dp))
                            Icon(
                                imageVector = Icons.Rounded.VerifiedUser,
                                contentDescription = stringResource(R.string.cd_verified_badge),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }

                    if (channel.lastMessageAtMs > 0L) {
                        Text(
                            text = formatShortTime(channel.lastMessageAtMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = summary.lastMessagePreview ?: "Tap to start encrypted conversation",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (summary.pendingOutboxCount > 0) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            Text(
                                text = "${summary.pendingOutboxCount} queued",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyChannelsView(
    onPairPartner: () -> Unit,
    onOpenPersonalVault: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_empty_vault),
            contentDescription = stringResource(R.string.cd_empty_vault),
            modifier = Modifier
                .fillMaxWidth()
                .height(172.dp)
                .clip(MaterialTheme.shapes.large)
                .border(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant,
                    MaterialTheme.shapes.large
                ),
            contentScale = ContentScale.Crop
        )
        Spacer(modifier = Modifier.height(20.dp))
        Text(
            text = stringResource(R.string.empty_chats_title),
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.empty_chats_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(20.dp))

        Button(
            onClick = onPairPartner,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .testTag("empty_pair_partner_button")
        ) {
            Icon(Icons.Rounded.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.pair_partner))
        }

        Spacer(modifier = Modifier.height(10.dp))

        OutlinedButton(
            onClick = onOpenPersonalVault,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .testTag("open_personal_vault_button")
        ) {
            Icon(Icons.Rounded.LockPerson, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.open_personal_vault))
        }
    }
}

@Composable
private fun EmptyDetailPlaceholder(
    onPairClick: () -> Unit,
    onVaultClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.Shield,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(52.dp)
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = "Select an Encrypted Channel",
            style = MaterialTheme.typography.titleLarge
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "All messages stay AES-256-GCM encrypted in local SQLite and Firestore.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onPairClick) {
                Text(stringResource(R.string.pair_partner))
            }
            OutlinedButton(onClick = onVaultClick) {
                Text(stringResource(R.string.open_personal_vault))
            }
        }
    }
}

private fun kotlinx.coroutines.CoroutineScope.launchSnackbar(
    snackbarHostState: SnackbarHostState,
    message: String
) {
    this.launch {
        snackbarHostState.showSnackbar(message)
    }
}

private fun formatShortTime(epochMs: Long): String {
    return SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(epochMs))
}
