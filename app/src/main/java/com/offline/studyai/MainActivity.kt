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

private val BgDark = Color(0xFF0E1420)
private val CardDark = Color(0xFF182235)
private val AccentGreen = Color(0xFF16C172)
private val AccentBlue = Color(0xFF3B82F6)
private val AccentAmber = Color(0xFFF59E0B)
private val TextMuted = Color(0xFF94A3B8)

private val SUBJECTS = listOf("All", "Chemistry", "Math", "Physics", "Biology", "English")
private val IMPORT_SUBJECTS = listOf("Chemistry", "Math", "Physics", "Biology", "English")

data class ChatMsg(val role: String, val text: String, val source: String = "")

private fun stripStopTokens(text: String): String =
    text.replace(Regex("<\\|im[^>]*>|<\\|im.*$|<end_of_turn>|<start_of_turn>.*$|<eos>|</s>"), "").trim()

private fun extractOptionLetter(reply: String, options: Map<String, String>): String {
    val clean = stripStopTokens(reply)
    if (clean.isBlank()) return ""

    // 1. Explicit ANS: / ANSWER: patterns
    Regex("(?:ANS|ANSWER|CORRECT\\s*ANSWER)\\s*[:\\-=]?\\s*\\**\\(?([A-D])\\)?\\**", RegexOption.IGNORE_CASE)
        .find(clean)?.groupValues?.get(1)?.uppercase()?.let { return it }

    // 2. Natural sentence pattern: "correct option is B", "choice is (C)"
    Regex("(?:correct|best|right)\\s+(?:option|choice|answer)?\\s*(?:is|:)?\\s*\\**\\(?([A-D])\\)?\\**", RegexOption.IGNORE_CASE)
        .find(clean)?.groupValues?.get(1)?.uppercase()?.let { return it }

    // 3. Leading letter on a line: "B)", "C.", "(A)", "**D**"
    Regex("^\\s*\\**\\(?([A-D])\\)?\\**[.):\\s]", RegexOption.MULTILINE)
        .find(clean)?.groupValues?.get(1)?.uppercase()?.let { return it }

    // 4. Lone letter inside parentheses or entire short reply
    Regex("^\\s*([A-D])\\s*$").find(clean)?.groupValues?.get(1)?.uppercase()?.let { return it }
    Regex("\\(([A-D])\\)").find(clean)?.groupValues?.get(1)?.uppercase()?.let { return it }

    // 5. Fallback: check if reply mentions one unique option's exact text
    val lower = clean.lowercase()
    val matchedKeys = options.entries.filter { (_, v) ->
        val vt = v.trim().lowercase()
        vt.length >= 4 && lower.contains(vt)
    }.map { it.key.uppercase() }
    if (matchedKeys.size == 1) return matchedKeys.first()

    return ""
}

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

    val isChatTab = activeTab == 1

    Scaffold(
        containerColor = if (isChatTab) Color(0xFF000000) else BgDark,
        bottomBar = {
            NavigationBar(containerColor = if (isChatTab) Color(0xFF000000) else Color(0xFF131B2B)) {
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
                .background(if (isChatTab) Color(0xFF000000) else BgDark)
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
    var inputBoxHeightDp by remember { mutableFloatStateOf(165f) } // Draggable/resizable live height!
    var results by remember { mutableStateOf<List<SolvedMcqResult>>(emptyList()) }
    var filterMode by remember { mutableStateOf("All") } // All | Low% | AI | PDF | Saved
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
            .padding(horizontal = 14.dp, vertical = 8.dp)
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
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "$fileCount PDF • $totalPages pages",
                    color = if (fileCount == 0) AccentAmber else TextMuted,
                    fontSize = 11.sp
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
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }

        Spacer(Modifier.height(6.dp))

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
                    label = { Text(subj, fontSize = 11.sp) }
                )
            }
        }

        // Mode toggle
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

        Spacer(Modifier.height(4.dp))

        // Draggable / Resizable & Auto-Collapsible MCQ Input Box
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
            // Drag Handle: slide up/down freely to resize the question box!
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

        // Action buttons (with Stop button during batch AI verification)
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
                    expandedIds = emptySet() // Always keep proofs folded cleanly!
                    results = emptyList()

                    solveJob = scope.launch {
                        val mcqs = withContext(Dispatchers.Default) { db.parseMcqs(inputText) }
                        if (mcqs.isEmpty()) {
                            statusText = "No MCQ questions detected"
                            isSolving = false
                            return@launch
                        }

                        // Compute instant PDF baseline first
                        val pdfBaseline = withContext(Dispatchers.IO) {
                            db.solveMcqBatch(inputText, selectedSubject)
                        }

                        if (useAiMode && aiReady) {
                            // Show instant rows immediately while AI checks each one
                            results = pdfBaseline
                            inputExpanded = false
                            val out = pdfBaseline.toMutableList()
                            var aiCount = 0

                            for ((idx, mcq) in mcqs.withIndex()) {
                                statusText = "🤖 AI verifying ${idx + 1}/${mcqs.size}..."
                                if (idx > 0) {
                                    // Give native llama.cpp a short breather so #2..#100 never choke!
                                    delay(300L)
                                }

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

                                // Automatic 1x retry with ultra-short forced prompt if reply missed A/B/C/D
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
                                val reason = Regex("(?:WHY|REASON)\\s*[:\\-]?\\s*(.+)", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                                    .find(cleanReply)?.groupValues?.get(1)?.trim()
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
                                    fileCount == 0 -> "AI timed out and no PDFs are imported yet. Open Database tab to add PDFs."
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
                            statusText = "✅ AI verified $aiCount/${out.size} (tap any row for proof)"
                        } else {
                            results = pdfBaseline
                            inputExpanded = false
                            statusText = if (useAiMode && !aiReady) {
                                "✅ PDF checked ${pdfBaseline.size} (Load .gguf for AI)"
                            } else {
                                "✅ PDF checked ${pdfBaseline.size} (tap any row for proof)"
                            }
                        }
                        expandedIds = emptySet() // Keep all reasons collapsed!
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

        // Status + Copy Key / Copy All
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

        // Filter chips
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

        // Ultra-compact 1-line rows (10–15+ visible at once!) with proofs ALWAYS folded until tapped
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
fun AiChatTab(db: PdfDatabase, localAi: LocalAiEngine) {
    val scope = rememberCoroutineScope()
    val aiReady by localAi.isReady.collectAsState()
    val aiLoading by localAi.isLoading.collectAsState()
    val listState = rememberLazyListState()
    val modelLabel = remember(aiReady, aiLoading) {
        val raw = localAi.savedModelName()
        when {
            raw.contains("gemma", ignoreCase = true) -> "Gemma 4"
            raw.contains("qwen", ignoreCase = true) -> "Qwen 3.5"
            raw.isNotBlank() -> raw.substringBefore("-").take(12)
            else -> "Offline AI"
        }
    }

    var input by remember { mutableStateOf("") }
    var messages by remember { mutableStateOf<List<ChatMsg>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(messages.size, messages.lastOrNull()?.text?.length) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    val oledBlack = Color(0xFF000000)
    val pillBg = Color(0xFF202123)
    val userBubbleBg = Color(0xFF2F2F2F)
    val subtleText = Color(0xFF9E9E9E)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(oledBlack)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        // Minimal ChatGPT-style top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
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
                    modifier = Modifier.size(38.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("=", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Medium)
                    }
                }
                Surface(
                    color = Color(0xFF1E222A),
                    shape = RoundedCornerShape(50)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = if (aiReady) "✦ $modelLabel" else if (aiLoading) "◌ Loading..." else "Offline AI",
                            color = if (aiReady) Color(0xFF93C5FD) else subtleText,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Surface(
                color = Color(0xFF1A1A1A),
                shape = RoundedCornerShape(50),
                modifier = Modifier
                    .size(38.dp)
                    .clickable {
                        if (!busy) messages = emptyList()
                    }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text("↻", color = Color.White, fontSize = 19.sp)
                }
            }
        }

        // Messages area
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
                        if (aiReady) "What can I help with?" else "Load a .gguf model in Settings",
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (aiReady) "$modelLabel • 100% Offline" else "OfflineStudyAI Tutor",
                        color = subtleText,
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
                        val isUser = msg.role == "user"
                        if (isUser) {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.CenterEnd
                            ) {
                                Surface(
                                    color = userBubbleBg,
                                    shape = RoundedCornerShape(22.dp),
                                    modifier = Modifier.widthIn(max = 295.dp)
                                ) {
                                    Text(
                                        msg.text,
                                        color = Color.White,
                                        fontSize = 15.sp,
                                        lineHeight = 22.sp,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp)
                                    )
                                }
                            }
                        } else {
                            // ChatGPT-style clean borderless AI text directly on OLED black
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
                                    Text(msg.source, color = subtleText, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Floating ChatGPT-style rounded pill input bar
        Surface(
            color = pillBg,
            shape = RoundedCornerShape(28.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp)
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
                    modifier = Modifier.padding(horizontal = 8.dp)
                )
                TextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = {
                        Text(
                            "Ask Offline AI",
                            color = subtleText,
                            fontSize = 16.sp
                        )
                    },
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
                val canSend = input.isNotBlank() && !busy
                Surface(
                    color = if (canSend && !busy) Color.White else Color(0xFF3B82F6),
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .size(38.dp)
                        .clickable {
                            val q = input.trim()
                            if (q.isEmpty() || busy) return@clickable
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
                                        val updated = messages.toMutableList()
                                        if (aiIndex in updated.indices) {
                                            updated[aiIndex] = updated[aiIndex].copy(text = cleanPartial)
                                            messages = updated
                                        }
                                    }
                                } else {
                                    hits.firstOrNull()?.snippet ?: "No matching PDF passage found. Load a .gguf model in Settings."
                                }

                                val src = hits.firstOrNull()?.let { "[PDF] ${it.fileName} (p.${it.pageNumber})" }
                                    ?: if (aiReady) "[Offline AI]" else ""
                                val cleanFinal = stripStopTokens(finalReply.ifBlank { streamed.toString() })
                                val updated = messages.toMutableList()
                                if (aiIndex in updated.indices) {
                                    updated[aiIndex] = ChatMsg("ai", cleanFinal, src)
                                    messages = updated
                                }
                                busy = false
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
