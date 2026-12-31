package com.kerneldroid.karchiver.data

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * FileProvider's external root is intentionally broad: users can explicitly
 * share a regular file anywhere in primary storage without copying it. The
 * root is not an authorization grant. This policy is applied both when a URI
 * is minted and when a receiver opens or queries that URI.
 */
internal object ShareProviderAdmission {
    private const val MAX_RELATIVE_BYTES = 4096

    internal data class Route(val root: String, val parts: List<String>)

    fun route(uri: Uri, authority: String): Route {
        require(uri.scheme == "content" && uri.authority == authority) { "Invalid share authority" }
        val path = requireNotNull(uri.encodedPath)
        // Bound parsing before decoding or splitting caller-supplied text.
        require(path.startsWith('/') && path.length <= MAX_RELATIVE_BYTES * 3 + 20) { "Invalid share path" }
        val slash = path.indexOf('/', 1)
        require(slash > 1 && slash < path.lastIndex) { "Invalid share path" }
        val root = path.substring(1, slash)
        require(root == "external" || root == "share_out") { "Unknown share root" }
        val relative = Uri.decode(path.substring(slash + 1))
        // FileProvider mints canonical percent encoding. Do not admit a
        // second spelling for the same path under a differently scoped grant.
        require(path == "/$root/${Uri.encode(relative, "/")}") { "Invalid share path encoding" }
        require(relative.length <= MAX_RELATIVE_BYTES &&
            relative.toByteArray(Charsets.UTF_8).size <= MAX_RELATIVE_BYTES) { "Invalid share path" }
        val parts = relative.split('/')
        require(parts.all { it.isNotEmpty() && it != "." && it != ".." && '\u0000' !in it }) {
            "Invalid share path component"
        }
        return Route(root, parts)
    }

    /**
     * Classify the relative path within the actual external root, rather than
     * trusting a particular /sdcard or /storage mount spelling. Every protected
     * component pair must name this app, not merely one matching pair somewhere
     * in the pathname.
     */
    internal fun externalPathAllowed(parts: List<String>, packageName: String): Boolean {
        for (i in 0 until parts.lastIndex) {
            if (parts[i].equals("Android", ignoreCase = true) &&
                (parts[i + 1].equals("data", ignoreCase = true) ||
                    parts[i + 1].equals("obb", ignoreCase = true))) {
                if (i + 2 >= parts.size ||
                    !parts[i + 2].equals(packageName, ignoreCase = true)) return false
            }
        }
        return true
    }

    internal fun privateRequestPathAllowed(parts: List<String>): Boolean =
        parts.size >= 2 && parts.first().startsWith("share-")

    internal data class Source(val file: File, val anchor: File, val components: List<String>) {
        /**
         * Pin each directory and finally the regular file. The final path is
         * opened read-only and non-blocking, so a changed name cannot turn the
         * read into a link traversal or an indefinitely blocked pipe open.
         * Android supplies the per-URI grant independently of this proof.
         */
        fun open(): ParcelFileDescriptor {
            var parent: ParcelFileDescriptor? = null
            try {
                require(file.canonicalFile == file) { "Share path changed" }
                val namedBefore = Os.lstat(file.path)
                require(OsConstants.S_ISREG(namedBefore.st_mode)) { "Not a regular file" }
                val anchorBefore = Os.lstat(anchor.path)
                require(anchor.canonicalFile == anchor && OsConstants.S_ISDIR(anchorBefore.st_mode)) {
                    "Invalid share directory"
                }
                parent = openDirectory(anchor.path, anchorBefore)
                for (part in components.dropLast(1)) {
                    val path = "/proc/self/fd/${checkNotNull(parent).fd}/$part"
                    val next = openDirectory(path, Os.lstat(path))
                    val previous = checkNotNull(parent)
                    parent = next
                    previous.close()
                }
                val path = "/proc/self/fd/${checkNotNull(parent).fd}/${components.last()}"
                val named = Os.lstat(path)
                require(OsConstants.S_ISREG(named.st_mode) && sameObject(namedBefore, named)) { "Share path changed" }
                val descriptor = openDescriptor(path)
                try {
                    val opened = Os.fstat(descriptor.fileDescriptor)
                    require(OsConstants.S_ISREG(opened.st_mode) && sameObject(named, opened) &&
                        sameObject(opened, Os.lstat(file.path)) && file.canonicalFile == file &&
                        sameObject(anchorBefore, Os.lstat(anchor.path))) { "Share path changed" }
                    return descriptor
                } catch (e: Exception) {
                    descriptor.close()
                    throw e
                }
            } catch (e: Exception) {
                throw FileNotFoundException("Shared regular file is unavailable").apply { initCause(e) }
            } finally {
                runCatching { parent?.close() }
            }
        }
    }

    @Suppress("DEPRECATION") // Same Android-managed primary storage root as FileProvider.
    fun resolve(context: Context, uri: Uri): Source {
        val route = route(uri, "${context.packageName}.provider")
        val rawRoot = if (route.root == "external") Environment.getExternalStorageDirectory()
            else ShareStaging.root(context.cacheDir)
        val root = rawRoot.canonicalFile
        val parts = route.parts
        val file = parts.fold(root) { parent, part -> File(parent, part) }
        require(file.canonicalFile == file) { "Share path contains a link" }
        require(Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Invalid share root" }
        if (route.root == "share_out") {
            require(privateRequestPathAllowed(parts) && ShareStaging.contains(context.cacheDir, file)) {
                "Not an explicit share request"
            }
        } else {
            require(externalPathAllowed(parts, context.packageName) &&
                !IncomingUriResolver.isInsideProtectedDataDir(file, context)) { "Protected share path" }
        }
        // Android may allow access to an app's own external data/obb directory
        // without granting read access to its parent. Open the app-owned root
        // directly; verify its canonical identity before and after opening it.
        val ownExternalRoot = route.root == "external" && parts.size > 3 &&
            parts[0].equals("Android", ignoreCase = true) &&
            (parts[1].equals("data", ignoreCase = true) || parts[1].equals("obb", ignoreCase = true)) &&
            parts[2].equals(context.packageName, ignoreCase = true)
        val anchor = if (ownExternalRoot) parts.take(3).fold(root) { parent, part -> File(parent, part) } else root
        val components = if (ownExternalRoot) parts.drop(3) else parts
        return Source(file, anchor, components)
    }

    private fun sameObject(a: StructStat, b: StructStat): Boolean =
        a.st_dev == b.st_dev && a.st_ino == b.st_ino

    private fun openDescriptor(path: String): ParcelFileDescriptor {
        val closeOnExec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) OsConstants.O_CLOEXEC else 0
        val fd = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK or closeOnExec, 0)
        return try { ParcelFileDescriptor.dup(fd) } finally { Os.close(fd) }
    }

    private fun openDirectory(path: String, before: StructStat): ParcelFileDescriptor {
        require(OsConstants.S_ISDIR(before.st_mode)) { "Invalid share directory" }
        val descriptor = openDescriptor(path)
        try {
            val opened = Os.fstat(descriptor.fileDescriptor)
            require(OsConstants.S_ISDIR(opened.st_mode) && sameObject(before, opened)) { "Share directory changed" }
            return descriptor
        } catch (e: Exception) {
            descriptor.close()
            throw e
        }
    }
}
