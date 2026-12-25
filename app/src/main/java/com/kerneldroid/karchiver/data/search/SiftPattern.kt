package com.kerneldroid.karchiver.data.search

/** Bounded Thompson-style state set over Unicode code points; never uses java.util.regex or recurses.
 *  Supports literals, dot, positive/negative classes, anchors, escape and single-atom ?, *, +.
 *  Grouping, alternation, backreferences and counted repetition are deliberately unsupported.
 */
internal class SiftPattern private constructor(
    private val atoms: List<Atom>, private val start: Boolean, private val end: Boolean, private val sensitive: Boolean
) {
    private data class Atom(val accepts: (Int) -> Boolean, val repeat: Char)

    private val optionalBits = atoms.indices.fold(0L) { mask, i ->
        if (atoms[i].repeat == '*' || atoms[i].repeat == '?') mask or (1L shl i) else mask
    }
    private val initialStates = epsilon(1L)

    fun matches(text: String): Boolean {
        // A state bit means "waiting for atom i". The last bit is accepting.
        val accept = 1L shl atoms.size
        var states = initialStates
        if (states and accept != 0L && (!end || text.isEmpty())) return true
        var pos = 0
        while (pos < text.length) {
            val raw = Character.codePointAt(text, pos)
            pos += Character.charCount(raw)
            val c = fold(raw, sensitive)
            if (!start) states = states or initialStates
            var active = states and (accept - 1)
            var next = 0L
            while (active != 0L) {
                val i = java.lang.Long.numberOfTrailingZeros(active)
                val bit = 1L shl i
                active = active and (active - 1L)
                val atom = atoms[i]
                if (atom.accepts(c)) {
                    next = next or (bit shl 1)
                    if (atom.repeat == '*' || atom.repeat == '+') next = next or bit
                }
            }
            states = epsilon(next)
            if (states and accept != 0L && (!end || pos == text.length)) return true
            if (start && states == 0L) return false
        }
        return !start && (initialStates and accept) != 0L
    }

    private fun epsilon(initial: Long): Long {
        var states = initial
        var frontier = initial
        while (true) {
            frontier = ((frontier and optionalBits) shl 1) and states.inv()
            if (frontier == 0L) break
            states = states or frontier
        }
        return states
    }

    companion object {
        private const val MAX_ATOMS = 62
        private fun fold(c: Int, sensitive: Boolean): Int =
            if (sensitive) c else Character.toLowerCase(Character.toUpperCase(c))

        fun glob(pattern: String, sensitive: Boolean): SiftPattern? {
            if (pattern.isEmpty() || pattern.length > 256) return null
            val atoms = mutableListOf<Atom>()
            for (c in pattern.codePoints().toArray()) {
                if (c == '*'.code) {
                    if (atoms.lastOrNull()?.repeat != '*') atoms += Atom({ true }, '*')
                } else if (c == '?'.code) atoms += Atom({ true }, ' ')
                else atoms += Atom({ it == fold(c, sensitive) }, ' ')
                if (atoms.size > MAX_ATOMS) return null
            }
            return SiftPattern(atoms, true, true, sensitive)
        }

        fun regex(pattern: String, sensitive: Boolean): SiftPattern? {
            if (pattern.isEmpty() || pattern.length > 256) return null
            val p = pattern.codePoints().toArray()
            val atoms = mutableListOf<Atom>()
            val start = p.first() == '^'.code
            var i = if (start) 1 else 0
            var end = false
            while (i < p.size) {
                val c = p[i++]
                if (c == '$'.code && i == p.size) { end = true; break }
                val accept: (Int) -> Boolean = when (c) {
                    '.'.code -> { _ -> true }
                    '['.code -> {
                        val negate = p.getOrNull(i) == '^'.code
                        if (negate) i++
                        val ranges = mutableListOf<IntRange>()
                        while (i < p.size && p[i] != ']'.code) {
                            val a = fold(p[i++], sensitive)
                            if (a == '\\'.code) return null
                            val b = if (p.getOrNull(i) == '-'.code && i + 1 < p.size && p[i + 1] != ']'.code) {
                                i++
                                fold(p[i++], sensitive)
                            } else a
                            if (a > b || b == '\\'.code) return null
                            ranges += a..b
                        }
                        if (ranges.isEmpty() || p.getOrNull(i++) != ']'.code) return null
                        val predicate: (Int) -> Boolean = { x -> ranges.any { x in it } != negate }
                        predicate
                    }
                    '\\'.code -> {
                        val literal = p.getOrNull(i++) ?: return null
                        if (Character.isLetterOrDigit(literal)) return null
                        val predicate: (Int) -> Boolean = { it == fold(literal, sensitive) }
                        predicate
                    }
                    in intArrayOf('('.code, ')'.code, '|'.code, '{'.code, '}'.code, '^'.code, '$'.code, '*'.code, '+'.code, '?'.code, ']'.code) -> return null
                    else -> { x -> x == fold(c, sensitive) }
                }
                val repeat = p.getOrNull(i)?.takeIf { it == '*'.code || it == '+'.code || it == '?'.code }
                if (repeat != null) i++
                atoms += Atom(accept, repeat?.toChar() ?: ' ')
                if (atoms.size > MAX_ATOMS) return null
            }
            return SiftPattern(atoms, start, end, sensitive)
        }
    }
}
