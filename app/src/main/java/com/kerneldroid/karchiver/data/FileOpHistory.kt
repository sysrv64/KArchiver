package com.kerneldroid.karchiver.data

import com.kerneldroid.karchiver.data.trash.TrashEntry
import java.io.File

data class StagedDeleteItem(
    val originalPath: String,
    val stagedPath: String,
)

sealed interface ReversibleFileOp {
    data class Rename(val parent: File, val oldName: String, val newName: String) : ReversibleFileOp
    data class CreateFolder(val dir: File) : ReversibleFileOp
    data class CreateFile(val file: File) : ReversibleFileOp
    data class Move(val pairs: List<Pair<File, File>>) : ReversibleFileOp
    data class Copy(val pairs: List<Pair<File, File>>) : ReversibleFileOp
    data class TrashDelete(val entries: List<TrashEntry>) : ReversibleFileOp
    data class StageDelete(val items: List<StagedDeleteItem>) : ReversibleFileOp
}

class FileOpHistory(
    private val maxSize: Int = 30,
    private val onEvict: (ReversibleFileOp) -> Unit = {},
) {
    private val undoStack = ArrayDeque<ReversibleFileOp>()
    private val redoStack = ArrayDeque<ReversibleFileOp>()

    val canUndo: Boolean
        get() = undoStack.isNotEmpty()

    val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    fun record(op: ReversibleFileOp) {
        undoStack.addLast(op)
        while (undoStack.size > maxSize) {
            onEvict(undoStack.removeFirst())
        }
        clearRedo()
    }

    fun popUndo(): ReversibleFileOp? = undoStack.removeLastOrNull()

    fun pushUndo(op: ReversibleFileOp) {
        undoStack.addLast(op)
        while (undoStack.size > maxSize) {
            onEvict(undoStack.removeFirst())
        }
    }

    fun popRedo(): ReversibleFileOp? = redoStack.removeLastOrNull()

    fun pushRedo(op: ReversibleFileOp) {
        redoStack.addLast(op)
        while (redoStack.size > maxSize) {
            onEvict(redoStack.removeFirst())
        }
    }

    fun clearRedo() {
        while (redoStack.isNotEmpty()) {
            onEvict(redoStack.removeFirst())
        }
    }

    fun clear() {
        while (undoStack.isNotEmpty()) {
            onEvict(undoStack.removeFirst())
        }
        clearRedo()
    }
}
