package com.kerneldroid.karchiver.data.isolation;

import android.os.ParcelFileDescriptor;
import com.kerneldroid.karchiver.data.isolation.IArchiveInspectionCallback;

// Exactly one owner-authorized request per isolated worker. No paths or writable input handles.
oneway interface IIsolatedZipInspection {
    // The operation-specific argument is empty, an internal member identifier,
    // or bounded Sift query JSON. It is never a filesystem destination path.
    void inspect(in ParcelFileDescriptor archive, String nameHint, in byte[] password,
                 int operation, String argument, long maxBytes, IArchiveInspectionCallback callback);
    void cancel();
}
