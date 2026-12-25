// Compile-only host adapter: no Android, SAF or elevated path is simulated.
package android.os
import java.io.Closeable
import java.io.InputStream
class ParcelFileDescriptor : Closeable {
    val fd:Int get() = error("SAF is not part of this host benchmark")
    override fun close() {}
    class AutoCloseInputStream(fd: ParcelFileDescriptor):InputStream(){
        override fun read():Int=error("SAF unsupported")
    }
}
