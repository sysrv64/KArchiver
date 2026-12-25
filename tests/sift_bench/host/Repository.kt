// Direct-file-only host adapter. The timed search uses production DeepSearch,
// parser, cache, Kotlin->JNI bindings, and native codec code on both revisions.
package com.kerneldroid.karchiver.data
import android.os.ParcelFileDescriptor
import com.kerneldroid.karchiver.data.elevation.ElevatedFS
import java.io.File
import org.json.JSONObject
data class FileItem(val file:File,val name:String=file.name,val isDirectory:Boolean=file.isDirectory,
                    val extension:String=file.extension.lowercase(),val size:Long=file.length(),
                    val lastModified:Long=file.lastModified(),val snippet:String?=null)
enum class SortBy { NAME }
object FormatRegistry { fun isArchiveFile(name:String)=listOf(".zip",".tar",".7z",".gz",".rar").any { name.endsWith(it) } }
class Saf { fun openReadFdFor(file:File, volumes:Unit):ParcelFileDescriptor?=error("not tested on host") }
data class Entry(val name:String)
data class Page(val entries:List<Entry>)
data class Hit(val line:Int,val snippet:String)
class FileSystemRepository {
    val safAutoFallback=false
    val safBridge:Saf?=null
    val safVolumes=Unit
    val tempDir:File?=null
    fun listDir(path:File,sortBy:SortBy,ascending:Boolean,foldersFirst:Boolean,elevated:ElevatedFS?,elevatedFirst:Boolean):List<FileItem> =
        path.listFiles().orEmpty().map { FileItem(it) }
    fun previewArchive(f:File,password:String?,elevated:ElevatedFS?,mode:String)= runCatching {
        check(RustBridge.isLoaded())
        val entries=JSONObject(RustBridge.listArchiveDetailed(f.absolutePath)).getJSONArray("entries")
        Page(List(entries.length()) { Entry(entries.getJSONObject(it).getString("name")) })
    }
    fun searchArchiveContent(f:File,n:String,s:Boolean,b:Long,elevated:ElevatedFS?)=runCatching {
        check(RustBridge.isLoaded())
        val hits=JSONObject(RustBridge.searchArchiveContent(f.absolutePath,n,s,b,byteArrayOf())).getJSONArray("matches")
        List(hits.length()) { hits.getJSONObject(it).let { o-> Hit(o.getInt("line"),o.getString("snippet")) } }
    }
}

// Mirror the three stable production JNI declarations used by the legacy path.
// The implementations are the real symbols exported by libkarchiver_rs.
object RustBridge {
    val loadError: Throwable? = runCatching { System.loadLibrary("karchiver_rs") }.exceptionOrNull()
    fun isLoaded() = loadError == null
    @JvmStatic external fun listArchiveDetailed(archivePath:String):String
    @JvmStatic external fun searchArchiveContent(archivePath:String,needle:String,caseSensitive:Boolean,maxBytes:Long,password:ByteArray):String
}
