package com.kerneldroid.karchiver.data.elevation;

import com.kerneldroid.karchiver.data.elevation.IDirectoryCursor;

// listDir entry encoding per element: name + '\0' + isDir(0/1) + '\0' + size + '\0' + mtime + '\0' + mode, null on error; int results are 0 on success, nonzero on failure.
interface IPrivilegedFS {
    void destroy() = 16777114;
    List<String> listDir(String path) = 1;
    int deleteAll(in List<String> paths) = 2;
    int makeDirs(String path) = 3;
    int setMode(String path, int mode) = 4;
    ParcelFileDescriptor openFile(in String path, int mode) = 5;
    int renamePath(String src, String dst) = 6;
    int copyPath(String src, String dst) = 7;
    int setLastModified(String path, long millis) = 8;
    List<String> listDirPaged(String path, int offset, int limit) = 9;
    int replacePath(String src, String dst) = 10;
    ParcelFileDescriptor openLowSpaceSource(String path, int expectedUid, boolean writable) = 11;
    int serviceUid() = 12;
    String statPath(String path) = 13;
    IDirectoryCursor openDirectory(String path, boolean namesOnly) = 14;
    long[] observeSpaceDirectory(String path, int expectedUid) = 15;
    // Read-only per-directory lstat; existing listDir/openDirectory/statPath wire format is unchanged.
    IDirectoryCursor openMeasurementDirectory(String path) = 16;
}
