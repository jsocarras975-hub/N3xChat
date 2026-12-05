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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import org.json.JSONArray
import org.json.JSONObject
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

val STICKERS = listOf(
    "😀", "😂", "😍", "🤣", "😎", "🥳", "😭", "😡",
    "👍", "👎", "🙏", "🔥", "💯", "🎉", "❤️", "💔",
    "🤖", "👾", "🚀", "🌮", "🍕", "🐱", "🐶", "⭐",
)

val AVATAR_EMOJIS = listOf("😀", "😎", "🤖", "👾", "🦊", "🐱", "🐶", "🦉", "🌟", "🔥")
val AVATAR_COLORS = listOf("#22D3EE", "#2FA84F", "#F59E0B", "#EF4444", "#A855F7", "#EC4899", "#9A9AC0")

private enum class Screen { Setup, Main, Chat, CreateGroup, BotFather }
private enum class Tab { Chats, Discover, Code, Profile }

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
    var screen by remember { mutableStateOf(if (store.hasIdentity) Screen.Main else Screen.Setup) }
    var tab by remember { mutableStateOf(Tab.Chats) }
    var chatConv by remember { mutableStateOf<String?>(null) }
    var createPublic by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) }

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
        Screen.Setup -> SetupScreen(onDone = { screen = Screen.Main; tick++ })
        Screen.Main -> MainScreen(
            tab = tab,
            tick = tick,
            onTab = { tab = it },
            onOpenChat = { conv -> chatConv = conv; screen = Screen.Chat },
            onOpenBotFather = { screen = Screen.BotFather },
            onCreateGroup = { pub -> createPublic = pub; screen = Screen.CreateGroup },
            onRefresh = {
                scope.launch { withContext(Dispatchers.IO) { Sync.syncNow(context) }; tick++ }
            },
        )
        Screen.Chat -> {
            val conv = chatConv
            if (conv == null) {
                screen = Screen.Main
            } else {
                ChatScreen(
                    conv = conv,
                    tick = tick,
                    onBack = { screen = Screen.Main; tick++ },
                    onSent = { tick++ },
                )
            }
        }
        Screen.CreateGroup -> CreateGroupScreen(
            isPublic = createPublic,
            onBack = { screen = Screen.Main; tick++ },
            onCreated = { screen = Screen.Main; tab = Tab.Chats; tick++ },
        )
        Screen.BotFather -> BotFatherScreen(onBack = { screen = Screen.Main; tick++ })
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
private fun BotBadge() {
    Surface(color = Cyan, shape = RoundedCornerShape(4.dp)) {
        Text("BOT", color = Navy, fontSize = 10.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp))
    }
}

@Composable
private fun AvatarCircle(emoji: String, colorHex: String, sizeDp: Int = 40) {
    val color = try {
        Color(android.graphics.Color.parseColor(colorHex))
    } catch (e: Exception) {
        Cyan
    }
    Box(
        modifier = Modifier.size(sizeDp.dp).background(color, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(emoji, fontSize = (sizeDp / 2).sp)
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
            "Private, end-to-end encrypted messaging. No phone number, no email - " +
                "your identity is a key that never leaves this phone.",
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
private fun MainScreen(
    tab: Tab,
    tick: Int,
    onTab: (Tab) -> Unit,
    onOpenChat: (String) -> Unit,
    onOpenBotFather: () -> Unit,
    onCreateGroup: (Boolean) -> Unit,
    onRefresh: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Box(modifier = Modifier.weight(1f)) {
            when (tab) {
                Tab.Chats -> ChatsTab(tick, onOpenChat, onOpenBotFather, onCreateGroup, onRefresh)
                Tab.Discover -> DiscoverTab(tick, onOpenChat, onCreateGroup)
                Tab.Code -> CodeTab()
                Tab.Profile -> ProfileTab()
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().background(NavyLight).padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            for (t in Tab.values()) {
                TextButton(onClick = { onTab(t) }) {
                    Text(
                        t.name,
                        color = if (t == tab) Cyan else Muted,
                        fontWeight = if (t == tab) FontWeight.Bold else FontWeight.Normal,
                        fontSize = 15.sp,
                    )
                }
            }
        }
    }
}

private data class ConvoRow(
    val conv: String,
    val title: String,
    val subtitle: String,
    val lastMessage: String,
    val lastTs: Long,
    val isBot: Boolean,
    val isGroup: Boolean,
)

@Composable
private fun ChatsTab(
    tick: Int,
    onOpenChat: (String) -> Unit,
    onOpenBotFather: () -> Unit,
    onCreateGroup: (Boolean) -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val db = AppDb.get(context)
    val contacts = remember(tick) { db.contacts() }
    val groups = remember(tick) { db.groups() }
    val rows = remember(tick) {
        val contactRows = contacts.map {
            ConvoRow(it.publicKeyB64, it.name, if (it.username.isNotEmpty()) "@${it.username}" else "",
                it.lastMessage, it.lastTs, it.isBot, false)
        }
        val groupRows = groups.map {
            ConvoRow(
                Db.groupConv(it.groupId), it.name,
                if (it.isPublic) "Public group" else "Group",
                it.lastMessage, it.lastTs, false, true,
            )
        }
        (contactRows + groupRows).sortedByDescending { it.lastTs }
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Header("N3xChat", actions = {
            TextButton(onClick = { onCreateGroup(false) }) { Text("+ Group", color = Cyan) }
        })
        // Pinned system bot: N3x BotFather (a local scripted chat, not a relay user).
        Row(
            modifier = Modifier.fillMaxWidth().clickable { onOpenBotFather() }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AvatarCircle("🤖", "#A855F7")
            Spacer(Modifier.width(12.dp))
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("N3x BotFather", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(6.dp))
                    BotBadge()
                }
                Text("@botfather · Create and manage your bots", color = Muted, fontSize = 13.sp)
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(NavyLight))
        if (rows.isEmpty()) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text("No chats yet.", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Find people in Discover, share your code from the Code tab, or create a group with + Group.",
                    color = Muted,
                )
            }
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(rows, key = { it.conv }) { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onOpenChat(row.conv) }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AvatarCircle(if (row.isGroup) "👥" else "💬", "#22D3EE")
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(row.title, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                                if (row.isBot) {
                                    Spacer(Modifier.width(6.dp))
                                    BotBadge()
                                }
                            }
                            if (row.subtitle.isNotEmpty()) {
                                Text(row.subtitle, color = Muted, fontSize = 12.sp)
                            }
                            if (row.lastMessage.isNotEmpty()) {
                                Text(row.lastMessage, color = Muted, fontSize = 14.sp, maxLines = 1)
                            }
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

private fun parseButtons(json: String): List<Pair<String, String>> {
    if (json.isEmpty()) return emptyList()
    return try {
        val arr = JSONArray(json)
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out += (o.optString("label", "Button") to o.optString("data", ""))
        }
        out
    } catch (e: Exception) {
        emptyList()
    }
}

private fun parseCommands(json: String): List<BotCommand> {
    if (json.isEmpty()) return emptyList()
    return try {
        val arr = JSONArray(json)
        val out = mutableListOf<BotCommand>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val name = o.optString("command", "")
            if (name.isNotEmpty()) out += BotCommand(name, o.optString("description", ""))
        }
        out
    } catch (e: Exception) {
        emptyList()
    }
}

@Composable
private fun ChatScreen(conv: String, tick: Int, onBack: () -> Unit, onSent: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = AppDb.get(context)
    val isGroup = Db.isGroupConv(conv)
    val contact = remember(tick, conv) {
        if (isGroup) null else db.contacts().firstOrNull { it.publicKeyB64 == conv }
    }
    val group = remember(tick, conv) {
        if (isGroup) db.groupById(Db.groupIdOf(conv)) else null
    }
    val title = when {
        isGroup -> group?.name ?: "Group"
        else -> contact?.name ?: "Chat"
    }
    val messages = remember(tick, conv) { db.messages(conv) }
    var draft by remember { mutableStateOf("") }
    var showStickers by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    fun send(text: String, kind: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                if (isGroup && group != null) {
                    Sync.sendGroupMessage(context, group, text, kind)
                } else if (contact != null) {
                    Sync.sendMessage(context, contact, text, kind)
                }
            }
            onSent()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Header(title, onBack = onBack, actions = {
            if (isGroup && group != null) {
                Text(if (group.isPublic) "Public" else "${db.groupMembers(group.groupId).size} members",
                    color = Muted, fontSize = 12.sp)
            }
            if (contact?.isBot == true) {
                BotBadge()
            }
        })
        if (isGroup && group?.isPublic == true) {
            Text(
                "Public groups aren't private - anyone can join and read.",
                color = Muted, fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().background(NavyLight).padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(messages, key = { it.id }) { msg ->
                val buttons = if (!msg.mine) parseButtons(msg.buttonsJson) else emptyList()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (msg.mine) Arrangement.End else Arrangement.Start,
                ) {
                    if (msg.kind == "sticker") {
                        Column {
                            if (isGroup && !msg.mine && msg.senderName.isNotEmpty()) {
                                Text(msg.senderName, color = Cyan, fontSize = 12.sp)
                            }
                            Text(msg.body, fontSize = 52.sp)
                            Text(formatTime(msg.ts), color = Muted, fontSize = 11.sp)
                        }
                    } else {
                        Surface(
                            color = if (msg.mine) Cyan else NavyBubble,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(0.82f),
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                if (isGroup && !msg.mine && msg.senderName.isNotEmpty()) {
                                    Text(msg.senderName, color = Cyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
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
                                for ((label, data) in buttons) {
                                    Spacer(Modifier.height(6.dp))
                                    OutlinedButton(
                                        onClick = {
                                            val c = contact
                                            if (c != null) {
                                                scope.launch {
                                                    withContext(Dispatchers.IO) {
                                                        Sync.sendCallback(context, c, label, data)
                                                    }
                                                    onSent()
                                                }
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(label, color = Cyan) }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (showStickers) {
            Column(modifier = Modifier.fillMaxWidth().background(NavyLight).padding(8.dp)) {
                for (rowEmojis in STICKERS.chunked(6)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        for (emoji in rowEmojis) {
                            Text(
                                emoji, fontSize = 34.sp,
                                modifier = Modifier.clickable {
                                    showStickers = false
                                    send(emoji, "sticker")
                                }.padding(4.dp),
                            )
                        }
                    }
                }
            }
        }
        val botCommands = if (contact?.isBot == true) parseCommands(contact.commandsJson) else emptyList()
        if (botCommands.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().background(NavyLight).padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (cmd in botCommands.take(4)) {
                    OutlinedButton(onClick = { draft = "/${cmd.command} " }) {
                        Text("/${cmd.command}", color = Cyan, fontSize = 13.sp)
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().background(NavyLight).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { showStickers = !showStickers }) { Text("😀", fontSize = 20.sp) }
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
                        send(text, "text")
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
            ) { Text("Send") }
        }
    }
}

@Composable
private fun CreateGroupScreen(isPublic: Boolean, onBack: () -> Unit, onCreated: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = AppDb.get(context)
    val contacts = remember { db.contacts() }
    var name by remember { mutableStateOf("") }
    var topic by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxSize()) {
        Header(if (isPublic) "Create public group" else "Create group", onBack = onBack)
        Column(modifier = Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
            if (isPublic) {
                Text(
                    "Public groups aren't private - anyone can join and read, and the group key is published in the listing.",
                    color = Muted, fontSize = 13.sp,
                )
                Spacer(Modifier.height(8.dp))
            }
            OutlinedTextField(
                value = name, onValueChange = { name = it },
                label = { Text("Group name") }, singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (isPublic) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = topic, onValueChange = { topic = it },
                    label = { Text("Topic / hashtag (optional)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                if (isPublic) "Invite contacts (optional)" else "Pick at least 2 contacts",
                color = Color.White, fontWeight = FontWeight.Bold,
            )
            Text(
                "Bots added to a group receive ALL group messages (like Telegram with privacy mode off).",
                color = Muted, fontSize = 12.sp,
            )
            for (c in contacts) {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable {
                        selected = if (c.publicKeyB64 in selected) selected - c.publicKeyB64 else selected + c.publicKeyB64
                    }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = c.publicKeyB64 in selected,
                        onCheckedChange = { checked ->
                            selected = if (checked) selected + c.publicKeyB64 else selected - c.publicKeyB64
                        },
                    )
                    Text(c.name, color = Color.White, fontSize = 16.sp)
                    if (c.isBot) {
                        Spacer(Modifier.width(6.dp))
                        BotBadge()
                    }
                }
            }
            if (contacts.isEmpty()) {
                Text("You have no contacts yet - add some first from Discover or the Code tab.", color = Muted)
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    val picked = contacts.filter { it.publicKeyB64 in selected }
                    busy = true
                    scope.launch {
                        val created = withContext(Dispatchers.IO) {
                            Sync.createGroup(context, name.trim(), picked, isPublic, topic.trim())
                        }
                        busy = false
                        if (created != null) {
                            onCreated()
                        } else {
                            status = "Could not create the group."
                        }
                    }
                },
                enabled = name.isNotBlank() && !busy && (isPublic || selected.size >= 2),
                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (busy) "Creating..." else "Create group") }
            if (status.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(status, color = Cyan, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun DiscoverTab(tick: Int, onOpenChat: (String) -> Unit, onCreateGroup: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = AppDb.get(context)
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<DirectoryEntry>>(emptyList()) }
    var searchStatus by remember { mutableStateOf("") }
    var publicGroups by remember { mutableStateOf<List<PublicGroupListing>>(emptyList()) }
    var groupsLoaded by remember { mutableStateOf(false) }
    val joinedIds = remember(tick) { db.groups().map { it.groupId }.toSet() }
    val contactPubs = remember(tick) { db.contacts().map { it.publicKeyB64 }.toSet() }

    LaunchedEffect(tick) {
        val list = withContext(Dispatchers.IO) {
            RelayClient(IdentityStore(context).relayUrl).fetchPublicGroups()
        }
        publicGroups = list
        groupsLoaded = true
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Header("Discover")
        Column(modifier = Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
            Text("Find people by @username", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = query, onValueChange = { query = it },
                    placeholder = { Text("username") }, singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        scope.launch {
                            val found = withContext(Dispatchers.IO) {
                                RelayClient(IdentityStore(context).relayUrl)
                                    .searchDirectory(query.trim().removePrefix("@"))
                            }
                            results = found
                            searchStatus = if (found.isEmpty()) "No matches." else ""
                        }
                    },
                    enabled = query.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
                ) { Text("Search") }
            }
            if (searchStatus.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(searchStatus, color = Muted, fontSize = 13.sp)
            }
            for (entry in results) {
                val pubBytes = try { Crypto.unb64(entry.pubKeyB64) } catch (e: Exception) { null }
                if (pubBytes == null || pubBytes.size != 32) continue
                val contact = Contact(
                    publicKeyB64 = Crypto.b64(pubBytes),
                    name = entry.displayName.ifEmpty { entry.username },
                    keyHash = Crypto.keyHash(pubBytes),
                    isBot = entry.isBot,
                    username = entry.username,
                    commandsJson = entry.commandsJson(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(contact.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            if (entry.isBot) {
                                Spacer(Modifier.width(6.dp))
                                BotBadge()
                            }
                        }
                        Text("@${entry.username}", color = Cyan, fontSize = 13.sp)
                        if (entry.bio.isNotEmpty()) {
                            Text(entry.bio, color = Muted, fontSize = 13.sp)
                        }
                    }
                    if (contact.publicKeyB64 in contactPubs) {
                        TextButton(onClick = { onOpenChat(contact.publicKeyB64) }) { Text("Chat", color = Cyan) }
                    } else {
                        Button(
                            onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { db.addContact(contact) }
                                    onOpenChat(contact.publicKeyB64)
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
                        ) { Text("Add") }
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(NavyLight))
            }
            Spacer(Modifier.height(24.dp))
            Text("Public groups", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Text(
                "Public groups aren't private - anyone can join and read.",
                color = Muted, fontSize = 13.sp,
            )
            Spacer(Modifier.height(8.dp))
            if (groupsLoaded && publicGroups.isEmpty()) {
                Text("No public groups listed right now (or the relay is unreachable).", color = Muted, fontSize = 13.sp)
            }
            for (listing in publicGroups) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(listing.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        val sub = listOf(listing.topic, "${listing.members.size} members")
                            .filter { it.isNotEmpty() }.joinToString(" · ")
                        Text(sub, color = Muted, fontSize = 13.sp)
                    }
                    if (listing.groupId in joinedIds) {
                        TextButton(onClick = { onOpenChat(Db.groupConv(listing.groupId)) }) {
                            Text("Open", color = Cyan)
                        }
                    } else {
                        Button(
                            onClick = {
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        Sync.joinPublicGroup(context, listing)
                                    }
                                    if (ok) onOpenChat(Db.groupConv(listing.groupId))
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
                        ) { Text("Join") }
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(NavyLight))
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { onCreateGroup(true) }, modifier = Modifier.fillMaxWidth()) {
                Text("Create a public group", color = Cyan)
            }
        }
    }
}

@Composable
private fun CodeTab() {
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
    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Header("My Kik Code")
        Column(modifier = Modifier.padding(16.dp)) {
            Text("Your code", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text(
                "Send this to a friend. It holds only your public key, name and relay - never your private key.",
                color = Muted, fontSize = 13.sp,
            )
            Spacer(Modifier.height(10.dp))
            if (qrBitmap != null) {
                Image(
                    bitmap = qrBitmap.asImageBitmap(),
                    contentDescription = "Your Kik Code QR",
                    modifier = Modifier.fillMaxWidth(0.7f).align(Alignment.CenterHorizontally),
                )
                Spacer(Modifier.height(10.dp))
            }
            OutlinedTextField(
                value = myCode, onValueChange = {}, readOnly = true,
                modifier = Modifier.fillMaxWidth(), maxLines = 4,
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { clipboard.setText(AnnotatedString(myCode)); status = "Copied." },
                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
            ) { Text("Copy my code") }
            Spacer(Modifier.height(24.dp))
            Text("Add by code", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text("Paste a friend's code:", color = Muted, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = paste, onValueChange = { paste = it },
                modifier = Modifier.fillMaxWidth(), maxLines = 4,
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
                            status = "Added ${contact.name}."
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
private fun ProfileTab() {
    val context = LocalContext.current
    val store = remember { IdentityStore(context) }
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(store.displayName) }
    var username by remember { mutableStateOf(store.username) }
    var bio by remember { mutableStateOf(store.bio) }
    var emoji by remember { mutableStateOf(store.avatarEmoji) }
    var colorHex by remember { mutableStateOf(store.avatarColor) }
    var relay by remember { mutableStateOf(store.relayUrl) }
    var status by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Header("Profile")
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AvatarCircle(emoji, colorHex, 56)
                Spacer(Modifier.width(12.dp))
                Text(name.ifEmpty { "You" }, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(16.dp))
            Text("Display name", color = Muted, fontSize = 13.sp)
            OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(12.dp))
            Text("Username (@)", color = Muted, fontSize = 13.sp)
            OutlinedTextField(
                value = username, onValueChange = { username = it.trim().lowercase() },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("e.g. juan_dev") },
            )
            Text(
                "Setting a username is OPT-IN: only then are you searchable in Discover. " +
                    "The relay then learns your username, display name and public key. " +
                    "Leave it empty to stay invite-only. Usernames: 3-20 chars, a-z 0-9 _.",
                color = Muted, fontSize = 12.sp,
            )
            Spacer(Modifier.height(12.dp))
            Text("Bio / status", color = Muted, fontSize = 13.sp)
            OutlinedTextField(value = bio, onValueChange = { bio = it }, modifier = Modifier.fillMaxWidth(), maxLines = 3)
            Spacer(Modifier.height(12.dp))
            Text("Avatar emoji", color = Muted, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (e in AVATAR_EMOJIS) {
                    Text(
                        e, fontSize = 26.sp,
                        modifier = Modifier.clickable { emoji = e }
                            .background(if (e == emoji) NavyBubble else Color.Transparent, RoundedCornerShape(8.dp))
                            .padding(4.dp),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("Avatar color", color = Muted, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (hex in AVATAR_COLORS) {
                    val c = try { Color(android.graphics.Color.parseColor(hex)) } catch (e: Exception) { Cyan }
                    Box(
                        modifier = Modifier.size(if (hex == colorHex) 34.dp else 28.dp)
                            .background(c, CircleShape)
                            .clickable { colorHex = hex },
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Text("Relay server URL (advanced)", color = Muted, fontSize = 13.sp)
            OutlinedTextField(value = relay, onValueChange = { relay = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Text(
                "This is the built-in N3xChat server - it works out of the box, no setup needed. " +
                    "Only change it if you run your own relay (self-hosting, advanced).",
                color = Muted, fontSize = 12.sp,
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    store.displayName = name.trim()
                    store.username = username
                    store.bio = bio.trim()
                    store.avatarEmoji = emoji
                    store.avatarColor = colorHex
                    store.relayUrl = relay
                    status = "Saved."
                    if (username.isNotEmpty()) {
                        scope.launch {
                            val code = withContext(Dispatchers.IO) {
                                val pub = store.publicKey
                                if (pub == null) {
                                    0
                                } else {
                                    RelayClient(store.relayUrl).registerDirectory(
                                        DirectoryEntry(
                                            username = store.username,
                                            keyHash = store.myKeyHash(),
                                            pubKeyB64 = Crypto.b64(pub),
                                            displayName = store.displayName,
                                            bio = store.bio,
                                        )
                                    )
                                }
                            }
                            status = when (code) {
                                200 -> "Saved. @${store.username} is now searchable in Discover."
                                409 -> "Saved locally, but @${store.username} is taken by someone else."
                                else -> "Saved locally. Could not reach the relay to publish your username."
                            }
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
            ) { Text("Save") }
            if (status.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(status, color = Cyan, fontSize = 14.sp)
            }
            Spacer(Modifier.height(24.dp))
            Text("Your public key hash", color = Muted, fontSize = 13.sp)
            Text(store.myKeyHash(), color = Muted, fontSize = 11.sp)
        }
    }
}

// ---------------------------------------------------------------------------
// N3x BotFather: a LOCAL scripted conversation inside the app. It is NOT a
// relay user and the relay holds no BotFather keys: bot keypairs are
// generated on this phone, bot private keys are stored here encrypted with
// the Android Keystore key (IdentityStore.encryptSecret), and the token it
// issues is just an encoding of the bot's own keys for the Node SDK.
// ---------------------------------------------------------------------------

private enum class BFState { Idle, AwaitName, AwaitUsername, PickBot }

@Composable
private fun BotFatherScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { IdentityStore(context) }
    val db = AppDb.get(context)
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var msgs by remember {
        mutableStateOf(
            listOf(
                true to "👋 Welcome to N3x BotFather. I create bots for N3xChat - right here on your phone.\n\n" +
                    "Commands:\n/newbot - create a new bot\n/mybots - your bots\n/token - show a bot's token\n" +
                    "/revoke - revoke a bot's token (new keypair)\n/deletebot - delete a bot\n/help - this list",
            )
        )
    }
    var draft by remember { mutableStateOf("") }
    var state by remember { mutableStateOf(BFState.Idle) }
    var pendingName by remember { mutableStateOf("") }
    var selectedBot by remember { mutableStateOf<String?>(null) }
    var lastToken by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    LaunchedEffect(msgs.size) {
        if (msgs.isNotEmpty()) listState.animateScrollToItem(msgs.size - 1)
    }

    fun botSay(text: String) { msgs = msgs + (true to text) }
    fun userSay(text: String) { msgs = msgs + (false to text) }

    fun tokenFor(bot: CreatedBot): String {
        val priv = store.decryptSecret(bot.privKeyEnc)
        return BotToken.encode(bot.username, Crypto.unb64(bot.pubKeyB64), priv, store.relayUrl)
    }

    fun showToken(bot: CreatedBot) {
        val token = tokenFor(bot)
        lastToken = token
        botSay(
            "🔑 Token for @${bot.username}:\n\n$token\n\n" +
                "⚠️ Keep this token secret - anyone with it can control this bot. " +
                "Paste it into your bot program as N3XBOT_TOKEN (see bots/BOT_API.md in the repo)."
        )
    }

    fun pickBot(action: String): CreatedBot? {
        val bots = db.createdBots()
        val sel = selectedBot?.let { u -> bots.firstOrNull { it.username == u } }
        if (sel != null) return sel
        if (bots.size == 1) return bots[0]
        if (bots.isEmpty()) {
            botSay("You haven't created any bots on this phone yet. Send /newbot to make one.")
        } else {
            state = BFState.PickBot
            botSay("Which bot? Send /mybots and tap one, then send $action again.")
        }
        return null
    }

    fun handle(raw: String) {
        val input = raw.trim()
        if (input.isEmpty() || busy) return
        userSay(input)
        when (state) {
            BFState.AwaitName -> {
                if (input.startsWith("/")) {
                    state = BFState.Idle
                    botSay("Cancelled. Send /newbot whenever you're ready.")
                    return
                }
                pendingName = input
                state = BFState.AwaitUsername
                botSay(
                    "Good name. Now choose a username for your bot - 3-20 characters: " +
                        "lowercase letters, numbers and underscores. Ending in 'bot' is traditional, but not required."
                )
                return
            }
            BFState.AwaitUsername -> {
                if (input.startsWith("/")) {
                    state = BFState.Idle
                    botSay("Cancelled. Send /newbot whenever you're ready.")
                    return
                }
                val username = input.removePrefix("@").lowercase()
                if (!Regex("^[a-z0-9_]{3,20}$").matches(username)) {
                    botSay("That username doesn't fit the rules (3-20 chars: a-z, 0-9, _). Try another one.")
                    return
                }
                busy = true
                scope.launch {
                    val relay = RelayClient(store.relayUrl)
                    val healthy = withContext(Dispatchers.IO) {
                        try {
                            val conn = java.net.URL(store.relayUrl.trimEnd('/') + "/health")
                                .openConnection() as java.net.HttpURLConnection
                            conn.connectTimeout = 6_000
                            conn.readTimeout = 6_000
                            conn.responseCode in 200..299
                        } catch (e: Exception) {
                            false
                        }
                    }
                    if (!healthy) {
                        busy = false
                        state = BFState.Idle
                        botSay(
                            "I can't reach your relay (${store.relayUrl}), so I can't check whether " +
                                "@$username is free. Set a working relay URL in Profile first, then send /newbot again."
                        )
                        return@launch
                    }
                    val existing = withContext(Dispatchers.IO) { relay.lookupDirectory(username) }
                    if (existing != null) {
                        busy = false
                        botSay("@$username is already taken. Choose a different username.")
                        return@launch
                    }
                    val pair = Crypto.generateKeyPair()
                    val botHash = Crypto.keyHash(pair.publicKey)
                    val code = withContext(Dispatchers.IO) {
                        relay.register(botHash)
                        relay.registerDirectory(
                            DirectoryEntry(
                                username = username,
                                keyHash = botHash,
                                pubKeyB64 = Crypto.b64(pair.publicKey),
                                displayName = pendingName,
                                bio = "",
                                isBot = true,
                                ownerKeyHash = store.myKeyHash(),
                            )
                        )
                    }
                    busy = false
                    state = BFState.Idle
                    if (code == 200) {
                        val created = CreatedBot(
                            username = username,
                            displayName = pendingName,
                            pubKeyB64 = Crypto.b64(pair.publicKey),
                            privKeyEnc = store.encryptSecret(pair.privateKey),
                            createdAt = System.currentTimeMillis(),
                        )
                        withContext(Dispatchers.IO) {
                            db.addCreatedBot(created)
                            db.addContact(
                                Contact(
                                    publicKeyB64 = created.pubKeyB64,
                                    name = created.displayName,
                                    keyHash = botHash,
                                    isBot = true,
                                    username = username,
                                )
                            )
                        }
                        selectedBot = username
                        botSay("✅ Done! Your bot is @${created.username} (\"${created.displayName}\"). I added it to your chats so you can talk to it once it's running.")
                        showToken(created)
                    } else if (code == 409) {
                        state = BFState.AwaitUsername
                        botSay("@$username was just taken. Choose a different username.")
                    } else {
                        botSay("The relay answered with an error (code $code). The bot was not created - try again in a moment.")
                    }
                }
                return
            }
            BFState.PickBot -> {
                val username = input.removePrefix("@").lowercase().removePrefix("/")
                val bot = db.createdBots().firstOrNull { it.username == username }
                if (bot != null) {
                    selectedBot = bot.username
                    state = BFState.Idle
                    botSay(
                        "Selected @${bot.username}. Now: /token shows its token, /revoke replaces its keypair " +
                            "(old token stops working), /deletebot deletes it."
                    )
                } else {
                    botSay("I don't have a bot with that username on this phone. Send /mybots to see them.")
                }
                return
            }
            BFState.Idle -> Unit
        }
        when (input.lowercase()) {
            "/start", "/help" -> botSay(
                "Commands:\n/newbot - create a new bot\n/mybots - your bots\n/token - show a bot's token\n" +
                    "/revoke - revoke a bot's token (new keypair)\n/deletebot - delete a bot\n/help - this list"
            )
            "/newbot" -> {
                state = BFState.AwaitName
                botSay("Alright, a new bot. What do you want to call it? (This is its display name - you can use spaces.)")
            }
            "/mybots" -> {
                val bots = db.createdBots()
                if (bots.isEmpty()) {
                    botSay("You haven't created any bots on this phone yet. Send /newbot to make one.")
                } else {
                    state = BFState.PickBot
                    botSay(
                        "Your bots on this phone:\n" +
                            bots.joinToString("\n") { "• @${it.username} - ${it.displayName}" } +
                            "\n\nTap a name below (or type the username) to select it."
                    )
                }
            }
            "/token" -> {
                val bot = pickBot("/token")
                if (bot != null) showToken(bot)
            }
            "/revoke" -> {
                val bot = pickBot("/revoke")
                if (bot != null) {
                    busy = true
                    scope.launch {
                        val relay = RelayClient(store.relayUrl)
                        val oldHash = Crypto.keyHash(Crypto.unb64(bot.pubKeyB64))
                        val pair = Crypto.generateKeyPair()
                        val newHash = Crypto.keyHash(pair.publicKey)
                        val code = withContext(Dispatchers.IO) {
                            // Remove the old entry first: the directory only lets an
                            // entry be updated by its own keyHash, so a re-key must
                            // delete-then-register. After this, the OLD token's key
                            // no longer matches the directory, so old copies are dead.
                            relay.removeDirectory(bot.username, oldHash)
                            relay.register(newHash)
                            relay.registerDirectory(
                                DirectoryEntry(
                                    username = bot.username,
                                    keyHash = newHash,
                                    pubKeyB64 = Crypto.b64(pair.publicKey),
                                    displayName = bot.displayName,
                                    bio = "",
                                    isBot = true,
                                    ownerKeyHash = store.myKeyHash(),
                                )
                            )
                        }
                        busy = false
                        if (code == 200) {
                            val updated = bot.copy(
                                pubKeyB64 = Crypto.b64(pair.publicKey),
                                privKeyEnc = store.encryptSecret(pair.privateKey),
                            )
                            withContext(Dispatchers.IO) {
                                db.addCreatedBot(updated)
                                db.addContact(
                                    Contact(
                                        publicKeyB64 = updated.pubKeyB64,
                                        name = updated.displayName,
                                        keyHash = newHash,
                                        isBot = true,
                                        username = updated.username,
                                    )
                                )
                            }
                            botSay(
                                "♻️ @${bot.username} has a brand-new keypair. The old token no longer works " +
                                    "(the directory now points at the new key; anyone still holding the old token " +
                                    "can no longer sign in as this bot, and friends may need to re-add the bot). Here is the new token:"
                            )
                            showToken(updated)
                        } else {
                            botSay("Revoke failed - the relay answered $code. The old token still works; try again when the relay is reachable.")
                        }
                    }
                }
            }
            "/deletebot" -> {
                val bot = pickBot("/deletebot")
                if (bot != null) {
                    busy = true
                    scope.launch {
                        val relay = RelayClient(store.relayUrl)
                        val botHash = Crypto.keyHash(Crypto.unb64(bot.pubKeyB64))
                        val code = withContext(Dispatchers.IO) {
                            relay.removeDirectory(bot.username, botHash)
                        }
                        withContext(Dispatchers.IO) { db.deleteCreatedBot(bot.username) }
                        busy = false
                        if (selectedBot == bot.username) selectedBot = null
                        botSay(
                            "🗑 @${bot.username} deleted from this phone" +
                                if (code == 200) " and removed from the directory."
                                else " (directory removal returned $code - if the relay was restarted the entry is already gone). " +
                                    "Its token no longer controls a registered bot."
                        )
                    }
                }
            }
            else -> {
                if (input.startsWith("/")) {
                    botSay("I don't know that command. Send /help for the list.")
                } else {
                    val bot = db.createdBots().firstOrNull { it.username == input.removePrefix("@").lowercase() }
                    if (bot != null && state == BFState.Idle) {
                        selectedBot = bot.username
                        botSay("Selected @${bot.username}. /token, /revoke or /deletebot?")
                    } else {
                        botSay("I'm a simple scripted bot - I only understand my commands. Send /help.")
                    }
                }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Header("N3x BotFather", onBack = onBack, actions = { BotBadge() })
        Text(
            "@botfather · local system bot - runs on this phone, not on the relay",
            color = Muted, fontSize = 12.sp,
            modifier = Modifier.fillMaxWidth().background(NavyLight).padding(horizontal = 16.dp, vertical = 4.dp),
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(msgs.size) { idx ->
                val (fromBot, text) = msgs[idx]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (fromBot) Arrangement.Start else Arrangement.End,
                ) {
                    Surface(
                        color = if (fromBot) NavyBubble else Cyan,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(0.88f),
                    ) {
                        Text(
                            text,
                            color = if (fromBot) Color.White else Navy,
                            fontSize = 15.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
        val myBots = remember(msgs.size) { db.createdBots() }
        if (state == BFState.PickBot && myBots.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().background(NavyLight).padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (bot in myBots.take(4)) {
                    OutlinedButton(onClick = { handle(bot.username) }) {
                        Text("@${bot.username}", color = Cyan, fontSize = 13.sp)
                    }
                }
            }
        }
        if (lastToken.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().background(NavyLight).padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Latest token issued in this chat:", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { clipboard.setText(AnnotatedString(lastToken)) }) {
                    Text("Copy token", color = Cyan)
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().background(NavyLight).padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (cmd in listOf("/newbot", "/mybots", "/token", "/revoke", "/help")) {
                TextButton(onClick = { handle(cmd) }) { Text(cmd, color = Cyan, fontSize = 13.sp) }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().background(NavyLight).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = draft, onValueChange = { draft = it },
                placeholder = { Text("Message BotFather") },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    val text = draft.trim()
                    if (text.isNotEmpty()) {
                        draft = ""
                        handle(text)
                    }
                },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(containerColor = Cyan, contentColor = Navy),
            ) { Text("Send") }
        }
    }
}

private fun formatTime(ts: Long): String =
    SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(ts))
