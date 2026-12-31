package com.kerneldroid.karchiver.data.isolation;

import android.os.SharedMemory;

// Positive result is the precise length of a read-only metadata frame;
// negative result is a typed status and carries no memory descriptor.
oneway interface IArchiveInspectionCallback {
    void onResult(int result, in @nullable SharedMemory memory);
}
