package com.offline.studyai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.InputStream
import java.util.Locale

data class SearchHit(
    val fileName: String,
    val subject: String,
    val page: Int,
    val score: Int,
    val snippet: String
)

data class PdfFileSummary(
    val fileName: String,
    val subject: String,
    val pageCount: Int
)

data class ParsedMcq(
    val number: String,
    val questionText: String,
    val options: Map<String, String>
)

data class SolvedMcqResult(
    val number: String,
    val questionPreview: String,
    val chosenLetter: String,
    val chosenText: String,
    val confidencePercent: Int,
    val explanation: String,
    val sourceInfo: String
)

class PdfDatabase(private val context: Context) :
    SQLiteOpenHelper(context, "offline_study_kb.db", null, 1) {

    init {
        PDFBoxResourceLoader.init(context.applicationContext)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE pdf_files (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                subject TEXT NOT NULL,
                file_name TEXT NOT NULL,
                page_count INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE pdf_pages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                subject TEXT NOT NULL,
                file_name TEXT NOT NULL,
                page_num INTEGER NOT NULL,
                content TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_pages_subject ON pdf_pages(subject)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS pdf_files")
        db.execSQL("DROP TABLE IF EXISTS pdf_pages")
        onCreate(db)
    }

    fun preloadAssetsPdfs(): Int {
        var loadedCount = 0
        try {
            val assetFiles = context.assets.list("")?.filter { it.lowercase(Locale.ROOT).endsWith(".pdf") } ?: emptyList()
            val existing = listFiles("All").map { it.fileName }.toSet()
            for (fileName in assetFiles) {
                if (fileName !in existing) {
                    val subject = detectSubjectFromName(fileName)
                    context.assets.open(fileName).use { stream ->
                        indexStream(stream, subject, fileName)
                        loadedCount++
                    }
                }
            }
        } catch (_: Exception) {
        }
        return loadedCount
    }

    private fun detectSubjectFromName(name: String): String {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            lower.contains("chem") -> "Chemistry"
            lower.contains("phys") -> "Physics"
            lower.contains("math") -> "Math"
            lower.contains("bio") -> "Biology"
            lower.contains("eng") -> "English"
            else -> "General"
        }
    }

    fun indexPdf(uri: Uri, subject: String, fileName: String): Int {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open PDF file")
        return inputStream.use { stream -> indexStream(stream, subject, fileName) }
    }

    private fun indexStream(inputStream: InputStream, subject: String, fileName: String): Int {
        var indexedPages = 0
        val document = PDDocument.load(inputStream)
        document.use { doc ->
            val totalPages = doc.numberOfPages
            val stripper = PDFTextStripper()
            val db = writableDatabase

            db.beginTransaction()
            try {
                db.delete("pdf_files", "file_name = ?", arrayOf(fileName))
                db.delete("pdf_pages", "file_name = ?", arrayOf(fileName))

                for (page in 1..totalPages) {
                    stripper.startPage = page
                    stripper.endPage = page
                    val rawText = stripper.getText(doc) ?: ""
                    val cleanText = rawText.replace(Regex("\\s+"), " ").trim()
                    if (cleanText.isNotEmpty()) {
                        val values = ContentValues().apply {
                            put("subject", subject)
                            put("file_name", fileName)
                            put("page_num", page)
                            put("content", cleanText)
                        }
                        db.insert("pdf_pages", null, values)
                        indexedPages++
                    }
                }

                val fileValues = ContentValues().apply {
                    put("subject", subject)
                    put("file_name", fileName)
                    put("page_count", indexedPages)
                }
                db.insert("pdf_files", null, fileValues)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return indexedPages
    }

    fun listFiles(subject: String): List<PdfFileSummary> {
        val db = readableDatabase
        val cursor = if (subject == "All") {
            db.rawQuery("SELECT file_name, subject, page_count FROM pdf_files ORDER BY subject, file_name", null)
        } else {
            db.rawQuery("SELECT file_name, subject, page_count FROM pdf_files WHERE subject = ? ORDER BY file_name", arrayOf(subject))
        }
        val results = mutableListOf<PdfFileSummary>()
        cursor.use { c ->
            while (c.moveToNext()) {
                results.add(PdfFileSummary(c.getString(0), c.getString(1), c.getInt(2)))
            }
        }
        return results
    }

    fun deleteFile(subject: String, fileName: String) {
        val db = writableDatabase
        db.delete("pdf_files", "subject = ? AND file_name = ?", arrayOf(subject, fileName))
        db.delete("pdf_pages", "subject = ? AND file_name = ?", arrayOf(subject, fileName))
    }

    fun solveBatchMcqs(subject: String, rawInput: String): List<SolvedMcqResult> {
        val mcqs = parseMcqs(rawInput)
        return mcqs.map { mcq -> solveSingleMcq(subject, mcq) }
    }

    private fun parseMcqs(rawInput: String): List<ParsedMcq> {
        val normalized = rawInput.replace("\r\n", "\n").trim()
        // Split by numbered question start like "1.", "2.", "10."
        val blocks = Regex("(?=^\\s*\\d{1,2}[.)]\\s+)", RegexOption.MULTILINE)
            .split(normalized)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val parsed = mutableListOf<ParsedMcq>()
        for ((index, block) in blocks.withIndex()) {
            val numMatch = Regex("^(\\d{1,2})[.)]\\s+").find(block)
            val number = numMatch?.groupValues?.get(1) ?: (index + 1).toString()
            val body = if (numMatch != null) block.substring(numMatch.range.last + 1).trim() else block

            val optMatches = Regex("(?:^|\\s)([A-D])[.)]\\s+").findAll(body).toList()
            val options = linkedMapOf<String, String>()
            val questionText = if (optMatches.isNotEmpty()) {
                body.substring(0, optMatches.first().range.first).trim()
            } else {
                body
            }

            for (i in optMatches.indices) {
                val letter = optMatches[i].groupValues[1]
                val start = optMatches[i].range.last + 1
                val end = if (i + 1 < optMatches.size) optMatches[i + 1].range.first else body.length
                val optText = body.substring(start, end).replace(Regex("\\s+"), " ").trim()
                if (optText.isNotEmpty()) {
                    options[letter] = optText
                }
            }

            parsed.add(ParsedMcq(number, questionText.replace(Regex("\\s+"), " "), options))
        }
        return parsed
    }

    private fun solveSingleMcq(subject: String, mcq: ParsedMcq): SolvedMcqResult {
        val queryKeywords = extractKeywords(mcq.questionText)
        val preview = if (mcq.questionText.length > 75) mcq.questionText.take(75) + "..." else mcq.questionText

        if (queryKeywords.isEmpty()) {
            return SolvedMcqResult(mcq.number, preview, "?", "ရှာမတွေ့ပါ", 0, "မေးခွန်းစာသား မပြည့်စုံပါ။", "No match")
        }

        val db = readableDatabase
        val cursor = if (subject == "All") {
            db.rawQuery("SELECT file_name, subject, page_num, content FROM pdf_pages", null)
        } else {
            db.rawQuery("SELECT file_name, subject, page_num, content FROM pdf_pages WHERE subject = ?", arrayOf(subject))
        }

        var bestWindow = ""
        var bestScore = -1
        var bestFile = ""
        var bestPage = 0
        var bestSubject = ""

        // Clean blank dots from question for phrase matching
        val cleanQuestionParts = mcq.questionText.lowercase(Locale.ROOT)
            .split(Regex("\\.{2,}|_{2,}"))
            .map { it.trim() }
            .filter { it.length >= 6 }

        cursor.use { c ->
            while (c.moveToNext()) {
                val fileName = c.getString(0)
                val rowSubject = c.getString(1)
                val pageNum = c.getInt(2)
                val content = c.getString(3)
                val lowerContent = content.lowercase(Locale.ROOT)

                // Find best anchor index
                var matchedCount = 0
                var firstIdx = -1
                for (kw in queryKeywords) {
                    val idx = lowerContent.indexOf(kw)
                    if (idx >= 0) {
                        matchedCount++
                        if (firstIdx < 0) firstIdx = idx
                    }
                }
                if (matchedCount == 0) continue

                var score = matchedCount * 3
                for (part in cleanQuestionParts) {
                    val pIdx = lowerContent.indexOf(part)
                    if (pIdx >= 0) {
                        score += 10
                        firstIdx = pIdx
                    }
                }

                if (score > bestScore) {
                    bestScore = score
                    bestFile = fileName
                    bestPage = pageNum
                    bestSubject = rowSubject
                    val start = (firstIdx - 120).coerceAtLeast(0)
                    val end = (firstIdx + 260).coerceAtMost(content.length)
                    bestWindow = content.substring(start, end).trim()
                }
            }
        }

        if (bestScore <= 0 || bestWindow.isEmpty()) {
            return SolvedMcqResult(
                number = mcq.number,
                questionPreview = preview,
                chosenLetter = "?",
                chosenText = "PDF ထဲ မတွေ့ပါ",
                confidencePercent = 0,
                explanation = "လက်ရှိ PDF Database ထဲမှာ ဒီမေးခွန်းနဲ့ ကိုက်ညီတဲ့ အချက်အလက် မတွေ့ပါ။",
                sourceInfo = "Not found in PDF"
            )
        }

        val lowerWindow = bestWindow.lowercase(Locale.ROOT)
        var bestLetter = "?"
        var bestOptText = ""
        var bestOptScore = -1
        var secondOptScore = 0

        if (mcq.options.isNotEmpty()) {
            for ((letter, optText) in mcq.options) {
                val lowerOpt = optText.lowercase(Locale.ROOT).trim()
                var oScore = 0

                // Direct option match near question text
                if (lowerOpt.length >= 2 && lowerWindow.contains(lowerOpt)) {
                    oScore += 12
                }
                // Word-by-word match
                val optWords = extractKeywords(optText)
                for (w in optWords) {
                    if (lowerWindow.contains(w)) oScore += 4
                }
                // Check if answer key pattern exists e.g. "Ans: A" or "Answer: A" or "(A)"
                if (Regex("(?:ans|answer)[:\\s]+$letter\\b", RegexOption.IGNORE_CASE).containsMatchIn(bestWindow)) {
                    oScore += 20
                }
                // Check fill-in-the-blank replacement match
                if (mcq.questionText.contains("...") || mcq.questionText.contains("___")) {
                    val filled = mcq.questionText.lowercase(Locale.ROOT)
                        .replace(Regex("\\.{2,}|_{2,}"), lowerOpt)
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    val shortFilled = filled.take(45)
                    if (shortFilled.length >= 10 && lowerWindow.contains(shortFilled)) {
                        oScore += 25
                    }
                }

                if (oScore > bestOptScore) {
                    secondOptScore = bestOptScore.coerceAtLeast(0)
                    bestOptScore = oScore
                    bestLetter = letter
                    bestOptText = optText
                } else if (oScore > secondOptScore) {
                    secondOptScore = oScore
                }
            }
        }

        // Confidence percentage calculation
        val rawConfidence = if (mcq.options.isEmpty()) {
            (bestScore * 6).coerceIn(50, 95)
        } else {
            val base = when {
                bestOptScore >= 20 -> 92
                bestOptScore >= 12 -> 84
                bestOptScore >= 6 -> 68
                bestOptScore > 0 -> 52
                else -> 30
            }
            val marginBonus = ((bestOptScore - secondOptScore).coerceIn(0, 12) / 2)
            (base + marginBonus).coerceIn(30, 98)
        }

        val cleanSnippet = if (bestWindow.length > 160) bestWindow.take(160) + "..." else bestWindow

        return SolvedMcqResult(
            number = mcq.number,
            questionPreview = preview,
            chosenLetter = bestLetter,
            chosenText = if (bestOptText.isNotEmpty()) bestOptText else "အပိုဒ်တိုက်စစ်ရလဒ်",
            confidencePercent = rawConfidence,
            explanation = cleanSnippet,
            sourceInfo = "$bestSubject • $bestFile (p.$bestPage)"
        )
    }

    private fun extractKeywords(text: String): List<String> {
        val stopWords = setOf(
            "the", "and", "for", "are", "but", "not", "you", "all", "can", "was",
            "that", "with", "from", "this", "what", "which", "when", "where", "how",
            "does", "will", "have", "has", "been", "into", "than", "then", "they",
            "its", "their", "true", "false", "following", "statement"
        )
        return Regex("[a-z0-9\\u1000-\\u109F]+")
            .findAll(text.lowercase(Locale.ROOT))
            .map { it.value }
            .filter { it.length >= 2 && it !in stopWords }
            .distinct()
            .toList()
    }
}
