package com.offline.studyai

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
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

    fun indexPdf(uri: Uri, subject: String, fileName: String): Int {
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open PDF file")

        var indexedPages = 0
        inputStream.use { stream ->
            val document = PDDocument.load(stream)
            document.use { doc ->
                val totalPages = doc.numberOfPages
                val stripper = PDFTextStripper()
                val db = writableDatabase

                db.beginTransaction()
                try {
                    // Replace existing entry with same file name in this subject
                    db.delete(
                        "pdf_files",
                        "subject = ? AND file_name = ?",
                        arrayOf(subject, fileName)
                    )
                    db.delete(
                        "pdf_pages",
                        "subject = ? AND file_name = ?",
                        arrayOf(subject, fileName)
                    )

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
        }
        return indexedPages
    }

    fun listFiles(subject: String): List<PdfFileSummary> {
        val db = readableDatabase
        val cursor = if (subject == "All") {
            db.rawQuery(
                "SELECT file_name, subject, page_count FROM pdf_files ORDER BY subject, file_name",
                null
            )
        } else {
            db.rawQuery(
                "SELECT file_name, subject, page_count FROM pdf_files WHERE subject = ? ORDER BY file_name",
                arrayOf(subject)
            )
        }
        val results = mutableListOf<PdfFileSummary>()
        cursor.use { c ->
            while (c.moveToNext()) {
                results.add(
                    PdfFileSummary(
                        fileName = c.getString(0),
                        subject = c.getString(1),
                        pageCount = c.getInt(2)
                    )
                )
            }
        }
        return results
    }

    fun deleteFile(subject: String, fileName: String) {
        val db = writableDatabase
        db.delete("pdf_files", "subject = ? AND file_name = ?", arrayOf(subject, fileName))
        db.delete("pdf_pages", "subject = ? AND file_name = ?", arrayOf(subject, fileName))
    }

    fun search(subject: String, query: String, limit: Int = 5): List<SearchHit> {
        val stopWords = setOf(
            "the", "and", "for", "are", "but", "not", "you", "all", "can", "was",
            "that", "with", "from", "this", "what", "which", "when", "where", "how",
            "does", "will", "have", "has", "been", "into", "than", "then", "they"
        )
        val normalizedQuery = query.lowercase(Locale.ROOT).trim()
        val keywords = Regex("[a-z0-9\\u1000-\\u109F]+")
            .findAll(normalizedQuery)
            .map { it.value }
            .filter { it.length >= 2 && it !in stopWords }
            .distinct()
            .toList()

        if (keywords.isEmpty()) return emptyList()

        val db = readableDatabase
        val cursor = if (subject == "All") {
            db.rawQuery("SELECT file_name, subject, page_num, content FROM pdf_pages", null)
        } else {
            db.rawQuery(
                "SELECT file_name, subject, page_num, content FROM pdf_pages WHERE subject = ?",
                arrayOf(subject)
            )
        }

        val hits = mutableListOf<SearchHit>()
        cursor.use { c ->
            while (c.moveToNext()) {
                val fileName = c.getString(0)
                val rowSubject = c.getString(1)
                val pageNum = c.getInt(2)
                val content = c.getString(3)
                val lowerContent = content.lowercase(Locale.ROOT)

                var score = 0
                var firstMatchIdx = -1

                for (kw in keywords) {
                    val idx = lowerContent.indexOf(kw)
                    if (idx >= 0) {
                        score += 2
                        if (firstMatchIdx < 0) firstMatchIdx = idx
                    }
                }
                if (normalizedQuery.length >= 5 && lowerContent.contains(normalizedQuery)) {
                    score += 6
                    val exactIdx = lowerContent.indexOf(normalizedQuery)
                    if (exactIdx >= 0) firstMatchIdx = exactIdx
                }

                if (score > 0) {
                    val start = (firstMatchIdx - 90).coerceAtLeast(0)
                    val end = (firstMatchIdx + 170).coerceAtMost(content.length)
                    val prefix = if (start > 0) "..." else ""
                    val suffix = if (end < content.length) "..." else ""
                    val snippet = prefix + content.substring(start, end).trim() + suffix
                    hits.add(SearchHit(fileName, rowSubject, pageNum, score, snippet))
                }
            }
        }
        return hits.sortedByDescending { it.score }.take(limit)
    }
}
