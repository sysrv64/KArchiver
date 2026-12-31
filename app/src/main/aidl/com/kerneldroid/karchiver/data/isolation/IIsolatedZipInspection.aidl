package com.kerneldroid.karchiver.data.isolation;

import android.os.ParcelFileDescriptor;

// One request per isolated worker instance. No paths, credentials or write handles to files.
oneway interface IIsolatedZipInspection {
    void inspect(in ParcelFileDescriptor archive, in ParcelFileDescriptor resultPipe);
    void cancel();
}
