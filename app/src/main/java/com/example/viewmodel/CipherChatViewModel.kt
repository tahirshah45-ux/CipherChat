package com.example.viewmodel

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.crypto.IdentityKeyInfo
import com.example.data.ChannelSummary
import com.example.data.CipherChatRepository
import com.example.data.DecryptedMessage
import com.example.data.NetworkConnectivityMonitor
import com.example.data.local.PeerChannelEntity
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class WorkspaceTab {
    CHATS,
    SECURITY
}

data class VaultUiState(
    val identity: IdentityKeyInfo? = null,
    val displayName: String = "",
    val selectedTab: WorkspaceTab = WorkspaceTab.CHATS,
    val activePairId: String? = null,
    val isDeviceOnline: Boolean = true,
    val isOfflinePaused: Boolean = false,
    val isSyncingOutbox: Boolean = false,
    val isPairing: Boolean = false,
    val showPairDialog: Boolean = false,
    val inspectedMessage: DecryptedMessage? = null,
    val showSafetyDialog: Boolean = false,
    val decryptedCacheEntries: Int = 0,
    val bannerMessage: String? = null,
    val errorMessage: String? = null
) {
    val isEffectivelyOnline: Boolean get() = isDeviceOnline && !isOfflinePaused
}

@OptIn(ExperimentalCoroutinesApi::class)
class CipherChatViewModel(
    private val repository: CipherChatRepository,
    private val connectivityMonitor: NetworkConnectivityMonitor,
    private val currentUserId: String,
    private val currentDisplayName: String
) : ViewModel() {

    private val _uiState = MutableStateFlow(VaultUiState(displayName = currentDisplayName))
    val uiState: StateFlow<VaultUiState> = _uiState.asStateFlow()

    val channels: StateFlow<List<ChannelSummary>> =
        repository.observeChannelsWithSummaries(currentUserId)
            .catch { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "Local channels stream error", error)
                emit(emptyList())
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
                initialValue = emptyList()
            )

    val pendingOutboxCount: StateFlow<Int> =
        repository.observePendingOutboxCount(currentUserId)
            .catch { if (it is CancellationException) throw it; emit(0) }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
                initialValue = 0
            )

    val totalStoredMessagesCount: StateFlow<Int> =
        repository.observeTotalStoredCount(currentUserId)
            .catch { if (it is CancellationException) throw it; emit(0) }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
                initialValue = 0
            )

    val activeChannel: StateFlow<PeerChannelEntity?> =
        combine(channels, _uiState) { list, state ->
            state.activePairId?.let { id -> list.firstOrNull { it.channel.pairId == id }?.channel }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = null
        )

    val activeMessages: StateFlow<List<DecryptedMessage>> =
        activeChannel.flatMapLatest { channel ->
            if (channel == null) {
                flowOf(emptyList())
            } else {
                repository.observeDecryptedMessages(currentUserId, channel)
            }
        }
            .catch { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "Local messages stream error", error)
                emit(emptyList())
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
                initialValue = emptyList()
            )

    private var cloudConversationsJob: Job? = null
    private var activeCloudMessagesJob: Job? = null

    init {
        bootstrapIdentityAndConnectivity()
    }

    private fun bootstrapIdentityAndConnectivity() {
        viewModelScope.launch {
            val identity = repository.initializeIdentity(
                uid = currentUserId,
                displayName = currentDisplayName,
                canSyncOnline = _uiState.value.isEffectivelyOnline
            )
            _uiState.update {
                it.copy(
                    identity = identity,
                    decryptedCacheEntries = repository.decryptedCacheCount()
                )
            }
            if (_uiState.value.isEffectivelyOnline) {
                startCloudConversationsListener(identity)
                flushOutboxInternal(showSuccessBanner = false)
            }
        }

        viewModelScope.launch {
            connectivityMonitor.observeIsOnline().collect { online ->
                val previouslyEffective = _uiState.value.isEffectivelyOnline
                _uiState.update { it.copy(isDeviceOnline = online) }
                val nowEffective = _uiState.value.isEffectivelyOnline
                if (!previouslyEffective && nowEffective) {
                    onConnectivityRestored()
                } else if (!nowEffective) {
                    stopCloudListeners()
                }
            }
        }
    }

    private fun onConnectivityRestored() {
        val identity = _uiState.value.identity ?: return
        viewModelScope.launch {
            repository.publishIdentityToCloud(identity, currentDisplayName)
            startCloudConversationsListener(identity)
            _uiState.value.activePairId?.let { startCloudMessagesListener(it) }
            flushOutboxInternal(showSuccessBanner = true)
        }
    }

    private fun startCloudConversationsListener(identity: IdentityKeyInfo) {
        cloudConversationsJob?.cancel()
        if (!_uiState.value.isEffectivelyOnline) return
        cloudConversationsJob = viewModelScope.launch {
            repository.observeCloudConversations(currentUserId)
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val root = firestoreError ?: error
                    Log.w(TAG, "Cloud conversations sync error", root)
                    _uiState.update {
                        it.copy(errorMessage = "Cloud sync paused: ${root.message ?: "check connection"}")
                    }
                }
                .collect { docs ->
                    repository.ingestCloudConversations(
                        ownerUid = currentUserId,
                        localPublicKeyB64 = identity.publicKeyB64,
                        docs = docs
                    )
                }
        }
    }

    private fun startCloudMessagesListener(pairId: String) {
        activeCloudMessagesJob?.cancel()
        if (!_uiState.value.isEffectivelyOnline) return
        activeCloudMessagesJob = viewModelScope.launch {
            repository.observeCloudMessages(pairId, currentUserId)
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val root = firestoreError ?: error
                    Log.w(TAG, "Cloud messages sync error", root)
                }
                .collect { docs ->
                    repository.ingestCloudMessages(
                        ownerUid = currentUserId,
                        pairId = pairId,
                        docs = docs,
                        markPartnerMessagesRead = _uiState.value.activePairId == pairId
                    )
                    _uiState.update { it.copy(decryptedCacheEntries = repository.decryptedCacheCount()) }
                }
        }
    }

    private fun stopCloudListeners() {
        cloudConversationsJob?.cancel()
        cloudConversationsJob = null
        activeCloudMessagesJob?.cancel()
        activeCloudMessagesJob = null
    }

    fun selectTab(tab: WorkspaceTab) {
        _uiState.update { it.copy(selectedTab = tab) }
    }

    fun openChannel(pairId: String) {
        _uiState.update {
            it.copy(
                activePairId = pairId,
                selectedTab = WorkspaceTab.CHATS,
                showSafetyDialog = false,
                inspectedMessage = null
            )
        }
        viewModelScope.launch {
            repository.resetUnread(currentUserId, pairId)
        }
        if (_uiState.value.isEffectivelyOnline) {
            startCloudMessagesListener(pairId)
        }
    }

    fun closeActiveChannel() {
        activeCloudMessagesJob?.cancel()
        activeCloudMessagesJob = null
        _uiState.update {
            it.copy(
                activePairId = null,
                showSafetyDialog = false,
                inspectedMessage = null
            )
        }
    }

    fun setPairDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(showPairDialog = visible, errorMessage = if (visible) null else it.errorMessage) }
    }

    fun pairWithCipherCode(rawCode: String) {
        val identity = _uiState.value.identity ?: return
        if (!_uiState.value.isEffectivelyOnline) {
            _uiState.update {
                it.copy(errorMessage = "Disable Offline Mode and connect to the internet to look up a new partner's public key.")
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isPairing = true, errorMessage = null) }
            val result = repository.pairWithDedicatedPartner(
                identity = identity,
                localDisplayName = currentDisplayName,
                partnerCipherCodeInput = rawCode
            )
            result.fold(
                onSuccess = { channel ->
                    _uiState.update {
                        it.copy(
                            isPairing = false,
                            showPairDialog = false,
                            bannerMessage = "Paired encrypted channel with ${channel.partnerName}"
                        )
                    }
                    openChannel(channel.pairId)
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isPairing = false,
                            errorMessage = err.localizedMessage ?: "Unable to pair with that Cipher ID"
                        )
                    }
                }
            )
        }
    }

    fun openPersonalVault() {
        val identity = _uiState.value.identity ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isPairing = true, errorMessage = null) }
            val result = repository.openPersonalVault(
                identity = identity,
                localDisplayName = currentDisplayName,
                canSyncOnline = _uiState.value.isEffectivelyOnline
            )
            result.fold(
                onSuccess = { channel ->
                    _uiState.update {
                        it.copy(
                            isPairing = false,
                            showPairDialog = false,
                            bannerMessage = "Personal Encrypted Vault ready"
                        )
                    }
                    openChannel(channel.pairId)
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isPairing = false,
                            errorMessage = err.localizedMessage ?: "Failed to open vault"
                        )
                    }
                }
            )
        }
    }

    fun sendMessage(plaintext: String) {
        val channel = activeChannel.value ?: return
        viewModelScope.launch {
            val result = repository.queueEncryptedMessage(
                ownerUid = currentUserId,
                channel = channel,
                rawPlaintext = plaintext
            )
            result.fold(
                onSuccess = {
                    _uiState.update { it.copy(decryptedCacheEntries = repository.decryptedCacheCount()) }
                    if (_uiState.value.isEffectivelyOnline) {
                        flushOutboxInternal(showSuccessBanner = false)
                    } else {
                        _uiState.update {
                            it.copy(bannerMessage = "Encrypted & queued in local SQLite outbox (Offline)")
                        }
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(errorMessage = err.localizedMessage ?: "Could not encrypt message")
                    }
                }
            )
        }
    }

    fun toggleOfflinePause(paused: Boolean) {
        _uiState.update { it.copy(isOfflinePaused = paused) }
        if (paused) {
            stopCloudListeners()
            _uiState.update {
                it.copy(bannerMessage = "Offline Pause active — outgoing encrypted messages queue in SQLite")
            }
        } else if (_uiState.value.isDeviceOnline) {
            onConnectivityRestored()
        }
    }

    fun triggerManualSync() {
        if (!_uiState.value.isEffectivelyOnline) {
            _uiState.update {
                it.copy(bannerMessage = "Offline — reconnect or turn off Offline Mode to sync queued messages")
            }
            return
        }
        viewModelScope.launch {
            flushOutboxInternal(showSuccessBanner = true)
        }
    }

    private suspend fun flushOutboxInternal(showSuccessBanner: Boolean) {
        val identity = _uiState.value.identity ?: return
        if (!_uiState.value.isEffectivelyOnline) return
        _uiState.update { it.copy(isSyncingOutbox = true) }
        val report = repository.flushPendingOutbox(identity, currentDisplayName)
        _uiState.update { state ->
            val msg = when {
                report.syncedCount > 0 && showSuccessBanner ->
                    "Synced ${report.syncedCount} queued encrypted message${if (report.syncedCount == 1) "" else "s"}"
                report.failedCount > 0 ->
                    "Outbox sync retry pending (${report.failedCount} queued)"
                showSuccessBanner ->
                    "All encrypted messages are up to date"
                else -> state.bannerMessage
            }
            state.copy(
                isSyncingOutbox = false,
                bannerMessage = msg
            )
        }
    }

    fun inspectMessage(message: DecryptedMessage?) {
        _uiState.update { it.copy(inspectedMessage = message) }
    }

    fun setSafetyDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(showSafetyDialog = visible) }
    }

    fun setPartnerVerified(pairId: String, verified: Boolean) {
        viewModelScope.launch {
            repository.toggleChannelVerified(currentUserId, pairId, verified)
            _uiState.update {
                it.copy(
                    bannerMessage = if (verified) "Safety Number marked as verified" else "Verification cleared"
                )
            }
        }
    }

    fun clearDecryptedMemoryCache() {
        val cleared = repository.clearDecryptedCache()
        _uiState.update {
            it.copy(
                decryptedCacheEntries = 0,
                bannerMessage = "Cleared $cleared decrypted message${if (cleared == 1) "" else "s"} from RAM (SQLite remains encrypted)"
            )
        }
    }

    fun prepareForSignOut() {
        stopCloudListeners()
        repository.clearDecryptedCache()
    }

    fun dismissBanner() {
        _uiState.update { it.copy(bannerMessage = null) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    override fun onCleared() {
        super.onCleared()
        stopCloudListeners()
        repository.clearDecryptedCache()
    }

    private companion object {
        const val TAG = "CipherChatVM"
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}
