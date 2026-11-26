package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.crypto.E2eeCryptoEngine
import com.example.data.CipherChatRepository
import com.example.data.NetworkConnectivityMonitor
import com.example.data.local.CipherChatDatabase
import com.example.data.remote.FirestoreRelayDataSource
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.MainWorkspaceScreen
import com.example.ui.theme.CipherChatTheme
import com.example.viewmodel.CipherChatViewModel
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            CipherChatTheme(darkTheme = true) {
                CipherChatRoot()
            }
        }
    }
}

@Composable
private fun CipherChatRoot() {
    var currentUser by remember { mutableStateOf(Firebase.auth.currentUser) }

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            currentUser = auth.currentUser
        }
        Firebase.auth.addAuthStateListener(listener)
        onDispose {
            Firebase.auth.removeAuthStateListener(listener)
        }
    }

    val user = currentUser
    if (user == null) {
        AuthScreen(onAuthSuccess = { currentUser = Firebase.auth.currentUser })
    } else {
        val uid = user.uid
        val displayName = user.displayName?.takeIf { it.isNotBlank() } ?: "Vault User"

        key(uid) {
            val viewModel: CipherChatViewModel = viewModel(
                key = uid,
                factory = viewModelFactory {
                    initializer {
                        val app = checkNotNull(this[APPLICATION_KEY]) {
                            "APPLICATION_KEY missing from CreationExtras"
                        }
                        val databaseId = app.getString(R.string.firestore_database_id)
                        val firestore = FirebaseFirestore.getInstance(databaseId)
                        val localDb = CipherChatDatabase.getInstance(app)
                        val crypto = E2eeCryptoEngine(app)
                        val relay = FirestoreRelayDataSource(firestore)
                        val repo = CipherChatRepository(localDb, relay, crypto)
                        val connectivity = NetworkConnectivityMonitor(app)
                        CipherChatViewModel(
                            repository = repo,
                            connectivityMonitor = connectivity,
                            currentUserId = uid,
                            currentDisplayName = displayName
                        )
                    }
                }
            )
            MainWorkspaceScreen(
                viewModel = viewModel,
                currentUserId = uid
            )
        }
    }
}
