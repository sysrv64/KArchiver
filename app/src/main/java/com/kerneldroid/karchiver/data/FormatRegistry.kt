package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.presentation.components.AppSymbols
import com.kerneldroid.karchiver.presentation.components.AppSymbol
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
