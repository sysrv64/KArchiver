// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.elevation

import java.io.File

/** Pin the selected directory in the command's working directory. Never copy bytes, make a
 * directory, enumerate filenames over the transport, or run archive-derived commands. */
internal fun rootSpaceCommand(directory: File): String? {
    val path = directory.path
    if (!directory.isAbsolute || path.any(Char::isISOControl) ||
        path.removePrefix("/").split('/').any { it.isEmpty() || it == "." || it == ".." }
    ) return null
    val parent = directory.parent ?: return null
    fun quote(v: String) = "'" + v.replace("'", "'\\''") + "'"
    val target = quote(path)
    val base = quote(parent)
    // "printf" emits only fixed words and numeric results; the first filename never leaves the shell.
    return """
        export LC_ALL=C PATH=/system/bin; p=$target; d=${'$'}p; state=1
        # test -e cannot distinguish a denied stat from ENOENT. Toybox/GNU stat under
        # the C locale report ENOENT explicitly; unknown diagnostics are not evidence.
        missing_leaf() {
          why=${'$'}(stat -c '%i' -- "${'$'}p" 2>&1) && return 1
          case "${'$'}why" in *': No such file or directory') return 0;; *) return 1;; esac
        }
        if [ ! -d "${'$'}p" ]; then
          missing_leaf || exit 1
          d=$base; state=0
        fi
        cd -P "${'$'}d" && [ "${'$'}(pwd -P)" = "${'$'}d" ] && [ -r . ] && [ -w . ] && [ -x . ] || exit 1
        id=${'$'}(stat -Lc '%d %i' .) || exit 1
        observe_state() {
          if first=${'$'}(find . -mindepth 1 -maxdepth 1 -print -quit 2>/dev/null); then
            if [ -z "${'$'}first" ]; then printf 1; else printf 2; fi
          else
            # Early Android Toybox lacks -quit. A successful empty listing
            # emits the sentinel first; every real child starts with "./".
            # Keep only one line and reject a failed listing with no child.
            first=${'$'}({ find . -mindepth 1 -maxdepth 1 -print 2>/dev/null && printf 'EMPTY_OK\n'; } | head -n 1) || return 1
            case "${'$'}first" in EMPTY_OK) printf 1;; ./*) printf 2;; *) return 1;; esac
          fi
        }
        if [ "${'$'}state" = 1 ]; then state=${'$'}(observe_state) || exit 1; fi
        fs=${'$'}(stat -f -c '%a %b %S %s' .) || exit 1
        [ "${'$'}(readlink -f "${'$'}d")" = "${'$'}d" ] && [ "${'$'}(stat -Lc '%d %i' "${'$'}d")" = "${'$'}id" ] || exit 1
        if [ "${'$'}state" = 0 ]; then
          missing_leaf || exit 1
        else [ "${'$'}(observe_state)" = "${'$'}state" ] || exit 1; fi
        printf '%s %s %s\n' "${'$'}id" "${'$'}fs" "${'$'}state"
    """.trimIndent()
}

internal fun parseRootSpaceAnswer(text: String, session: Any): ElevatedSpaceBudget? {
    val values = text.trim().split(' ')
    if (values.size != 7 || values.any { it.isEmpty() || it.any { c -> c !in '0'..'9' } }) return null
    val numbers = LongArray(7) { values[it].toLongOrNull() ?: return null }
    // Older Android Toybox swapped the meanings of stat -f %s and %S.
    // Use the smaller unit for available bytes and the larger for allocation;
    // do not assume the applet version or overstate free space.
    if (numbers[4] > numbers[5]) {
        val unit = numbers[4]
        numbers[4] = numbers[5]
        numbers[5] = unit
    }
    return decodeSpaceBudget("root:0", session, numbers)
}

/** A read-only stat of one selected name. The root namespace must name the same file that
 * a UID-0 broker supplied for the read-only contents scan; no file bytes are sent by su. */
internal fun rootSpaceSourceCommand(file: File): String? {
    val path = file.path
    if (!file.isAbsolute || path.any(Char::isISOControl) ||
        path.removePrefix("/").split('/').any { it.isEmpty() || it == "." || it == ".." }
    ) return null
    val q = "'" + path.replace("'", "'\\''") + "'"
    return """
        export LC_ALL=C PATH=/system/bin; p=$q
        [ "${'$'}(readlink -f "${'$'}p")" = "${'$'}p" ] && [ -f "${'$'}p" ] && [ ! -L "${'$'}p" ] && [ -r "${'$'}p" ] || exit 1
        stat -c '%d %i %s %Y %Z %h' "${'$'}p" || exit 1
        [ "${'$'}(readlink -f "${'$'}p")" = "${'$'}p" ] && [ -f "${'$'}p" ] && [ ! -L "${'$'}p" ]
    """.trimIndent()
}

internal data class RootSpaceFile(
    val session: Any, val device: Long, val inode: Long, val length: Long,
    val modifiedSeconds: Long, val changedSeconds: Long
)

internal fun parseRootSpaceFile(text: String, session: Any): RootSpaceFile? {
    val fields = text.trim().split(' ')
    if (fields.size != 6 || fields.last() != "1") return null
    val numbers = fields.map { it.toLongOrNull() ?: return null }
    if (numbers[0] <= 0L || numbers[1] == 0L || numbers[2] <= 0L) return null
    return RootSpaceFile(session, numbers[0], numbers[1], numbers[2], numbers[3], numbers[4])
}
