package com.kerneldroid.karchiver.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FileOpHistoryTest {

    @Test
    fun recordUndoRedoLifecycle() {
        val history = FileOpHistory(maxSize = 3)
        assertFalse(history.canUndo)
        assertFalse(history.canRedo)

        val op1 = ReversibleFileOp.CreateFolder(File("/tmp/a"))
        val op2 = ReversibleFileOp.CreateFile(File("/tmp/b.txt"))
        history.record(op1)
        history.record(op2)
        assertTrue(history.canUndo)
        assertFalse(history.canRedo)

        val undone = history.popUndo()
        assertEquals(op2, undone)
        history.pushRedo(undone!!)
        assertTrue(history.canRedo)

        val redone = history.popRedo()
        assertEquals(op2, redone)
        history.pushUndo(redone!!)
        assertFalse(history.canRedo)
    }

    @Test
    fun recordingNewOpClearsRedoAndRespectsMaxSize() {
        val history = FileOpHistory(maxSize = 2)
        val op1 = ReversibleFileOp.CreateFolder(File("/tmp/1"))
        val op2 = ReversibleFileOp.CreateFolder(File("/tmp/2"))
        val op3 = ReversibleFileOp.CreateFolder(File("/tmp/3"))
        history.record(op1)
        history.record(op2)
        val u = history.popUndo()!!
        history.pushRedo(u)
        assertTrue(history.canRedo)

        history.record(op3)
        assertFalse(history.canRedo)
        assertEquals(op3, history.popUndo())
        assertEquals(op1, history.popUndo())
        assertNull(history.popUndo())
    }
}
