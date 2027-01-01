package com.offline.studyai

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ChatMsg(val isUser: Boolean, val text: String, val meta: String = "")

class MainActivity : ComponentActivity() {
    private lateinit var pdfDb: PdfDatabase

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pdfDb = PdfDatabase(this)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF3B82F6),
                    secondary = Color(0xFF10B981),
                    background = Color(0xFF0F172A),
                    surface = Color(0xFF1E293B),
                    onPrimary = Color.White,
                    onBackground = Color(0xFFF1F5F9),
                    onSurface = Color(0xFFF1F5F9)
                )
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    OfflineStudyRoot(pdfDb)
                }
            }
        }
    }
}

@Composable
fun OfflineStudyRoot(pdfDb: PdfDatabase) {
    var currentTab by remember { mutableIntStateOf(0) } // 0=MCQ, 1=Chat, 2=Database, 3=Settings
    var selectedSubject by remember { mutableStateOf("All") }
    val subjects = listOf("All", "Chemistry", "Math", "Physics", "Biology", "English")

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = Color(0xFF1E293B)) {
                NavigationBarItem(
                    selected = currentTab == 0,
                    onClick = { currentTab = 0 },
                    icon = { Text("📝", fontSize = 18.sp) },
                    label = { Text("MCQ", fontSize = 11.sp) }
                )
                NavigationBarItem(
                    selected = currentTab == 1,
                    onClick = { currentTab = 1 },
                    icon = { Text("💬", fontSize = 18.sp) },
                    label = { Text("AI Chat", fontSize = 11.sp) }
                )
                NavigationBarItem(
                    selected = currentTab == 2,
                    onClick = { currentTab = 2 },
                    icon = { Text("📚", fontSize = 18.sp) },
                    label = { Text("Database", fontSize = 11.sp) }
                )
                NavigationBarItem(
                    selected = currentTab == 3,
                    onClick = { currentTab = 3 },
                    icon = { Text("⚙️", fontSize = 18.sp) },
                    label = { Text("Settings", fontSize = 11.sp) }
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (currentTab) {
                0 -> McqSolverTab(pdfDb, subjects, selectedSubject, { selectedSubject = it }, { currentTab = 3 })
                1 -> AiChatTab(pdfDb, subjects, selectedSubject) { selectedSubject = it }
                2 -> DatabaseManagerTab(pdfDb, subjects, selectedSubject) { selectedSubject = it }
                3 -> SettingsTab(pdfDb) { currentTab = 2 }
            }
        }
    }
}

@Composable
fun McqSolverTab(
    pdfDb: PdfDatabase,
    subjects: List<String>,
    selectedSubject: String,
    onSubjectChange: (String) -> Unit,
    onOpenSettings: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var questionInput by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf("အသင့်ဖြစ်ပါပြီ (100% Offline)") }
    var isBusy by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf(emptyList<SolvedMcqResult>()) }
    var dbStats by remember { mutableStateOf("") }

    LaunchedEffect(selectedSubject) {
        val (fileCount, pageCount) = withContext(Dispatchers.IO) {
            pdfDb.listFiles(selectedSubject).size to pdfDb.totalPages(selectedSubject)
        }
        dbStats = "$fileCount PDF • $pageCount စာမျက်နှာ"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // Header bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onOpenSettings, contentPadding = PaddingValues(0.dp)) {
                    Text("☰", fontSize = 22.sp, color = Color.White)
                }
                Spacer(modifier = Modifier.width(4.dp))
                Column {
                    Text("OfflineStudyAI v3.0", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(dbStats, fontSize = 11.sp, color = Color(0xFF94A3B8))
                }
            }
            Surface(color = Color(0xFF065F46), shape = RoundedCornerShape(8.dp)) {
                Text(
                    "100% Offline",
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    fontSize = 11.sp,
                    color = Color(0xFF6EE7B7),
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Subject selector
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(subjects) { subject ->
                FilterChip(
                    selected = selectedSubject == subject,
                    onClick = { onSubjectChange(subject) },
                    label = { Text(subject, fontSize = 12.sp) }
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Big spacious MCQ input
        OutlinedTextField(
            value = questionInput,
            onValueChange = { questionInput = it },
            placeholder = {
                Text(
                    "MCQ 1 ပုဒ်မှ 100 ပုဒ်အထိ ထည့်ပါ...\nဥပမာ:\nQ1. ...\nA. ... B. ... C. ... D. ...",
                    fontSize = 13.sp,
                    color = Color(0xFF64748B)
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 130.dp, max = 200.dp),
            shape = RoundedCornerShape(12.dp)
        )

        Spacer(modifier = Modifier.height(10.dp))

        // Main Check + Clear buttons side by side (like G12 v6!)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    if (questionInput.isBlank()) {
                        statusText = "⚠️ မေးခွန်းအရင် ထည့်ပါ"
                        return@Button
                    }
                    scope.launch {
                        isBusy = true
                        statusText = "PDF Database နဲ့ တိုက်စစ်နေပါတယ်..."
                        val solved = withContext(Dispatchers.IO) {
                            pdfDb.solveMcqBatch(selectedSubject, questionInput)
                        }
                        results = solved
                        statusText = "✅ မေးခွန်း ${solved.size} ပုဒ်လုံး တိုက်စစ်ပြီးပါပြီ"
                        isBusy = false
                    }
                },
                enabled = !isBusy,
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
            ) {
                Text("⚡ အဖြေမှန် တိုက်စစ်မည်", fontWeight = FontWeight.Bold, fontSize = 15.sp)
            }

            OutlinedButton(
                onClick = {
                    questionInput = ""
                    results = emptyList()
                    statusText = "ရှင်းလင်းပြီးပါပြီ"
                },
                modifier = Modifier.height(48.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("ဖျက်", color = Color(0xFFF87171), fontWeight = FontWeight.Bold)
            }
        }

        if (isBusy) {
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(statusText, fontSize = 12.sp, color = Color(0xFFCBD5E1))
            if (results.isNotEmpty()) {
                TextButton(onClick = {
                    val export = results.joinToString("\n") {
                        "${it.number}. ${it.chosenLetter}) ${it.chosenText} (${it.confidencePercent}%)"
                    }
                    clipboard.setText(AnnotatedString(export))
                    statusText = "📋 အဖြေအားလုံး Copy ကူးပြီးပါပြီ"
                }) {
                    Text("📋 Copy All", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Spacious Results List (zero PDF clutter here!)
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(results) { r ->
                val confColor = when {
                    r.confidencePercent >= 75 -> Color(0xFF22C55E)
                    r.confidencePercent >= 50 -> Color(0xFFFBBF24)
                    else -> Color(0xFFF87171)
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${r.number}. အဖြေမှန်: ${r.chosenLetter}. ${r.chosenText}",
                                fontWeight = FontWeight.Bold,
                                fontSize = 15.sp,
                                color = Color.White,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "${r.confidencePercent}%",
                                fontWeight = FontWeight.Bold,
                                color = confColor,
                                fontSize = 14.sp
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "ရှင်းပြချက်: ${r.explanation}",
                            fontSize = 12.sp,
                            color = Color(0xFFCBD5E1),
                            lineHeight = 17.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(text = r.sourceInfo, fontSize = 11.sp, color = Color(0xFF60A5FA))
                    }
                }
            }
        }
    }
}

@Composable
fun AiChatTab(
    pdfDb: PdfDatabase,
    subjects: List<String>,
    selectedSubject: String,
    onSubjectChange: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var history by remember {
        mutableStateOf(
            listOf(
                ChatMsg(
                    isUser = false,
                    text = "မင်္ဂလာပါ! ပြင်ပမေးခွန်းနဲ့ PDF ထဲက အကြောင်းအရာတွေကို ဒီမှာ လွတ်လပ်စွာ မေးနိုင်ပါတယ်။\n(v3.1 မှာ Offline LLM မော်ဒယ် ချိတ်ဆက်ပြီးရင် AI ကိုယ်တိုင် အပြည့်အစုံ တွက်ချက်ရှင်းပြပေးပါမယ်။)"
                )
            )
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Text("AI Tutor Chat (Offline)", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Spacer(modifier = Modifier.height(6.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(subjects) { subject ->
                FilterChip(
                    selected = selectedSubject == subject,
                    onClick = { onSubjectChange(subject) },
                    label = { Text(subject, fontSize = 12.sp) }
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(history) { item ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (item.isUser) Arrangement.End else Arrangement.Start
                ) {
                    Surface(
                        color = if (item.isUser) Color(0xFF1D4ED8) else Color(0xFF1E293B),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.widthIn(max = 310.dp)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(item.text, fontSize = 14.sp, lineHeight = 20.sp, color = Color.White)
                            if (item.meta.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(item.meta, fontSize = 11.sp, color = Color(0xFF93C5FD))
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = message,
                onValueChange = { message = it },
                placeholder = { Text("မေးခွန်းရိုက်ထည့်ပါ...", fontSize = 13.sp) },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
                singleLine = true
            )
            Button(
                onClick = {
                    val q = message.trim()
                    if (q.isEmpty()) return@Button
                    message = ""
                    history = history + ChatMsg(isUser = true, text = q)
                    scope.launch {
                        val hits = withContext(Dispatchers.IO) {
                            pdfDb.search(selectedSubject, q, limit = 3)
                        }
                        val reply = if (hits.isEmpty()) {
                            ChatMsg(
                                isUser = false,
                                text = "PDF ထဲမှာ တိုက်ရိုက်မတွေ့ပါ။ v3.1 Offline AI Model ချိတ်ဆက်ပြီးပါက ပြင်ပမေးခွန်းအဖြစ် အပြည့်အစုံ ဖြေပေးပါမည်။",
                                meta = "Subject: $selectedSubject"
                            )
                        } else {
                            val top = hits.first()
                            ChatMsg(
                                isUser = false,
                                text = top.snippet,
                                meta = "[PDF] ${top.subject} • ${top.fileName} (p.${top.page})"
                            )
                        }
                        history = history + reply
                    }
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.height(52.dp)
            ) {
                Text("ပို့")
            }
        }
    }
}

@Composable
fun DatabaseManagerTab(
    pdfDb: PdfDatabase,
    subjects: List<String>,
    selectedSubject: String,
    onSubjectChange: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf(emptyList<PdfFileSummary>()) }
    var status by remember { mutableStateOf("Database ready") }
    var isBusy by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            files = withContext(Dispatchers.IO) { pdfDb.listFiles(selectedSubject) }
        }
    }

    LaunchedEffect(selectedSubject) { refresh() }

    val pdfPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val target = if (selectedSubject == "All") "Chemistry" else selectedSubject
        scope.launch {
            isBusy = true
            var added = 0
            var skipped = 0
            for (uri in uris) {
                val name = getDisplayFileName(context, uri)
                status = "Processing $name..."
                try {
                    val pages = withContext(Dispatchers.IO) { pdfDb.indexPdf(uri, target, name) }
                    if (pages == -1) skipped++ else added++
                } catch (t: Throwable) {
                    status = "Error ($name): ${t.message}"
                }
            }
            refresh()
            status = "✅ အသစ် $added ဖိုင် ထည့်ပြီး | ထည့်ပြီးသား $skipped ဖိုင် ကျော်ပြီး"
            isBusy = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Text("PDF Database Manager", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Spacer(modifier = Modifier.height(6.dp))

        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(subjects) { subject ->
                FilterChip(
                    selected = selectedSubject == subject,
                    onClick = { onSubjectChange(subject) },
                    label = { Text(subject, fontSize = 12.sp) }
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { pdfPicker.launch(arrayOf("application/pdf")) },
                enabled = !isBusy,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(if (selectedSubject == "All") "📄 PDF ထည့် (Chemistry)" else "📄 PDF ထည့် ($selectedSubject)")
            }
            OutlinedButton(
                onClick = {
                    scope.launch {
                        val removed = withContext(Dispatchers.IO) { pdfDb.deleteZeroPageFiles() }
                        refresh()
                        status = "🗑 Scan PDF (0 pages) $removed ဖိုင် ရှင်းပြီး"
                    }
                },
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("0p ဖျက်", fontSize = 12.sp, color = Color(0xFFF87171))
            }
        }

        if (isBusy) {
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(status, fontSize = 12.sp, color = Color(0xFFCBD5E1))
        Spacer(modifier = Modifier.height(8.dp))
        Text("စုစုပေါင်း: ${files.size} ဖိုင်", fontWeight = FontWeight.Bold, color = Color(0xFF94A3B8))
        Spacer(modifier = Modifier.height(6.dp))

        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(files) { file ->
                val isScan = file.pageCount == 0
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1E293B), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(file.fileName, fontWeight = FontWeight.Medium, fontSize = 13.sp, color = Color.White)
                        Text(
                            if (isScan) "${file.subject} • 0 pages (Scan PDF — OCR လိုပါသည်)"
                            else "${file.subject} • ${file.pageCount} pages",
                            fontSize = 11.sp,
                            color = if (isScan) Color(0xFFF87171) else Color(0xFF94A3B8)
                        )
                    }
                    TextButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { pdfDb.deleteFile(file.subject, file.fileName) }
                            refresh()
                        }
                    }) {
                        Text("✕", color = Color(0xFFF87171), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsTab(pdfDb: PdfDatabase, onOpenDatabase: () -> Unit) {
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf("Loading...") }

    LaunchedEffect(Unit) {
        val (f, p) = withContext(Dispatchers.IO) {
            pdfDb.listFiles("All").size to pdfDb.totalPages("All")
        }
        info = "သိမ်းဆည်းထားသော PDF: $f ဖိုင် ($p စာမျက်နှာ)"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Settings", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("OfflineStudyAI v3.0", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.White)
                Text(info, fontSize = 13.sp, color = Color(0xFFCBD5E1))
                Text("Mode: 100% Offline (No Internet Permission)", fontSize = 12.sp, color = Color(0xFF6EE7B7))
                Spacer(modifier = Modifier.height(6.dp))
                Button(onClick = onOpenDatabase, modifier = Modifier.fillMaxWidth()) {
                    Text("📚 PDF Database စီမံခန့်ခွဲမည်")
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Offline AI Engine (v3.1 အဆင့်)", fontWeight = FontWeight.Bold, color = Color.White)
                Text(
                    "Gemma 4 E2B/E4B သို့မဟုတ် Qwen3 4B မော်ဒယ်ကို ချိတ်ဆက်ပြီး NOT မေးခွန်းများ၊ သွယ်ဝိုက်မေးခွန်းများနှင့် တွက်စာများကို လုံးဝနီးပါး မှန်ကန်အောင် ဖြေရှင်းရန် ပြင်ဆင်ထားပါသည်။",
                    fontSize = 13.sp,
                    color = Color(0xFFCBD5E1),
                    lineHeight = 19.sp
                )
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Database ရှင်းလင်းခြင်း", fontWeight = FontWeight.Bold, color = Color(0xFFF87171))
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { pdfDb.clearSubject("All") }
                            info = "သိမ်းဆည်းထားသော PDF: 0 ဖိုင် (0 စာမျက်နှာ)"
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("🗑 Database အားလုံး ဖျက်မည်", color = Color(0xFFF87171))
                }
            }
        }
    }
}

private fun getDisplayFileName(context: Context, uri: Uri): String {
    var result: String? = null
    if (uri.scheme == "content") {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) result = cursor.getString(idx)
            }
        }
    }
    return result ?: "document_${System.currentTimeMillis()}.pdf"
}
