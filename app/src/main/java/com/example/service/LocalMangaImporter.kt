package com.example.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.example.data.db.ChapterDao
import com.example.data.db.ChapterEntity
import com.example.data.db.MangaDao
import com.example.data.db.MangaEntity
import com.github.junrar.Archive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

data class LocalImportResult(
    val success: Boolean,
    val message: String,
    val mangaId: String? = null,
    val mangaTitle: String? = null,
    val pageCount: Int = 0,
    val chapterCount: Int = 0
)

data class BulkLocalImportResult(
    val success: Boolean,
    val message: String,
    val importedMangaIds: List<String> = emptyList(),
    val importedCount: Int = 0,
    val failedCount: Int = 0
)

object NaturalOrderComparator : Comparator<String> {
    override fun compare(s1: String, s2: String): Int {
        val len1 = s1.length
        val len2 = s2.length
        var i1 = 0
        var i2 = 0
        while (i1 < len1 && i2 < len2) {
            val c1 = s1[i1]
            val c2 = s2[i2]
            val d1 = c1 in '0'..'9'
            val d2 = c2 in '0'..'9'
            if (d1 && d2) {
                // Skip leading zeros in each numeric run
                while (i1 < len1 && s1[i1] == '0') i1++
                while (i2 < len2 && s2[i2] == '0') i2++
                val start1 = i1
                val start2 = i2
                while (i1 < len1 && s1[i1] in '0'..'9') i1++
                while (i2 < len2 && s2[i2] in '0'..'9') i2++
                val sigLen1 = i1 - start1
                val sigLen2 = i2 - start2
                if (sigLen1 != sigLen2) return sigLen1.compareTo(sigLen2)
                for (k in 0 until sigLen1) {
                    val diff = s1[start1 + k] - s2[start2 + k]
                    if (diff != 0) return diff
                }
            } else {
                val lc1 = c1.lowercaseChar()
                val lc2 = c2.lowercaseChar()
                if (lc1 != lc2) return lc1 - lc2
                i1++
                i2++
            }
        }
        return (len1 - i1).compareTo(len2 - i2)
    }
}

class LocalMangaImporter(
    private val context: Context,
    private val mangaDao: MangaDao,
    private val chapterDao: ChapterDao
) {
    internal class BoundedOutputStream(
        private val delegate: OutputStream,
        private val maxBytes: Long
    ) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            if (bytesWritten + 1L > maxBytes) {
                throw IOException("Arşiv güvenlik sınırını aşıyor (en fazla ${MAX_ARCHIVE_UNCOMPRESSED_BYTES / (1024 * 1024)} MB).")
            }
            delegate.write(b)
            bytesWritten += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len <= 0) return
            if (bytesWritten + len.toLong() > maxBytes) {
                throw IOException("Arşiv güvenlik sınırını aşıyor (en fazla ${MAX_ARCHIVE_UNCOMPRESSED_BYTES / (1024 * 1024)} MB).")
            }
            delegate.write(b, off, len)
            bytesWritten += len.toLong()
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }

    companion object {
        private const val TAG = "LocalMangaImporter"
        internal const val MAX_ARCHIVE_ENTRIES = 4000
        internal const val MAX_ARCHIVE_UNCOMPRESSED_BYTES = 1_500_000_000L

        internal fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long): Long {
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read.toLong()
                if (total > maxBytes) {
                    throw IOException("Arşiv güvenlik sınırını aşıyor (en fazla ${MAX_ARCHIVE_UNCOMPRESSED_BYTES / (1024 * 1024)} MB).")
                }
                output.write(buffer, 0, read)
            }
            return total
        }

        fun isImageFileName(name: String): Boolean {
            val lower = name.lowercase().trim()
            val fileName = File(lower).name
            if (fileName.startsWith(".") || lower.contains("__macosx")) return false
            return lower.endsWith(".jpg") ||
                    lower.endsWith(".jpeg") ||
                    lower.endsWith(".png") ||
                    lower.endsWith(".webp") ||
                    lower.endsWith(".bmp") ||
                    lower.endsWith(".gif")
        }

        fun isArchiveOrPdfFileName(name: String): Boolean {
            val lower = name.lowercase().trim()
            if (lower.startsWith(".")) return false
            return lower.endsWith(".cbz") ||
                    lower.endsWith(".zip") ||
                    lower.endsWith(".cbr") ||
                    lower.endsWith(".rar") ||
                    lower.endsWith(".pdf")
        }

        fun isCbzFileName(name: String): Boolean {
            val lower = name.lowercase().trim()
            return !lower.startsWith(".") && lower.endsWith(".cbz")
        }
    }

    private fun getFileName(uri: Uri): String {
        return try {
            val cursor = context.contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = it.getString(idx)
                        if (!name.isNullOrBlank() && !name.equals("null", ignoreCase = true)) {
                            return name
                        }
                    }
                }
            }
            val last = uri.lastPathSegment
            if (!last.isNullOrBlank() && !last.equals("null", ignoreCase = true)) {
                java.net.URLDecoder.decode(last, "UTF-8")
            } else {
                "Yerel_Manga"
            }
        } catch (e: Exception) {
            "Yerel_Manga"
        }
    }

    private fun cleanTitle(rawName: String): String {
        return rawName
            .substringBeforeLast(".")
            .replace("_", " ")
            .replace("-", " ")
            .replace(".", " ")
            .trim()
            .ifBlank { "Yerel Manga" }
    }

    private fun safeStorageSegment(rawName: String, addCollisionSuffix: Boolean = false): String {
        val leafName = rawName.replace('\\', '/').substringAfterLast('/')
        val cleaned = leafName
            .replace(Regex("[\\u0000-\\u001F<>:\"|?*]"), "_")
            .trim()
            .trimEnd('.', ' ')
            .take(100)
            .ifBlank { "_" }
        return if (addCollisionSuffix && cleaned != leafName) {
            "${cleaned.take(88)}_${Integer.toHexString(leafName.hashCode())}"
        } else {
            cleaned
        }
    }

    private fun newImportId(prefix: String): String =
        "${prefix}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}"

    private fun uniqueChapterTitle(rawTitle: String, used: MutableSet<String>): String {
        val base = rawTitle.trim().ifBlank { "Bölüm" }
        var candidate = base
        var suffix = 2
        while (!used.add(candidate)) {
            candidate = "$base ($suffix)"
            suffix++
        }
        return candidate
    }

    private fun collectCbzFilesRecursive(
        folder: DocumentFile,
        prefix: String = "",
        depth: Int = 0
    ): List<Pair<DocumentFile, String>> {
        if (depth > 8) return emptyList()
        val out = mutableListOf<Pair<DocumentFile, String>>()
        folder.listFiles().forEach { child ->
            val name = child.name?.trim().orEmpty()
            if (name.isBlank() || name.startsWith(".")) return@forEach
            if (child.isDirectory) {
                out += collectCbzFilesRecursive(child, "$prefix$name/", depth + 1)
            } else if (isCbzFileName(name)) {
                out += child to "$prefix$name"
            }
        }
        return out.sortedWith { a, b -> NaturalOrderComparator.compare(a.second, b.second) }
    }

    private fun hasCbzContent(folder: DocumentFile, depth: Int = 0): Boolean {
        if (depth > 8) return false
        return folder.listFiles().any { child ->
            val name = child.name?.trim().orEmpty()
            if (name.isBlank() || name.startsWith(".")) {
                false
            } else if (child.isDirectory) {
                hasCbzContent(child, depth + 1)
            } else {
                isCbzFileName(name)
            }
        }
    }

    private fun extractDocumentPages(
        uri: Uri,
        targetDir: File,
        onProgress: (String) -> Unit
    ): Pair<List<File>, String?> {
        val rawFileName = getFileName(uri)
        val tempFile = File(context.cacheDir, "temp_import_${UUID.randomUUID()}.tmp")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { out ->
                    input.copyTo(out)
                }
            } ?: return Pair(emptyList(), "Dosyaya erişilemedi veya izin reddedildi.")
            if (!tempFile.exists() || tempFile.length() == 0L) {
                return Pair(emptyList(), "Seçilen dosya boş veya okunamadı.")
            }

            val chapterPagesMap = mutableMapOf<String, MutableList<File>>()
            when (detectFormat(tempFile)) {
                "zip" -> extractZip(tempFile, targetDir, chapterPagesMap, onProgress)
                "rar" -> extractRar(tempFile, targetDir, chapterPagesMap, onProgress)
                "rar5" -> return Pair(
                    emptyList(),
                    "Bu arşiv RAR5 biçiminde. Uygulama yalnızca RAR4 açabiliyor."
                )
                "pdf" -> extractPdf(tempFile, targetDir, chapterPagesMap, onProgress)
                "image" -> {
                    targetDir.mkdirs()
                    val destFile = File(
                        targetDir,
                        "p_0001_${safeStorageSegment(rawFileName)}"
                    )
                    tempFile.copyTo(destFile, overwrite = true)
                    chapterPagesMap.getOrPut("Bölüm 1") { mutableListOf() }.add(destFile)
                }
                else -> {
                    val extracted = runCatching {
                        extractZip(tempFile, targetDir, chapterPagesMap, onProgress)
                    }.isSuccess
                    if (!extracted || chapterPagesMap.isEmpty()) {
                        runCatching {
                            extractRar(tempFile, targetDir, chapterPagesMap, onProgress)
                        }
                    }
                }
            }

            val pages = chapterPagesMap.entries
                .sortedWith { a, b -> NaturalOrderComparator.compare(a.key, b.key) }
                .flatMap { entry ->
                    entry.value.sortedWith { a, b -> NaturalOrderComparator.compare(a.name, b.name) }
                }
            return if (pages.isEmpty()) {
                Pair(emptyList(), "Dosyada okunabilir resim bulunamadı.")
            } else {
                Pair(pages, null)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Document extraction error for $rawFileName", e)
            return Pair(emptyList(), e.localizedMessage ?: e.message ?: "İçe aktarma hatası")
        } finally {
            tempFile.delete()
        }
    }

    private fun detectFormat(file: File): String {
        if (!file.exists() || file.length() < 4) return "unknown"
        val bytes = ByteArray(8)
        try {
            file.inputStream().use { it.read(bytes) }
        } catch (e: Exception) {
            return "unknown"
        }

        // ZIP / CBZ: PK (0x50 0x4B)
        if (bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) return "zip"
        // RAR / CBR: Rar! (0x52 0x61 0x72 0x21)
        if (bytes[0] == 0x52.toByte() && bytes[1] == 0x61.toByte() && bytes[2] == 0x72.toByte() && bytes[3] == 0x21.toByte()) {
            return if (bytes.size >= 8 && bytes[4] == 0x1A.toByte() && bytes[5] == 0x07.toByte() && bytes[6] == 0x01.toByte()) {
                "rar5"
            } else {
                "rar"
            }
        }
        // PDF: %PDF (0x25 0x50 0x44 0x46)
        if (bytes[0] == 0x25.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x44.toByte() && bytes[3] == 0x46.toByte()) return "pdf"
        // JPEG: 0xFF 0xD8 0xFF
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) return "image"
        // PNG: 0x89 PNG
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) return "image"
        // WEBP: RIFF...
        if (bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte()) return "image"

        val name = file.name.lowercase()
        return when {
            name.endsWith(".cbz") || name.endsWith(".zip") -> "zip"
            name.endsWith(".cbr") || name.endsWith(".rar") -> "rar"
            name.endsWith(".pdf") -> "pdf"
            isImageFileName(name) -> "image"
            else -> "unknown"
        }
    }

    suspend fun importArchiveOrDocument(uri: Uri, onProgress: (String) -> Unit = {}): LocalImportResult = withContext(Dispatchers.IO) {
        val rawFileName = getFileName(uri)
        val title = cleanTitle(rawFileName)
        val importId = newImportId("local_manga")
        val baseImportDir = File(context.filesDir, "local_imports/$importId").apply { mkdirs() }
        val tempFile = File(context.cacheDir, "temp_import_${System.currentTimeMillis()}.tmp")

        try {
            onProgress("Dosya okunuyor...")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { out ->
                    input.copyTo(out)
                }
            } ?: return@withContext LocalImportResult(false, "Dosyaya erişilemedi veya izin reddedildi.")

            if (!tempFile.exists() || tempFile.length() == 0L) {
                return@withContext LocalImportResult(false, "Seçilen dosya boş veya okunamadı.")
            }

            val format = detectFormat(tempFile)
            Log.d(TAG, "Importing file: $rawFileName, size: ${tempFile.length()}, detected format: $format")

            val chapterPagesMap = mutableMapOf<String, MutableList<File>>()
            when (format) {
                "zip" -> {
                    onProgress("Arşiv taranıyor ve ayıklanıyor...")
                    extractZip(tempFile, baseImportDir, chapterPagesMap, onProgress)
                }
                "rar" -> {
                    onProgress("RAR / CBR arşivi ayıklanıyor...")
                    extractRar(tempFile, baseImportDir, chapterPagesMap, onProgress)
                }
                "rar5" -> {
                    baseImportDir.deleteRecursively()
                    return@withContext LocalImportResult(
                        false,
                        "Bu arşiv RAR5 biçiminde. Uygulama yalnızca RAR4 açabiliyor; dosyayı CBZ/ZIP olarak yeniden kaydedip tekrar deneyin."
                    )
                }
                "pdf" -> {
                    onProgress("PDF sayfaları yüksek kalitede işleniyor...")
                    extractPdf(tempFile, baseImportDir, chapterPagesMap, onProgress)
                }
                "image" -> {
                    onProgress("Resim aktarılıyor...")
                    val destFile = File(baseImportDir, "page_0001_${tempFile.name}.jpg")
                    tempFile.copyTo(destFile, overwrite = true)
                    chapterPagesMap.getOrPut("Bölüm 1") { mutableListOf() }.add(destFile)
                }
                else -> {
                    onProgress("Dosya biçimi çözümleniyor...")
                    val extracted = try {
                        extractZip(tempFile, baseImportDir, chapterPagesMap, onProgress)
                        true
                    } catch (e: Exception) {
                        false
                    }
                    if (!extracted || chapterPagesMap.isEmpty()) {
                        try {
                            extractRar(tempFile, baseImportDir, chapterPagesMap, onProgress)
                        } catch (e2: Exception) {
                            Log.w(TAG, "Fallback extraction failed", e2)
                        }
                    }
                }
            }

            val totalExtracted = chapterPagesMap.values.sumOf { it.size }
            if (totalExtracted == 0) {
                baseImportDir.deleteRecursively()
                return@withContext LocalImportResult(
                    false,
                    "Arşivde veya belgede okunabilir resim (.jpg, .png, .webp) bulunamadı."
                )
            }

            onProgress("Veritabanına kaydediliyor...")
            val result = saveMangaAndChapters(importId, title, chapterPagesMap)
            return@withContext result
        } catch (e: Exception) {
            Log.e(TAG, "Archive import error", e)
            baseImportDir.deleteRecursively()
            return@withContext LocalImportResult(false, "İçe aktarma hatası: ${e.localizedMessage ?: e.message}")
        } finally {
            tempFile.delete()
        }
    }

    private fun archiveEntryDestination(rawEntryName: String, baseDir: File, counter: Int): Pair<String, File> {
        val normalized = rawEntryName.replace('\\', '/')
        if (normalized.startsWith('/') || Regex("^[A-Za-z]:").containsMatchIn(normalized)) {
            throw IOException("Absolute archive path is not allowed: $rawEntryName")
        }
        val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.any { it == ".." }) {
            throw IOException("Unsafe archive path: $rawEntryName")
        }

        fun safeSegment(segment: String): String {
            val cleaned = segment.replace(Regex("""[\u0000-\u001F<>:"|?*]"""), "_")
                .trim().trimEnd('.', ' ')
                .ifBlank { "_" }
            val bounded = cleaned.take(120)
            return if (bounded != segment) "${bounded}_${Integer.toHexString(segment.hashCode())}" else bounded
        }

        val parentSegments = segments.dropLast(1)
        val chapterKey = parentSegments.joinToString("/").ifBlank { "Bölüm 1" }
        val safeParents = parentSegments.map(::safeSegment)
        val safeName = safeSegment(segments.last())
        val baseCanonical = baseDir.canonicalFile
        val chapterDir = File(baseCanonical, (safeParents.ifEmpty { listOf("Bölüm 1") }).joinToString(File.separator)).canonicalFile
        val allowedPrefix = baseCanonical.path.trimEnd(File.separatorChar) + File.separator
        if (!chapterDir.path.startsWith(allowedPrefix)) {
            throw IOException("Archive entry escaped extraction directory: $rawEntryName")
        }
        if (!chapterDir.exists() && !chapterDir.mkdirs()) {
            throw IOException("Could not create extraction directory: ${chapterDir.path}")
        }
        val destFile = File(chapterDir, "p_${String.format("%04d", counter)}_$safeName").canonicalFile
        if (!destFile.path.startsWith(allowedPrefix)) {
            throw IOException("Archive entry escaped extraction directory: $rawEntryName")
        }
        return chapterKey to destFile
    }

    private fun extractZip(
        zipFileOnDisk: File,
        baseDir: File,
        chapterPagesMap: MutableMap<String, MutableList<File>>,
        onProgress: (String) -> Unit
    ) {
        var zip: ZipFile? = null
        try {
            zip = ZipFile(zipFileOnDisk, StandardCharsets.UTF_8)
        } catch (e: Exception) {
            try {
                zip = ZipFile(zipFileOnDisk, Charset.forName("CP437"))
            } catch (e2: Exception) {
                try {
                    zip = ZipFile(zipFileOnDisk, StandardCharsets.ISO_8859_1)
                } catch (e3: Exception) {
                    Log.w(TAG, "ZipFile constructor failed, falling back to stream", e3)
                }
            }
        }

        if (zip != null) {
            zip.use { archive ->
                val entries = archive.entries().asSequence()
                    .filter { !it.isDirectory && isImageFileName(it.name) }
                    .sortedWith { a, b -> NaturalOrderComparator.compare(a.name, b.name) }
                    .toList()
                if (entries.size > MAX_ARCHIVE_ENTRIES) {
                    throw IOException("Arşiv güvenlik sınırını aşıyor (en fazla $MAX_ARCHIVE_ENTRIES sayfa).")
                }
                var counter = 1
                var totalExtractedBytes = 0L
                entries.forEach { entry ->
                    val declaredSize = entry.size
                    if (declaredSize > 0 && totalExtractedBytes + declaredSize > MAX_ARCHIVE_UNCOMPRESSED_BYTES) {
                        throw IOException("Arşiv güvenlik sınırını aşıyor (en fazla ${MAX_ARCHIVE_UNCOMPRESSED_BYTES / (1024 * 1024)} MB).")
                    }
                    val (chapterKey, destFile) = archiveEntryDestination(entry.name, baseDir, counter)
                    archive.getInputStream(entry).use { inStream ->
                        FileOutputStream(destFile).use { outStream ->
                            totalExtractedBytes += copyBounded(
                                input = inStream,
                                output = outStream,
                                maxBytes = MAX_ARCHIVE_UNCOMPRESSED_BYTES - totalExtractedBytes
                            )
                        }
                    }
                    chapterPagesMap.getOrPut(chapterKey) { mutableListOf() }.add(destFile)
                    counter++
                }
            }
        } else {
            ZipInputStream(zipFileOnDisk.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                var counter = 1
                var entryCount = 0
                var totalExtractedBytes = 0L
                while (entry != null) {
                    if (!entry.isDirectory && isImageFileName(entry.name)) {
                        entryCount++
                        if (entryCount > MAX_ARCHIVE_ENTRIES) {
                            throw IOException("Arşiv güvenlik sınırını aşıyor (en fazla $MAX_ARCHIVE_ENTRIES sayfa).")
                        }
                        val declaredSize = entry.size
                        if (declaredSize > 0 && totalExtractedBytes + declaredSize > MAX_ARCHIVE_UNCOMPRESSED_BYTES) {
                            throw IOException("Arşiv güvenlik sınırını aşıyor (en fazla ${MAX_ARCHIVE_UNCOMPRESSED_BYTES / (1024 * 1024)} MB).")
                        }
                        val (chapterKey, destFile) = archiveEntryDestination(entry.name, baseDir, counter)
                        FileOutputStream(destFile).use { fos ->
                            totalExtractedBytes += copyBounded(
                                input = zis,
                                output = fos,
                                maxBytes = MAX_ARCHIVE_UNCOMPRESSED_BYTES - totalExtractedBytes
                            )
                        }
                        chapterPagesMap.getOrPut(chapterKey) { mutableListOf() }.add(destFile)
                        counter++
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
    }

    private fun extractRar(
        rarFile: File,
        baseDir: File,
        chapterPagesMap: MutableMap<String, MutableList<File>>,
        onProgress: (String) -> Unit
    ) {
        Archive(rarFile).use { archive ->
            val headers = archive.fileHeaders
                .filter { !it.isDirectory && isImageFileName(it.fileName) }
                .sortedWith { a, b -> NaturalOrderComparator.compare(a.fileName, b.fileName) }
            if (headers.size > MAX_ARCHIVE_ENTRIES) {
                throw IOException("Arşiv güvenlik sınırını aşıyor (en fazla $MAX_ARCHIVE_ENTRIES sayfa).")
            }
            var counter = 1
            var totalExtractedBytes = 0L
            headers.forEach { header ->
                val declaredSize = header.fullUnpackSize
                if (declaredSize > 0 && totalExtractedBytes + declaredSize > MAX_ARCHIVE_UNCOMPRESSED_BYTES) {
                    throw IOException("Arşiv güvenlik sınırını aşıyor (en fazla ${MAX_ARCHIVE_UNCOMPRESSED_BYTES / (1024 * 1024)} MB).")
                }
                val (chapterKey, destFile) = archiveEntryDestination(header.fileName, baseDir, counter)
                FileOutputStream(destFile).use { fos ->
                    val bounded = BoundedOutputStream(
                        delegate = fos,
                        maxBytes = MAX_ARCHIVE_UNCOMPRESSED_BYTES - totalExtractedBytes
                    )
                    archive.extractFile(header, bounded)
                    totalExtractedBytes += bounded.bytesWritten
                }
                chapterPagesMap.getOrPut(chapterKey) { mutableListOf() }.add(destFile)
                counter++
            }
        }
    }

    private fun extractPdf(
        pdfFile: File,
        baseDir: File,
        chapterPagesMap: MutableMap<String, MutableList<File>>,
        onProgress: (String) -> Unit
    ) {
        val pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY) ?: return
        pfd.use { fd ->
            val renderer = PdfRenderer(fd)
            try {
                val chapterDir = File(baseDir, "Bölüm_1").apply { mkdirs() }
                val pageList = mutableListOf<File>()
                val pageCount = renderer.pageCount
                for (i in 0 until pageCount) {
                    onProgress("PDF işleniyor: ${i + 1} / $pageCount sayfa")
                    val page = renderer.openPage(i)
                    var bitmap: Bitmap? = null
                    try {
                        val maxDim = 2048
                        val maxPageDim = maxOf(page.width, page.height).coerceAtLeast(1)
                        val scale = if (maxPageDim * 2 > maxDim) {
                            (maxDim.toFloat() / maxPageDim.toFloat()).coerceAtMost(2.0f)
                        } else {
                            2.0f
                        }
                        val width = (page.width * scale).toInt().coerceIn(1, maxDim)
                        val height = (page.height * scale).toInt().coerceIn(1, maxDim)
                        bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                        val pageFile = File(chapterDir, "p_${String.format("%04d", i + 1)}.jpg")
                        FileOutputStream(pageFile).use { fos ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, fos)
                        }
                        pageList.add(pageFile)
                    } catch (oom: OutOfMemoryError) {
                        var lowBmp: Bitmap? = null
                        try {
                            bitmap?.recycle()
                            bitmap = null
                            val lowMaxDim = 1024
                            val lowPageDim = maxOf(page.width, page.height).coerceAtLeast(1)
                            val lowScale = (lowMaxDim.toFloat() / lowPageDim.toFloat()).coerceAtMost(1.0f)
                            val lowW = (page.width * lowScale).toInt().coerceIn(1, lowMaxDim)
                            val lowH = (page.height * lowScale).toInt().coerceIn(1, lowMaxDim)
                            lowBmp = Bitmap.createBitmap(lowW, lowH, Bitmap.Config.ARGB_8888)
                            lowBmp.eraseColor(Color.WHITE)
                            page.render(lowBmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val pageFile = File(chapterDir, "p_${String.format("%04d", i + 1)}.jpg")
                            FileOutputStream(pageFile).use { fos ->
                                lowBmp.compress(Bitmap.CompressFormat.JPEG, 85, fos)
                            }
                            pageList.add(pageFile)
                        } catch (_: Throwable) {
                            // Skip page if device has critically low RAM
                        } finally {
                            if (lowBmp != null && !lowBmp.isRecycled) lowBmp.recycle()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Error rendering PDF page $i", e)
                    } finally {
                        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
                        page.close()
                    }
                }
                chapterPagesMap["Bölüm 1"] = pageList
            } finally {
                renderer.close()
            }
        }
    }

    suspend fun importFolderTree(treeUri: Uri, onProgress: (String) -> Unit = {}): LocalImportResult = withContext(Dispatchers.IO) {
        val treeDir = DocumentFile.fromTreeUri(context, treeUri)
            ?: return@withContext LocalImportResult(false, "Klasöre erişilemedi.")
        val rawTitle = treeDir.name ?: "Yerel Manga"
        val title = cleanTitle(rawTitle)
        val importId = newImportId("local_folder")
        val baseImportDir = File(context.filesDir, "local_imports/$importId").apply { mkdirs() }

        try {
            onProgress("Klasör taranıyor...")
            val chapterPagesMap = mutableMapOf<String, MutableList<File>>()
            val children = treeDir.listFiles()
            val subFolders = children.filter { it.isDirectory }
            val directImages = children.filter { it.isFile && isImageFileName(it.name ?: "") }
                .sortedWith { a, b -> NaturalOrderComparator.compare(a.name ?: "", b.name ?: "") }

            if (directImages.isNotEmpty()) {
                val chapterDir = File(baseImportDir, "Bölüm_1").apply { mkdirs() }
                val pageList = mutableListOf<File>()
                directImages.forEachIndexed { index, docFile ->
                    val safeName = "p_${String.format("%04d", index + 1)}_${safeStorageSegment(docFile.name ?: "page.jpg")}"
                    val destFile = File(chapterDir, safeName)
                    context.contentResolver.openInputStream(docFile.uri)?.use { inStream ->
                        FileOutputStream(destFile).use { outStream ->
                            inStream.copyTo(outStream)
                        }
                    }
                    if (destFile.exists() && destFile.length() > 0) {
                        pageList.add(destFile)
                    }
                }
                if (pageList.isNotEmpty()) {
                    chapterPagesMap["Bölüm 1"] = pageList
                }
            }

            subFolders.forEach { folder ->
                val folderName = folder.name?.trim() ?: "Bölüm"
                val images = folder.listFiles()
                    .filter { it.isFile && isImageFileName(it.name ?: "") }
                    .sortedWith { a, b -> NaturalOrderComparator.compare(a.name ?: "", b.name ?: "") }
                if (images.isNotEmpty()) {
                    val chapterDir = File(baseImportDir, safeStorageSegment(folderName, addCollisionSuffix = true)).apply { mkdirs() }
                    val pageList = mutableListOf<File>()
                    images.forEachIndexed { index, docFile ->
                        val safeName = "p_${String.format("%04d", index + 1)}_${safeStorageSegment(docFile.name ?: "page.jpg")}"
                        val destFile = File(chapterDir, safeName)
                        context.contentResolver.openInputStream(docFile.uri)?.use { inStream ->
                            FileOutputStream(destFile).use { outStream ->
                                inStream.copyTo(outStream)
                            }
                        }
                        if (destFile.exists() && destFile.length() > 0) {
                            pageList.add(destFile)
                        }
                    }
                    if (pageList.isNotEmpty()) {
                        chapterPagesMap[folderName] = pageList
                    }
                }
            }

            val totalCount = chapterPagesMap.values.sumOf { it.size }
            if (totalCount == 0) {
                baseImportDir.deleteRecursively()
                return@withContext LocalImportResult(
                    false,
                    "Seçilen klasörde ve alt klasörlerinde hiç resim dosyası (.jpg, .png, .webp) bulunamadı."
                )
            }

            val result = saveMangaAndChapters(importId, title, chapterPagesMap)
            return@withContext result
        } catch (e: Exception) {
            Log.e(TAG, "Folder import error", e)
            baseImportDir.deleteRecursively()
            return@withContext LocalImportResult(false, "Klasör içe aktarma hatası: ${e.localizedMessage ?: e.message}")
        }
    }

    suspend fun importMultipleImages(
        uris: List<Uri>,
        customTitle: String? = null,
        onProgress: (String) -> Unit = {}
    ): LocalImportResult = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext LocalImportResult(false, "Hiç resim seçilmedi.")
        val firstFileName = getFileName(uris.first())
        val title = customTitle?.trim()?.ifBlank { null } ?: cleanTitle(firstFileName)
        val importId = newImportId("local_images")
        val baseImportDir = File(context.filesDir, "local_imports/$importId/Bölüm_1").apply { mkdirs() }

        try {
            onProgress("Resimler kopyalanıyor ve sıralanıyor...")
            val uriWithNames = uris.map { uri ->
                Pair(uri, getFileName(uri))
            }.sortedWith { a, b ->
                NaturalOrderComparator.compare(a.second, b.second)
            }
            val savedFiles = mutableListOf<File>()
            uriWithNames.forEachIndexed { index, (uri, originalName) ->
                val safeName = "p_${String.format("%04d", index + 1)}_${safeStorageSegment(originalName)}"
                val destFile = File(baseImportDir, safeName)
                context.contentResolver.openInputStream(uri)?.use { inStream ->
                    FileOutputStream(destFile).use { outStream ->
                        inStream.copyTo(outStream)
                    }
                }
                if (destFile.exists() && destFile.length() > 0) {
                    savedFiles.add(destFile)
                }
            }

            if (savedFiles.isEmpty()) {
                baseImportDir.parentFile?.deleteRecursively()
                return@withContext LocalImportResult(false, "Resimler aktarılamadı.")
            }

            val chapterPagesMap = mapOf("Bölüm 1" to savedFiles)
            return@withContext saveMangaAndChapters(importId, title, chapterPagesMap)
        } catch (e: Exception) {
            Log.e(TAG, "Multi images import error", e)
            baseImportDir.parentFile?.deleteRecursively()
            return@withContext LocalImportResult(false, "Resim içe aktarma hatası: ${e.localizedMessage ?: e.message}")
        }
    }

    private data class FolderImportGroup(
        val title: String,
        val folder: DocumentFile? = null,
        val files: List<DocumentFile> = emptyList()
    )

    suspend fun importFolderLibrary(
        treeUri: Uri,
        onProgress: (String) -> Unit = {}
    ): BulkLocalImportResult = withContext(Dispatchers.IO) {
        val treeDir = DocumentFile.fromTreeUri(context, treeUri)
            ?: return@withContext BulkLocalImportResult(false, "Klasöre erişilemedi.")
        val rootTitle = cleanTitle(treeDir.name ?: "Yerel Kütüphane")
        val children = treeDir.listFiles()
        val directories = children
            .filter { it.isDirectory }
            .sortedWith { a, b -> NaturalOrderComparator.compare(a.name ?: "", b.name ?: "") }
        val rootCbzFiles = children
            .filter { it.isFile && isCbzFileName(it.name ?: "") }
            .sortedWith { a, b -> NaturalOrderComparator.compare(a.name ?: "", b.name ?: "") }

        val groups = mutableListOf<FolderImportGroup>()
        var skippedItems = 0
        if (directories.isNotEmpty()) {
            directories.forEach { folder ->
                if (hasCbzContent(folder)) {
                    groups += FolderImportGroup(
                        title = folder.name?.trim().orEmpty().ifBlank { "Manga" },
                        folder = folder
                    )
                } else {
                    skippedItems++
                }
            }
            rootCbzFiles.forEach { document ->
                groups += FolderImportGroup(
                    title = cleanTitle(document.name ?: "Manga"),
                    files = listOf(document)
                )
            }
        } else if (rootCbzFiles.isNotEmpty()) {
            groups += FolderImportGroup(title = rootTitle, folder = treeDir)
        }

        if (groups.isEmpty()) {
            return@withContext BulkLocalImportResult(
                false,
                "Seçilen klasörde CBZ dosyası bulunamadı."
            )
        }

        var importedCount = 0
        var failedCount = 0
        var pageCount = 0
        var chapterCount = 0
        val importedIds = mutableListOf<String>()
        val firstError = StringBuilder()

        groups.forEachIndexed { index, group ->
            onProgress("Toplu klasör: ${index + 1}/${groups.size} - ${group.title}")
            val importId = newImportId("local_bulk")
            val result = try {
                if (group.folder != null) {
                    importFolderAsManga(group.folder, group.title, importId, onProgress)
                } else {
                    importDocumentsAsManga(
                        documents = group.files.map { it.uri },
                        mangaTitle = group.title,
                        importId = importId,
                        onProgress = onProgress
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Bulk folder group failed: ${group.title}", e)
                LocalImportResult(
                    false,
                    "İçe aktarma hatası: ${e.localizedMessage ?: e.message}"
                )
            }
            if (result.success) {
                importedCount++
                pageCount += result.pageCount
                chapterCount += result.chapterCount
                result.mangaId?.let(importedIds::add)
            } else {
                failedCount++
                if (firstError.isEmpty()) firstError.append(result.message)
            }
        }

        val message = buildString {
            if (importedCount > 0) {
                append("Toplu içe aktarma tamamlandı: $importedCount manga eklendi")
                if (chapterCount > 0) append(" ($chapterCount bölüm, $pageCount sayfa)")
                append(".")
            } else {
                append("Hiçbir manga içe aktarılamadı.")
            }
            if (failedCount > 0) append(" $failedCount manga atlandı.")
            if (skippedItems > 0) append(" CBZ içermeyen $skippedItems klasör atlandı.")
            if (importedCount == 0 && firstError.isNotEmpty()) {
                append(" ${firstError.toString().take(180)}")
            }
        }
        BulkLocalImportResult(
            success = importedCount > 0,
            message = message,
            importedMangaIds = importedIds,
            importedCount = importedCount,
            failedCount = failedCount + skippedItems
        )
    }

    suspend fun importMultipleArchives(
        uris: List<Uri>,
        customTitle: String? = null,
        asSingleManga: Boolean,
        onProgress: (String) -> Unit = {}
    ): BulkLocalImportResult = withContext(Dispatchers.IO) {
        val selected = uris
            .distinct()
            .map { it to getFileName(it) }
            .sortedWith { a, b -> NaturalOrderComparator.compare(a.second, b.second) }
        if (selected.isEmpty()) {
            return@withContext BulkLocalImportResult(false, "Hiç dosya seçilmedi.")
        }

        val supported = selected.filter { isArchiveOrPdfFileName(it.second) }
        val skippedUnsupported = selected.size - supported.size
        if (supported.isEmpty()) {
            return@withContext BulkLocalImportResult(
                false,
                "Seçilen dosyalarda desteklenen arşiv veya PDF bulunamadı."
            )
        }

        if (asSingleManga) {
            val title = customTitle?.trim()?.ifBlank { null }
                ?: cleanTitle(supported.first().second)
            val result = importDocumentsAsManga(
                documents = supported.map { it.first },
                mangaTitle = title,
                importId = newImportId("local_multi"),
                onProgress = onProgress
            )
            val suffix = if (skippedUnsupported > 0) {
                " $skippedUnsupported desteklenmeyen dosya atlandı."
            } else {
                ""
            }
            return@withContext BulkLocalImportResult(
                success = result.success,
                message = result.message + suffix,
                importedMangaIds = listOfNotNull(result.mangaId),
                importedCount = if (result.success) 1 else 0,
                failedCount = skippedUnsupported
            )
        }

        var importedCount = 0
        var failedCount = skippedUnsupported
        val importedIds = mutableListOf<String>()
        var firstError = ""
        supported.forEachIndexed { index, (uri, name) ->
            onProgress("Dosya ${index + 1}/${supported.size} aktarılıyor: $name")
            val result = importArchiveOrDocument(uri, onProgress)
            if (result.success) {
                importedCount++
                result.mangaId?.let(importedIds::add)
            } else {
                failedCount++
                if (firstError.isBlank()) firstError = result.message
            }
        }

        val message = buildString {
            if (importedCount > 0) {
                append("$importedCount manga ayrı ayrı eklendi.")
            } else {
                append("Hiçbir manga içe aktarılamadı.")
            }
            if (failedCount > 0) append(" $failedCount dosya atlandı.")
            if (importedCount == 0 && firstError.isNotBlank()) {
                append(" ${firstError.take(180)}")
            }
        }
        BulkLocalImportResult(
            success = importedCount > 0,
            message = message,
            importedMangaIds = importedIds,
            importedCount = importedCount,
            failedCount = failedCount
        )
    }

    private suspend fun importFolderAsManga(
        folder: DocumentFile,
        mangaTitle: String,
        importId: String,
        onProgress: (String) -> Unit
    ): LocalImportResult {
        val baseImportDir = File(context.filesDir, "local_imports/$importId").apply { mkdirs() }
        try {
            val chapterPagesMap = linkedMapOf<String, MutableList<File>>()
            val usedTitles = mutableSetOf<String>()
            var chapterSequence = 0
            var failedDocuments = 0

            val cbzFiles = collectCbzFilesRecursive(folder)
            cbzFiles.forEach { (document, relativeName) ->
                val name = relativeName.substringAfterLast('/')
                onProgress("$mangaTitle: $name işleniyor...")
                val title = uniqueChapterTitle(cleanTitle(name), usedTitles)
                val targetDir = File(baseImportDir, "chapter_${chapterSequence++}")
                val (pages, _) = extractDocumentPages(document.uri, targetDir, onProgress)
                if (pages.isEmpty()) {
                    failedDocuments++
                    targetDir.deleteRecursively()
                } else {
                    chapterPagesMap[title] = pages.toMutableList()
                }
            }

            if (chapterPagesMap.isEmpty()) {
                baseImportDir.deleteRecursively()
                return LocalImportResult(
                    false,
                    "Klasörde okunabilir CBZ bölümü bulunamadı."
                )
            }

            val result = saveMangaAndChapters(importId, mangaTitle, chapterPagesMap)
            return if (result.success && failedDocuments > 0) {
                result.copy(message = result.message + " $failedDocuments dosya atlandı.")
            } else {
                result
            }
        } catch (e: Exception) {
            Log.e(TAG, "Bulk manga folder import error", e)
            baseImportDir.deleteRecursively()
            return LocalImportResult(false, "Klasör içe aktarma hatası: ${e.localizedMessage ?: e.message}")
        }
    }

    private suspend fun importDocumentsAsManga(
        documents: List<Uri>,
        mangaTitle: String,
        importId: String,
        onProgress: (String) -> Unit
    ): LocalImportResult {
        val baseImportDir = File(context.filesDir, "local_imports/$importId").apply { mkdirs() }
        try {
            val uriWithNames = documents
                .map { it to getFileName(it) }
                .sortedWith { a, b -> NaturalOrderComparator.compare(a.second, b.second) }
            val chapterPagesMap = linkedMapOf<String, MutableList<File>>()
            val usedTitles = mutableSetOf<String>()
            var failedDocuments = 0

            uriWithNames.forEachIndexed { index, (uri, name) ->
                onProgress("$mangaTitle: $name işleniyor...")
                val title = uniqueChapterTitle(cleanTitle(name), usedTitles)
                val targetDir = File(baseImportDir, "chapter_${index + 1}")
                val (pages, _) = extractDocumentPages(uri, targetDir, onProgress)
                if (pages.isEmpty()) {
                    failedDocuments++
                    targetDir.deleteRecursively()
                } else {
                    chapterPagesMap[title] = pages.toMutableList()
                }
            }

            if (chapterPagesMap.isEmpty()) {
                baseImportDir.deleteRecursively()
                return LocalImportResult(
                    false,
                    "Seçilen dosyalarda okunabilir sayfa bulunamadı."
                )
            }

            val result = saveMangaAndChapters(importId, mangaTitle, chapterPagesMap)
            return if (result.success && failedDocuments > 0) {
                result.copy(message = result.message + " $failedDocuments dosya atlandı.")
            } else {
                result
            }
        } catch (e: Exception) {
            Log.e(TAG, "Combined archive import error", e)
            baseImportDir.deleteRecursively()
            return LocalImportResult(false, "Arşiv içe aktarma hatası: ${e.localizedMessage ?: e.message}")
        }
    }

    private suspend fun saveMangaAndChapters(
        mangaId: String,
        mangaTitle: String,
        chapterPagesMap: Map<String, List<File>>
    ): LocalImportResult {
        val sortedChapters = chapterPagesMap.entries.sortedWith { a, b ->
            NaturalOrderComparator.compare(a.key, b.key)
        }
        val totalPages = sortedChapters.sumOf { it.value.size }
        val firstChapterFiles = sortedChapters.firstOrNull()?.value ?: emptyList()
        val coverFile = firstChapterFiles.firstOrNull()
        val coverUrl = if (coverFile != null) "file://${coverFile.absolutePath}" else ""

        val mangaEntity = MangaEntity(
            id = mangaId,
            title = mangaTitle,
            coverUrl = coverUrl,
            author = "Cihaz Arşivi",
            artist = "Yerel",
            description = "Cihazınızdan aktarılan yerel manga (${sortedChapters.size} bölüm, $totalPages sayfa).",
            status = "Tamamlandı",
            rating = 5.0,
            sourceName = "Cihaz / Yerel Mangalar",
            originLanguage = "Yerel",
            availableLanguages = "Yerel, TR",
            isFavorite = true,
            addedAt = System.currentTimeMillis()
        )
        mangaDao.insertManga(mangaEntity)

        val chapterEntities = sortedChapters.mapIndexed { index, entry ->
            val sortedPages = entry.value.sortedWith { a, b ->
                NaturalOrderComparator.compare(a.name, b.name)
            }
            val paths = sortedPages.map { "file://${it.absolutePath}" }
            val chapterNum = (index + 1).toDouble()
            ChapterEntity(
                id = "${mangaId}_ch_${index + 1}",
                mangaId = mangaId,
                title = "$mangaTitle - ${entry.key}",
                chapterNumber = chapterNum,
                uploadDate = "Bugün",
                isRead = false,
                readPage = 0,
                isDownloaded = true,
                localImagePathList = com.example.data.db.PagePathCodec.encode(paths),
                totalPages = paths.size,
                language = "tr"
            )
        }
        chapterDao.insertChapters(chapterEntities)

        val chCount = sortedChapters.size
        val summaryMsg = if (chCount > 1) {
            "'$mangaTitle' ($chCount bölüm, $totalPages sayfa) başarıyla kütüphanenize eklendi!"
        } else {
            "'$mangaTitle' ($totalPages sayfa) başarıyla kütüphanenize eklendi!"
        }

        return LocalImportResult(
            success = true,
            message = summaryMsg,
            mangaId = mangaId,
            mangaTitle = mangaTitle,
            pageCount = totalPages,
            chapterCount = chCount
        )
    }
}
