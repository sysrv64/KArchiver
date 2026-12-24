package com.kerneldroid.karchiver.data.elevation
import android.os.ParcelFileDescriptor
import java.io.File
class ElevatedFS {
    fun openReadFd(path: String):ParcelFileDescriptor? = error("not tested on host")
    fun copyInto(src:File, dst:File):Boolean=error("not tested on host")
}
fun canUseElevatedForPath(path:String, write:Boolean)=false
fun isAndroidDataOrObbPath(path:String)=false
fun isAndroidSystemPath(path:String)=false
