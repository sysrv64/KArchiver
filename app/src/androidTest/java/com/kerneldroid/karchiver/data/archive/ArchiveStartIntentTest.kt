package com.kerneldroid.karchiver.data.archive

import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveStartIntentTest {
    @Test
    fun binderHandoffCarriesOnlyTheTaskId() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = buildServiceStartIntent(context, 42L)
        assertEquals(setOf(ArchiveService.EXTRA_TASK_ID), intent.extras!!.keySet())
        assertEquals(42L, intent.getLongExtra(ArchiveService.EXTRA_TASK_ID, 0L))
        val parcel = Parcel.obtain()
        try {
            intent.writeToParcel(parcel, 0)
            assertTrue(parcel.dataSize() < 4 * 1024)
        } finally {
            parcel.recycle()
        }
    }
}
