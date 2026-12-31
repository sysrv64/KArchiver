package com.kerneldroid.karchiver.data.isolation;

import android.os.SharedMemory;

// Positive result is the exact length of a read-only operation response.
// Zero is an empty member; negative is a typed error. Neither carries memory.
oneway interface IArchiveInspectionCallback {
    void onResult(int result, in @nullable SharedMemory memory);
}
