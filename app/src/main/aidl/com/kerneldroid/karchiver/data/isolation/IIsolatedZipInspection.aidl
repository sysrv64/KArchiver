package com.kerneldroid.karchiver.data.isolation;

import android.os.ParcelFileDescriptor;
import com.kerneldroid.karchiver.data.isolation.IArchiveInspectionCallback;

// Exactly one owner-authorized request per isolated worker. No paths or writable input handles.
oneway interface IIsolatedZipInspection {
    void inspect(in ParcelFileDescriptor archive, String nameHint, in byte[] password,
                 int operation, String entryName, long maxBytes, IArchiveInspectionCallback callback);
    void cancel();
}
