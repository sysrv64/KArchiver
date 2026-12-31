package com.kerneldroid.karchiver.data.elevation

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Copy into a fresh private tree. Each remote regular file uses the existing
 * bounded, pinned read transport. Never follow links or skip unknown entries.
 * The entire tree must be ready before it can be published. */
internal suspend fun stageRootCopyTree(
    source: File,
    staged: File,
    listDirectory: suspend (File) -> List<ElevatedEntry>?,
    stageFile: suspend (File, File, Long) -> Boolean,
    maxDepth: Int = 64,
    maxEntries: Int = 100_000,
): Boolean {
    var remaining = maxEntries
    suspend fun stageDirectory(src: File, out: File, depth: Int): Boolean {
        currentCoroutineContext().ensureActive()
        if (depth > maxDepth) return false
        val children = listDirectory(src) ?: return false
        if (children.size > remaining) return false
        remaining -= children.size
        if (!Files.notExists(out.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        Files.createDirectory(out.toPath())
        val seen = HashSet<String>()
        for (child in children) {
            currentCoroutineContext().ensureActive()
            val name = child.file.name
            if (child.symbolicLink != false || child.size < 0 ||
                name.isEmpty() || name == "." || name == ".." ||
                child.file.absoluteFile != File(src, name).absoluteFile || !seen.add(name)) return false
            val target = File(out, name)
            if (child.isDirectory) {
                if (!stageDirectory(child.file, target, depth + 1)) return false
            } else {
                if (!stageFile(child.file, target, child.size) ||
                    !Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    target.length() != child.size) return false
            }
        }
        // Names and size/type evidence must still describe this directory.
        // This is not a claim of an atomic multi-file snapshot.
        val after = listDirectory(src) ?: return false
        return children.toSet() == after.toSet() && children.size == after.size
    }
    if (maxDepth < 0 || maxEntries < 0) return false
    return stageDirectory(source, staged, 0)
}

/** A staged object must contain ordinary files and directories only. The
 * application owns this tree; it is never sourced from a shared root path. */
internal fun isOrdinaryRootCopyTree(file: File): Boolean {
    val path = file.toPath()
    return Files.walk(path).use { paths ->
        paths.allMatch { node ->
            val attrs = Files.readAttributes(node, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            attrs.isDirectory || attrs.isRegularFile
        }
    }
}

internal fun rootCopyDestinationTreeAllowed(staged: File, destination: File, allowed: (String) -> Boolean): Boolean =
    Files.walk(staged.toPath()).use { paths ->
        paths.allMatch { path ->
            val relative = staged.toPath().relativize(path)
            allowed(destination.toPath().resolve(relative).toString())
        }
    }

/** Local reads do not need a root session. An unreadable descendant selects
 * the checked root read route before any destination has been touched. */
internal fun canReadRootCopyLocally(source: File): Boolean = runCatching {
    var readable = true
    Files.walkFileTree(source.toPath(), object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
            if (Files.isReadable(dir)) FileVisitResult.CONTINUE else {
                readable = false
                FileVisitResult.TERMINATE
            }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult =
            if (attrs.isSymbolicLink || (attrs.isRegularFile && Files.isReadable(file))) {
                FileVisitResult.CONTINUE
            } else {
                readable = false
                FileVisitResult.TERMINATE
            }
    })
    readable
}.getOrDefault(false)

internal fun canPublishRootCopyLocally(destination: File): Boolean {
    var parent = destination.absoluteFile.parentFile ?: return false
    while (Files.notExists(parent.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        parent = parent.parentFile ?: return false
    }
    return parent.isDirectory && parent.canWrite()
}

/**
 * Root-only publication is intentionally narrower than local publication.
 *
 * A pathname is safe against another *unprivileged* process changing its
 * entries only if every parent is a real root-owned directory with no group
 * or other write permission. Verify that chain from '/' before creating
 * anything below it; never infer trust from a successful final lstat alone.
 *
 * The payload is already a verified, app-private ordinary tree. Stage a new
 * object in an exclusive same-parent directory, then use exact-target rename.
 * An unsupported mv -T fails; no cp/cat fallback and no recursive deletion of
 * the old destination. A hostile root actor and filesystem/mount changes
 * are outside this guarantee. Existing nonempty directory replacement is
 * deliberately unsupported in this root-only route.
 */
internal fun rootTrustedPublishCommand(
    staged: File,
    destination: File,
    temporaryName: String,
    stagedDevice: Long,
    stagedInode: Long,
    appUid: Int,
    packageName: String,
    replaceExisting: Boolean = true,
): String? {
    val src = staged.absoluteFile
    val dst = destination.absoluteFile
    val parent = dst.parentFile ?: return null
    if (!isRootStagePath(src.path) || !isRootStagePath(dst.path) ||
        src == dst || appUid < 10_000 || stagedDevice < 0 || stagedInode <= 0 ||
        !isPrivateRootStageDirectory(src.parentFile?.path ?: return null, packageName, appUid) ||
        !temporaryName.matches(Regex("\\.karchiver-root-copy-[a-f0-9-]{36}"))) return null
    fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    val chain = generateSequence(parent) { it.parentFile }.toList().asReversed()
    val guards = chain.joinToString(" && ") { dir ->
        val q = quote(dir.path)
        // The already verified parent cannot be changed by a different app.
        // Only a missing directory is created, and its ownership is checked.
        "( if [ ! -e $q ] && [ ! -L $q ]; then mkdir -m 755 -- $q || exit 1; fi; " +
            "[ -d $q ] && [ ! -L $q ] && " +
            "meta=\$(stat -c '%u %a' -- $q) && " +
            "case \"\$meta\" in '0 '*) mode=\${meta#* };; *) exit 1;; esac && " +
            "case \"\$mode\" in [0-7][0-7][0-7]|[0-7][0-7][0-7][0-7]) true;; *) exit 1;; esac && " +
            "case \"\$mode\" in *[2367][0-7]|*[2367]) false;; *) true;; esac )"
    }
    val tmp = File(parent, temporaryName)
    if (tmp == dst) return null
    val payload = File(tmp, "payload")
    val qTmp = quote(tmp.path)
    val qSrc = quote(src.path)
    val qDst = quote(dst.path)
    val qPayload = quote(payload.path)
    val destinationGuard = if (replaceExisting) {
        "[ ! -L $qDst ] && { [ ! -e $qDst ] || [ -f $qDst ] || [ -d $qDst ]; }"
    } else {
        "[ ! -e $qDst ] && [ ! -L $qDst ]"
    }
    val move = if (replaceExisting) "mv -T -- $qPayload $qDst"
        else "mv -n -T -- $qPayload $qDst && [ ! -e $qPayload ] && [ ! -L $qPayload ]"
    return "( export PATH=/system/bin; umask 077; " +
        "[ ! -L $qSrc ] && [ \"\$(readlink -f -- $qSrc)\" = $qSrc ] && " +
        "[ \"\$(stat -c '%d %i %u' -- $qSrc)\" = '$stagedDevice $stagedInode $appUid' ] && " +
        "$guards && " +
        "$destinationGuard && mkdir -m 700 -- $qTmp || exit 1; " +
        // Cleanup only an exclusive, root-owned directory created in the
        // verified parent. No rm/chown/chmod is issued against the user target.
        "trap 'rm -rf -- \"\$1\"' EXIT; set -- $qTmp; " +
        "[ -d $qTmp ] && [ ! -L $qTmp ] && " +
        "[ \"\$(stat -c '%u %a' -- $qTmp)\" = '0 700' ] && " +
        "cp -RP -- $qSrc $qPayload && " +
        // Both names are in the same mount and trusted parent chain.
        "$move )"
}
