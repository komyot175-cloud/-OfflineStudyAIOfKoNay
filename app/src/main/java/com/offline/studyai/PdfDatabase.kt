package com.offline.studyai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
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

    fun fileExists(fileName: String): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM pdf_files WHERE file_name = ? LIMIT 1",
            arrayOf(fileName)
        ).use { return it.moveToFirst() }
    }

    fun totalPages(subject: String = "All"): Int {
        val db = readableDatabase
        val cursor = if (subject == "All") {
            db.rawQuery("SELECT COUNT(*) FROM pdf_pages", null)
        } else {
            db.rawQuery("SELECT COUNT(*) FROM pdf_pages WHERE subject = ?", arrayOf(subject))
        }
        cursor.use { return if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    fun indexPdf(uri: Uri, subject: String, fileName: String): Int {
        if (fileExists(fileName)) return -1
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open PDF file")
        return inputStream.use { stream -> indexStream(stream, subject, fileName) }
    }

    private fun indexStream(inputStream: InputStream, subject: String, fileName: String): Int {
        var indexedPages = 0
        val document = PDDocument.load(inputStream, MemoryUsageSetting.setupTempFileOnly())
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

    fun deleteZeroPageFiles(): Int {
        val db = writableDatabase
        return db.delete("pdf_files", "page_count = 0", null)
    }

    fun clearSubject(subject: String) {
        val db = writableDatabase
        if (subject == "All") {
            db.delete("pdf_files", null, null)
            db.delete("pdf_pages", null, null)
        } else {
            db.delete("pdf_files", "subject = ?", arrayOf(subject))
            db.delete("pdf_pages", "subject = ?", arrayOf(subject))
        }
    }

    private val stopWords = setOf(
        "the", "and", "for", "are", "but", "not", "you", "all", "can", "was",
        "that", "with", "from", "this", "what", "which", "when", "where", "how",
        "does", "will", "have", "has", "been", "into", "than", "then", "they",
        "following", "considered", "above", "below", "none", "true", "false"
    )

    private fun extractKeywords(text: String): List<String> {
        return Regex("[a-z0-9\\u1000-\\u109F]+")
            .findAll(text.lowercase(Locale.ROOT))
            .map { it.value }
            .filter { it.length >= 2 && it !in stopWords }
            .distinct()
            .toList()
    }

    fun search(subject: String, query: String, limit: Int = 5): List<SearchHit> {
        val keywords = extractKeywords(query)
        if (keywords.isEmpty()) return emptyList()

        val db = readableDatabase
        val cursor = if (subject == "All") {
            db.rawQuery("SELECT file_name, subject, page_num, content FROM pdf_pages", null)
        } else {
            db.rawQuery("SELECT file_name, subject, page_num, content FROM pdf_pages WHERE subject = ?", arrayOf(subject))
        }

        val hits = mutableListOf<SearchHit>()
        cursor.use { c ->
            while (c.moveToNext()) {
                val fileName = c.getString(0)
                val rowSubject = c.getString(1)
                val pageNum = c.getInt(2)
                val content = c.getString(3)
                val lower = content.lowercase(Locale.ROOT)

                var score = 0
                var firstIdx = -1
                for (kw in keywords) {
                    val idx = lower.indexOf(kw)
                    if (idx >= 0) {
                        score += if (kw.length >= 5) 3 else 2
                        if (firstIdx < 0) firstIdx = idx
                    }
                }
                if (score > 0) {
                    val start = (firstIdx - 80).coerceAtLeast(0)
                    val end = (firstIdx + 180).coerceAtMost(content.length)
                    val snippet = (if (start > 0) "..." else "") +
                        content.substring(start, end).trim() +
                        (if (end < content.length) "..." else "")
                    hits.add(SearchHit(fileName, rowSubject, pageNum, score, snippet))
                }
            }
        }
        return hits.sortedByDescending { it.score }.take(limit)
    }

    fun parseMcqs(rawInput: String): List<ParsedMcq> {
        val text = rawInput.trim()
        if (text.isEmpty()) return emptyList()

        // Match 1., 1), Q1., Q1:, Question 1. etc
       
    
       
    
        val qStartRegex = Regex("(?:^|\\n|(?<=[.?!])\\s+)(?:Question\\s+|Q\\s*)?(\\d{1,3})\\s*[.):\\-]\\s+(?=[A-Z\"'._\\u1000-\\u109F])")
        val matches = qStartRegex.findAll(text).toList()

        if (matches.isEmpty()) {
            return listOf(parseSingleBlock("1", text))
        }

        val parsed = mutableListOf<ParsedMcq>()
        for (i in matches.indices) {
            val number = matches[i].groupValues[1]
            val start = matches[i].range.last + 1
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else text.length
            val block = text.substring(start, end).trim()
            if (block.isNotEmpty()) {
                parsed.add(parseSingleBlock(number, block))
            }
        }
        return parsed
    }

    private fun parseSingleBlock(number: String, block: String): ParsedMcq {
        // Split inline or multi-line options: A. ... B. ... C. ... D. ...
        val optRegex = Regex("(?<=^|[\\s\\n])([A-Da-d])\\s*[.):]\\s*")
        val optMatches = optRegex.findAll(block).toList()

        if (optMatches.isEmpty()) {
            return ParsedMcq(number, block.replace(Regex("\\s+"), " ").trim(), emptyMap())
        }

        val questionPart = block.substring(0, optMatches.first().range.first)
            .replace(Regex("\\s+"), " ").trim()
        val options = linkedMapOf<String, String>()
        for (i in optMatches.indices) {
            val letter = optMatches[i].groupValues[1].uppercase(Locale.ROOT)
            val valStart = optMatches[i].range.last + 1
            val valEnd = if (i + 1 < optMatches.size) optMatches[i + 1].range.first else block.length
            val optText = block.substring(valStart, valEnd).replace(Regex("\\s+"), " ").trim()
            if (optText.isNotEmpty() && letter !in options) {
                options[letter] = optText
            }
        }
        return ParsedMcq(number, questionPart, options)
    }

    fun solveMcqBatch(subject: String, rawInput: String): List<SolvedMcqResult> {
        val mcqs = parseMcqs(rawInput)
        return mcqs.map { mcq -> solveSingleMcq(subject, mcq) }
    }

    private fun solveSingleMcq(subject: String, mcq: ParsedMcq): SolvedMcqResult {
        val hits = search(subject, mcq.questionText, limit = 5)
        if (hits.isEmpty()) {
            return SolvedMcqResult(
                number = mcq.number,
                questionPreview = mcq.questionText.take(100),
                chosenLetter = "?",
                chosenText = "PDF ထဲမှာ တိုက်ရိုက်မတွေ့ပါ",
                confidencePercent = 0,
                explanation = "Offline AI မော်ဒယ် (v3.1) ချိတ်ဆက်ပြီးပါက တွက်ချက်ဖြေပေးပါမည်။",
                sourceInfo = "Not found in PDF"
            )
        }

        val isNegation = Regex("\\b(not|except|false|incorrect|least)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(mcq.questionText)
        val combinedText = hits.joinToString(" ") { it.snippet.lowercase(Locale.ROOT) }
        val topHit = hits.first()

        if (mcq.options.isEmpty()) {
            return SolvedMcqResult(
                number = mcq.number,
                questionPreview = mcq.questionText.take(100),
                chosenLetter = "✓",
                chosenText = "PDF အထောက်အထား တွေ့ရှိ",
                confidencePercent = (topHit.score * 6).coerceIn(30, 95),
                explanation = topHit.snippet,
                sourceInfo = "[PDF] ${topHit.subject} • ${topHit.fileName} (p.${topHit.page})"
            )
        }

        // Score each option against retrieved PDF evidence
        val scores = mcq.options.mapValues { (_, optText) ->
            val optLower = optText.lowercase(Locale.ROOT)
            val optKeywords = extractKeywords(optText)
            var s = 0
            if (optLower.length >= 3 && combinedText.contains(optLower)) s += 10
            for (kw in optKeywords) {
                if (combinedText.contains(kw)) s += 3
            }
            s
        }

        val chosenEntry = if (isNegation) {
            // For "NOT / EXCEPT" questions, pick the option LEAST mentioned in the matching textbook passage
            scores.entries.minByOrNull { it.value }!!
        } else {
            scores.entries.maxByOrNull { it.value }!!
        }

        val bestLetter = chosenEntry.key
        val bestText = mcq.options[bestLetter] ?: ""
        val maxOptScore = scores.values.maxOrNull() ?: 0
        val confidence = when {
            isNegation && maxOptScore > 0 -> (60 + topHit.score * 2).coerceIn(50, 88)
            chosenEntry.value == 0 -> 25
            else -> ((chosenEntry.value * 6) + (topHit.score * 2)).coerceIn(35, 96)
        }

        val note = if (isNegation) " [NOT မေးခွန်း]" else ""
        return SolvedMcqResult(
            number = mcq.number,
            questionPreview = mcq.questionText.take(100),
            chosenLetter = bestLetter,
            chosenText = bestText,
            confidencePercent = confidence,
            explanation = topHit.snippet + note,
            sourceInfo = "[PDF] ${topHit.subject} • ${topHit.fileName} (p.${topHit.page})"
        )
    }
}
