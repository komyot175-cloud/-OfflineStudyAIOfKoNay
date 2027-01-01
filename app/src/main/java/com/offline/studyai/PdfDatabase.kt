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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class PdfFileEntry(
    val id: Long,
    val subject: String,
    val fileName: String,
    val pageCount: Int
)

data class SearchHit(
    val subject: String,
    val fileName: String,
    val pageNumber: Int,
    val snippet: String,
    val score: Int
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
    val sourceInfo: String,
    val isAiVerified: Boolean = false
)

class PdfDatabase(private val context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    init {
        PDFBoxResourceLoader.init(context.applicationContext)
        copyPrebuiltDbIfExists()
    }

    /**
     * Automatically loads a baked-in assets/offline_study_kb.db on first launch
     * so pre-built PDF knowledge is permanently embedded inside the app.
     */
    private fun copyPrebuiltDbIfExists() {
        try {
            val dbFile = context.getDatabasePath(DB_NAME)
            val assetList = context.assets.list("") ?: emptyArray()
            if (!assetList.contains(DB_NAME)) return
            if (dbFile.exists() && dbFile.length() > 16_384L) return
            dbFile.parentFile?.mkdirs()
            context.assets.open(DB_NAME).use { input ->
                FileOutputStream(dbFile).use { output ->
                    input.copyTo(output)
                }
            }
        } catch (_: Exception) {
            // Fall back to empty database if no asset DB is bundled
        }
    }

    fun exportDatabaseToUri(destUri: Uri): Boolean {
        return try {
            close()
            val dbFile = context.getDatabasePath(DB_NAME)
            if (!dbFile.exists()) return false
            context.contentResolver.openOutputStream(destUri)?.use { out ->
                FileInputStream(dbFile).use { input ->
                    input.copyTo(out)
                }
            } ?: return false
            true
        } catch (_: Exception) {
            false
        }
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
                file_id INTEGER NOT NULL,
                subject TEXT NOT NULL,
                file_name TEXT NOT NULL,
                page_number INTEGER NOT NULL,
                content TEXT NOT NULL,
                FOREIGN KEY(file_id) REFERENCES pdf_files(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_pages_subject ON pdf_pages(subject)")
        db.execSQL("CREATE INDEX idx_pages_file ON pdf_pages(file_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS pdf_pages")
        db.execSQL("DROP TABLE IF EXISTS pdf_files")
        onCreate(db)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    fun fileExists(fileName: String): Boolean {
        val c = readableDatabase.rawQuery(
            "SELECT 1 FROM pdf_files WHERE file_name = ? LIMIT 1",
            arrayOf(fileName)
        )
        c.use { return it.moveToFirst() }
    }

    fun fileCount(): Int {
        val c = readableDatabase.rawQuery("SELECT COUNT(*) FROM pdf_files", null)
        c.use { return if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    fun totalPages(): Int {
        val c = readableDatabase.rawQuery("SELECT COALESCE(SUM(page_count), 0) FROM pdf_files", null)
        c.use { return if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    fun listFiles(): List<PdfFileEntry> {
        val list = mutableListOf<PdfFileEntry>()
        val c = readableDatabase.rawQuery(
            "SELECT id, subject, file_name, page_count FROM pdf_files ORDER BY subject, file_name",
            null
        )
        c.use {
            while (it.moveToNext()) {
                list.add(
                    PdfFileEntry(
                        id = it.getLong(0),
                        subject = it.getString(1),
                        fileName = it.getString(2),
                        pageCount = it.getInt(3)
                    )
                )
            }
        }
        return list
    }

    fun importPdf(
        uri: Uri,
        subject: String,
        fileName: String,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): Int {
        if (fileExists(fileName)) return -1
        val tempFile = File(context.cacheDir, "import_temp.pdf")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output -> input.copyTo(output) }
            } ?: return 0

            val doc = PDDocument.load(tempFile, MemoryUsageSetting.setupTempFileOnly())
            val pageCount = doc.numberOfPages
            val stripper = PDFTextStripper()

            val db = writableDatabase
            db.beginTransaction()
            var textPages = 0
            try {
                val fileValues = ContentValues().apply {
                    put("subject", subject)
                    put("file_name", fileName)
                    put("page_count", 0)
                }
                val fileId = db.insert("pdf_files", null, fileValues)

                for (p in 1..pageCount) {
                    stripper.startPage = p
                    stripper.endPage = p
                    val raw = cleanExtractedText(stripper.getText(doc) ?: "")
                    if (raw.length >= 20) {
                        val pageValues = ContentValues().apply {
                            put("file_id", fileId)
                            put("subject", subject)
                            put("file_name", fileName)
                            put("page_number", p)
                            put("content", raw)
                        }
                        db.insert("pdf_pages", null, pageValues)
                        textPages++
                    }
                    if (p % 5 == 0 || p == pageCount) onProgress(p, pageCount)
                }

                val update = ContentValues().apply { put("page_count", textPages) }
                db.update("pdf_files", update, "id = ?", arrayOf(fileId.toString()))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
                doc.close()
            }
            return textPages
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    private fun cleanExtractedText(raw: String): String {
        return raw
            .replace(Regex("N\\s*U\\s*G\\s*M\\s*O\\s*E", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun deleteFile(fileId: Long) {
        writableDatabase.delete("pdf_files", "id = ?", arrayOf(fileId.toString()))
    }

    fun deleteZeroPageFiles(): Int {
        return writableDatabase.delete("pdf_files", "page_count = 0", null)
    }

    fun clearAll() {
        val db = writableDatabase
        db.delete("pdf_pages", null, null)
        db.delete("pdf_files", null, null)
    }

    fun extractKeywords(text: String): List<String> {
        val stopWords = setOf(
            "the", "and", "for", "that", "this", "with", "from", "are", "was", "were",
            "which", "what", "when", "where", "who", "how", "why", "following", "statement",
            "statements", "true", "false", "correct", "incorrect", "not", "except", "most",
            "least", "only", "all", "none", "above", "below", "both", "each", "than", "then",
            "have", "has", "had", "does", "did", "can", "will", "would", "should", "could",
            "into", "onto", "about", "there", "their", "them", "they", "you", "your", "our",
            "its", "one", "two", "three", "given", "called", "known", "used", "using"
        )
        return Regex("[a-zA-Z0-9]{3,}|[\\u1000-\\u109F]{2,}")
            .findAll(text.lowercase())
            .map { it.value }
            .filter { it !in stopWords }
            .distinct()
            .toList()
    }

    /**
     * Weighted passage search that penalizes bare question-list pages and
     * prioritizes pages containing actual explanations, definitions, or answer keys.
     */
    fun search(query: String, subject: String = "All", limit: Int = 3): List<SearchHit> {
        val keywords = extractKeywords(query)
        if (keywords.isEmpty()) return emptyList()

        val sql = if (subject == "All") {
            "SELECT subject, file_name, page_number, content FROM pdf_pages"
        } else {
            "SELECT subject, file_name, page_number, content FROM pdf_pages WHERE subject = ?"
        }
        val args = if (subject == "All") null else arrayOf(subject)

        // Build bigrams for exact-phrase matching bonus
        val qTokens = query.lowercase().split(Regex("\\s+")).filter { it.length >= 3 }
        val bigrams = qTokens.zipWithNext { a, b -> "$a $b" }.distinct().take(12)

        val candidates = mutableListOf<SearchHit>()
        val c = readableDatabase.rawQuery(sql, args)
        c.use {
            while (it.moveToNext()) {
                val subj = it.getString(0)
                val fName = it.getString(1)
                val page = it.getInt(2)
                val content = it.getString(3)
                val lower = content.lowercase()

                var score = 0
                var matchedCount = 0
                for (kw in keywords) {
                    if (lower.contains(kw)) {
                        matchedCount++
                        score += when {
                            kw.length >= 8 -> 5
                            kw.length >= 5 -> 3
                            else -> 2
                        }
                    }
                }
                if (matchedCount == 0) continue

                // Phrase bonus
                for (bg in bigrams) {
                    if (lower.contains(bg)) score += 6
                }

                // Prefer real explanation / answer-key pages over bare exercise lists
                val hasAnswerCue = lower.contains("answer") || lower.contains("ans:") ||
                    lower.contains("ans.") || lower.contains("solution") ||
                    lower.contains("therefore") || lower.contains("because") ||
                    lower.contains("is defined as")
                if (hasAnswerCue) score += 5

                val isSolutionFile = fName.lowercase().contains("solution") ||
                    fName.lowercase().contains("answer") ||
                    fName.contains("အဖြေ")
                if (isSolutionFile) score += 4

                // Extract tightest snippet around first matching keyword
                val firstIdx = keywords.mapNotNull { kw ->
                    val i = lower.indexOf(kw)
                    if (i >= 0) i else null
                }.minOrNull() ?: 0
                val start = (firstIdx - 120).coerceAtLeast(0)
                val end = (firstIdx + 280).coerceAtMost(content.length)
                val prefix = if (start > 0) "..." else ""
                val suffix = if (end < content.length) "..." else ""
                val snippet = prefix + content.substring(start, end).trim() + suffix

                candidates.add(SearchHit(subj, fName, page, snippet, score))
            }
        }
        return candidates.sortedByDescending { it.score }.take(limit)
    }

    /**
     * Splits 1 to 100+ MCQs even when inline with NO period and NO newline
     * (e.g. "D. digestive enzyme 5. RNA is..." or "D. mv2r/g 3. A road is...").
     */
    fun parseMcqs(rawInput: String): List<ParsedMcq> {
        val text = rawInput.replace("\r\n", "\n").trim()
        if (text.isEmpty()) return emptyList()

        // Step 1: Insert newline before inline question numbers after option markers or punctuation
        val normalized = text
            .replace(Regex("(?<=\\S)\\s+(?=(?:Q(?:uestion)?\\s*)?\\d{1,3}\\s*[.):]\\s+[A-Z\"'(])")) { match ->
                // Check nearby prefix to avoid splitting decimals or inline measurements
                val beforeStart = (match.range.first - 60).coerceAtLeast(0)
                val before = text.substring(beforeStart, match.range.first)
                val looksLikeNewQuestion =
                    before.endsWith(".") || before.endsWith("?") || before.endsWith("!") ||
                    before.endsWith(")") ||
                    Regex("(?:^|\\s)(?:\\([Dd]\\)|[Dd][.)])\\s+.{1,55}$").containsMatchIn(before)
                if (looksLikeNewQuestion) "\n" else match.value
            }

        val qStartRegex = Regex(
            "(?:^|\\n)\\s*(?:Q(?:uestion)?\\s*|\\()?" +
                "(\\d{1,3})\\s*[.):]\\s+(?=[A-Za-z\"'(])",
            RegexOption.IGNORE_CASE
        )

        val matches = qStartRegex.findAll(normalized).toList()
        if (matches.isEmpty()) {
            return listOf(parseSingleBlock("1", normalized))
        }

        val parsed = mutableListOf<ParsedMcq>()
        for (i in matches.indices) {
            val number = matches[i].groupValues[1]
            val start = matches[i].range.last + 1
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else normalized.length
            val block = normalized.substring(start, end).trim()
            if (block.isNotEmpty()) {
                parsed.add(parseSingleBlock(number, block))
            }
        }
        return parsed
    }

    /**
     * Parses options in ALL common formats:
     * A. / A) / A: / (A) / [A] / (a) / a.
     */
    private fun parseSingleBlock(number: String, block: String): ParsedMcq {
        val optRegex = Regex("(?:^|\\s)(?:\\(([A-Da-d])\\)|\\[([A-Da-d])\\]|([A-D])[.):])\\s+")
        val optMatches = optRegex.findAll(block).toList()

        if (optMatches.size < 2) {
            return ParsedMcq(number, block.trim(), emptyMap())
        }

        val questionText = block.substring(0, optMatches.first().range.first).trim()
        val options = linkedMapOf<String, String>()

        for (i in optMatches.indices) {
            val m = optMatches[i]
            val letter = (m.groupValues[1].ifEmpty {
                m.groupValues[2].ifEmpty { m.groupValues[3] }
            }).uppercase()
            val start = m.range.last + 1
            val end = if (i + 1 < optMatches.size) optMatches[i + 1].range.first else block.length
            val optText = block.substring(start, end).trim()
            if (letter in listOf("A", "B", "C", "D") && optText.isNotEmpty()) {
                options[letter] = optText
            }
        }

        return ParsedMcq(number, questionText.ifEmpty { block }, options)
    }

    /**
     * Checks PDFs for an explicit answer key first (e.g. "Ans: B", "Answer: (C)"),
     * then falls back to weighted option scoring with honest confidence values.
     */
    fun solveMcqBatch(rawInput: String, subject: String = "All"): List<SolvedMcqResult> {
        val mcqs = parseMcqs(rawInput)
        return mcqs.map { mcq ->
            val hits = search(mcq.questionText, subject, limit = 3)
            if (hits.isEmpty()) {
                return@map SolvedMcqResult(
                    number = mcq.number,
                    questionPreview = mcq.questionText.take(100),
                    chosenLetter = "?",
                    chosenText = "No matching passage in PDF",
                    confidencePercent = 0,
                    explanation = "Load a .gguf model in Settings for indirect / general questions.",
                    sourceInfo = "Not found in loaded PDFs",
                    isAiVerified = false
                )
            }

            val topHit = hits.first()
            val combinedText = hits.joinToString(" ") { it.snippet }.lowercase()
            val isNegation = Regex("\\b(not|except|incorrect|false|least|never)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(mcq.questionText)

            if (mcq.options.isEmpty()) {
                return@map SolvedMcqResult(
                    number = mcq.number,
                    questionPreview = mcq.questionText.take(100),
                    chosenLetter = "✓",
                    chosenText = "PDF reference found",
                    confidencePercent = (topHit.score * 4).coerceIn(40, 88),
                    explanation = topHit.snippet,
                    sourceInfo = "[PDF] ${topHit.subject} • ${topHit.fileName} (p.${topHit.pageNumber})",
                    isAiVerified = false
                )
            }

            // 1) Look for explicit answer cue right inside the retrieved passage
            val explicitAns = Regex("(?:ans(?:wer)?\\s*[:.\\-]?\\s*\\(?([A-D])\\)?)", RegexOption.IGNORE_CASE)
                .find(combinedText)
                ?.groupValues?.get(1)?.uppercase()

            if (explicitAns != null && mcq.options.containsKey(explicitAns)) {
                return@map SolvedMcqResult(
                    number = mcq.number,
                    questionPreview = mcq.questionText.take(100),
                    chosenLetter = explicitAns,
                    chosenText = mcq.options[explicitAns].orEmpty(),
                    confidencePercent = 94,
                    explanation = topHit.snippet,
                    sourceInfo = "[PDF Key] ${topHit.subject} • ${topHit.fileName} (p.${topHit.pageNumber})",
                    isAiVerified = false
                )
            }

            // 2) Weighted option-vs-passage scoring
            val scores = mcq.options.mapValues { (_, optText) ->
                val optLower = optText.lowercase()
                val optKeywords = extractKeywords(optLower)
                var s = 0
                if (optLower.length >= 3 && combinedText.contains(optLower)) s += 10
                for (kw in optKeywords) {
                    if (combinedText.contains(kw)) s += 3
                }
                s
            }

            val chosenEntry = if (isNegation) {
                scores.entries.minByOrNull { it.value } ?: scores.entries.first()
            } else {
                scores.entries.maxByOrNull { it.value } ?: scores.entries.first()
            }

            val maxOptScore = scores.values.maxOrNull() ?: 0
            val runnerUp = scores.values.sortedDescending().getOrElse(1) { 0 }
            val margin = (maxOptScore - runnerUp).coerceAtLeast(0)

            val confidence = when {
                isNegation && maxOptScore > 0 -> 58
                chosenEntry.value == 0 -> 28
                margin == 0 -> 45
                else -> (48 + margin * 5 + chosenEntry.value * 2).coerceIn(50, 88)
            }

            val note = if (isNegation) " [NOT/EXCEPT — verify with AI]" else ""
            SolvedMcqResult(
                number = mcq.number,
                questionPreview = mcq.questionText.take(100),
                chosenLetter = chosenEntry.key,
                chosenText = mcq.options[chosenEntry.key].orEmpty(),
                confidencePercent = confidence,
                explanation = topHit.snippet + note,
                sourceInfo = "[PDF] ${topHit.subject} • ${topHit.fileName} (p.${topHit.pageNumber})",
                isAiVerified = false
            )
        }
    }

    companion object {
        const val DB_NAME = "offline_study_kb.db"
        private const val DB_VERSION = 1
    }
}
