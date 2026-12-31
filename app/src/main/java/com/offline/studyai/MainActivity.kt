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

    val subjects = listOf("Chemistry", "Math", "Physics", "Biology", "English", "All")
    var selectedSubject by remember { mutableStateOf("Chemistry") }
    var query by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf("Ready — PDF ထည့်ပြီး မေးခွန်းရှာနိုင်ပါပြီ") }
    var isBusy by remember { mutableStateOf(false) }

    var files by remember { mutableStateOf(emptyList<PdfFileSummary>()) }
    var results by remember { mutableStateOf(emptyList<SearchHit>()) }

    fun refreshFiles() {
        scope.launch {
            files = withContext(Dispatchers.IO) { pdfDb.listFiles(selectedSubject) }
        }
    }

    LaunchedEffect(selectedSubject) {
        refreshFiles()
    }

    val pdfPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val targetSubject = if (selectedSubject == "All") "Chemistry" else selectedSubject
        scope.launch {
            isBusy = true
            var totalPages = 0
            var count = 0
            for (uri in uris) {
                val fileName = getDisplayFileName(context, uri)
                statusMessage = "Indexing $fileName ($targetSubject)..."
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
            statusMessage = "✅ $targetSubject ထဲ PDF $count ဖိုင် (စာမျက်နှာ $totalPages) ထည့်ပြီးပါပြီ"
            isBusy = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Text(
            text = "OfflineStudyAI v1.0",
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = "100% Offline Multi-Subject PDF Verifier",
            fontSize = 13.sp,
            color = Color(0xFF94A3B8)
        )

        Spacer(modifier = Modifier.height(12.dp))

        // Subject selector chips
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(subjects) { subject ->
                FilterChip(
                    selected = selectedSubject == subject,
                    onClick = { selectedSubject = subject },
                    label = { Text(subject) }
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Import PDF button + status
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { pdfPicker.launch(arrayOf("application/pdf")) },
                enabled = !isBusy,
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    if (selectedSubject == "All") "📄 PDF ထည့် (Chemistry)"
                    else "📄 PDF ထည့် ($selectedSubject)"
                )
            }
        }

        if (isBusy) {
            Spacer(modifier = Modifier.height(8.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(text = statusMessage, fontSize = 12.sp, color = Color(0xFFCBD5E1))

        Spacer(modifier = Modifier.height(12.dp))

        // Query / MCQ box
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("မေးခွန်း / MCQ ရိုက်ထည့်ပါ (English or Myanmar)") },
            placeholder = { Text("ဥပမာ: What is the molarity of H2SO4...") },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 90.dp, max = 140.dp),
            shape = RoundedCornerShape(12.dp)
        )

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = {
                if (query.isBlank()) {
                    statusMessage = "မေးခွန်းစာသား အရင်ရိုက်ထည့်ပါ"
                    return@Button
                }
                scope.launch {
                    isBusy = true
                    statusMessage = "PDF တွေထဲ ရှာနေပါတယ်..."
                    val found = withContext(Dispatchers.IO) {
                        pdfDb.search(selectedSubject, query, limit = 8)
                    }
                    results = found
                    statusMessage = if (found.isEmpty()) {
                        "PDF ထဲမှာ တိုက်ရိုက်မတွေ့ပါ (v3 မှာ Offline AI က ဖြေပေးပါမည်)"
                    } else {
                        "✅ PDF ထဲမှာ အကိုက်ညီဆုံး ရလဒ် ${found.size} ခု တွေ့ပါတယ်"
                    }
                    isBusy = false
                }
            },
            enabled = !isBusy,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)
        ) {
            Text("🔍 PDF နဲ့ တိုက်စစ်မည်", fontWeight = FontWeight.Bold)
        }

        Spacer(modifier = Modifier.height(12.dp))

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (results.isNotEmpty()) {
                item {
                    Text(
                        "ရှာဖွေမှု ရလဒ်များ",
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                items(results) { hit ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = "[PDF] ${hit.subject} • ${hit.fileName} (p.${hit.page})",
                                color = MaterialTheme.colorScheme.primary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(text = hit.snippet, fontSize = 14.sp, lineHeight = 20.sp)
                        }
                    }
                }
            }

            if (files.isNotEmpty()) {
                item {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "ထည့်ထားပြီးသော PDF များ (${files.size})",
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF94A3B8)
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
