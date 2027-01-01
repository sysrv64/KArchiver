package com.kerneldroid.karchiver.data.isolation;

import android.os.ParcelFileDescriptor;
import com.kerneldroid.karchiver.data.isolation.IArchiveInspectionCallback;

// Exactly one owner-authorized request per isolated worker. No paths or writable input handles.
oneway interface IIsolatedZipInspection {
    // Input FDs are read-only. The only writable FD is an anonymous scratch file.
    // Arguments contain bounded archive-relative identifiers or a query.
    void inspect(in ParcelFileDescriptor[] inputs, in @nullable ParcelFileDescriptor scratch, String nameHint, in byte[] password,
                 int operation, String argument, long maxBytes, IArchiveInspectionCallback callback);
    void cancel();
}
