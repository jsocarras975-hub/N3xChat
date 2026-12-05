package com.n3xchat.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Navy = Color(0xFF0B0B27)
private val NavyLight = Color(0xFF17173D)
private val NavyBubble = Color(0xFF23234F)
private val Cyan = Color(0xFF22D3EE)
private val Muted = Color(0xFF9A9AC0)

private val N3xScheme = darkColorScheme(
    primary = Cyan,
    onPrimary = Navy,
    background = Navy,
    onBackground = Color.White,
    surface = NavyLight,
    onSurface = Color.White,
)

private enum class Screen { Setup, Home, Chat, Invite, Settings }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = N3xScheme) {
                Surface(modifier = Modifier.fillMaxSize(), color = Navy) {
                    N3xChatApp()
                }
            }
        }
    }
}

@Composable
private fun N3xChatApp() {
    val context = LocalContext.current
    val store = remember { IdentityStore(context) }
    val scope = rememberCoroutineScope()
    var screen by remember { mutableStateOf(if (store.hasIdentity) Screen.Home else Screen.Setup) }
    var chatPub by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableStateOf(0) }

    // Foreground polling loop: fetch new messages every 12 s while the app
    // is open. (v1 has no push notifications; see README.)
    LaunchedEffect(store.hasIdentity) {
        if (store.hasIdentity) {
            while (true) {
                withContext(Dispatchers.IO) { Sync.syncNow(context) }
                tick++
                delay(12_000)
            }
        }
    }

    when (screen) {
        Screen.Setup -> SetupScreen(onDone = { screen = Screen.Home; tick++ })
        Screen.Home -> HomeScreen(
            tick = tick,
            onOpenChat = { pub -> chatPub = pub; screen = Screen.Chat },
            onInvite = { screen = Screen.Invite },
            onSettings = { screen = Screen.Settings },
            onRefresh = {
                scope.launch { withContext(Dispatchers.IO) { Sync.syncNow(context) }; tick++ }
            },
        )
        Screen.Chat -> {
            val contact = AppDb.get(context).contacts().firstOrNull { it.publicKeyB64 == chatPub }
            if (contact == null) {
                screen = Screen.Home
            } else {
                ChatScreen(
                    contact = contact,
                    tick = tick,
                    onBack = { screen = Screen.Home; tick++ },
                    onSent = { tick++ },
                )
            }
        }
        Screen.Invite -> InviteScreen(onBack = { screen = Screen.Home; tick++ })
        Screen.Settings -> SettingsScreen(onBack = { screen = Screen.Home; tick++ })
    }
}

@Composable
private fun Header(title: String, onBack: (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    Row(
        modifier = Modifier.fillMaxWidth().background(NavyLight).padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            TextButton(onClick = onBack) { Text("← Back", color = Cyan) }
        }
        Text(
            title,
            color = Color.White,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 8.dp).weight(1f),
        )
        actions()
    }
}

@Composable
private fun SetupScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val store = remember { IdentityStore(context) }
    var name by remember { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("N3xChat", color = Cyan, fontSize = 36.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text(
            "Private, end-to-end encrypted messaging. No phone number, no email, " +
                "no account - your identity is a key that never leaves this phone.",
            color = Muted, fontSize = 15.sp,
        )
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Your display name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = { store.createIdentity(name.trim()); onDone() },
            enabled = name.isNotBlank(),
            colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Create my identity") }
    }
}

@Composable
private fun HomeScreen(
    tick: Int,
    onOpenChat: (String) -> Unit,
    onInvite: () -> Unit,
    onSettings: () -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val contacts = remember(tick) { AppDb.get(context).contacts() }
    Column(modifier = Modifier.fillMaxSize()) {
        Header("N3xChat", actions = {
            TextButton(onClick = onInvite) { Text("Invite", color = Cyan) }
            TextButton(onClick = onSettings) { Text("Settings", color = Cyan) }
        })
        if (contacts.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Text("No contacts yet.", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(
                    "N3xChat is invite-only. Tap Invite to get your code, send it to a friend, " +
                        "and paste theirs to add them.",
                    color = Muted,
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = onInvite,
                    colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
                ) { Text("Go to Invite") }
            }
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(contacts, key = { it.publicKeyB64 }) { contact ->
                    Column(
                        modifier = Modifier.fillMaxWidth()
                            .clickable { onOpenChat(contact.publicKeyB64) }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Text(contact.name, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        if (contact.lastMessage.isNotEmpty()) {
                            Text(
                                contact.lastMessage,
                                color = Muted, fontSize = 14.sp, maxLines = 1,
                            )
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(NavyLight))
                }
            }
        }
        TextButton(onClick = onRefresh, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("Check for new messages", color = Cyan)
        }
    }
}

@Composable
private fun ChatScreen(contact: Contact, tick: Int, onBack: () -> Unit, onSent: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val messages = remember(tick, contact.publicKeyB64) {
        AppDb.get(context).messages(contact.publicKeyB64)
    }
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Header(contact.name, onBack = onBack)
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(messages, key = { it.id }) { msg ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (msg.mine) Arrangement.End else Arrangement.Start,
                ) {
                    Surface(
                        color = if (msg.mine) Cyan else NavyBubble,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(0.82f),
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(
                                msg.body,
                                color = if (msg.mine) Navy else Color.White,
                                fontSize = 16.sp,
                            )
                            Text(
                                formatTime(msg.ts) + if (msg.mine && msg.status == "queued") " · queued" else "",
                                color = if (msg.mine) Navy.copy(alpha = 0.6f) else Muted,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().background(NavyLight).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text("Message") },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    val text = draft.trim()
                    if (text.isNotEmpty()) {
                        draft = ""
                        scope.launch {
                            withContext(Dispatchers.IO) { Sync.sendMessage(context, contact, text) }
                            onSent()
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
            ) { Text("Send") }
        }
    }
}

@Composable
private fun InviteScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { IdentityStore(context) }
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val myCode = remember {
        Invite.encode(store.displayName, store.publicKey ?: ByteArray(0), store.relayUrl)
    }
    val qrBitmap = remember(myCode) { runCatching { Qr.bitmap(myCode) }.getOrNull() }
    var paste by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
    ) {
        Header("Invite", onBack = onBack)
        Column(modifier = Modifier.padding(16.dp)) {
            Text("Your invite code", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text(
                "Send this to a friend. It holds only your public key, name and relay - never your private key.",
                color = Muted, fontSize = 13.sp,
            )
            Spacer(Modifier.height(10.dp))
            if (qrBitmap != null) {
                Image(
                    bitmap = qrBitmap.asImageBitmap(),
                    contentDescription = "Your invite QR code",
                    modifier = Modifier.fillMaxWidth(0.7f).align(Alignment.CenterHorizontally),
                )
                Spacer(Modifier.height(10.dp))
            }
            OutlinedTextField(
                value = myCode,
                onValueChange = {},
                readOnly = true,
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4,
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { clipboard.setText(AnnotatedString(myCode)); status = "Copied." },
                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
            ) { Text("Copy my code") }
            Spacer(Modifier.height(24.dp))
            Text("Add a contact", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text("Paste a friend's invite code:", color = Muted, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = paste,
                onValueChange = { paste = it },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4,
                placeholder = { Text("N3XCHAT1:...") },
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    val contact = Invite.decode(paste)
                    if (contact == null) {
                        status = "That code doesn't look right."
                    } else if (contact.keyHash == store.myKeyHash()) {
                        status = "That's your own code."
                    } else {
                        scope.launch {
                            withContext(Dispatchers.IO) { AppDb.get(context).addContact(contact) }
                            status = "Added ${contact.name}. Go back and tap their name to chat."
                            paste = ""
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
            ) { Text("Add contact") }
            if (status.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(status, color = Cyan, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { IdentityStore(context) }
    var name by remember { mutableStateOf(store.displayName) }
    var relay by remember { mutableStateOf(store.relayUrl) }
    var saved by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxSize()) {
        Header("Settings", onBack = onBack)
        Column(modifier = Modifier.padding(16.dp)) {
            Text("Display name", color = Muted, fontSize = 13.sp)
            OutlinedTextField(
                value = name,
                onValueChange = { name = it; saved = false },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
            Text("Relay server URL", color = Muted, fontSize = 13.sp)
            OutlinedTextField(
                value = relay,
                onValueChange = { relay = it; saved = false },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "The default is a placeholder. N3xChat only delivers messages once a real " +
                    "relay is running and its URL is set here (see the server folder in the repo). " +
                    "Everything else - identity, invites, history - works without it.",
                color = Muted, fontSize = 12.sp,
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    store.displayName = name.trim()
                    store.relayUrl = relay
                    saved = true
                },
                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
            ) { Text("Save") }
            if (saved) {
                Spacer(Modifier.height(8.dp))
                Text("Saved.", color = Cyan)
            }
            Spacer(Modifier.height(24.dp))
            Text("Your public key hash", color = Muted, fontSize = 13.sp)
            Text(store.myKeyHash(), color = Muted, fontSize = 11.sp)
        }
    }
}

private fun formatTime(ts: Long): String =
    SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(ts))
