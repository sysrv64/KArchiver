package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.AppSymbol
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale


enum class FormatCategory { ARCHIVE, APP, IMAGE, AUDIO, VIDEO, SUBTITLE, DOCUMENT, CODE, SYSTEM, UNKNOWN }

data class FormatInfo(
    val extension: String,
    val mime: String,
    val icon: AppSymbol,
    val category: FormatCategory
) {
    companion object {
        val DIRECTORY = FormatInfo("", "inode/directory", AppSymbols.Folder, FormatCategory.UNKNOWN)
    }
}

object FormatRegistry {

    private val map: Map<String, FormatInfo> = buildMap {
        fun a(ext: String, mime: String) = put(ext, FormatInfo(ext, mime, AppSymbols.Archive, FormatCategory.ARCHIVE))
        a("zip","application/zip"); a("7z","application/x-7z-compressed"); a("rar","application/vnd.rar")
        a("tar","application/x-tar"); a("gz","application/gzip"); a("tgz","application/gzip")
        a("bz2","application/x-bzip2"); a("tbz2","application/x-bzip2"); a("tbz","application/x-bzip2")
        a("xz","application/x-xz"); a("txz","application/x-xz")
        a("zst","application/zstd"); a("tzst","application/zstd")
        a("lz4","application/x-lz4"); a("tlz4","application/x-lz4")

        fun app(ext: String, mime: String) = put(ext, FormatInfo(ext, mime, AppSymbols.Android, FormatCategory.APP))
        app("apk","application/vnd.android.package-archive"); app("xapk","application/x-xapk"); app("apks","application/x-apks")
        app("apkm","application/x-apkm"); app("aab","application/x-authorware-bin")

        listOf("jpg","jpeg").forEach { put(it, FormatInfo(it,"image/jpeg", AppSymbols.Image, FormatCategory.IMAGE)) }
        listOf("png" to "image/png","webp" to "image/webp","heic" to "image/heic","heif" to "image/heif","avif" to "image/avif","gif" to "image/gif","svg" to "image/svg+xml","dng" to "image/x-adobe-dng","ico" to "image/x-icon").forEach { (e,m) -> put(e, FormatInfo(e,m, AppSymbols.Image, FormatCategory.IMAGE)) }

        listOf("mp3" to "audio/mpeg","m4a" to "audio/mp4","aac" to "audio/aac","flac" to "audio/flac","wav" to "audio/wav","ogg" to "audio/ogg","opus" to "audio/opus").forEach { (e,m) -> put(e, FormatInfo(e,m, AppSymbols.AudioFile, FormatCategory.AUDIO)) }
        listOf("mp4" to "video/mp4","mkv" to "video/x-matroska","webm" to "video/webm","mov" to "video/quicktime","avi" to "video/x-msvideo","ts" to "video/mp2t").forEach { (e,m) -> put(e, FormatInfo(e,m, AppSymbols.VideoFile, FormatCategory.VIDEO)) }
        listOf("srt","vtt","ass").forEach { put(it, FormatInfo(it,"text/plain", AppSymbols.Subtitles, FormatCategory.SUBTITLE)) }

        listOf("pdf" to "application/pdf","docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document","xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet","pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation","txt" to "text/plain","rtf" to "application/rtf","epub" to "application/epub+zip","fb2" to "application/x-fictionbook+xml","mobi" to "application/x-mobipocket-ebook","djvu" to "image/vnd.djvu","cbr" to "application/x-cbr","cbz" to "application/x-cbz").forEach { (e,m) -> put(e, FormatInfo(e,m, AppSymbols.Description, FormatCategory.DOCUMENT)) }
        listOf("md" to "text/markdown","markdown" to "text/markdown","mdx" to "text/markdown","json" to "application/json","jsonl" to "application/json","geojson" to "application/json","json5" to "text/plain","xml" to "application/xml","xhtml" to "application/xml","yaml" to "text/yaml","yml" to "text/yaml","csv" to "text/csv","log" to "text/plain","html" to "text/html","htm" to "text/html","sh" to "application/x-sh","bash" to "application/x-sh","zsh" to "application/x-sh","ini" to "text/plain","conf" to "text/plain","cfg" to "text/plain","toml" to "text/plain","prop" to "text/plain","properties" to "text/plain","env" to "text/plain","kt" to "text/plain","kts" to "text/plain","rs" to "text/plain","py" to "text/plain","js" to "text/plain","tsx" to "text/plain","jsx" to "text/plain","java" to "text/plain","c" to "text/plain","cpp" to "text/plain","h" to "text/plain","hpp" to "text/plain","gradle" to "text/plain","sql" to "text/plain","css" to "text/css","scss" to "text/plain","go" to "text/plain","dart" to "text/plain","lua" to "text/plain","smali" to "text/plain","tex" to "application/x-tex","latex" to "application/x-latex","sty" to "text/plain","cls" to "text/plain","bib" to "text/plain").forEach { (e,m) -> put(e, FormatInfo(e,m, AppSymbols.Code, FormatCategory.CODE)) }
        listOf("vcf" to "text/vcard","ics" to "text/calendar","iso" to "application/x-iso9660-image","img" to "application/x-raw-disk-image","torrent" to "application/x-bittorrent","crt" to "application/x-x509-ca-cert","pem" to "application/x-pem-file").forEach { (e,m) -> put(e, FormatInfo(e,m, AppSymbols.Settings, FormatCategory.SYSTEM)) }
    }

    fun forExtension(ext: String): FormatInfo =
        map[ext.lowercase().removePrefix(".")] ?: FormatInfo(ext.lowercase(), "application/octet-stream", AppSymbols.InsertDriveFile, FormatCategory.UNKNOWN)

    private val textExtensions = setOf(
        "txt", "md", "markdown", "mdx", "tex", "latex", "sty", "cls", "bib",
        "json", "jsonl", "geojson", "json5", "xml", "html", "htm", "xhtml", "gradle",
        "yml", "yaml", "ini", "conf", "cfg", "toml", "prop", "properties", "env",
        "csv", "log", "sh", "bash", "zsh", "kt", "kts", "java", "rs", "py",
        "js", "tsx", "jsx", "c", "cpp", "h", "hpp", "sql", "css", "scss",
        "go", "dart", "lua", "smali", "srt", "vtt", "ass"
    )

    fun isTextFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in textExtensions
    }

    /**
     * Returns true for extensionless files (e.g. `temp`, `Makefile`, `.gitignore`) and files with
     * unrecognized extensions, while excluding recognized binary/media/archive/document formats.
     */
    fun isUnrecognizedFile(name: String): Boolean {
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
        if (base.isEmpty() || isArchiveFile(base) || isTextFile(base)) return false
        val dot = base.lastIndexOf('.')
        val ext = if (dot <= 0 || dot == base.lastIndex) "" else base.substring(dot + 1)
        return forExtension(ext).category == FormatCategory.UNKNOWN
    }

    private const val PLAIN_TEXT_PROBE_BYTES = 8192
    private const val MAX_PLAIN_TEXT_CANDIDATE_BYTES = 2L * 1024L * 1024L

    private val binarySignatures: List<ByteArray> = listOf(
        byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()),
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A),
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()),
        "GIF87a".encodeToByteArray(),
        "GIF89a".encodeToByteArray(),
        byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 0x03, 0x04),
        byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 0x05, 0x06),
        byteArrayOf('7'.code.toByte(), 'z'.code.toByte(), 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C),
        byteArrayOf('R'.code.toByte(), 'a'.code.toByte(), 'r'.code.toByte(), '!'.code.toByte(), 0x1A, 0x07),
        byteArrayOf(0x1F, 0x8B.toByte()),
        "%PDF-".encodeToByteArray(),
        "SQLite format 3\u0000".encodeToByteArray(),
        "OggS".encodeToByteArray(),
        "fLaC".encodeToByteArray(),
        byteArrayOf('d'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), '\n'.code.toByte()),
        byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()),
        byteArrayOf('B'.code.toByte(), 'Z'.code.toByte(), 'h'.code.toByte()),
        byteArrayOf(0xFD.toByte(), '7'.code.toByte(), 'z'.code.toByte(), 'X'.code.toByte(), 'Z'.code.toByte(), 0x00),
        byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte()),
        byteArrayOf(0x04, 0x22, 0x4D, 0x18)
    )

    private fun hasPrefix(bytes: ByteArray, length: Int, prefix: ByteArray): Boolean {
        if (length < prefix.size) return false
        for (i in prefix.indices) {
            if (bytes[i] != prefix[i]) return false
        }
        return true
    }

    /**
     * Conservative plain-text byte classifier used to guard explicit opening of extensionless and
     * unrecognized files. Rejects known binary signatures, NUL bytes in non-UTF-16 streams, and
     * streams with excessive control bytes while allowing empty files, UTF-8, UTF-16 with BOM,
     * and common single-byte text encodings.
     */
    fun isPlainTextContent(bytes: ByteArray, length: Int = bytes.size): Boolean {
        val len = length.coerceIn(0, bytes.size)
        if (len == 0) return true
        for (sig in binarySignatures) {
            if (hasPrefix(bytes, len, sig)) return false
        }
        if (len >= 12 && hasPrefix(bytes, len, "RIFF".encodeToByteArray())) {
            val tag = String(bytes, 8, 4, Charsets.US_ASCII)
            if (tag == "WEBP" || tag == "WAVE" || tag == "AVI ") return false
        }
        val sampleLen = minOf(len, PLAIN_TEXT_PROBE_BYTES)
        if (sampleLen >= 4 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() &&
            bytes[2] == 0x00.toByte() && bytes[3] == 0x00.toByte()
        ) {
            return false
        }
        if (sampleLen >= 2 &&
            ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
        ) {
            val charset = if (bytes[0] == 0xFF.toByte()) Charsets.UTF_16LE else Charsets.UTF_16BE
            val usable = (sampleLen - 2) and 1.inv()
            if (usable == 0) return true
            val decoded = runCatching {
                charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, 2, usable))
                    .toString()
            }.getOrNull() ?: return false
            var bad = 0
            for (ch in decoded) {
                val code = ch.code
                if (code == 0 || (code < 0x20 && code != 0x09 && code != 0x0A && code != 0x0C && code != 0x0D && code != 0x1B) || code == 0x7F) {
                    bad++
                }
            }
            return bad == 0 || (decoded.length >= 50 && bad * 100 <= decoded.length * 2)
        }
        val start = if (sampleLen >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) 3 else 0
        val checked = sampleLen - start
        if (checked <= 0) return true
        var badControl = 0
        for (i in start until sampleLen) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0x00) return false
            if ((b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0C && b != 0x0D && b != 0x1B) || b == 0x7F) {
                badControl++
            }
        }
        return badControl == 0 || (checked >= 50 && badControl * 100 <= checked * 2)
    }

    fun isPlainTextFileCandidate(file: File, maxBytes: Long = MAX_PLAIN_TEXT_CANDIDATE_BYTES): Boolean {
        if (!file.isFile || !file.canRead()) return false
        val size = file.length()
        if (size < 0L || size > maxBytes) return false
        if (size == 0L) return true
        return runCatching {
            val buf = ByteArray(minOf(size, PLAIN_TEXT_PROBE_BYTES.toLong()).toInt())
            var total = 0
            file.inputStream().use { input ->
                while (total < buf.size) {
                    val read = input.read(buf, total, buf.size - total)
                    if (read <= 0) break
                    total += read
                }
            }
            isPlainTextContent(buf, total)
        }.getOrDefault(false)
    }

    fun isArchive(ext: String): Boolean = forExtension(ext).category == FormatCategory.ARCHIVE
    fun isApp(ext: String): Boolean = forExtension(ext).category == FormatCategory.APP

    /**
     * Unified archive predicate operating on a full file name (or path).
     * Covers all single-file archive extensions, compound `.tar.*`, shorthand
     * `.tgz`/`.tbz2`/`.tbz`/`.txz`/`.tzst`/`.tlz4`, comic archives (`.cbz`, `.cbr`),
     * and split volumes (`.zip.001`, `.7z.001`, `.z01`, etc.).
     */
    fun isArchiveFile(name: String): Boolean {
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim().lowercase(Locale.US)
        if (base.isEmpty()) return false
        if (isSplitArchiveName(base)) return true
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot == base.lastIndex) return false
        val ext = base.substring(dot + 1)
        return isArchive(ext) || ext == "cbz" || ext == "cbr"
    }

    fun isSplitArchiveName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        val zipIdx = lower.lastIndexOf(".zip.")
        if (zipIdx >= 0) {
            val tail = lower.substring(zipIdx + 5)
            if (tail.isNotEmpty() && tail.all { it.isDigit() }) return true
        }
        val sevenIdx = lower.lastIndexOf(".7z.")
        if (sevenIdx >= 0) {
            val tail = lower.substring(sevenIdx + 4)
            if (tail.isNotEmpty() && tail.all { it.isDigit() }) return true
        }
        val zIdx = lower.lastIndexOf(".z")
        if (zIdx > 0 && !lower.endsWith(".zip")) {
            val tail = lower.substring(zIdx + 2)
            if (tail.isNotEmpty() && tail.all { it.isDigit() }) return true
        }
        val rIdx = lower.lastIndexOf(".r")
        if (rIdx > 0 && !lower.endsWith(".rar")) {
            val tail = lower.substring(rIdx + 2)
            if (tail.length >= 2 && tail.all { it.isDigit() }) return true
        }
        return false
    }

    /**
     * Mirrors Rust `backend::delete_entries` / `add_files` / `rename_entry` editability rules:
     * supports ZIP/CBZ, 7Z, and TAR family (unencrypted); rejects RAR/CBR, single-stream
     * compressors (`.gz`, `.bz2`, `.xz`, `.zst`, `.lz4`), and split volumes.
     */
    fun isEditableArchiveName(name: String): Boolean {
        val lower = name.lowercase()
        if (isSplitArchiveName(lower)) return false
        if (lower.endsWith(".rar") || lower.endsWith(".cbr")) return false
        val editableSuffixes = listOf(
            ".zip", ".cbz", ".7z",
            ".tar", ".tar.gz", ".tgz",
            ".tar.bz2", ".tbz2", ".tbz",
            ".tar.xz", ".txz",
            ".tar.zst", ".tzst",
            ".tar.lz4", ".tlz4"
        )
        return editableSuffixes.any { lower.endsWith(it) }
    }
}

fun suggestedArchiveName(
    selectedNames: List<String>,
    format: CompressFormat,
    fallbackBase: String = "archive"
): String {
    val candidate = if (selectedNames.size == 1) {
        selectedNames.first()
            .replace('/', '_')
            .replace('\\', '_')
            .replace("\u0000", "")
            .trim()
            .trim('.')
            .takeIf { it.isNotBlank() && it != "." && it != ".." }
            ?: fallbackBase
    } else {
        fallbackBase
    }
    return normalizeArchiveName(candidate, format)
}
