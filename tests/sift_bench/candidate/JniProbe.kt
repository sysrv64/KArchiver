// Linux/JVM integration smoke test against the production JNI library.
// Requires --add-opens java.base/java.io=ALL-UNNAMED solely to obtain a host raw fd.
package com.kerneldroid.karchiver.data.search
import com.kerneldroid.karchiver.data.RustBridge
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

fun main(args:Array<String>) {
    val data=File(args.single())
    check(RustBridge.isLoaded()) { RustBridge.loadError.toString() }
    val fdField=java.io.FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible=true }
    val archive=File(data, "dataset.7z")
    val req="""{"includeIndex":false,"needles":["absent in corpus"],"memberBytes":262144,"totalBytes":16777216}"""
    fun scan(fd:Int, name:String, token:Long, query:String)=JSONObject(SiftBridge.siftScan(name,fd,query,token))
    fun countFds()=File("/proc/self/fd").list()!!.size
    // Warm JVM/native class initializers before counting descriptors.
    val warm=SiftBridge.siftStart()
    try { check(!scan(-1, archive.absolutePath, warm, req).has("error")) } finally { SiftBridge.siftFinish(warm) }
    val before=countFds()
    var cancelled=0
    repeat(12) {
        val id=SiftBridge.siftStart()
        val independent=SiftBridge.siftStart()
        check(id!=0L && independent!=0L && id!=independent)
        try {
            FileInputStream(archive).use { stream ->
                val raw=fdField.getInt(stream.fd)
                val entered=CountDownLatch(1)
                val result=AtomicReference<JSONObject>()
                val worker=thread(name="sift-cancel-probe") {
                    entered.countDown()
                    try { result.set(scan(raw, archive.name, id, req)) }
                    catch (e:RuntimeException) { result.set(JSONObject().put("error", e.message)) }
                }
                check(entered.await(5,TimeUnit.SECONDS))
                Thread.sleep(1)
                SiftBridge.siftCancel(id)
                worker.join(5_000)
                check(!worker.isAlive)
                val out=checkNotNull(result.get())
                if (out.optString("error").contains("cancel",ignoreCase=true)) cancelled++
                else check(!out.has("error")) {out}
                check(stream.fd.valid()) // scan duplicates caller's FD, never consumes its ownership
            }
            val untouched=scan(-1,File(data,"dataset.zip").absolutePath, independent,
                """{"includeIndex":false,"needles":["amber-ray"],"memberBytes":262144,"totalBytes":16777216}""")
            check(untouched.getJSONArray("matches").length()>0) { untouched }
        } finally { SiftBridge.siftFinish(id); SiftBridge.siftFinish(independent) }
        check(!Thread.getAllStackTraces().keys.any { it.name=="sift-cancel-probe" && it.isAlive })
    }
    check(cancelled>0) { "No in-flight cancellations observed; use a larger, bounded fixture" }
    val after=countFds()
    check(after<=before) {"FD leak: $before -> $after"}
    println("PASS: cancellation $cancelled/12, worker joins 12/12, successful isolated peer queries 12/12, FD count $before -> $after")
}
