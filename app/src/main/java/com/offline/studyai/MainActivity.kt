package com.offline.studyai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val BgDark = Color(0xFF0E1420)
private val CardDark = Color(0xFF182235)
private val AccentGreen = Color(0xFF16C172)
private val AccentBlue = Color(0xFF3B82F6)
private val AccentAmber = Color(0xFFF59E0B)
private val TextMuted = Color(0xFF94A3B8)

private val SUBJECTS = listOf("All", "Chemistry", "Math", "Physics", "Biology", "English")
private val IMPORT_SUBJECTS = listOf("Chemistry", "Math", "Physics", "Biology", "English")

data class ChatMsg(val role: String, val text: String, val source: String = "")

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = BgDark, surface = CardDark)) {
                OfflineStudyApp()
            }
        }
    }
}

@Composable
fun OfflineStudyApp() {
    val context = LocalContext.current
    val db = remember { PdfDatabase(context) }
    val localAi = remember { LocalAiEngine(context) }
    val prefs = remember { context.getSharedPreferences("offline_studyai_prefs", Context.MODE_PRIVATE) }

    var activeTab by remember { mutableIntStateOf(0) } // 0 MCQ | 1 AI Chat | 2 Database | 3 Settings
    var fileCount by remember { mutableIntStateOf(db.fileCount()) }
    var totalPages by remember { mutableIntStateOf(db.totalPages()) }
    var files by remember { mutableStateOf(db.listFiles()) }
    var dbLocked by remember { mutableStateOf(prefs.getBoolean("db_locked", true)) }
    var savedBookmarks by remember {
        mutableStateOf(prefs.getStringSet("bookmarks", emptySet())?.toSet() ?: emptySet())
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

    Scaffold(
        containerColor = BgDark,
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF131B2B)) {
                NavigationBarItem(
                    selected = activeTab == 0,
                    onClick = { activeTab = 0 },
                    icon = { Text("📝", fontSize = 18.sp) },
                    label = { Text("MCQ") }
                )
                NavigationBarItem(
                    selected = activeTab == 1,
                    onClick = { activeTab = 1 },
                    icon = { Text("💬", fontSize = 18.sp) },
                    label = { Text("AI Chat") }
                )
                NavigationBarItem(
                    selected = activeTab == 2,
                    onClick = { activeTab = 2 },
                    icon = { Text("📚", fontSize = 18.sp) },
                    label = { Text("Database") }
                )
                NavigationBarItem(
                    selected = activeTab == 3,
                    onClick = { activeTab = 3 },
                    icon = { Text("⚙️", fontSize = 18.sp) },
                    label = { Text("Settings") }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(BgDark)
        ) {
            when (activeTab) {
                0 -> McqSolverTab(
                    db = db,
                    localAi = localAi,
                    fileCount = fileCount,
                    totalPages = totalPages,
                    savedBookmarks = savedBookmarks,
                    isBookmarked = isBookmarked,
                    onToggleBookmark = toggleBookmark
                )
                1 -> AiChatTab(db = db, localAi = localAi)
                2 -> DatabaseManagerTab(
                    db = db,
                    files = files,
                    dbLocked = dbLocked,
                    onRefresh = refreshDb
                )
                3 -> SettingsTab(
                    db = db,
                    localAi = localAi,
                    fileCount = fileCount,
                    totalPages = totalPages,
                    dbLocked = dbLocked,
                    onToggleLock = toggleDbLock,
                    onOpenDatabase = { activeTab = 2 },
                    onRefreshDb = refreshDb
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
    var results by remember { mutableStateOf<List<SolvedMcqResult>>(emptyList()) }
    var filterMode by remember { mutableStateOf("All") } // All | Low% | AI | PDF | Saved
    var expandedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var statusText by remember { mutableStateOf("Ready (100% Offline)") }
    var isSolving by remember { mutableStateOf(false) }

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
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    "OfflineStudyAI v4.0",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "$fileCount PDF • $totalPages pages",
                    color = TextMuted,
                    fontSize = 12.sp
                )
            }
            Surface(
                color = if (aiReady) AccentGreen.copy(alpha = 0.2f) else CardDark,
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    if (aiReady) "🤖 AI Ready" else "PDF Only",
                    color = if (aiReady) AccentGreen else TextMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // Subject chips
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
                    label = { Text(subj, fontSize = 12.sp) }
                )
            }
        }

        // Mode toggle
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = useAiMode,
                onClick = { useAiMode = true },
                label = { Text("🤖 PDF + AI", fontSize = 12.sp) }
            )
            FilterChip(
                selected = !useAiMode,
                onClick = { useAiMode = false },
                label = { Text("⚡ PDF Fast", fontSize = 12.sp) }
            )
        }

        Spacer(Modifier.height(6.dp))

        // Auto-growing & auto-collapsible MCQ Input Box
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
                maxLines = 20,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 110.dp, max = 380.dp),
                shape = RoundedCornerShape(12.dp)
            )
        } else {
            Surface(
                color = CardDark,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { inputExpanded = true }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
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
        }

        Spacer(Modifier.height(8.dp))

        // Action buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    if (inputText.isBlank() || isSolving) return@Button
                    isSolving = true
                    filterMode = "All"
                    expandedIds = emptySet()
                    scope.launch {
                        val mcqs = withContext(Dispatchers.Default) { db.parseMcqs(inputText) }
                        if (useAiMode && aiReady) {
                            val out = mutableListOf<SolvedMcqResult>()
                            for ((idx, mcq) in mcqs.withIndex()) {
                                statusText = "🤖 AI solving ${idx + 1}/${mcqs.size}..."
                                val hits = withContext(Dispatchers.IO) {
                                    db.search(mcq.questionText, selectedSubject, limit = 2)
                                }
                                val contextStr = hits.joinToString("\n") {
                                    "[${it.fileName} p.${it.pageNumber}] ${it.snippet}"
                                }
                                val optsStr = mcq.options.entries.joinToString("\n") { "${it.key}. ${it.value}" }
                                val prompt = buildString {
                                    appendLine("You are an expert exam tutor. Answer the MCQ carefully (watch for NOT, EXCEPT, indirect wording, and calculations).")
                                    if (contextStr.isNotBlank()) {
                                        appendLine("Reference PDF notes:\n$contextStr")
                                    }
                                    appendLine("Question ${mcq.number}: ${mcq.questionText}")
                                    if (optsStr.isNotBlank()) appendLine(optsStr)
                                    appendLine("Reply strictly in ONE line: ANSWER: <A/B/C/D> | REASON: <brief proof>")
                                }
                                val aiReply = localAi.ask(prompt)
                                val ansLetter = Regex("ANSWER\\s*:\\s*\\(?([A-D])\\)?", RegexOption.IGNORE_CASE)
                                    .find(aiReply)?.groupValues?.get(1)?.uppercase()
                                    ?: Regex("\\b([A-D])\\b").find(aiReply)?.groupValues?.get(1) ?: "?"
                                val reason = Regex("REASON\\s*:\\s*(.+)", RegexOption.IGNORE_CASE)
                                    .find(aiReply)?.groupValues?.get(1)?.trim()
                                    ?: aiReply.trim()
                                val src = hits.firstOrNull()?.let {
                                    "[AI + PDF] ${it.subject} • ${it.fileName} (p.${it.pageNumber})"
                                } ?: "[AI Reasoning]"
                                out.add(
                                    SolvedMcqResult(
                                        number = mcq.number,
                                        questionPreview = mcq.questionText.take(100),
                                        chosenLetter = ansLetter,
                                        chosenText = mcq.options[ansLetter].orEmpty(),
                                        confidencePercent = if (ansLetter in listOf("A", "B", "C", "D")) 92 else 45,
                                        explanation = reason,
                                        sourceInfo = src,
                                        isAiVerified = true
                                    )
                                )
                                results = out.toList()
                            }
                            statusText = "✅ AI verified ${out.size} question(s)"
                        } else {
                            statusText = "Searching PDFs..."
                            val solved = withContext(Dispatchers.IO) {
                                db.solveMcqBatch(inputText, selectedSubject)
                            }
                            results = solved
                            statusText = if (useAiMode && !aiReady) {
                                "✅ PDF checked ${solved.size} (Load .gguf in Settings for AI)"
                            } else {
                                "✅ PDF checked ${solved.size} question(s)"
                            }
                        }
                        inputExpanded = false
                        expandedIds = if (results.size <= 3) {
                            results.map { "${it.number}_${it.questionPreview}" }.toSet()
                        } else {
                            emptySet()
                        }
                        isSolving = false
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentGreen),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    if (isSolving) "Checking..." else "⚡ Verify Answers",
                    color = Color.Black,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
            }
            OutlinedButton(
                onClick = {
                    inputText = ""
                    results = emptyList()
                    inputExpanded = true
                    statusText = "Cleared"
                },
                modifier = Modifier.height(48.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("Clear", color = Color(0xFFFCA5A5))
            }
        }

        Spacer(Modifier.height(6.dp))

        // Status + Copy Key / Copy All
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                statusText,
                color = TextMuted,
                fontSize = 12.sp,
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

        // Filter chips
        if (results.isNotEmpty() || savedBookmarks.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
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

        Spacer(Modifier.height(6.dp))

        // Compact 1-line rows (8–12 visible at once) with Tap-to-Expand
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (filterMode == "Saved") {
                items(savedBookmarks.toList()) { item ->
                    Surface(color = CardDark, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "★ $item",
                            color = Color.White,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(10.dp)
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
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                expandedIds = if (isExpanded) expandedIds - rowKey else expandedIds + rowKey
                            }
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${res.number}. ${res.chosenLetter}" +
                                        if (res.chosenText.isNotBlank()) " • ${res.chosenText}" else "",
                                    color = Color.White,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = if (isExpanded) 3 else 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "${res.confidencePercent}%",
                                    color = confColor,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (isBookmarked(res)) "★" else "☆",
                                    color = if (isBookmarked(res)) AccentAmber else TextMuted,
                                    fontSize = 16.sp,
                                    modifier = Modifier.clickable { onToggleBookmark(res) }
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (isExpanded) "▲" else "▼",
                                    color = TextMuted,
                                    fontSize = 11.sp
                                )
                            }

                            if (isExpanded) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    "Proof: ${res.explanation}",
                                    color = Color(0xFFCBD5E1),
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp
                                )
                                Spacer(Modifier.height(4.dp))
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
fun AiChatTab(db: PdfDatabase, localAi: LocalAiEngine) {
    val scope = rememberCoroutineScope()
    val aiReady by localAi.isReady.collectAsState()
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    var messages by remember {
        mutableStateOf(
            listOf(
                ChatMsg(
                    "ai",
                    "Ask any question — direct, indirect, calculations, or outside-PDF topics. Load a .gguf model in Settings for full AI reasoning."
                )
            )
        )
    }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(messages.size, messages.lastOrNull()?.text?.length) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text("AI Tutor Chat", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (aiReady) "🤖 AI Ready (Live Streaming)" else "PDF Search Fallback (Load .gguf in Settings)",
                    color = if (aiReady) AccentGreen else TextMuted,
                    fontSize = 12.sp
                )
            }
            if (messages.size > 1) {
                TextButton(onClick = {
                    if (!busy) {
                        messages = listOf(messages.first())
                    }
                }) {
                    Text("Clear", color = TextMuted, fontSize = 12.sp)
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // ChatGPT-style bubbles: User RIGHT, AI LEFT
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(messages) { msg ->
                val isUser = msg.role == "user"
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = if (isUser) Alignment.CenterEnd else Alignment.CenterStart
                ) {
                    Surface(
                        color = if (isUser) Color(0xFF1D4ED8) else CardDark,
                        shape = if (isUser) {
                            RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 4.dp)
                        } else {
                            RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 4.dp, bottomEnd = 16.dp)
                        },
                        modifier = Modifier.widthIn(max = 310.dp)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp)) {
                            Text(
                                if (isUser) "You" else "AI Tutor",
                                color = if (isUser) Color(0xFFDBEAFE) else AccentGreen,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                msg.text.ifBlank { "Thinking..." },
                                color = Color.White,
                                fontSize = 14.sp,
                                lineHeight = 20.sp
                            )
                            if (msg.source.isNotBlank()) {
                                Spacer(Modifier.height(4.dp))
                                Text(msg.source, color = TextMuted, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text("Ask anything...", color = TextMuted) },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp, max = 140.dp),
                maxLines = 5,
                shape = RoundedCornerShape(14.dp)
            )
            Button(
                onClick = {
                    val q = input.trim()
                    if (q.isEmpty() || busy) return@Button
                    input = ""
                    busy = true
                    messages = messages + ChatMsg("user", q) + ChatMsg("ai", "")
                    val aiIndex = messages.lastIndex

                    scope.launch {
                        val hits = withContext(Dispatchers.IO) { db.search(q, "All", limit = 2) }
                        val ref = hits.joinToString("\n") { "[${it.fileName} p.${it.pageNumber}] ${it.snippet}" }
                        val streamed = StringBuilder()

                        val finalReply = if (aiReady) {
                            val prompt = if (ref.isNotBlank()) {
                                "Answer clearly using these notes if relevant:\n$ref\n\nQuestion: $q"
                            } else {
                                "Answer clearly and concisely:\n$q"
                            }
                            localAi.ask(prompt) { token ->
                                streamed.append(token)
                                val partial = streamed.toString()
                                val updated = messages.toMutableList()
                                if (aiIndex in updated.indices) {
                                    updated[aiIndex] = updated[aiIndex].copy(text = partial)
                                    messages = updated
                                }
                            }
                        } else {
                            hits.firstOrNull()?.snippet ?: "No matching PDF passage found. Load a .gguf model in Settings."
                        }

                        val src = hits.firstOrNull()?.let { "[PDF] ${it.fileName} (p.${it.pageNumber})" }
                            ?: if (aiReady) "[Offline AI]" else ""
                        val updated = messages.toMutableList()
                        if (aiIndex in updated.indices) {
                            updated[aiIndex] = ChatMsg("ai", finalReply.ifBlank { streamed.toString() }, src)
                            messages = updated
                        }
                        busy = false
                    }
                },
                modifier = Modifier.height(48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = AccentGreen),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(if (busy) "..." else "Send", color = Color.Black, fontWeight = FontWeight.Bold)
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
            Text("PDF Database", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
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
        Text("Settings", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)

        // Offline AI Model Card + Saved Models Switcher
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

        // Database Info & Backup Card
        Surface(color = CardDark, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("OfflineStudyAI v4.0", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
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

        // Permanent Lock Card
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
