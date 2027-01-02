package com.offline.studyai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val OledBlack = Color(0xFF000000)
private val DrawerBg = Color(0xFF171717)
private val BgDark = Color(0xFF0E1420)
private val CardDark = Color(0xFF182235)
private val PillBg = Color(0xFF202123)
private val UserBubbleBg = Color(0xFF2F2F2F)
private val AccentGreen = Color(0xFF16C172)
private val AccentBlue = Color(0xFF3B82F6)
private val AccentAmber = Color(0xFFF59E0B)
private val TextMuted = Color(0xFF9E9E9E)

private val SUBJECTS = listOf("All", "Chemistry", "Math", "Physics", "Biology", "English")
private val IMPORT_SUBJECTS = listOf("Chemistry", "Math", "Physics", "Biology", "English")

private enum class AppScreen { CHAT, MCQ, DATABASE, SETTINGS }

data class ChatMsg(
    val role: String,
    val text: String,
    val source: String = "",
    val attachmentName: String = ""
)

private data class SavedChatThread(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val messages: List<ChatMsg>
)

private fun stripStopTokens(text: String): String =
    text.replace(Regex("<\\|im[^>]*>|<\\|im.*$|<end_of_turn>|<start_of_turn>.*$|<eos>|</s>"), "").trim()

private fun extractOptionLetter(reply: String, options: Map<String, String>): String {
    val clean = stripStopTokens(reply)
    if (clean.isBlank()) return ""

    Regex("(?:ANS|ANSWER|CORRECT\\s*ANSWER)\\s*[:\\-=]?\\s*\\**\\(?([A-D])\\)?\\**", RegexOption.IGNORE_CASE)
        .find(clean)?.groupValues?.get(1)?.uppercase()?.let { return it }

    Regex("(?:correct|best|right)\\s+(?:option|choice|answer)?\\s*(?:is|:)?\\s*\\**\\(?([A-D])\\)?\\**", RegexOption.IGNORE_CASE)
        .find(clean)?.groupValues?.get(1)?.uppercase()?.let { return it }

    Regex("^\\s*\\**\\(?([A-D])\\)?\\**[.):\\s]", RegexOption.MULTILINE)
        .find(clean)?.groupValues?.get(1)?.uppercase()?.let { return it }

    Regex("^\\s*([A-D])\\s*$").find(clean)?.groupValues?.get(1)?.uppercase()?.let { return it }
    Regex("\\(([A-D])\\)").find(clean)?.groupValues?.get(1)?.uppercase()?.let { return it }

    val lower = clean.lowercase()
    val matchedKeys = options.entries.filter { (_, v) ->
        val vt = v.trim().lowercase()
        vt.length >= 4 && lower.contains(vt)
    }.map { it.key.uppercase() }
    if (matchedKeys.size == 1) return matchedKeys.first()

    return ""
}

private fun formatModelLabel(raw: String): String = when {
    raw.contains("gemma", ignoreCase = true) -> "Gemma 4"
    raw.contains("qwen", ignoreCase = true) -> "Qwen 3.5"
    raw.isNotBlank() -> raw.substringBefore("-").take(12)
    else -> "Offline AI"
}

private fun historyGroupLabel(updatedAt: Long, now: Long): String {
    val dayMs = 86_400_000L
    val diffDays = ((now - updatedAt).coerceAtLeast(0L)) / dayMs
    return when {
        diffDays < 1L -> "Today"
        diffDays < 2L -> "Yesterday"
        diffDays < 7L -> "Previous 7 Days"
        diffDays < 30L -> "Previous 30 Days"
        else -> "Older (30+ Days)"
    }
}

private fun loadChatThreads(prefs: SharedPreferences): List<SavedChatThread> {
    val raw = prefs.getString("chat_history_json", null) ?: return emptyList()
    return try {
        val arr = org.json.JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optString("id")
            val title = obj.optString("title")
            val updatedAt = obj.optLong("updatedAt", id.toLongOrNull() ?: System.currentTimeMillis())
            val msgsArr = obj.optJSONArray("messages") ?: org.json.JSONArray()
            val msgs = (0 until msgsArr.length()).mapNotNull { j ->
                val m = msgsArr.optJSONObject(j) ?: return@mapNotNull null
                ChatMsg(
                    role = m.optString("role"),
                    text = m.optString("text"),
                    source = m.optString("source"),
                    attachmentName = m.optString("attachmentName")
                )
            }
            if (id.isBlank() || msgs.isEmpty()) null else SavedChatThread(id, title, updatedAt, msgs)
        }.sortedByDescending { it.updatedAt }
    } catch (_: Exception) {
        emptyList()
    }
}

private fun saveChatThreads(prefs: SharedPreferences, threads: List<SavedChatThread>) {
    val arr = org.json.JSONArray()
    threads.sortedByDescending { it.updatedAt }.take(500).forEach { t ->
        val obj = org.json.JSONObject()
        obj.put("id", t.id)
        obj.put("title", t.title)
        obj.put("updatedAt", t.updatedAt)
        val msgsArr = org.json.JSONArray()
        t.messages.forEach { m ->
            val mo = org.json.JSONObject()
            mo.put("role", m.role)
            mo.put("text", m.text)
            mo.put("source", m.source)
            mo.put("attachmentName", m.attachmentName)
            msgsArr.put(mo)
        }
        obj.put("messages", msgsArr)
        arr.put(obj)
    }
    prefs.edit().putString("chat_history_json", arr.toString()).apply()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = OledBlack, surface = CardDark)) {
                OfflineStudyApp()
            }
        }
    }
}

@Composable
fun OfflineStudyApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = remember { PdfDatabase(context) }
    val localAi = remember { LocalAiEngine(context) }
    val prefs = remember { context.getSharedPreferences("offline_studyai_prefs", Context.MODE_PRIVATE) }

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    var screen by remember { mutableStateOf(AppScreen.CHAT) }
    var showModelDialog by remember { mutableStateOf(false) }

    var fileCount by remember { mutableIntStateOf(db.fileCount()) }
    var totalPages by remember { mutableIntStateOf(db.totalPages()) }
    var files by remember { mutableStateOf(db.listFiles()) }
    var dbLocked by remember { mutableStateOf(prefs.getBoolean("db_locked", true)) }
    var savedBookmarks by remember {
        mutableStateOf(prefs.getStringSet("bookmarks", emptySet())?.toSet() ?: emptySet())
    }

    // Shared Chat state so Drawer & Top Bar control it seamlessly
    var threads by remember { mutableStateOf(loadChatThreads(prefs)) }
    var activeThreadId by remember { mutableStateOf(System.currentTimeMillis().toString()) }
    var chatMessages by remember { mutableStateOf<List<ChatMsg>>(emptyList()) }
    var chatBusy by remember { mutableStateOf(false) }
    var chatSearchQuery by remember { mutableStateOf("") }

    val aiReady by localAi.isReady.collectAsState()
    val aiLoading by localAi.isLoading.collectAsState()
    val savedModels by localAi.savedModels.collectAsState()
    val activeUri = localAi.savedModelUri()
    val activeModelLabel = remember(aiReady, aiLoading, activeUri) {
        formatModelLabel(localAi.savedModelName())
    }

    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        val name = getDisplayName(context, uri)
        localAi.saveAndLoadModel(uri, name)
    }

    val refreshDb = {
        fileCount = db.fileCount()
        totalPages = db.totalPages()
        files = db.listFiles()
    }

    val toggleDbLock: (Boolean) -> Unit = { locked ->
        dbLocked = locked
        prefs.edit().putBoolean("db_locked", locked).apply()
    }

    val toggleBookmark: (SolvedMcqResult) -> Unit = { res ->
        val key = "${res.number}. ${res.chosenLetter}. ${res.chosenText} — ${res.questionPreview}"
        val next = if (savedBookmarks.contains(key)) savedBookmarks - key else savedBookmarks + key
        savedBookmarks = next
        prefs.edit().putStringSet("bookmarks", next).apply()
    }

    val isBookmarked: (SolvedMcqResult) -> Boolean = { res ->
        val key = "${res.number}. ${res.chosenLetter}. ${res.chosenText} — ${res.questionPreview}"
        savedBookmarks.contains(key)
    }

    val persistCurrentThread: (List<ChatMsg>) -> Unit = { msgs ->
        if (msgs.isNotEmpty()) {
            val firstUser = msgs.firstOrNull { it.role == "user" }?.text.orEmpty()
            val title = firstUser.replace("\n", " ").trim().take(34).ifBlank { "New chat" }
            val updated = SavedChatThread(
                id = activeThreadId,
                title = title,
                updatedAt = System.currentTimeMillis(),
                messages = msgs
            )
            val next = (listOf(updated) + threads.filter { it.id != activeThreadId })
                .sortedByDescending { it.updatedAt }
            threads = next
            saveChatThreads(prefs, next)
        }
    }

    val startNewChat: () -> Unit = {
        if (!chatBusy) {
            activeThreadId = System.currentTimeMillis().toString()
            chatMessages = emptyList()
            screen = AppScreen.CHAT
        }
    }

    val filteredThreads = remember(threads, chatSearchQuery) {
        val q = chatSearchQuery.trim().lowercase()
        if (q.isEmpty()) threads
        else threads.filter { t ->
            t.title.lowercase().contains(q) || t.messages.any { it.text.lowercase().contains(q) }
        }
    }

    val groupedThreads = remember(filteredThreads) {
        val now = System.currentTimeMillis()
        val order = listOf("Today", "Yesterday", "Previous 7 Days", "Previous 30 Days", "Older (30+ Days)")
        filteredThreads
            .groupBy { historyGroupLabel(it.updatedAt, now) }
            .toList()
            .sortedBy { order.indexOf(it.first).let { idx -> if (idx < 0) 99 else idx } }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = DrawerBg,
                modifier = Modifier.width(300.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxHeight()
                        .padding(horizontal = 14.dp, vertical = 14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "OfflineStudyAI",
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "${threads.size} chats",
                            color = TextMuted,
                            fontSize = 11.sp
                        )
                    }

                    Spacer(Modifier.height(10.dp))

                    // Search 30+ day chat history
                    TextField(
                        value = chatSearchQuery,
                        onValueChange = { chatSearchQuery = it },
                        placeholder = { Text("Search chats...", color = TextMuted, fontSize = 14.sp) },
                        singleLine = true,
                        shape = RoundedCornerShape(22.dp),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color(0xFF242424),
                            unfocusedContainerColor = Color(0xFF242424),
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            cursorColor = Color.White
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(12.dp))

                    // Main Menu Items (ChatGPT style!)
                    DrawerNavRow("💬", "AI Chat", screen == AppScreen.CHAT) {
                        screen = AppScreen.CHAT
                        scope.launch { drawerState.close() }
                    }
                    DrawerNavRow("⚡", "MCQ Checker (AI + PDF)", screen == AppScreen.MCQ) {
                        screen = AppScreen.MCQ
                        scope.launch { drawerState.close() }
                    }
                    DrawerNavRow("📚", "PDF Database ($fileCount)", screen == AppScreen.DATABASE) {
                        screen = AppScreen.DATABASE
                        scope.launch { drawerState.close() }
                    }
                    DrawerNavRow("⚙️", "Settings & Models", screen == AppScreen.SETTINGS) {
                        screen = AppScreen.SETTINGS
                        scope.launch { drawerState.close() }
                    }

                    Spacer(Modifier.height(12.dp))
                    Text(
                        "History (30+ Days)",
                        color = TextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)
                    )

                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        if (groupedThreads.isEmpty()) {
                            item {
                                Text(
                                    if (threads.isEmpty()) "No saved chats yet" else "No matching chats",
                                    color = TextMuted,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(8.dp)
                                )
                            }
                        } else {
                            groupedThreads.forEach { (groupName, groupItems) ->
                                item(key = "hdr_$groupName") {
                                    Text(
                                        groupName,
                                        color = AccentBlue,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(start = 8.dp, top = 8.dp, bottom = 3.dp)
                                    )
                                }
                                items(groupItems, key = { it.id }) { thread ->
                                    val isSelected = screen == AppScreen.CHAT && thread.id == activeThreadId
                                    Surface(
                                        color = if (isSelected) Color(0xFF2A2A2A) else Color.Transparent,
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                if (!chatBusy) {
                                                    activeThreadId = thread.id
                                                    chatMessages = thread.messages
                                                    screen = AppScreen.CHAT
                                                    scope.launch { drawerState.close() }
                                                }
                                            }
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                thread.title,
                                                color = Color.White,
                                                fontSize = 13.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Text(
                                                "✕",
                                                color = TextMuted,
                                                fontSize = 12.sp,
                                                modifier = Modifier
                                                    .padding(start = 8.dp)
                                                    .clickable {
                                                        val remaining = threads.filter { it.id != thread.id }
                                                        threads = remaining
                                                        saveChatThreads(prefs, remaining)
                                                        if (activeThreadId == thread.id) {
                                                            startNewChat()
                                                        }
                                                    }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // Unified single-tap Model Switcher chip at bottom of Drawer
                    Surface(
                        color = Color(0xFF242424),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showModelDialog = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                if (aiReady) "✦ $activeModelLabel" else if (aiLoading) "◌ Loading..." else "Select AI Model",
                                color = if (aiReady) AccentGreen else Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text("Switch ▾", color = AccentBlue, fontSize = 11.sp)
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    Button(
                        onClick = {
                            startNewChat()
                            scope.launch { drawerState.close() }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                    ) {
                        Text(
                            "✎  New chat",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    ) {
        val screenBg = if (screen == AppScreen.CHAT) OledBlack else BgDark
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(screenBg)
        ) {
            // Unified ChatGPT-style Top Bar (always has '=' Menu + Model Selector + New Chat '✎')
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(screenBg)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Surface(
                        color = Color(0xFF1A1A1A),
                        shape = RoundedCornerShape(50),
                        modifier = Modifier
                            .size(38.dp)
                            .clickable { scope.launch { drawerState.open() } }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text("=", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Medium)
                        }
                    }

                    // Single unified Model Switcher Pill!
                    Surface(
                        color = Color(0xFF1E222A),
                        shape = RoundedCornerShape(50),
                        modifier = Modifier.clickable { showModelDialog = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Text(
                                text = when (screen) {
                                    AppScreen.CHAT -> if (aiReady) "✦ $activeModelLabel ▾" else if (aiLoading) "◌ Loading..." else "Select Model ▾"
                                    AppScreen.MCQ -> "⚡ MCQ • $activeModelLabel ▾"
                                    AppScreen.DATABASE -> "📚 Database"
                                    AppScreen.SETTINGS -> "⚙️ Settings"
                                },
                                color = if (aiReady) Color(0xFF93C5FD) else TextMuted,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                // Top-right New Chat icon (✎)
                Surface(
                    color = Color(0xFF1A1A1A),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .size(38.dp)
                        .clickable { startNewChat() }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("✎", color = Color.White, fontSize = 17.sp)
                    }
                }
            }

            // Screen Content
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (screen) {
                    AppScreen.CHAT -> AiChatView(
                        db = db,
                        localAi = localAi,
                        modelLabel = activeModelLabel,
                        messages = chatMessages,
                        busy = chatBusy,
                        onMessagesChange = { chatMessages = it },
                        onBusyChange = { chatBusy = it },
                        onPersist = persistCurrentThread,
                        onOpenMcq = { screen = AppScreen.MCQ },
                        onOpenDb = { screen = AppScreen.DATABASE }
                    )
                    AppScreen.MCQ -> McqSolverTab(
                        db = db,
                        localAi = localAi,
                        fileCount = fileCount,
                        totalPages = totalPages,
                        savedBookmarks = savedBookmarks,
                        isBookmarked = isBookmarked,
                        onToggleBookmark = toggleBookmark
                    )
                    AppScreen.DATABASE -> DatabaseManagerTab(
                        db = db,
                        files = files,
                        dbLocked = dbLocked,
                        onRefresh = refreshDb
                    )
                    AppScreen.SETTINGS -> SettingsTab(
                        db = db,
                        localAi = localAi,
                        fileCount = fileCount,
                        totalPages = totalPages,
                        dbLocked = dbLocked,
                        onToggleLock = toggleDbLock,
                        onOpenDatabase = { screen = AppScreen.DATABASE },
                        onRefreshDb = refreshDb
                    )
                }
            }
        }
    }

    // Unified Model Switcher Popup
    if (showModelDialog) {
        AlertDialog(
            onDismissRequest = { showModelDialog = false },
            containerColor = DrawerBg,
            title = { Text("Choose AI Model", color = Color.White, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (savedModels.isEmpty()) {
                        Text(
                            "No .gguf models saved yet. Add Gemma 4 E4B or Qwen 3.5 4B below.",
                            color = TextMuted,
                            fontSize = 13.sp
                        )
                    } else {
                        savedModels.forEach { model ->
                            val isActive = model.uri == activeUri
                            Surface(
                                color = if (isActive) AccentGreen.copy(alpha = 0.16f) else Color(0xFF242424),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (!isActive) localAi.switchToSavedModel(model)
                                        showModelDialog = false
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        model.name,
                                        color = Color.White,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (isActive) {
                                        Text(
                                            if (aiReady) "Active ✅" else "Loading",
                                            color = AccentGreen,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(start = 6.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                    Button(
                        onClick = {
                            showModelDialog = false
                            modelPicker.launch(arrayOf("*/*"))
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("📂 Add New .gguf Model", color = Color.White, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModelDialog = false }) {
                    Text("Close", color = Color.White)
                }
            }
        )
    }
}

@Composable
private fun DrawerNavRow(icon: String, label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (selected) Color(0xFF2A2A2A) else Color.Transparent,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(icon, fontSize = 17.sp)
            Text(
                label,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
        }
    }
}

@Composable
fun AiChatView(
    db: PdfDatabase,
    localAi: LocalAiEngine,
    modelLabel: String,
    messages: List<ChatMsg>,
    busy: Boolean,
    onMessagesChange: (List<ChatMsg>) -> Unit,
    onBusyChange: (Boolean) -> Unit,
    onPersist: (List<ChatMsg>) -> Unit,
    onOpenMcq: () -> Unit,
    onOpenDb: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val aiReady by localAi.isReady.collectAsState()
    val listState = rememberLazyListState()

    var input by remember { mutableStateOf("") }
    var attachedPhotoName by remember { mutableStateOf("") }
    var showPlusMenu by remember { mutableStateOf(false) }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            attachedPhotoName = getDisplayName(context, uri)
            Toast.makeText(context, "Photo attached: $attachedPhotoName", Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(messages.size, messages.lastOrNull()?.text?.length) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OledBlack)
            .padding(horizontal = 14.dp, vertical = 4.dp)
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (messages.isEmpty()) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        if (aiReady) "What can I help with?" else "Select a .gguf model at the top",
                        color = Color.White.copy(alpha = 0.88f),
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (aiReady) "$modelLabel • 100% Offline" else "OfflineStudyAI • Zero Internet",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(messages) { msg ->
                        if (msg.role == "user") {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.CenterEnd
                            ) {
                                Surface(
                                    color = UserBubbleBg,
                                    shape = RoundedCornerShape(22.dp),
                                    modifier = Modifier.widthIn(max = 295.dp)
                                ) {
                                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp)) {
                                        if (msg.attachmentName.isNotBlank()) {
                                            Text(
                                                "📷 ${msg.attachmentName}",
                                                color = Color(0xFF93C5FD),
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Spacer(Modifier.height(4.dp))
                                        }
                                        Text(
                                            msg.text,
                                            color = Color.White,
                                            fontSize = 15.sp,
                                            lineHeight = 22.sp
                                        )
                                    }
                                }
                            }
                        } else {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(end = 18.dp)
                            ) {
                                Text(
                                    msg.text.ifBlank { "●" },
                                    color = Color(0xFFEDEDED),
                                    fontSize = 15.sp,
                                    lineHeight = 23.sp
                                )
                                if (msg.source.isNotBlank() && msg.source != "[Offline AI]") {
                                    Spacer(Modifier.height(4.dp))
                                    Text(msg.source, color = TextMuted, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Attached photo preview strip
        if (attachedPhotoName.isNotBlank()) {
            Surface(
                color = Color(0xFF1F2937),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "📷 $attachedPhotoName (OCR ready in v5.1)",
                        color = Color(0xFF93C5FD),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        "✕",
                        color = Color.White,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .clickable { attachedPhotoName = "" }
                    )
                }
            }
        }

        // Floating ChatGPT-style rounded pill input bar
        Box(modifier = Modifier.fillMaxWidth()) {
            Surface(
                color = PillBg,
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "+",
                        color = Color.White,
                        fontSize = 24.sp,
                        modifier = Modifier
                            .padding(horizontal = 8.dp)
                            .clickable { showPlusMenu = true }
                    )
                    TextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = { Text("Ask Offline AI", color = TextMuted, fontSize = 16.sp) },
                        maxLines = 5,
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            disabledContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            cursorColor = Color.White
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 44.dp, max = 130.dp)
                    )
                    val canSend = (input.isNotBlank() || attachedPhotoName.isNotBlank()) && !busy
                    Surface(
                        color = if (canSend && !busy) Color.White else AccentBlue,
                        shape = RoundedCornerShape(50),
                        modifier = Modifier
                            .size(38.dp)
                            .clickable {
                                val photo = attachedPhotoName
                                val q = input.trim().ifBlank {
                                    if (photo.isNotBlank()) "Attached photo: $photo" else ""
                                }
                                if (q.isEmpty() || busy) return@clickable
                                input = ""
                                attachedPhotoName = ""
                                onBusyChange(true)

                                val withUserAndPlaceholder = messages + ChatMsg("user", q, attachmentName = photo) + ChatMsg("ai", "")
                                onMessagesChange(withUserAndPlaceholder)
                                val aiIndex = withUserAndPlaceholder.lastIndex

                                scope.launch {
                                    val hits = withContext(Dispatchers.IO) { db.search(q, "All", limit = 2) }
                                    val ref = hits.joinToString("\n") { "[${it.fileName} p.${it.pageNumber}] ${it.snippet}" }
                                    val streamed = StringBuilder()

                                    val finalReply = if (aiReady) {
                                        val prompt = if (ref.isNotBlank()) {
                                            "Answer clearly using these notes if relevant:\n$ref\n\nQuestion: $q"
                                        } else if (photo.isNotBlank() && q == "Attached photo: $photo") {
                                            "Tell the user politely in Burmese that the photo ($photo) is attached and offline OCR text reading will be enabled in the next update."
                                        } else {
                                            "Answer clearly and concisely:\n$q"
                                        }
                                        localAi.ask(prompt) { token ->
                                            val prev = streamed.toString()
                                            val next = if (prev.isNotEmpty() && token.startsWith(prev)) {
                                                token
                                            } else if (token.length >= prev.length && prev.length >= 4 && token.contains(prev.take(4))) {
                                                token
                                            } else {
                                                prev + token
                                            }
                                            streamed.clear()
                                            streamed.append(next)
                                            val cleanPartial = stripStopTokens(next)
                                            val updated = withUserAndPlaceholder.toMutableList()
                                            if (aiIndex in updated.indices) {
                                                updated[aiIndex] = updated[aiIndex].copy(text = cleanPartial)
                                                onMessagesChange(updated)
                                            }
                                        }
                                    } else {
                                        hits.firstOrNull()?.snippet ?: "Select a .gguf model from the top bar first."
                                    }

                                    val src = hits.firstOrNull()?.let { "[PDF] ${it.fileName} (p.${it.pageNumber})" }
                                        ?: if (aiReady) "[Offline AI]" else ""
                                    val cleanFinal = stripStopTokens(finalReply.ifBlank { streamed.toString() })
                                    val finalList = withUserAndPlaceholder.toMutableList()
                                    if (aiIndex in finalList.indices) {
                                        finalList[aiIndex] = ChatMsg("ai", cleanFinal, src)
                                    }
                                    onMessagesChange(finalList)
                                    onPersist(finalList)
                                    onBusyChange(false)
                                }
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = if (busy) "■" else if (canSend) "↑" else "✦",
                                color = if (canSend && !busy) Color.Black else Color.White,
                                fontSize = if (busy) 12.sp else 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            DropdownMenu(
                expanded = showPlusMenu,
                onDismissRequest = { showPlusMenu = false },
                modifier = Modifier.background(Color(0xFF242424))
            ) {
                DropdownMenuItem(
                    text = { Text("📷  Attach Photo (Gallery)", color = Color.White) },
                    onClick = {
                        showPlusMenu = false
                        photoPicker.launch("image/*")
                    }
                )
                DropdownMenuItem(
                    text = { Text("⚡  Open MCQ Checker (AI + PDF)", color = Color.White) },
                    onClick = {
                        showPlusMenu = false
                        onOpenMcq()
                    }
                )
                DropdownMenuItem(
                    text = { Text("📚  Open PDF Database", color = Color.White) },
                    onClick = {
                        showPlusMenu = false
                        onOpenDb()
                    }
                )
            }
        }
    }
}

@Composable
fun McqSolverTab(
    db: PdfDatabase,
    localAi: LocalAiEngine,
    fileCount: Int,
    totalPages: Int,
    savedBookmarks: Set<String>,
    isBookmarked: (SolvedMcqResult) -> Boolean,
    onToggleBookmark: (SolvedMcqResult) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedSubject by remember { mutableStateOf("All") }
    var useAiMode by remember { mutableStateOf(true) }
    var inputText by remember { mutableStateOf("") }
    var inputExpanded by remember { mutableStateOf(true) }
    var inputBoxHeightDp by remember { mutableFloatStateOf(165f) }
    var results by remember { mutableStateOf<List<SolvedMcqResult>>(emptyList()) }
    var filterMode by remember { mutableStateOf("All") }
    var expandedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var statusText by remember { mutableStateOf("Ready (100% Offline)") }
    var isSolving by remember { mutableStateOf(false) }
    var solveJob by remember { mutableStateOf<Job?>(null) }

    val aiReady by localAi.isReady.collectAsState()

    val copyToClipboard: (String, String) -> Unit = { label, text ->
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cb.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
    }

    val filteredResults = remember(results, filterMode) {
        when (filterMode) {
            "Low%" -> results.filter { it.confidencePercent < 70 }
            "AI" -> results.filter { it.isAiVerified }
            "PDF" -> results.filter { !it.isAiVerified }
            else -> results
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "$fileCount PDF • $totalPages pages",
                color = if (fileCount == 0) AccentAmber else TextMuted,
                fontSize = 12.sp
            )
            Surface(
                color = if (aiReady) AccentGreen.copy(alpha = 0.2f) else CardDark,
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    if (aiReady) "🤖 AI Ready" else "PDF Only",
                    color = if (aiReady) AccentGreen else TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SUBJECTS.forEach { subj ->
                FilterChip(
                    selected = selectedSubject == subj,
                    onClick = { selectedSubject = subj },
                    label = { Text(subj, fontSize = 11.sp) }
                )
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = useAiMode,
                onClick = { useAiMode = true },
                label = { Text("🤖 PDF + AI", fontSize = 11.sp) }
            )
            FilterChip(
                selected = !useAiMode,
                onClick = { useAiMode = false },
                label = { Text("⚡ PDF Fast", fontSize = 11.sp) }
            )
        }

        if (inputExpanded || results.isEmpty()) {
            OutlinedTextField(
                value = inputText,
                onValueChange = { inputText = it },
                placeholder = {
                    Text(
                        "Paste 1 to 100 MCQs...\n1. Question... A. ... B. ... C. ... D. ...",
                        color = TextMuted,
                        fontSize = 13.sp
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(inputBoxHeightDp.dp),
                shape = RoundedCornerShape(12.dp)
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(18.dp)
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { _, dragAmount ->
                            inputBoxHeightDp = (inputBoxHeightDp + dragAmount * 0.45f).coerceIn(80f, 440f)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(46.dp)
                        .height(4.dp)
                        .background(TextMuted.copy(alpha = 0.55f), RoundedCornerShape(50))
                )
            }
        } else {
            Surface(
                color = CardDark,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { inputExpanded = true }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "📝 Edit Questions (${results.size} parsed)",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text("Expand ▼", color = AccentBlue, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    if (isSolving) {
                        solveJob?.cancel()
                        isSolving = false
                        statusText = "Stopped (${results.size} shown)"
                        return@Button
                    }
                    if (inputText.isBlank()) return@Button

                    isSolving = true
                    filterMode = "All"
                    expandedIds = emptySet()
                    results = emptyList()

                    solveJob = scope.launch {
                        val mcqs = withContext(Dispatchers.Default) { db.parseMcqs(inputText) }
                        if (mcqs.isEmpty()) {
                            statusText = "No MCQ questions detected"
                            isSolving = false
                            return@launch
                        }

                        val pdfBaseline = withContext(Dispatchers.IO) {
                            db.solveMcqBatch(inputText, selectedSubject)
                        }

                        if (useAiMode && aiReady) {
                            results = pdfBaseline
                            inputExpanded = false
                            val out = pdfBaseline.toMutableList()
                            var aiCount = 0

                            for ((idx, mcq) in mcqs.withIndex()) {
                                statusText = "🤖 AI verifying ${idx + 1}/${mcqs.size}..."
                                if (idx > 0) delay(300L)

                                val hits = withContext(Dispatchers.IO) {
                                    db.search(mcq.questionText, selectedSubject, limit = 1)
                                }
                                val contextStr = hits.firstOrNull()?.let {
                                    "[${it.fileName} p.${it.pageNumber}] ${it.snippet.take(320)}"
                                }.orEmpty()
                                val optsStr = mcq.options.entries.joinToString("\n") { "${it.key}) ${it.value}" }

                                val prompt = buildString {
                                    appendLine("Choose the ONE best answer (check NOT, EXCEPT, logic, and calculations).")
                                    if (contextStr.isNotBlank()) appendLine("Note: $contextStr")
                                    appendLine("Q: ${mcq.questionText}")
                                    if (optsStr.isNotBlank()) appendLine(optsStr)
                                    appendLine("Reply concisely:")
                                    appendLine("ANS: A/B/C/D")
                                    appendLine("WHY: short reason")
                                }

                                var rawReply = localAi.ask(prompt)
                                var ansLetter = extractOptionLetter(rawReply, mcq.options)

                                if (ansLetter !in listOf("A", "B", "C", "D")) {
                                    delay(350L)
                                    val retryPrompt = buildString {
                                        appendLine("Q: ${mcq.questionText}")
                                        if (optsStr.isNotBlank()) appendLine(optsStr)
                                        appendLine("Reply with ONLY the single correct letter: A, B, C, or D.")
                                    }
                                    val retryReply = localAi.ask(retryPrompt)
                                    ansLetter = extractOptionLetter(retryReply, mcq.options)
                                    if (rawReply.isBlank()) rawReply = retryReply
                                }

                                val cleanReply = stripStopTokens(rawReply)
                                val reason = Regex(
                                    "(?:WHY|REASON)\\s*[:\\-]?\\s*(.+)",
                                    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
                                ).find(cleanReply)?.groupValues?.get(1)?.trim()
                                    ?: cleanReply.lines().drop(1).joinToString(" ").ifBlank { cleanReply }.take(220)

                                val fallback = pdfBaseline.getOrNull(idx)
                                val usedAi = ansLetter in listOf("A", "B", "C", "D")
                                if (usedAi) aiCount++

                                val finalLetter = when {
                                    usedAi -> ansLetter
                                    fallback != null && fallback.chosenLetter in listOf("A", "B", "C", "D") -> fallback.chosenLetter
                                    else -> "?"
                                }
                                val src = if (usedAi) {
                                    hits.firstOrNull()?.let { "[AI + PDF] ${it.subject} • ${it.fileName} (p.${it.pageNumber})" }
                                        ?: "[AI Reasoning]"
                                } else {
                                    fallback?.sourceInfo ?: if (fileCount == 0) "[No PDFs loaded]" else "[PDF Fallback]"
                                }
                                val finalReason = when {
                                    usedAi -> reason.ifBlank { fallback?.explanation.orEmpty().ifBlank { "Verified by Offline AI." } }
                                    fallback != null && fallback.explanation.isNotBlank() -> fallback.explanation
                                    fileCount == 0 -> "No PDFs loaded yet. Add PDFs in Database tab for fallback."
                                    else -> cleanReply.ifBlank { "Could not verify confidently." }
                                }

                                val item = SolvedMcqResult(
                                    number = mcq.number,
                                    questionPreview = mcq.questionText.take(100),
                                    chosenLetter = finalLetter,
                                    chosenText = mcq.options[finalLetter].orEmpty(),
                                    confidencePercent = when {
                                        usedAi -> if (fallback?.chosenLetter == finalLetter) 96 else 88
                                        else -> fallback?.confidencePercent ?: 45
                                    },
                                    explanation = finalReason,
                                    sourceInfo = src,
                                    isAiVerified = usedAi
                                )
                                if (idx < out.size) out[idx] = item else out.add(item)
                                results = out.toList()
                            }
                            statusText = "✅ AI verified $aiCount/${out.size} (tap row for proof)"
                        } else {
                            results = pdfBaseline
                            inputExpanded = false
                            statusText = if (useAiMode && !aiReady) {
                                "✅ PDF checked ${pdfBaseline.size} (Select model at top for AI)"
                            } else {
                                "✅ PDF checked ${pdfBaseline.size} (tap row for proof)"
                            }
                        }
                        expandedIds = emptySet()
                        isSolving = false
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isSolving) Color(0xFFEF4444) else AccentGreen
                ),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    if (isSolving) "■ Stop" else "⚡ Verify Answers",
                    color = if (isSolving) Color.White else Color.Black,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            }
            OutlinedButton(
                onClick = {
                    solveJob?.cancel()
                    isSolving = false
                    inputText = ""
                    results = emptyList()
                    inputExpanded = true
                    expandedIds = emptySet()
                    statusText = "Cleared"
                },
                modifier = Modifier.height(44.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Clear", color = Color(0xFFFCA5A5), fontSize = 13.sp)
            }
        }

        Spacer(Modifier.height(4.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                statusText,
                color = TextMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (results.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "🔑 Key",
                        color = AccentGreen,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable {
                            val keyText = results.joinToString("  ") { "${it.number}.${it.chosenLetter}" }
                            copyToClipboard("Answer Key", keyText)
                        }
                    )
                    Text(
                        "📋 Copy All",
                        color = AccentBlue,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable {
                            val allText = results.joinToString("\n\n") {
                                "${it.number}. ${it.chosenLetter}. ${it.chosenText} (${it.confidencePercent}%)\n${it.explanation}\n${it.sourceInfo}"
                            }
                            copyToClipboard("MCQ Results", allText)
                        }
                    )
                }
            }
        }

        if (results.isNotEmpty() || savedBookmarks.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("All", "Low%", "AI", "PDF", "Saved").forEach { mode ->
                    val label = if (mode == "Saved") "★ Saved (${savedBookmarks.size})" else mode
                    FilterChip(
                        selected = filterMode == mode,
                        onClick = { filterMode = mode },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
            }
        }

        Spacer(Modifier.height(4.dp))

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (filterMode == "Saved") {
                items(savedBookmarks.toList()) { item ->
                    Surface(color = CardDark, shape = RoundedCornerShape(9.dp), modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "★ $item",
                            color = Color.White,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                }
            } else {
                items(filteredResults) { res ->
                    val rowKey = "${res.number}_${res.questionPreview}"
                    val isExpanded = expandedIds.contains(rowKey)
                    val confColor = when {
                        res.confidencePercent >= 80 -> AccentGreen
                        res.confidencePercent >= 55 -> AccentAmber
                        else -> Color(0xFFF87171)
                    }
                    Surface(
                        color = CardDark,
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                expandedIds = if (isExpanded) expandedIds - rowKey else expandedIds + rowKey
                            }
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${res.number}. ${res.chosenLetter}" +
                                        if (res.chosenText.isNotBlank()) " • ${res.chosenText}" else "",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = if (isExpanded) 3 else 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "${res.confidencePercent}%",
                                    color = confColor,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (isBookmarked(res)) "★" else "☆",
                                    color = if (isBookmarked(res)) AccentAmber else TextMuted,
                                    fontSize = 15.sp,
                                    modifier = Modifier.clickable { onToggleBookmark(res) }
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (isExpanded) "▲" else "▼",
                                    color = TextMuted,
                                    fontSize = 10.sp
                                )
                            }

                            if (isExpanded) {
                                Spacer(Modifier.height(5.dp))
                                Text(
                                    "Proof: ${res.explanation}",
                                    color = Color(0xFFCBD5E1),
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    res.sourceInfo,
                                    color = AccentBlue,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DatabaseManagerTab(
    db: PdfDatabase,
    files: List<PdfFileEntry>,
    dbLocked: Boolean,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var targetSubject by remember { mutableStateOf("Physics") }
    var importStatus by remember { mutableStateOf("") }

    val pdfPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            var added = 0
            var skipped = 0
            var zeroPage = 0
            for (uri in uris) {
                val name = getDisplayName(context, uri)
                if (db.fileExists(name)) {
                    skipped++
                    continue
                }
                importStatus = "Importing $name..."
                val pages = withContext(Dispatchers.IO) {
                    db.importPdf(uri, targetSubject, name) { p, t ->
                        importStatus = "Reading $name ($p/$t)..."
                    }
                }
                if (pages == 0) zeroPage++ else if (pages > 0) added++
            }
            importStatus = "Done: +$added added, $skipped skipped, $zeroPage scan(0p)"
            onRefresh()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("PDF Database", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Surface(
                color = if (dbLocked) AccentGreen.copy(alpha = 0.2f) else AccentAmber.copy(alpha = 0.2f),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(
                    if (dbLocked) "🔒 Locked" else "🔓 Unlocked",
                    color = if (dbLocked) AccentGreen else AccentAmber,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            IMPORT_SUBJECTS.forEach { subj ->
                FilterChip(
                    selected = targetSubject == subj,
                    onClick = { targetSubject = subj },
                    label = { Text(subj, fontSize = 12.sp) }
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { pdfPicker.launch(arrayOf("application/pdf")) },
                colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("➕ Add PDFs ($targetSubject)", color = Color.White, fontSize = 13.sp)
            }
            if (!dbLocked) {
                OutlinedButton(
                    onClick = {
                        val removed = db.deleteZeroPageFiles()
                        importStatus = "Removed $removed scan (0p) PDFs"
                        onRefresh()
                    },
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text("Clean 0p", color = AccentAmber, fontSize = 12.sp)
                }
            }
        }

        if (importStatus.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(importStatus, color = AccentGreen, fontSize = 12.sp)
        }

        Spacer(Modifier.height(10.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(files) { entry ->
                Surface(color = CardDark, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                entry.fileName,
                                color = Color.White,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${entry.subject} • ${entry.pageCount} pages" +
                                    if (entry.pageCount == 0) " (Scan/OCR needed)" else "",
                                color = if (entry.pageCount == 0) AccentAmber else TextMuted,
                                fontSize = 11.sp
                            )
                        }
                        if (!dbLocked) {
                            Text(
                                "🗑️",
                                fontSize = 16.sp,
                                modifier = Modifier
                                    .padding(start = 8.dp)
                                    .clickable {
                                        db.deleteFile(entry.id)
                                        onRefresh()
                                    }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsTab(
    db: PdfDatabase,
    localAi: LocalAiEngine,
    fileCount: Int,
    totalPages: Int,
    dbLocked: Boolean,
    onToggleLock: (Boolean) -> Unit,
    onOpenDatabase: () -> Unit,
    onRefreshDb: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val aiReady by localAi.isReady.collectAsState()
    val aiLoading by localAi.isLoading.collectAsState()
    val aiStatus by localAi.status.collectAsState()
    val savedModels by localAi.savedModels.collectAsState()
    val activeUri = localAi.savedModelUri()
    var showUnlockDialog by remember { mutableStateOf(false) }

    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        val name = getDisplayName(context, uri)
        localAi.saveAndLoadModel(uri, name)
    }

    val exportDbLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { destUri ->
        if (destUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) { db.exportDatabaseToUri(destUri) }
            Toast.makeText(
                context,
                if (ok) "Exported offline_study_kb.db successfully" else "Export failed",
                Toast.LENGTH_SHORT
            ).show()
            onRefreshDb()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("🤖 Offline AI Models (.gguf)", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    aiStatus,
                    color = when {
                        aiReady -> AccentGreen
                        aiLoading -> AccentAmber
                        else -> TextMuted
                    },
                    fontSize = 13.sp
                )
                Button(
                    onClick = { modelPicker.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(
                        "📂 Add & Save .gguf Model (Qwen 3.5 / Gemma 4)",
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp
                    )
                }
                OutlinedButton(
                    onClick = { localAi.loadSavedModel() },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("🔄 Reload Active Model", color = Color.White, fontSize = 13.sp)
                }

                if (savedModels.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Saved Models (${savedModels.size})",
                        color = TextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    savedModels.forEach { model ->
                        val isActive = model.uri == activeUri
                        Surface(
                            color = if (isActive) AccentGreen.copy(alpha = 0.14f) else BgDark,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    model.name,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(8.dp))
                                if (isActive) {
                                    Text(
                                        if (aiReady) "Active ✅" else "Selected",
                                        color = AccentGreen,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                } else {
                                    TextButton(
                                        onClick = { localAi.switchToSavedModel(model) },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) {
                                        Text("Use", color = AccentBlue, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                Text(
                                    "✕",
                                    color = TextMuted,
                                    fontSize = 14.sp,
                                    modifier = Modifier
                                        .padding(start = 8.dp)
                                        .clickable { localAi.removeSavedModel(model) }
                                )
                            }
                        }
                    }
                }
            }
        }

        Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("OfflineStudyAI v5.0", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text("Stored PDFs: $fileCount files ($totalPages pages)", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                Text("Mode: 100% Offline (No Internet Permission)", color = AccentGreen, fontSize = 12.sp)
                Button(
                    onClick = onOpenDatabase,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("📚 Manage PDF Database", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = { exportDbLauncher.launch(PdfDatabase.DB_NAME) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("📦 Export Backup (offline_study_kb.db)", color = AccentGreen, fontSize = 13.sp)
                }
            }
        }

        Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (dbLocked) "🔒 Database Protected (Permanent)" else "🔓 Database Unlocked",
                    color = if (dbLocked) AccentGreen else Color(0xFFFCA5A5),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    if (dbLocked) {
                        "Delete actions are disabled to prevent accidental loss. Export offline_study_kb.db to bake it permanently into app/src/main/assets/."
                    } else {
                        "Delete actions are currently enabled inside the Database tab."
                    },
                    color = TextMuted,
                    fontSize = 12.sp
                )
                OutlinedButton(
                    onClick = {
                        if (dbLocked) showUnlockDialog = true else onToggleLock(true)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(
                        if (dbLocked) "Unlock Temporarily" else "🔒 Lock Database Permanently",
                        color = if (dbLocked) TextMuted else AccentGreen,
                        fontSize = 13.sp
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
    }

    if (showUnlockDialog) {
        AlertDialog(
            onDismissRequest = { showUnlockDialog = false },
            title = { Text("Unlock Database?") },
            text = { Text("This enables deleting individual PDFs in the Database tab. You can re-lock anytime.") },
            confirmButton = {
                TextButton(onClick = {
                    onToggleLock(false)
                    showUnlockDialog = false
                }) { Text("Unlock", color = AccentAmber) }
            },
            dismissButton = {
                TextButton(onClick = { showUnlockDialog = false }) { Text("Cancel") }
            }
        )
    }
}

private fun getDisplayName(context: Context, uri: Uri): String {
    val c = context.contentResolver.query(uri, null, null, null, null)
    c?.use {
        if (it.moveToFirst()) {
            val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) return it.getString(idx)
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "document.pdf"
}
