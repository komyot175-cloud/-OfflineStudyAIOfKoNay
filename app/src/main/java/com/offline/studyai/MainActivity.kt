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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var pdfDb: PdfDatabase

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pdfDb = PdfDatabase(this)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF4F9CF9),
                    secondary = Color(0xFF22C55E),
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
                    StudyAiScreen(pdfDb)
                }
            }
        }
    }
}

@Composable
fun StudyAiScreen(pdfDb: PdfDatabase) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val subjects = listOf("All", "Chemistry", "Math", "Physics", "Biology", "English")
    var selectedSubject by remember { mutableStateOf("All") }
    var query by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf("Ready — မေးခွန်း ၁၀ ပုဒ်အထိ တစ်ခါတည်း ထည့်စစ်နိုင်ပါပြီ") }
    var isBusy by remember { mutableStateOf(false) }

    var files by remember { mutableStateOf(emptyList<PdfFileSummary>()) }
    var solvedResults by remember { mutableStateOf(emptyList<SolvedMcqResult>()) }

    fun refreshFiles() {
        scope.launch {
            files = withContext(Dispatchers.IO) { pdfDb.listFiles(selectedSubject) }
        }
    }

    // Load any pre-bundled PDFs inside app assets once
    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) { pdfDb.preloadAssetsPdfs() }
        if (loaded > 0) {
            statusMessage = "✅ App ထဲ အသေပါ PDF $loaded ဖိုင် အလိုအလျောက် ထည့်ပြီးပါပြီ"
        }
        refreshFiles()
    }

    LaunchedEffect(selectedSubject) {
        refreshFiles()
    }

    val pdfPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val targetSubject = if (selectedSubject == "All") "General" else selectedSubject
        scope.launch {
            isBusy = true
            var totalPages = 0
            var count = 0
            for (uri in uris) {
                val fileName = getDisplayFileName(context, uri)
                statusMessage = "Database ထဲ အသေသိမ်းနေပါတယ်: $fileName..."
                try {
                    val pages = withContext(Dispatchers.IO) {
                        pdfDb.indexPdf(uri, targetSubject, fileName)
                    }
                    totalPages += pages
                    count++
                } catch (e: Exception) {
                    statusMessage = "Error reading $fileName: ${e.message}"
                }
            }
            refreshFiles()
            statusMessage = "✅ PDF $count ဖိုင် (စာမျက်နှာ $totalPages) Database ထဲ အသေသိမ်းပြီးပါပြီ"
            isBusy = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Text(
            text = "OfflineStudyAI v2.0",
            fontSize = 23.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = "Batch 10-MCQ Answer Key + Confidence % + Explanation",
            fontSize = 12.sp,
            color = Color(0xFF94A3B8)
        )

        Spacer(modifier = Modifier.height(10.dp))

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(subjects) { subject ->
                FilterChip(
                    selected = selectedSubject == subject,
                    onClick = { selectedSubject = subject },
                    label = { Text(subject) }
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = { pdfPicker.launch(arrayOf("application/pdf")) },
            enabled = !isBusy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("📄 PDF ထပ်ထည့်မည် (Database ထဲ အသေသိမ်း)")
        }

        if (isBusy) {
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(text = statusMessage, fontSize = 12.sp, color = Color(0xFFCBD5E1))

        Spacer(modifier = Modifier.height(10.dp))

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("MCQ မေးခွန်း ၁၀ ပုဒ်အထိ တစ်ခါတည်း ထည့်ပါ") },
            placeholder = { Text("1. ...\nA. ... B. ... C. ... D. ...\n2. ...") },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 120.dp, max = 180.dp),
            shape = RoundedCornerShape(12.dp)
        )

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = {
                if (query.isBlank()) {
                    statusMessage = "မေးခွန်းစာသား အရင်ထည့်ပါ"
                    return@Button
                }
                scope.launch {
                    isBusy = true
                    statusMessage = "PDF Database နဲ့ တစ်ပုဒ်ချင်း တိုက်စစ်နေပါတယ်..."
                    val solved = withContext(Dispatchers.IO) {
                        pdfDb.solveBatchMcqs(selectedSubject, query)
                    }
                    solvedResults = solved
                    statusMessage = "✅ မေးခွန်း ${solved.size} ပုဒ်လုံး တိုက်စစ်ပြီးပါပြီ"
                    isBusy = false
                }
            },
            enabled = !isBusy,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
        ) {
            Text("⚡ အဖြေမှန် + မှန်နိုင်ခြေ % ထုတ်မည်", fontWeight = FontWeight.Bold)
        }

        Spacer(modifier = Modifier.height(10.dp))

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (solvedResults.isNotEmpty()) {
                item {
                    Text(
                        "အဖြေမှန် စာရင်း (${solvedResults.size} ပုဒ်)",
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.secondary,
                        fontSize = 15.sp
                    )
                }
                items(solvedResults) { item ->
                    val confColor = when {
                        item.confidencePercent >= 80 -> Color(0xFF22C55E)
                        item.confidencePercent >= 55 -> Color(0xFFF59E0B)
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
                                    text = "${item.number}. အဖြေမှန်: ${item.chosenLetter}. ${item.chosenText}",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "${item.confidencePercent}%",
                                    color = confColor,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "ရှင်းပြချက်: ${item.explanation}",
                                color = Color(0xFFCBD5E1),
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = "[PDF] ${item.sourceInfo}",
                                color = MaterialTheme.colorScheme.primary,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }

            if (files.isNotEmpty()) {
                item {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "Database ထဲ အသေသိမ်းထားသော PDF များ (${files.size})",
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF94A3B8),
                        fontSize = 13.sp
                    )
                }
                items(files) { file ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF1E293B), RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(file.fileName, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            Text(
                                "${file.subject} • ${file.pageCount} pages",
                                fontSize = 11.sp,
                                color = Color(0xFF94A3B8)
                            )
                        }
                        TextButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    pdfDb.deleteFile(file.subject, file.fileName)
                                }
                                refreshFiles()
                            }
                        }) {
                            Text("✕", color = Color(0xFFF87171))
                        }
                    }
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
