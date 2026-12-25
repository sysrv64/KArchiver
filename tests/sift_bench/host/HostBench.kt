package com.kerneldroid.karchiver.data.search
import com.kerneldroid.karchiver.data.FileSystemRepository
import com.kerneldroid.karchiver.data.RustBridge
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.system.measureNanoTime
fun main(args:Array<String>)=runBlocking {
    val folder=File(args[0])
    require(folder.isDirectory && folder.listFiles()?.size==1)
    check(RustBridge.isLoaded()){RustBridge.loadError.toString()}
    val deep=DeepSearch(FileSystemRepository())
    val q=parseSearchQuery(args[1])
    // Android's VM, coroutine dispatcher and JNI class loader are normally already live.
    // Prime those on a DIFFERENT archive; never access the target before first timing.
    val tmp=java.nio.file.Files.createTempDirectory("sift-prime").toFile()
    try {
        val z=File(tmp,"primer.zip")
        java.util.zip.ZipOutputStream(z.outputStream()).use { out ->
            out.putNextEntry(java.util.zip.ZipEntry("primer.txt"))
            out.write("warm reader\n".toByteArray())
            out.closeEntry()
        }
        repeat(8) {
            deep.run(tmp,parseSearchQuery(if(it%2==0) "archive:primer" else "content:warm"),
                    benchOptions(),null){}
        }
    } finally { tmp.deleteRecursively() }

    repeat(args.getOrNull(2)?.toInt() ?: 9) { i ->
        lateinit var r:DeepSearchResult
        val ns=measureNanoTime {
            r=deep.run(folder,q,benchOptions(),null){}
        }
        println("$i\t${ns/1000}\t${r.items.size}\t${r.items.firstOrNull()?.snippet.orEmpty()}")
    }
}
